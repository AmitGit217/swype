package com.draven.phonecontroller

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The spoken voice. Offline neural text-to-speech (Piper via sherpa-onnx) played through an AudioTrack on
 * the voice-call stream, so the phone's echo canceller knows what it is playing.
 *
 * Sentence by sentence: the reply is split into sentences; the first one plays as soon as it is synthesized
 * while the next ones are synthesized behind it. [append] adds more text while it is already talking (for
 * replies that stream in). [stop] cuts the voice at once (barge-in) and returns what was left unsaid.
 *
 * 0.3.10, so the voice is always heard:
 *  - 16-bit PCM (float output is not taken by every Samsung call path) raised to a clear level,
 *  - the track's real output device is checked; the earpiece (without headphones) is moved to the loudspeaker,
 *  - any sentence the neural voice can't say (model not loaded, error, silent audio, track failure) is said
 *    by Android's own TextToSpeech, which is started up front so it is ready; nothing is dropped silently,
 *  - every failure is logged (tag Swype/voice) and kept in [status].
 */
class Mouth(private val ctx: Context) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var gen = 0
    private val sentences = LinkedBlockingQueue<Pair<Int, String>>()
    private val audio = LinkedBlockingQueue<Triple<Int, FloatArray, Int>>()
    private val pending = AtomicInteger(0)
    @Volatile private var track: AudioTrack? = null
    /** Frames written since the track was last flushed (owned exclusively by playLoop). */
    private var written = 0L
    private var lastPlayedGen = -1
    @Volatile private var routeChecksLeft = 0
    private var onDone: (() -> Unit)? = null
    @Volatile private var lang = "en"
    private val unsaid = ArrayList<String>()
    @Volatile var speaking = false
        private set
    /** "neural" once Piper spoke, "android" when it fell back to the phone's TTS. */
    @Volatile var engine = ""
        private set
    /** Last problem with the voice ("" when fine). */
    @Volatile var status = ""
        private set
    /** Live [0, 1] playback energy for animating the call orb (called on main thread). */
    @Volatile var onAudioLevel: ((Float) -> Unit)? = null
    /** Smooth full-duplex ducking target (1f normal, VoicePolicy.DUCK_GAIN while user starts speaking). */
    @Volatile private var duckTarget = 1f
    private var duckGain = 1f

    private var fallback: TextToSpeech? = null
    @Volatile private var fallbackState = 0 // 0 starting, 1 ready, -1 unavailable
    private val fallbackWaiting = ArrayList<Triple<Int, String, String>>()
    @Volatile private var alive = true

    private val synth = Thread({ synthLoop() }, "mouth-synth").apply { start() }
    private val player = Thread({ playLoop() }, "mouth-play").apply { priority = Thread.MAX_PRIORITY; start() }

    init { startFallback() }

    /** Speaks [text] (replacing anything still being said). [done] runs on the main thread when finished. */
    fun speak(text: String, language: String, done: (() -> Unit)? = null) {
        stopInternal()
        lang = if (language == "es") "es" else "en"
        onDone = done
        val parts = VoiceText.speakChunks(text)
        if (parts.isEmpty()) { finish(gen); return }
        speaking = true
        routeChecksLeft = 6
        val g = gen
        synchronized(unsaid) { unsaid.clear(); unsaid.addAll(parts) }
        pending.set(parts.size)
        parts.forEach { sentences.put(g to it) }
    }

    /** More text for the reply being spoken (streamed answers). */
    fun append(text: String) {
        if (!speaking) { speak(text, lang, onDone); return }
        val parts = VoiceText.sentences(text)
        synchronized(unsaid) { unsaid.addAll(parts) }
        pending.addAndGet(parts.size)
        parts.forEach { sentences.put(gen to it) }
    }

    /** Smoothly lowers (or restores) loudspeaker playback gain on potential barge-in without cutting the sentence. */
    fun duck(ducked: Boolean) {
        duckTarget = if (ducked) VoicePolicy.DUCK_GAIN else 1f
    }

    /** Stops the voice now. Returns the sentences it had not finished saying (to resume after a false alarm). */
    fun stop(): String {
        val left = synchronized(unsaid) { unsaid.joinToString(" ") }
        stopInternal()
        onDone = null
        return left
    }

    private fun stopInternal() {
        gen++
        speaking = false
        duckTarget = 1f
        pending.set(0)
        sentences.clear(); audio.clear()
        synchronized(unsaid) { unsaid.clear() }
        synchronized(fallbackWaiting) { fallbackWaiting.clear() }
        main.post { onAudioLevel?.invoke(0f) }
        track?.let { try { it.pause(); it.flush() } catch (_: Throwable) { } }
        try { fallback?.stop() } catch (_: Throwable) { }
    }

    fun release() {
        alive = false
        stopInternal()
        synth.interrupt(); player.interrupt()
        try { track?.release() } catch (_: Throwable) { }
        try { fallback?.shutdown() } catch (_: Throwable) { }
    }

    private fun problem(msg: String, t: Throwable? = null) {
        status = msg.take(80)
        if (t != null) Log.w(TAG, msg, t) else Log.w(TAG, msg)
    }

    private fun synthLoop() {
        while (alive) {
            val (g, s) = try { sentences.poll(500, TimeUnit.MILLISECONDS) ?: continue } catch (_: InterruptedException) { return }
            if (g != gen) continue
            val l = lang
            val tts = VoiceModels.voice(ctx, l)
            if (tts == null) { problem("neural voice not loaded: " + VoiceModels.error); toFallback(g, s, l); continue }
            try {
                val spokenText = VoiceText.forSpeech(s, l)
                val out = tts.generate(spokenText, VoiceModels.speaker(l), VoicePolicy.sentenceSpeed(s, l))
                if (g != gen) continue
                if (VoicePolicy.isSilent(out.samples)) { problem("neural voice gave silence for: " + s.take(30)); toFallback(g, s, l); continue }
                val rate = if (out.sampleRate > 0) out.sampleRate else tts.sampleRate()
                engine = "neural"
                // Natural breath-sized gaps (shorter for speculative first-clause breaks) and click-free edges.
                val tailMs = if (VoiceText.isClauseChunk(s)) VoicePolicy.CLAUSE_TAIL_MS else VoicePolicy.TAIL_MS
                audio.put(Triple(g, VoicePolicy.shapeSentence(out.samples, rate, tailMs), rate))
            } catch (t: Throwable) {
                problem("neural voice failed", t)
                toFallback(g, s, l)
            }
        }
    }

    private fun ensureTrack(rate: Int): AudioTrack {
        track?.let { if (it.sampleRate == rate && it.state == AudioTrack.STATE_INITIALIZED) return it; try { it.release() } catch (_: Throwable) { }; written = 0 }
        val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(minBuf, rate / 5 * 2)) // >= 200 ms
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (t.state != AudioTrack.STATE_INITIALIZED) { t.release(); throw IllegalStateException("audio track not initialized") }
        track = t
        return t
    }

    /** The voice must not end up on the earpiece when no headphones are connected (Samsung VoIP default). */
    private fun checkRoute(t: AudioTrack) {
        if (routeChecksLeft <= 0) return
        routeChecksLeft--
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val type = t.routedDevice?.type ?: return // HAL may not have committed the route on slice 1; retry next slice.
            Log.i(TAG, "voice plays on device type $type (call route ${CallAudio.lastRoute})")
            if (VoicePolicy.needsSpeakerFix(type, CallAudio.headphones(am))) {
                problem("voice was on the earpiece; moving it to the loudspeaker")
                CallAudio.route(am)
                // Keep one more check on a later slice to verify the route actually moved.
                if (routeChecksLeft > 1) routeChecksLeft = 1
            } else {
                routeChecksLeft = 0
            }
        } catch (t2: Throwable) { Log.w(TAG, "route check", t2) }
    }

    private fun playLoop() {
        while (alive) {
            val (g, samples, rate) = try { audio.poll(500, TimeUnit.MILLISECONDS) ?: continue } catch (_: InterruptedException) { return }
            if (g != gen) continue
            val l = lang
            try {
                val t = ensureTrack(rate)
                if (lastPlayedGen != g) {
                    // Flush on playLoop's own thread so playbackHeadPosition and written always start at 0 together.
                    try { t.pause(); t.flush() } catch (_: Throwable) { }
                    written = 0L
                    duckGain = duckTarget
                    lastPlayedGen = g
                }
                val pcm = VoicePolicy.toPcm16(samples, VoicePolicy.speakerGain(samples))
                if (t.playState != AudioTrack.PLAYSTATE_PLAYING) t.play()
                // Write in small slices so a barge-in ducks or stops within ~50 ms.
                var off = 0
                val slice = rate / 20
                while (off < pcm.size && g == gen && alive) {
                    val n = minOf(slice, pcm.size - off)
                    val nextGain = VoicePolicy.nextDuckGain(duckGain, duckTarget)
                    val cb = onAudioLevel
                    if (cb != null && g == gen) {
                        val endIdx = minOf(off + n, samples.size)
                        val lvl = if (off < endIdx) VoicePolicy.rmsLevel(samples.copyOfRange(off, endIdx)) * nextGain else 0f
                        main.post { if (g == gen) cb.invoke(lvl) }
                    }
                    val w = if (duckGain == 1f && nextGain == 1f) {
                        t.write(pcm, off, n, AudioTrack.WRITE_BLOCKING)
                    } else {
                        val ramped = VoicePolicy.applyGainRamp(pcm, off, n, duckGain, nextGain)
                        t.write(ramped, 0, ramped.size, AudioTrack.WRITE_BLOCKING)
                    }
                    duckGain = nextGain
                    if (w < 0) throw IllegalStateException("audio write error $w")
                    if (w == 0) break
                    off += w
                    if (g == gen) written += w
                    checkRoute(t)
                }
                if (g != gen) continue
                sentenceDone()
                if (pending.get() <= 0) {
                    // Wait for the last sentence to actually leave the speaker before saying "done".
                    val end = written
                    val deadline = System.currentTimeMillis() + samples.size * 1000L / rate + 600
                    while (g == gen && (t.playbackHeadPosition.toLong() and 0xffffffffL) < end && System.currentTimeMillis() < deadline) Thread.sleep(20)
                    finish(g)
                }
            } catch (_: InterruptedException) { return } catch (t: Throwable) {
                // The neural audio couldn't be played: say the sentence with Android's voice instead.
                problem("voice playback failed", t)
                try { track?.release() } catch (_: Throwable) { }
                track = null
                val s = synchronized(unsaid) { unsaid.firstOrNull() }
                if (s != null && g == gen) toFallback(g, s, l) else { sentenceDone(); if (pending.get() <= 0) finish(g) }
            }
        }
    }

    private fun sentenceDone() {
        synchronized(unsaid) { if (unsaid.isNotEmpty()) unsaid.removeAt(0) }
        pending.decrementAndGet()
    }

    private fun finish(g: Int) {
        main.post {
            if (g != gen) return@post
            speaking = false
            onAudioLevel?.invoke(0f)
            val f = onDone
            onDone = null
            f?.invoke()
        }
    }

    // ---------- Android TextToSpeech: whenever the neural voice can't say a sentence ----------

    private fun startFallback() {
        try {
            fallback = TextToSpeech(ctx.applicationContext) { st ->
                main.post {
                    fallbackState = if (st == TextToSpeech.SUCCESS) 1 else -1
                    if (fallbackState == 1) {
                        try {
                            fallback?.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                        } catch (_: Throwable) { }
                        fallback?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(id: String?) {}
                            override fun onDone(id: String?) { fallbackDone(id) }
                            @Deprecated("Deprecated in Java") override fun onError(id: String?) { fallbackDone(id) }
                        })
                    } else problem("Android voice unavailable")
                    val waiting = synchronized(fallbackWaiting) { ArrayList(fallbackWaiting).also { fallbackWaiting.clear() } }
                    waiting.forEach { (g, s, l) -> speakFallback(g, s, l) }
                }
            }
        } catch (t: Throwable) { fallbackState = -1; problem("Android voice failed to start", t) }
    }

    private fun toFallback(g: Int, s: String, l: String) {
        main.post { if (g == gen) speakFallback(g, s, l) }
    }

    private fun speakFallback(g: Int, s: String, l: String) {
        if (g != gen) return
        val t = fallback
        when {
            t == null || fallbackState == -1 -> { fallbackDone("$g"); return }
            fallbackState == 0 -> { synchronized(fallbackWaiting) { fallbackWaiting.add(Triple(g, s, l)) }; return }
        }
        engine = "android"
        try { t!!.language = if (l == "es") Locale("es", "ES") else Locale.US } catch (_: Throwable) { }
        val r = try { t!!.speak(s, TextToSpeech.QUEUE_ADD, null, "$g") } catch (_: Throwable) { TextToSpeech.ERROR }
        if (r != TextToSpeech.SUCCESS) { problem("Android voice refused the sentence"); fallbackDone("$g") }
    }

    private fun fallbackDone(id: String?) {
        val g = id?.toIntOrNull() ?: return
        if (g != gen) return
        sentenceDone()
        if (pending.get() <= 0) finish(g)
    }

    companion object { private const val TAG = "Swype/voice" }
}
