package com.draven.phonecontroller

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The spoken voice. Offline neural text-to-speech (Piper via sherpa-onnx) played through an AudioTrack on
 * the voice-call stream, so the phone's echo canceller knows what it is playing.
 *
 * Sentence by sentence: the reply is split into sentences; the first one plays as soon as it is synthesized
 * while the next ones are synthesized behind it. [append] adds more text while it is already talking (for
 * replies that stream in). [stop] cuts the voice at once (barge-in) and returns what was left unsaid.
 * If the neural voice can't load, Android's own TextToSpeech is used instead (fallback only).
 */
class Mouth(private val ctx: Context) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var gen = 0
    private val sentences = LinkedBlockingQueue<Pair<Int, String>>()
    private val audio = LinkedBlockingQueue<Pair<Int, FloatArray>>()
    @Volatile private var pending = 0
    @Volatile private var track: AudioTrack? = null
    /** Frames written since the track was last flushed (its playback head counts from there). */
    @Volatile private var written = 0L
    private var onDone: (() -> Unit)? = null
    private var lang = "en"
    private val unsaid = ArrayList<String>()
    @Volatile var speaking = false
        private set
    /** "neural" once Piper spoke, "android" when it fell back to the phone's TTS. */
    @Volatile var engine = ""
        private set

    private var fallback: TextToSpeech? = null
    private var fallbackReady = false
    private var alive = true

    private val synth = Thread({ synthLoop() }, "mouth-synth").apply { start() }
    private val player = Thread({ playLoop() }, "mouth-play").apply { priority = Thread.MAX_PRIORITY; start() }

    /** Speaks [text] (replacing anything still being said). [done] runs on the main thread when finished. */
    fun speak(text: String, language: String, done: (() -> Unit)? = null) {
        stopInternal()
        lang = if (language == "es") "es" else "en"
        onDone = done
        val parts = VoiceText.sentences(text)
        if (parts.isEmpty()) { finish(gen); return }
        speaking = true
        val g = gen
        synchronized(unsaid) { unsaid.clear(); unsaid.addAll(parts) }
        pending = parts.size
        parts.forEach { sentences.put(g to it) }
    }

    /** More text for the reply being spoken (streamed answers). */
    fun append(text: String) {
        if (!speaking) { speak(text, lang, onDone); return }
        val parts = VoiceText.sentences(text)
        synchronized(unsaid) { unsaid.addAll(parts) }
        pending += parts.size
        parts.forEach { sentences.put(gen to it) }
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
        pending = 0
        sentences.clear(); audio.clear()
        synchronized(unsaid) { unsaid.clear() }
        track?.let { try { it.pause(); it.flush() } catch (_: Throwable) { } }
        written = 0
        try { fallback?.stop() } catch (_: Throwable) { }
    }

    fun release() {
        alive = false
        stopInternal()
        synth.interrupt(); player.interrupt()
        try { track?.release() } catch (_: Throwable) { }
        try { fallback?.shutdown() } catch (_: Throwable) { }
    }

    private fun synthLoop() {
        while (alive) {
            val (g, s) = try { sentences.poll(500, TimeUnit.MILLISECONDS) ?: continue } catch (_: InterruptedException) { return }
            if (g != gen) continue
            val l = lang
            val tts = VoiceModels.voice(ctx, l)
            if (tts == null) { main.post { if (g == gen) speakFallback(g, s, l) }; continue }
            try {
                val out = tts.generate(s, VoiceModels.speaker(l), if (l == "es") 1.05f else 1.0f)
                if (g != gen) continue
                engine = "neural"
                audio.put(g to out.samples)
            } catch (_: Throwable) {
                main.post { if (g == gen) speakFallback(g, s, l) }
            }
        }
    }

    private fun ensureTrack(rate: Int): AudioTrack {
        track?.let { if (it.sampleRate == rate) return it; it.release(); written = 0 }
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT), rate))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = t
        return t
    }

    private fun playLoop() {
        while (alive) {
            val (g, samples) = try { audio.poll(500, TimeUnit.MILLISECONDS) ?: continue } catch (_: InterruptedException) { return }
            if (g != gen) continue
            try {
                val rate = VoiceModels.voice(ctx, lang)?.sampleRate() ?: 22050
                val t = ensureTrack(rate)
                if (t.playState != AudioTrack.PLAYSTATE_PLAYING) t.play()
                // Write in small slices so a barge-in stops within ~50 ms.
                var off = 0
                val slice = rate / 20
                while (off < samples.size && g == gen && alive) {
                    val n = minOf(slice, samples.size - off)
                    val w = t.write(samples, off, n, AudioTrack.WRITE_BLOCKING)
                    if (w <= 0) break
                    off += w
                    written += w
                }
                if (g != gen) continue
                synchronized(unsaid) { if (unsaid.isNotEmpty()) unsaid.removeAt(0) }
                pending--
                if (pending <= 0) {
                    // Wait for the last sentence to actually leave the speaker before saying "done".
                    val end = written
                    val deadline = System.currentTimeMillis() + samples.size * 1000L / rate + 600
                    while (g == gen && (t.playbackHeadPosition.toLong() and 0xffffffffL) < end && System.currentTimeMillis() < deadline) Thread.sleep(20)
                    finish(g)
                }
            } catch (_: InterruptedException) { return } catch (_: Throwable) { finish(g) }
        }
    }

    private fun finish(g: Int) {
        main.post {
            if (g != gen) return@post
            speaking = false
            val f = onDone
            onDone = null
            f?.invoke()
        }
    }

    // ---------- Android TextToSpeech, only if the neural voice failed ----------

    private fun speakFallback(g: Int, s: String, l: String) {
        val t = fallback
        if (t == null) {
            fallback = TextToSpeech(ctx) { st ->
                main.post {
                    fallbackReady = st == TextToSpeech.SUCCESS
                    fallback?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(id: String?) {}
                        override fun onDone(id: String?) { fallbackDone(id) }
                        @Deprecated("Deprecated in Java") override fun onError(id: String?) { fallbackDone(id) }
                    })
                    speakFallback(g, s, l)
                }
            }
            return
        }
        if (!fallbackReady) { fallbackDone("$g"); return }
        engine = "android"
        try { t.language = if (l == "es") Locale("es", "ES") else Locale.US } catch (_: Throwable) { }
        t.speak(s, TextToSpeech.QUEUE_ADD, null, "$g")
    }

    private fun fallbackDone(id: String?) {
        val g = id?.toIntOrNull() ?: return
        synchronized(unsaid) { if (unsaid.isNotEmpty()) unsaid.removeAt(0) }
        pending--
        if (pending <= 0) finish(g)
    }
}
