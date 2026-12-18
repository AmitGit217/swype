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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Always-on offline listening, like a phone call: one raw microphone stream (VOICE_COMMUNICATION source on
 * the loudspeaker with hardware AEC, VOICE_RECOGNITION on headphones without AEC), Silero VAD to find speech,
 * and Whisper to turn each spoken turn into text. Nothing leaves the phone.
 *
 * 0.3.21 unstuck hardening:
 *  - [stop] stops the active AudioRecord immediately before joining (max 250 ms) so it never stalls the main thread.
 *  - Whisper decode queue is capped ([MAX_PENDING_DECODES]) so stale segments never pile up into multi-minute lag.
 *  - Speech turn length is hard-capped ([MAX_SPEECH_WINDOWS]) so VAD can never stay trapped in inSpeech=true.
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
    @Volatile private var activeRec: AudioRecord? = null
    private val decoder = Executors.newSingleThreadExecutor { r -> Thread(r, "ears-decode") }
    private val partialBusy = AtomicBoolean(false)
    private val pendingDecodes = AtomicInteger(0)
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
        val vad = try { VoiceModels.newVad(ctx) } catch (t: Throwable) { main.post { listener.onEarsError("vad: " + (t.message ?: "")) }; return false }
        val rec = openMic() ?: run { vad.release(); main.post { listener.onEarsError("mic busy") }; return false }
        activeRec = rec
        reopenForRoute.set(false)
        CallAudio.addRouteListener(routeListener)
        running.set(true)
        thread = Thread({ loop(rec, vad) }, "ears").apply { priority = Thread.MAX_PRIORITY; start() }
        return true
    }

    fun stop() {
        CallAudio.removeRouteListener(routeListener)
        running.set(false)
        // Unblock any blocking AudioRecord.read() immediately so join never stalls the main thread.
        try { activeRec?.stop() } catch (_: Throwable) { }
        thread?.let { try { it.join(250) } catch (_: Exception) { } }
        thread = null
        activeRec = null
        effects.forEach { try { it.release() } catch (_: Exception) { } }
        effects.clear()
    }

    fun release() { stop(); decoder.shutdownNow() }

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
                    activeRec = rec
                    rec.startRecording()
                    dead = 0; healthy = 0
                }
                val n = rec.read(pcm, 0, window)
                if (!running.get()) break
                if (VoicePolicy.isDeadWindow(pcm, n)) {
                    healthy = 0
                    if (n <= 0) Thread.sleep(5)
                    if (++dead >= VoicePolicy.DEAD_MIC_WINDOWS && reopened < 5) {
                        Log.w(TAG, "mic gave no sound (read $n); opening it again")
                        dead = 0; reopened++
                        try { rec.stop() } catch (_: Throwable) { }
                        rec.release()
                        rec = openMic() ?: throw IllegalStateException("mic lost")
                        activeRec = rec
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
                    val guard = VoicePolicy.effectiveEchoGuard(_echoGuard, echoGuardClearedAt, System.currentTimeMillis())
                    val need = VoicePolicy.announceWindows(guard)
                    if (!announced && speechWindows >= need) { announced = true; main.post { listener.onSpeechStart() } }
                    val now = System.currentTimeMillis()
                    if (partials && announced && pendingDecodes.get() == 0 && now - lastPartialAt > VoicePolicy.partialIntervalMs(guard) && turn.size in VoicePolicy.minPartialWindows(guard)..300 && partialBusy.compareAndSet(false, true)) {
                        lastPartialAt = now
                        val audio = VoicePolicy.normalizeForAsr(join(turn))
                        decoder.execute {
                            try {
                                val h = VoiceModels.transcribe(ctx, audio, lang)
                                if (h != null && running.get() && !VoiceText.isHallucination(h.text, audio.size / 16000.0)) main.post { listener.onPartial(h.text) }
                            } finally { partialBusy.set(false) }
                        }
                    }
                    // Hard ceiling so noisy environments can never trap VAD in inSpeech=true forever.
                    if (speechWindows >= MAX_SPEECH_WINDOWS) {
                        val forced = VoicePolicy.normalizeForAsr(join(turn))
                        val wasAnnounced = announced
                        vad.reset()
                        inSpeech = false; announced = false; speechWindows = 0; turn.clear()
                        if (wasAnnounced) main.post { listener.onSpeechEnd() }
                        if (wasAnnounced && forced.size >= VoiceModels.RATE / 4) enqueueFinalDecode(forced)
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
                    if (seg.size < VoiceModels.RATE / 4 || !wasAnnounced) continue
                    enqueueFinalDecode(seg)
                }
            }
        } catch (t: Throwable) {
            if (running.get()) main.post { listener.onEarsError("mic: " + (t.message ?: t.javaClass.simpleName)) }
        } finally {
            CallAudio.removeRouteListener(routeListener)
            activeRec = null
            try { rec.stop() } catch (_: Throwable) { }
            rec.release()
            vad.release()
            running.set(false)
        }
    }

    private fun enqueueFinalDecode(seg: FloatArray) {
        if (pendingDecodes.get() >= MAX_PENDING_DECODES) {
            Log.w(TAG, "dropping stale audio segment (decode backlog full)")
            return
        }
        pendingDecodes.incrementAndGet()
        decoder.execute {
            try {
                if (!running.get()) return@execute
                val h = VoiceModels.transcribe(ctx, seg, lang) ?: run { main.post { listener.onEarsError(VoiceModels.error) }; return@execute }
                if (!running.get()) return@execute
                if (VoiceText.isHallucination(h.text, seg.size / 16000.0)) { main.post { listener.onFinal("", h.lang) }; return@execute }
                lang = h.lang
                main.post { listener.onFinal(h.text, h.lang) }
            } finally {
                pendingDecodes.decrementAndGet()
            }
        }
    }

    companion object {
        private const val TAG = "Swype/ears"
        private const val MAX_PENDING_DECODES = 2
        private const val MAX_SPEECH_WINDOWS = 450 // ~14.4 s hard cap
    }

    private fun join(parts: List<FloatArray>): FloatArray {
        val out = FloatArray(parts.sumOf { it.size })
        var o = 0
        for (p in parts) { System.arraycopy(p, 0, out, o, p.size); o += p.size }
        return out
    }
}
