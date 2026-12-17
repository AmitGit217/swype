package com.draven.phonecontroller

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Always-on offline listening, like a phone call: one raw microphone stream (VOICE_COMMUNICATION source,
 * with the phone's echo canceller and noise suppressor when it has them), Silero VAD to find speech, and
 * Whisper to turn each spoken turn into text. Nothing leaves the phone.
 *
 * Events (always on the main thread):
 *  - onSpeechStart: the user started talking (used for instant barge-in: the voice stops at once),
 *  - onPartial: a live caption of the turn so far (decoded about once a second while the user talks),
 *  - onFinal: the finished turn, with its language ("en" / "es").
 * While [echoGuard] is on (the phone is speaking on its loudspeaker) speech has to last longer before it
 * counts as the user, so the phone's own voice leaking past the echo canceller doesn't interrupt itself.
 */
class Ears(private val ctx: Context, private val listener: Listener) {
    interface Listener {
        fun onSpeechStart() {}
        fun onPartial(text: String) {}
        fun onFinal(text: String, lang: String)
        fun onEarsError(message: String) {}
    }

    @Volatile var echoGuard = false
    /** Language to fall back on when Whisper isn't sure (the last one the user spoke). */
    @Volatile var lang = "en"
    /** Live captions cost CPU; the wake-name service turns them off. */
    var partials = true

    private val main = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null
    private val decoder = Executors.newSingleThreadExecutor { r -> Thread(r, "ears-decode") }
    private val partialBusy = AtomicBoolean(false)
    @Volatile private var muted = false
    private var effects = ArrayList<android.media.audiofx.AudioEffect>()

    val isRunning get() = running.get()

    /** Mic stays open but input is ignored (e.g. while the model is thinking). */
    fun mute(m: Boolean) { muted = m }

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running.get()) return true
        val vad = try { VoiceModels.newVad(ctx) } catch (t: Throwable) { listener.onEarsError("vad: " + (t.message ?: "")); return false }
        val rate = VoiceModels.RATE
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, rate / 2 * 2))
        } catch (t: Throwable) { vad.release(); listener.onEarsError("mic: " + (t.message ?: "")); return false }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); vad.release(); listener.onEarsError("mic busy"); return false }
        attachEffects(rec.audioSessionId)
        running.set(true)
        thread = Thread({ loop(rec, vad) }, "ears").apply { priority = Thread.MAX_PRIORITY; start() }
        return true
    }

    fun stop() {
        running.set(false)
        thread?.let { try { it.join(800) } catch (_: Exception) { } }
        thread = null
        effects.forEach { try { it.release() } catch (_: Exception) { } }
        effects.clear()
    }

    fun release() { stop(); decoder.shutdownNow() }

    private fun attachEffects(session: Int) {
        try { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(session)?.let { it.enabled = true; effects.add(it) } } catch (_: Throwable) { }
        try { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(session)?.let { it.enabled = true; effects.add(it) } } catch (_: Throwable) { }
        try { if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(session)?.let { it.enabled = true; effects.add(it) } } catch (_: Throwable) { }
    }

    private fun loop(rec: AudioRecord, vad: com.k2fsa.sherpa.onnx.Vad) {
        val window = 512 // 32 ms at 16 kHz, Silero's window
        val pcm = ShortArray(window)
        // The current turn, with a little audio from before the VAD fired so first syllables aren't cut.
        val preRoll = ArrayDeque<FloatArray>()
        val turn = ArrayList<FloatArray>()
        var inSpeech = false
        var speechWindows = 0
        var announced = false
        var lastPartialAt = 0L
        try {
            rec.startRecording()
            while (running.get()) {
                val n = rec.read(pcm, 0, window)
                if (n <= 0) { Thread.sleep(5); continue }
                if (muted) { vad.reset(); turn.clear(); inSpeech = false; announced = false; speechWindows = 0; continue }
                val f = VoiceText.toFloat(pcm, n)
                vad.acceptWaveform(f)
                val speaking = vad.isSpeechDetected()
                if (speaking) {
                    if (!inSpeech) { inSpeech = true; turn.clear(); turn.addAll(preRoll); speechWindows = 0; announced = false }
                    turn.add(f)
                    speechWindows++
                    // ~130 ms of speech normally; ~450 ms while the phone itself is talking on the speaker.
                    val need = if (echoGuard) 14 else 4
                    if (!announced && speechWindows >= need) { announced = true; main.post { listener.onSpeechStart() } }
                    val now = System.currentTimeMillis()
                    if (partials && announced && now - lastPartialAt > 900 && turn.size in 20..300 && partialBusy.compareAndSet(false, true)) {
                        lastPartialAt = now
                        val audio = join(turn)
                        decoder.execute {
                            try {
                                val h = VoiceModels.transcribe(ctx, audio, lang)
                                if (h != null && running.get() && !VoiceText.isHallucination(h.text, audio.size / 16000.0)) main.post { listener.onPartial(h.text) }
                            } finally { partialBusy.set(false) }
                        }
                    }
                } else {
                    preRoll.addLast(f); while (preRoll.size > 8) preRoll.removeFirst()
                    if (inSpeech) turn.add(f)
                }
                while (!vad.empty()) {
                    val seg = vad.front().samples
                    vad.pop()
                    val wasAnnounced = announced
                    inSpeech = false; announced = false; speechWindows = 0; turn.clear()
                    // Too short to be words, or the phone's own voice that never passed the echo guard.
                    if (seg.size < VoiceModels.RATE / 4 || !wasAnnounced) continue
                    decoder.execute {
                        val h = VoiceModels.transcribe(ctx, seg, lang) ?: run { main.post { listener.onEarsError(VoiceModels.error) }; return@execute }
                        if (!running.get()) return@execute
                        if (VoiceText.isHallucination(h.text, seg.size / 16000.0)) { main.post { listener.onFinal("", h.lang) }; return@execute }
                        lang = h.lang
                        main.post { listener.onFinal(h.text, h.lang) }
                    }
                }
            }
        } catch (t: Throwable) {
            main.post { listener.onEarsError("mic: " + (t.message ?: t.javaClass.simpleName)) }
        } finally {
            try { rec.stop() } catch (_: Throwable) { }
            rec.release()
            vad.release()
            running.set(false)
        }
    }

    private fun join(parts: List<FloatArray>): FloatArray {
        val out = FloatArray(parts.sumOf { it.size })
        var o = 0
        for (p in parts) { System.arraycopy(p, 0, out, o, p.size); o += p.size }
        return out
    }
}
