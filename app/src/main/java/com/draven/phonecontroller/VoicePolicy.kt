package com.draven.phonecontroller

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * The voice decisions, kept free of Android calls so they are unit-tested:
 *  - how loud and where the voice plays (it must always be heard on the loudspeaker),
 *  - which devices count as communication headsets (excluding A2DP-only / BLE speakers),
 *  - which microphone path, AEC, VAD settings, echo tail, and input level give Whisper clear speech,
 *  - when hearing speech may cut the voice (never on the loudspeaker just because sound started:
 *    that was the phone hearing itself and cutting its own voice).
 */
object VoicePolicy {
    // ---------- speech out ----------

    /** Piper's output peaks around 0.45-0.56 of full scale; the voice is raised to this peak. */
    const val TARGET_PEAK = 0.89f
    /** Never amplify more than this (keeps a quiet, breathy sentence from becoming noise). */
    const val MAX_GAIN = 3f
    /** Below this the synthesized audio counts as silent (then Android's voice says the sentence). */
    const val SILENT_PEAK = 0.003f
    /** The call volume is raised to at least this share of its maximum when the voice is on the loudspeaker. */
    const val MIN_CALL_VOLUME = 0.7f

    fun peak(samples: FloatArray): Float {
        var p = 0f
        for (s in samples) { val a = abs(s); if (a > p) p = a }
        return p
    }

    /** Empty or near-silent audio from the neural voice: nothing would be heard. */
    fun isSilent(samples: FloatArray?): Boolean = samples == null || samples.isEmpty() || peak(samples) < SILENT_PEAK

    /** Gain that brings the sentence's peak to [TARGET_PEAK] (never below 1, never above [MAX_GAIN]). */
    fun speakerGain(samples: FloatArray): Float {
        val p = peak(samples)
        if (p < SILENT_PEAK) return 1f
        return (TARGET_PEAK / p).coerceIn(1f, MAX_GAIN)
    }

    /** Float samples to 16-bit PCM with gain, clipped (16-bit plays on every Samsung output, float does not always). */
    fun toPcm16(samples: FloatArray, gain: Float = 1f): ShortArray = ShortArray(samples.size) {
        val v = (samples[it] * gain).coerceIn(-1f, 1f)
        (v * 32767f).roundToInt().toShort()
    }

    /** The call-stream volume to set so the voice is heard, or null to leave it. Headphones are left alone. */
    fun wantedCallVolume(current: Int, max: Int, headphones: Boolean): Int? {
        if (headphones || max <= 0) return null
        val want = ceil(max * MIN_CALL_VOLUME).toInt().coerceAtMost(max)
        return if (current < want) want else null
    }

    /** Output device types (AudioDeviceInfo) */
    const val DEVICE_EARPIECE = 1
    const val DEVICE_SPEAKER = 2

    /**
     * Communication-capable headset device types (AudioDeviceInfo) where USAGE_VOICE_COMMUNICATION actually
     * routes away from the loudspeaker and does not feed back into the phone's microphone.
     * Excludes TYPE_BLUETOOTH_A2DP (8) and TYPE_BLE_SPEAKER (27): in MODE_IN_COMMUNICATION Android does not
     * route call audio to A2DP-only speakers/watches, so treating them as headphones dropped audio onto the
     * earpiece and disabled echo protection.
     */
    val COMM_HEADSET_TYPES = setOf(
        3,  // TYPE_WIRED_HEADSET
        4,  // TYPE_WIRED_HEADPHONES
        7,  // TYPE_BLUETOOTH_SCO
        22, // TYPE_USB_HEADSET
        26, // TYPE_BLE_HEADSET
    )

    fun isCommHeadset(deviceType: Int): Boolean = deviceType in COMM_HEADSET_TYPES

    fun hasCommHeadset(deviceTypes: Collection<Int>): Boolean = deviceTypes.any { it in COMM_HEADSET_TYPES }

    /** The voice reached the earpiece while no headphones are connected: it must be moved to the loudspeaker. */
    fun needsSpeakerFix(routedType: Int?, headphones: Boolean): Boolean = !headphones && routedType == DEVICE_EARPIECE

    // ---------- speech in ----------

    /** MediaRecorder.AudioSource values. */
    const val SOURCE_VOICE_RECOGNITION = 6
    const val SOURCE_VOICE_COMMUNICATION = 7

    /**
     * With headphones the phone can't hear itself, so the clean, unfiltered speech-recognition path is used.
     * On the loudspeaker the call path is kept for its echo canceller (it knows what the phone is playing).
     */
    fun micSource(headphones: Boolean): Int = if (headphones) SOURCE_VOICE_RECOGNITION else SOURCE_VOICE_COMMUNICATION

    /** Hardware AEC is only useful on the loudspeaker call path; with headphones it can smear the user's voice. */
    fun useHardwareAec(micSource: Int): Boolean = micSource == SOURCE_VOICE_COMMUNICATION

    /** Silero VAD: 0.5 missed normal conversational speech; 0.6 s of silence ends a turn (0.45 cut people mid-sentence). */
    const val VAD_THRESHOLD = 0.35f
    const val VAD_MIN_SILENCE = 0.6f
    const val VAD_MIN_SPEECH = 0.15f
    /** Audio kept from before the VAD fires so first syllables are not lost (10 x 32 ms). */
    const val PRE_ROLL_WINDOWS = 10

    /** Echo-guard holdover (ms) after the phone stops speaking so loudspeaker reverb doesn't fire a phantom turn. */
    const val ECHO_TAIL_MS = 250L

    fun effectiveEchoGuard(echoGuard: Boolean, echoGuardClearedAtMs: Long, nowMs: Long): Boolean =
        echoGuard || (echoGuardClearedAtMs > 0L && nowMs >= echoGuardClearedAtMs && nowMs - echoGuardClearedAtMs < ECHO_TAIL_MS)

    /** Speech windows (32 ms) before it counts as the user: ~130 ms normally, ~450 ms while the phone talks. */
    fun announceWindows(echoGuard: Boolean): Int = if (echoGuard) 14 else 4

    /**
     * Speech just started while the phone is talking. With headphones that is the user: cut the voice at once.
     * On the loudspeaker it is very often the phone's own voice, so the voice is only cut once the recognizer
     * hears words that are not the reply being spoken (LiveLoop.isBargeIn on the live captions).
     */
    fun cutOnSpeechStart(headphones: Boolean): Boolean = headphones

    /** Whisper input level: quiet speech raised to ~0.9 peak (at most x8); loud speech untouched. */
    const val ASR_TARGET_PEAK = 0.9f
    const val ASR_MAX_GAIN = 8f

    fun normalizeForAsr(samples: FloatArray): FloatArray {
        val p = peak(samples)
        if (p < 1e-4f) return samples
        val g = (ASR_TARGET_PEAK / p).coerceIn(1f, ASR_MAX_GAIN)
        if (g == 1f) return samples
        return FloatArray(samples.size) { (samples[it] * g).coerceIn(-1f, 1f) }
    }

    /** Consecutive failed or all-zero mic reads (32 ms each) after which the recorder is opened again (~2 s). */
    const val DEAD_MIC_WINDOWS = 62

    /** Consecutive healthy (non-dead) mic windows (~1 s) before resetting the dead-mic reopen counter. */
    const val HEALTHY_RESET_WINDOWS = 32

    /** A window of exact zeros: the system silenced this recorder (another capture took the mic) or it died. */
    fun isDeadWindow(pcm: ShortArray, n: Int): Boolean {
        if (n <= 0) return true
        for (i in 0 until n) if (pcm[i].toInt() != 0) return false
        return true
    }
}
