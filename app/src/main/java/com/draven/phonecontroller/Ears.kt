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
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Always-on offline listening, like a phone call: one raw microphone stream (VOICE_COMMUNICATION source on
 * the loudspeaker with hardware AEC, VOICE_RECOGNITION on headphones without AEC), Silero VAD to find speech,
 * and Whisper to turn each spoken turn into text. Nothing leaves the phone.
 *
 * Events (always on the main thread):
 *  - onSpeechStart: the user started talking (used for instant barge-in: the voice stops at once),
 *  - onPartial: a live caption of the turn so far (decoded about once a second while the user talks),
 *  - onFinal: the finished turn, with its language ("en" / "es").
 * While [echoGuard] is on (plus a 250 ms echo tail after it clears) speech has to last longer before it
 * counts as the user, so loudspeaker reverb doesn't interrupt or trigger a phantom turn.
 */
class Ears(private val ctx: Context, private val listener: Listener) {
    interface Listener {
        fun onSpeechStart() {}
        fun onSpeechEnd() {}
        fun onPartial(text: String) {}
        fun onFinal(text: String, lang: String)
        fun onEarsError(message: String) {}
        /** Live [0, 1] mic energy (~15 Hz) for animating the call orb. */
        fun onAudioLevel(level: Float) {}
    }

    @Volatile private var _echoGuard = false
    @Volatile private var echoGuardClearedAt = 0L
    var echoGuard: Boolean
        get() = _echoGuard
        set(value) {
            if (_echoGuard && !value) echoGuardClearedAt = System.currentTimeMillis()
            else if (value) echoGuardClearedAt = 0L
            _echoGuard = value
        }

    /** Language to fall back on when Whisper isn't sure (the last one the user spoke). */
    @Volatile var lang = "en"
    /** Live captions cost CPU; the wake-name service turns them off. */
    var partials = true

    private val main = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val reopenForRoute = AtomicBoolean(false)
    private var thread: Thread? = null
    private val decoder = Executors.newSingleThreadExecutor { r -> Thread(r, "ears-decode") }
    private val partialBusy = AtomicBoolean(false)
    @Volatile private var muted = false
    private var effects = ArrayList<android.media.audiofx.AudioEffect>()
    /** Which microphone path is open (MediaRecorder.AudioSource), for logs and tests. */
    @Volatile var source = VoicePolicy.SOURCE_VOICE_COMMUNICATION
        private set

    private val routeListener: (Boolean) -> Unit = { headphones ->
        if (running.get() && VoicePolicy.micSource(headphones) != source) {
            reopenForRoute.set(true)
        }
    }

    val isRunning get() = running.get()

