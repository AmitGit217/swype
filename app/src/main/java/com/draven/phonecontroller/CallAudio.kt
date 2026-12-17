package com.draven.phonecontroller

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * Puts the phone in voice-call audio mode while the call is open, like a VoIP app: the hardware echo
 * canceller then knows what the phone is playing, so the user can talk over Swype (barge-in) on the
 * loudspeaker. Without headphones the voice goes to the loudspeaker, not the earpiece.
 */
object CallAudio {
    private var savedMode = AudioManager.MODE_NORMAL
    private var active = false

    fun begin(c: Context) {
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (active) { route(am); return }
        try {
            savedMode = am.mode
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            active = true
            route(am)
        } catch (_: Throwable) { }
    }

    /** Loudspeaker unless a headset / Bluetooth device is connected. */
    fun route(am: AudioManager) {
        try {
            if (headphones(am)) {
                if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice() else @Suppress("DEPRECATION") { am.isSpeakerphoneOn = false }
                return
            }
            if (Build.VERSION.SDK_INT >= 31) {
                am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.let { am.setCommunicationDevice(it) }
            } else @Suppress("DEPRECATION") { am.isSpeakerphoneOn = true }
        } catch (_: Throwable) { }
    }

    fun end(c: Context) {
        if (!active) return
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try {
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice() else @Suppress("DEPRECATION") { am.isSpeakerphoneOn = false }
            am.mode = savedMode
        } catch (_: Throwable) { }
        active = false
    }

    /** Headphones or a headset: the phone's voice doesn't reach the microphone. */
    fun headphones(am: AudioManager): Boolean = try {
        val kinds = setOf(3, 4, 7, 8, 22, 26, 27) // wired headset/headphones, BT SCO/A2DP, USB headset, BLE headset/speaker
        am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in kinds }
    } catch (_: Exception) { false }
}
