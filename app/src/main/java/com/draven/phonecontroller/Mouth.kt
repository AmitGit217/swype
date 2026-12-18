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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The spoken voice. Offline neural text-to-speech played through an AudioTrack on the voice-call stream,
 * so the phone's echo canceller knows what it is playing.
 *
 * 0.3.21 upgrades:
 *  - Kokoro-82M fp32 streaming neural voice (24 kHz, EN af_heart sid 3, ES ef_dora sid 28) via
 *    [com.k2fsa.sherpa.onnx.OfflineTts.generateWithCallback] for ~0.2s time-to-first-audio and instant
 *    native abort on barge-in / orb tap (returning 0 from the callback when [gen] changes).
 *  - Piper VITS remains installed for instant ultra-short cues (<= 14 chars) and automatic fallback.
 *  - Single-thread AudioTrack ownership: [playLoop] exclusively calls pause/flush/write/release, and
 *    writes in 20 ms WRITE_NON_BLOCKING slices with a 2 s stall guard so [stopInternal] never deadlocks.
 *  - 5 s Android TTS init watchdog so fallback speech can never hang waiting for TextToSpeech.onInit.
 */
class Mouth(private val ctx: Context) {
    private data class AudioChunk(
        val gen: Int,
        val samples: FloatArray,
        val rate: Int,
        val endOfSentence: Boolean,
    )

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var gen = 0
    private val sentences = LinkedBlockingQueue<Pair<Int, String>>()
    private val audio = LinkedBlockingQueue<AudioChunk>()
    private val pending = AtomicInteger(0)
    private val flushRequested = AtomicBoolean(false)

    // Owned exclusively by playLoop (and release() after playLoop exits).
    private var track: AudioTrack? = null
    private var written = 0L
    private var lastPlayedGen = -1

