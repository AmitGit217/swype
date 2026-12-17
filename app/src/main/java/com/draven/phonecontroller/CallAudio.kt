package com.draven.phonecontroller

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Puts the phone in voice-call audio mode while the call is open, like a VoIP app: the hardware echo
 * canceller then knows what the phone is playing, so the user can talk over Swype (barge-in) on the
 * loudspeaker. Without headphones the voice goes to the loudspeaker, not the earpiece.
 *
 * 0.3.10: checked speaker route with speakerphone fallback, and call volume raised to at least 70%.
 * 0.3.11: communication-capable headset detection (ignoring A2DP-only / BLE speakers), transient-exclusive
 * voice-call audio focus, and live AudioDeviceCallback re-routing on plug/unplug.
 */
object CallAudio {
    private const val TAG = "Swype/audio"
    private var savedMode = AudioManager.MODE_NORMAL
    private var savedVolume = -1
    private var focusRequest: AudioFocusRequest? = null
    private var deviceCallback: AudioDeviceCallback? = null
    private var registeredAm: AudioManager? = null
    private val main = Handler(Looper.getMainLooper())
    private val routeListeners = CopyOnWriteArraySet<(Boolean) -> Unit>()

    @Volatile var active = false
        private set
    /** Last routing result, for the status line and logs. */
    @Volatile var lastRoute = ""
        private set

    fun addRouteListener(listener: (headphones: Boolean) -> Unit) { routeListeners.add(listener) }
    fun removeRouteListener(listener: (headphones: Boolean) -> Unit) { routeListeners.remove(listener) }

    fun begin(c: Context) {
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (active) { route(am); return }
        try {
            savedMode = am.mode
            requestFocus(am)
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            active = true
            registerDeviceCallback(am)
            route(am)
            loudEnough(am)
        } catch (t: Throwable) { Log.w(TAG, "begin failed", t) }
    }

    private fun requestFocus(am: AudioManager) {
        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener({ change -> Log.i(TAG, "audio focus change: $change") }, main)
                .build()
            val res = am.requestAudioFocus(req)
            focusRequest = req
            Log.i(TAG, "audio focus result: $res")
        } catch (t: Throwable) { Log.w(TAG, "audio focus failed", t) }
    }

    private fun registerDeviceCallback(am: AudioManager) {
        if (deviceCallback != null) return
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                if (!active) return
                route(am)
                val hp = headphones(am)
                routeListeners.forEach { try { it(hp) } catch (_: Throwable) { } }
            }
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                if (!active) return
                route(am)
                val hp = headphones(am)
                routeListeners.forEach { try { it(hp) } catch (_: Throwable) { } }
            }
        }
        try {
            am.registerAudioDeviceCallback(cb, main)
            deviceCallback = cb
            registeredAm = am
        } catch (t: Throwable) { Log.w(TAG, "device callback failed", t) }
    }

    /** Loudspeaker unless a communication-capable headset is connected. Returns true when the route is right. */
    fun route(am: AudioManager): Boolean {
        try {
            if (headphones(am)) {
                if (Build.VERSION.SDK_INT >= 31) {
                    val headset = am.availableCommunicationDevices.firstOrNull { VoicePolicy.isCommHeadset(it.type) }
                    if (headset != null) am.setCommunicationDevice(headset) else am.clearCommunicationDevice()
                    lastRoute = "headset(${headset?.type ?: 0})"
                } else {
                    @Suppress("DEPRECATION")
                    am.isSpeakerphoneOn = false
                    lastRoute = "headphones"
                }
                Log.i(TAG, "route: $lastRoute mode=${am.mode}")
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
            deviceCallback?.let { cb -> try { (registeredAm ?: am).unregisterAudioDeviceCallback(cb) } catch (_: Throwable) { } }
            deviceCallback = null
            registeredAm = null
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = false
            if (savedVolume >= 0) am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, savedVolume, 0)
            am.mode = savedMode
            focusRequest?.let { req -> try { am.abandonAudioFocusRequest(req) } catch (_: Throwable) { } }
            focusRequest = null
        } catch (_: Throwable) { }
        savedVolume = -1
        active = false
    }

    /** Communication-capable headphones or headset: the phone's voice doesn't reach the phone's microphone. */
    fun headphones(am: AudioManager): Boolean = try {
        val types = if (Build.VERSION.SDK_INT >= 31) {
            val comm = am.availableCommunicationDevices
            if (comm.isNotEmpty()) comm.map { it.type } else am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
        } else {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
        }
        VoicePolicy.hasCommHeadset(types)
    } catch (_: Exception) { false }
}