    /** Mic stays open but input is ignored (e.g. while the model is thinking). */
    fun mute(m: Boolean) { muted = m }

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running.get()) return true
        val vad = try { VoiceModels.newVad(ctx) } catch (t: Throwable) { listener.onEarsError("vad: " + (t.message ?: "")); return false }
        val rec = openMic() ?: run { vad.release(); listener.onEarsError("mic busy"); return false }
        reopenForRoute.set(false)
        CallAudio.addRouteListener(routeListener)
        running.set(true)
        thread = Thread({ loop(rec, vad) }, "ears").apply { priority = Thread.MAX_PRIORITY; start() }
        return true
    }

    fun stop() {
        CallAudio.removeRouteListener(routeListener)
        running.set(false)
        thread?.let { try { it.join(800) } catch (_: Exception) { } }
        thread = null
        effects.forEach { try { it.release() } catch (_: Exception) { } }
        effects.clear()
    }

    fun release() { stop(); decoder.shutdownNow() }

    /**
     * Opens the microphone: the speech-recognition path with headphones, the call path (with its echo
     * canceller) on the loudspeaker. Falls back to the other path, then the plain mic, if one can't open.
     */
    @SuppressLint("MissingPermission")
    private fun openMic(): AudioRecord? {
        val rate = VoiceModels.RATE
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val first = VoicePolicy.micSource(CallAudio.headphones(am))
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        for (src in listOf(first, if (first == VoicePolicy.SOURCE_VOICE_RECOGNITION) VoicePolicy.SOURCE_VOICE_COMMUNICATION else VoicePolicy.SOURCE_VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)) {
            val rec = try {
                AudioRecord(src, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, rate / 2 * 2))
            } catch (t: Throwable) { Log.w(TAG, "mic source $src failed", t); continue }
            if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); continue }
            source = src
            attachEffects(rec.audioSessionId, src)
            Log.i(TAG, "mic open: source $src at $rate Hz")
            return rec
        }
        return null
    }

    /**
     * Hardware AEC on only for the loudspeaker call path (it removes the phone's own voice); off on
     * VOICE_RECOGNITION (headphones) so it doesn't distort clean speech. Extra noise suppressor stays off:
     * on the call path it attenuates and smears speech, which made Whisper miss words.
     */
    private fun attachEffects(session: Int, src: Int) {
        effects.forEach { try { it.release() } catch (_: Throwable) { } }
        effects.clear()
        if (VoicePolicy.useHardwareAec(src)) {
            try { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(session)?.let { it.enabled = true; effects.add(it) } } catch (_: Throwable) { }
        }
        try { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(session)?.let { it.enabled = false; effects.add(it) } } catch (_: Throwable) { }
        if (src == VoicePolicy.SOURCE_VOICE_COMMUNICATION) {
            try { if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(session)?.let { it.enabled = true; effects.add(it) } } catch (_: Throwable) { }
        }
    }

    private fun loop(first: AudioRecord, vad: com.k2fsa.sherpa.onnx.Vad) {
        var rec = first
        var dead = 0
        var healthy = 0
        var reopened = 0
        val window = 512 // 32 ms at 16 kHz, Silero's window
        val pcm = ShortArray(window)
        // The current turn, with a little audio from before the VAD fired so first syllables aren't cut.
        val preRoll = ArrayDeque<FloatArray>()
        val turn = ArrayList<FloatArray>()
        var inSpeech = false
        var speechWindows = 0
        var announced = false
        var lastPartialAt = 0L
        var levelTick = 0
        try {
            rec.startRecording()
            while (running.get()) {
                if (reopenForRoute.compareAndSet(true, false)) {
                    Log.i(TAG, "audio route changed; reopening mic on matching path")
                    try { rec.stop() } catch (_: Throwable) { }
                    rec.release()
                    rec = openMic() ?: throw IllegalStateException("mic lost on route change")
                    rec.startRecording()
                    dead = 0; healthy = 0
                }
                val n = rec.read(pcm, 0, window)
                // A dead or silenced recorder (read errors, or nothing but zeros: another capture took the mic)
                // left the call deaf for good. After ~2 s it is opened again; healthy audio resets the cap.
                if (VoicePolicy.isDeadWindow(pcm, n)) {
                    healthy = 0
                    if (n <= 0) Thread.sleep(5)
                    if (++dead >= VoicePolicy.DEAD_MIC_WINDOWS && reopened < 5) {
                        Log.w(TAG, "mic gave no sound (read $n); opening it again")
                        dead = 0; reopened++
                        try { rec.stop() } catch (_: Throwable) { }
                        rec.release()
                        rec = openMic() ?: throw IllegalStateException("mic lost")
                        rec.startRecording()
                    }
                    if (n <= 0) continue
                } else {
                    dead = 0
                    if (reopened > 0 && ++healthy >= VoicePolicy.HEALTHY_RESET_WINDOWS) reopened = 0
                }
                if (muted) { vad.reset(); turn.clear(); inSpeech = false; announced = false; speechWindows = 0; continue }
                val f = VoiceText.toFloat(pcm, n)
                if (++levelTick >= 2) {
                    levelTick = 0
                    val lvl = VoicePolicy.rmsLevel(f)
                    main.post { if (running.get()) listener.onAudioLevel(lvl) }
                }
                vad.acceptWaveform(f)
                val speaking = vad.isSpeechDetected()
                if (speaking) {
                    if (!inSpeech) { inSpeech = true; turn.clear(); turn.addAll(preRoll); speechWindows = 0; announced = false }
                    turn.add(f)
                    speechWindows++
                    // ~130 ms of speech normally; ~450 ms while the phone talks (plus 250 ms echo tail).
                    val guard = VoicePolicy.effectiveEchoGuard(_echoGuard, echoGuardClearedAt, System.currentTimeMillis())
                    val need = VoicePolicy.announceWindows(guard)
                    if (!announced && speechWindows >= need) { announced = true; main.post { listener.onSpeechStart() } }
                    val now = System.currentTimeMillis()
                    if (partials && announced && now - lastPartialAt > VoicePolicy.partialIntervalMs(guard) && turn.size in VoicePolicy.minPartialWindows(guard)..300 && partialBusy.compareAndSet(false, true)) {
                        lastPartialAt = now
                        val audio = VoicePolicy.normalizeForAsr(join(turn))
                        decoder.execute {
                            try {
                                val h = VoiceModels.transcribe(ctx, audio, lang)
                                if (h != null && running.get() && !VoiceText.isHallucination(h.text, audio.size / 16000.0)) main.post { listener.onPartial(h.text) }
                            } finally { partialBusy.set(false) }
                        }
                    }
                } else {
                    preRoll.addLast(f); while (preRoll.size > VoicePolicy.PRE_ROLL_WINDOWS) preRoll.removeFirst()
                    if (inSpeech) turn.add(f)
                }
                while (!vad.empty()) {
                    val seg = VoicePolicy.normalizeForAsr(vad.front().samples)
                    vad.pop()
                    val wasAnnounced = announced
                    inSpeech = false; announced = false; speechWindows = 0; turn.clear()
                    if (wasAnnounced) main.post { listener.onSpeechEnd() }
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
            CallAudio.removeRouteListener(routeListener)
            try { rec.stop() } catch (_: Throwable) { }
            rec.release()
            vad.release()
            running.set(false)
        }
    }

    companion object { private const val TAG = "Swype/ears" }

    private fun join(parts: List<FloatArray>): FloatArray {
        val out = FloatArray(parts.sumOf { it.size })
        var o = 0
        for (p in parts) { System.arraycopy(p, 0, out, o, p.size); o += p.size }
        return out
    }
}