    @Volatile private var routeChecksLeft = 0
    private var onDone: (() -> Unit)? = null
    @Volatile private var lang = "en"
    private val unsaid = ArrayList<String>()
    @Volatile var speaking = false
        private set
    /** "kokoro" when Kokoro fp32 spoke, "neural" when Piper spoke, "android" on Android TTS fallback. */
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
        flushRequested.set(true)
        sentences.clear(); audio.clear()
        synchronized(unsaid) { unsaid.clear() }
        synchronized(fallbackWaiting) { fallbackWaiting.clear() }
        main.post { onAudioLevel?.invoke(0f) }
        try { fallback?.stop() } catch (_: Throwable) { }
    }

    fun release() {
        alive = false
        stopInternal()
        synth.interrupt(); player.interrupt()
        try { player.join(250) } catch (_: Throwable) { }
        try { track?.release() } catch (_: Throwable) { }
        track = null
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
            val spokenText = VoiceText.forSpeech(s, l)
            val isShortCue = s.trim().length <= SHORT_CUE_CHARS

            // Prefer Kokoro fp32 streaming for natural speech (skip for ultra-short cues when Piper is already ready).
            val kokoro = if (!isShortCue || VoiceModels.voice(ctx, l) == null) VoiceModels.kokoroVoice(ctx, l) else null
            if (kokoro != null) {
                if (synthKokoroStreaming(kokoro, g, s, spokenText, l)) continue
                if (g != gen || !alive) continue
            }

            // Piper VITS (instant cues + seamless automatic fallback).
            val tts = VoiceModels.voice(ctx, l)
            if (tts == null) { problem("neural voice not loaded: " + VoiceModels.error); toFallback(g, s, l); continue }
            try {
                val out = tts.generate(spokenText, VoiceModels.speaker(l), VoicePolicy.sentenceSpeed(s, l))
                if (g != gen) continue
                if (VoicePolicy.isSilent(out.samples)) { problem("neural voice gave silence for: " + s.take(30)); toFallback(g, s, l); continue }
                val rate = if (out.sampleRate > 0) out.sampleRate else tts.sampleRate()
                engine = "neural"
                val tailMs = if (VoiceText.isClauseChunk(s)) VoicePolicy.CLAUSE_TAIL_MS else VoicePolicy.TAIL_MS
                audio.put(AudioChunk(g, VoicePolicy.shapeSentence(out.samples, rate, tailMs), rate, endOfSentence = true))
            } catch (t: Throwable) {
                problem("neural voice failed", t)
                toFallback(g, s, l)
            }
        }
    }

    /**
     * Streams Kokoro fp32 chunks straight to [audio] via generateWithCallback (~0.2s first audio).
     * Returning 0 from the callback aborts native synthesis immediately on barge-in or orb tap.
     * Returns true if Kokoro handled the sentence (or it was cancelled); false to fall back to Piper.
     */
    private fun synthKokoroStreaming(
        kokoro: com.k2fsa.sherpa.onnx.OfflineTts,
        g: Int,
        rawSentence: String,
        spokenText: String,
        l: String,
    ): Boolean {
        return try {
            val rate = kokoro.sampleRate().let { if (it > 0) it else VoiceModels.KOKORO_RATE }
            val speed = if (l == "es") 1.04f else 1.02f
            var emittedAny = false
            val out = kokoro.generateWithCallback(spokenText, VoiceModels.kokoroSpeaker(l), speed) { chunk ->
                if (g != gen || !alive) return@generateWithCallback 0
                if (chunk.isNotEmpty() && !VoicePolicy.isSilent(chunk)) {
                    emittedAny = true
                    engine = "kokoro"
                    audio.put(AudioChunk(g, chunk, rate, endOfSentence = false))
                }
                if (g == gen && alive) 1 else 0
            }
            if (g != gen || !alive) return true
            if (!emittedAny) {
                if (out != null && !VoicePolicy.isSilent(out.samples)) {
                    engine = "kokoro"
                    val tailMs = if (VoiceText.isClauseChunk(rawSentence)) VoicePolicy.CLAUSE_TAIL_MS else VoicePolicy.TAIL_MS
                    audio.put(AudioChunk(g, VoicePolicy.shapeSentence(out.samples, rate, tailMs), rate, endOfSentence = true))
                    return true
                }
                problem("kokoro gave silence for: " + rawSentence.take(30))
                return false
            }
            // Add a short natural breath tail at end of streamed sentence and mark sentence complete.
            val tailMs = if (VoiceText.isClauseChunk(rawSentence)) VoicePolicy.CLAUSE_TAIL_MS else VoicePolicy.TAIL_MS
            val tailSamples = FloatArray((tailMs * rate / 1000).coerceAtLeast(0))
            audio.put(AudioChunk(g, tailSamples, rate, endOfSentence = true))
            true
        } catch (t: Throwable) {
            problem("kokoro streaming failed", t)
            false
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

    /** Executed exclusively on playLoop's thread so AudioTrack never sees concurrent pause/flush/write. */
    private fun flushTrackOnPlayThread() {
        flushRequested.set(false)
        track?.let { t ->
            try {
                if (t.playState == AudioTrack.PLAYSTATE_PLAYING) t.pause()
                t.flush()
            } catch (_: Throwable) { }
        }
        written = 0L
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
                if (routeChecksLeft > 1) routeChecksLeft = 1
            } else {
                routeChecksLeft = 0
            }
        } catch (t2: Throwable) { Log.w(TAG, "route check", t2) }
    }

    private fun playLoop() {
        while (alive) {
            if (flushRequested.get()) flushTrackOnPlayThread()
            val chunk = try { audio.poll(100, TimeUnit.MILLISECONDS) ?: continue } catch (_: InterruptedException) { return }
            if (flushRequested.get()) flushTrackOnPlayThread()
            val g = chunk.gen
            if (g != gen) continue
            val samples = chunk.samples
            val rate = chunk.rate
            val l = lang
            try {
                val t = ensureTrack(rate)
                if (lastPlayedGen != g) {
                    flushTrackOnPlayThread()
                    duckGain = duckTarget
                    lastPlayedGen = g
                }
                if (samples.isNotEmpty()) {
                    val pcm = VoicePolicy.toPcm16(samples, VoicePolicy.speakerGain(samples))
                    if (t.playState != AudioTrack.PLAYSTATE_PLAYING) t.play()
                    // Write in 20 ms WRITE_NON_BLOCKING slices so barge-in / orb tap cuts within ~20 ms and never deadlocks.
                    var off = 0
                    val slice = (rate / 50).coerceAtLeast(160)
                    var zeroWriteSince = 0L
                    while (off < pcm.size && g == gen && alive && !flushRequested.get()) {
                        val n = minOf(slice, pcm.size - off)
                        val nextGain = VoicePolicy.nextDuckGain(duckGain, duckTarget)
                        val cb = onAudioLevel
                        if (cb != null && g == gen) {
                            val endIdx = minOf(off + n, samples.size)
                            val lvl = if (off < endIdx) VoicePolicy.rmsLevel(samples.copyOfRange(off, endIdx)) * nextGain else 0f
                            main.post { if (g == gen) cb.invoke(lvl) }
                        }
                        val w = if (duckGain == 1f && nextGain == 1f) {
                            t.write(pcm, off, n, AudioTrack.WRITE_NON_BLOCKING)
                        } else {
                            val ramped = VoicePolicy.applyGainRamp(pcm, off, n, duckGain, nextGain)
                            t.write(ramped, 0, ramped.size, AudioTrack.WRITE_NON_BLOCKING)
                        }
                        if (w < 0) throw IllegalStateException("audio write error $w")
                        if (w == 0) {
                            val now = System.currentTimeMillis()
                            if (zeroWriteSince == 0L) zeroWriteSince = now
                            else if (now - zeroWriteSince > WRITE_STALL_MS) throw IllegalStateException("audio track stalled")
                            Thread.sleep(8)
                            continue
                        }
                        zeroWriteSince = 0L
                        duckGain = nextGain
                        off += w
                        if (g == gen) written += w
                        checkRoute(t)
                    }
                }
                if (g != gen || flushRequested.get()) {
                    flushTrackOnPlayThread()
                    continue
                }
                if (chunk.endOfSentence) {
                    sentenceDone()
                    if (pending.get() <= 0) {
                        // Wait for the last sentence to leave the speaker, bounded by a strict deadline.
                        val end = written
                        val drainMs = (samples.size * 1000L / rate.coerceAtLeast(1)).coerceIn(200L, 4_000L) + 500L
                        val deadline = System.currentTimeMillis() + drainMs
                        while (g == gen && !flushRequested.get() && (t.playbackHeadPosition.toLong() and 0xffffffffL) < end && System.currentTimeMillis() < deadline) {
                            Thread.sleep(20)
                        }
                        if (g == gen && !flushRequested.get()) finish(g)
                    }
                }
            } catch (_: InterruptedException) { return } catch (t: Throwable) {
                problem("voice playback failed", t)
                try { track?.release() } catch (_: Throwable) { }
                track = null
                written = 0L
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
        // Watchdog: if Android TTS never calls onInit within 5s, mark unavailable so fallbackWaiting can never hang.
        main.postDelayed({
            if (fallbackState == 0) {
                fallbackState = -1
                problem("Android voice init timed out")
                val waiting = synchronized(fallbackWaiting) { ArrayList(fallbackWaiting).also { fallbackWaiting.clear() } }
                waiting.forEach { (g, _, _) -> fallbackDone("$g") }
            }
        }, FALLBACK_INIT_TIMEOUT_MS)

        try {
            fallback = TextToSpeech(ctx.applicationContext) { st ->
                main.post {
                    if (fallbackState == -1) return@post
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

    companion object {
        private const val TAG = "Swype/voice"
        private const val SHORT_CUE_CHARS = 14
        private const val WRITE_STALL_MS = 2_000L
        private const val FALLBACK_INIT_TIMEOUT_MS = 5_000L
    }
}
