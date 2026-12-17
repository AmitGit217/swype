package com.draven.phonecontroller

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log

/**
 * Puts the phone in voice-call audio mode while the call is open, like a VoIP app: the hardware echo
 * canceller then knows what the phone is playing, so the user can talk over Swype (barge-in) on the
 * loudspeaker. Without headphones the voice goes to the loudspeaker, not the earpiece.
 *
 * 0.3.10: the loudspeaker route is checked after it is set (Samsung can leave a VoIP stream on the earpiece)
 * with the old speakerphone switch as a second way, and the call volume is raised to at least 70% while the
 * call is open (restored when it ends) so the voice is clearly heard.
 */
object CallAudio {
    private const val TAG = "Swype/audio"
    private var savedMode = AudioManager.MODE_NORMAL
    private var savedVolume = -1
    @Volatile var active = false
        private set
    /** Last routing result, for the status line and logs. */
    @Volatile var lastRoute = ""
        private set

    fun begin(c: Context) {
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (active) { route(am); return }
        try {
            savedMode = am.mode
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            active = true
            route(am)
            loudEnough(am)
        } catch (t: Throwable) { Log.w(TAG, "begin failed", t) }
    }

    /** Loudspeaker unless a headset / Bluetooth device is connected. Returns true when the route is right. */
    fun route(am: AudioManager): Boolean {
        try {
            if (headphones(am)) {
                if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice() else @Suppress("DEPRECATION") { am.isSpeakerphoneOn = false }
                lastRoute = "headphones"
                return true
            }
            var ok = false
            if (Build.VERSION.SDK_INT >= 31) {
                val speaker = am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speaker != null) ok = am.setCommunicationDevice(speaker)
                ok = ok && am.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
            if (!ok) {
                // Second way (all versions): the speakerphone switch.
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
                @Suppress("DEPRECATION")
                ok = am.isSpeakerphoneOn
            }
            lastRoute = if (ok) "speaker" else "speaker?"
            Log.i(TAG, "route: $lastRoute mode=${am.mode}")
            return ok
        } catch (t: Throwable) {
            lastRoute = "error"
            Log.w(TAG, "route failed", t)
            return false
        }
    }

    /** The call stream is used for the voice: make sure it isn't near-muted on the loudspeaker. */
    private fun loudEnough(am: AudioManager) {
        try {
            val s = AudioManager.STREAM_VOICE_CALL
            val cur = am.getStreamVolume(s)
            val want = VoicePolicy.wantedCallVolume(cur, am.getStreamMaxVolume(s), headphones(am)) ?: return
            savedVolume = cur
            am.setStreamVolume(s, want, 0)
            Log.i(TAG, "call volume $cur -> $want")
        } catch (t: Throwable) { Log.w(TAG, "volume", t) }
    }

    fun end(c: Context) {
        if (!active) return
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try {
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = false
            if (savedVolume >= 0) am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, savedVolume, 0)
            am.mode = savedMode
        } catch (_: Throwable) { }
        savedVolume = -1
        active = false
    }

    /** Headphones or a headset: the phone's voice doesn't reach the microphone. */
    fun headphones(am: AudioManager): Boolean = try {
        val kinds = setOf(3, 4, 7, 8, 22, 26, 27) // wired headset/headphones, BT SCO/A2DP, USB headset, BLE headset/speaker
        am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in kinds }
    } catch (_: Exception) { false }
}
