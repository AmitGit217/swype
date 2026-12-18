package com.draven.phonecontroller

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * Wake name: the name of whichever AI this phone is paired with. Off until the user turns it on.
 *
 * 0.3.9: listens with Swype's own offline engine (raw microphone + Silero VAD + Whisper, see [Ears]); only
 * stretches of speech are transcribed, on the phone. Speech-recognition variants of the name are accepted
 * ("raven", "the raven", "brave in" for Draven; see NameVariants). If the offline engine can't start, Android's
 * speech recognizer is used instead. While it runs there is a quiet icon-only notification (and Android's
 * green microphone dot).
 * When it hears the name it opens the conversation with the mini agent inside Swype (the default).
 * It does not open the bot's chat app and does not call the full bot.
 */
class WakeWordService : Service(), RecognitionListener, Ears.Listener {
    companion object {
        @Volatile var running = false
            private set
        @Volatile var state = "off"
            private set
        @Volatile var onState: (() -> Unit)? = null
        /** "on-device" or "system" speech recognizer, once listening. */
        @Volatile var mode = ""
            private set
        @Volatile var listeningFor = ""
            private set
        /** True while the mini conversation is open, so the two don't fight over the microphone. */
        @Volatile var pausedForCall = false
        private const val CHANNEL = "wake_quiet"
        private const val OLD_CHANNEL = "wake"
        private const val NOTE_ID = 42
        private const val ACTION_STOP = "com.draven.phonecontroller.WAKE_STOP"

        fun start(c: Context) {
            val i = Intent(c, WakeWordService::class.java)
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i)
        }

        fun stop(c: Context) { c.stopService(Intent(c, WakeWordService::class.java)) }

        /** Restarts listening with a new name, if it is on. */
        fun restartIfRunning(c: Context) { if (running) { stop(c); start(c) } }

        /** Opens the conversation with the mini inside Swype. */
        fun openMiniCall(c: Context, request: String = "") {
            val i = Intent(c, MiniCallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MiniCallActivity.EXTRA_REQUEST, request)
            try { c.startActivity(i) } catch (e: Exception) { StepLog.add("✗ Couldn't open the mini conversation: " + (e.message ?: "")) }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var ears: Ears? = null
    private var onDevice = false
    private var fellBack = false
    private var lastWake = 0L
    private var stopping = false
    private var errors = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Prefs.setWake(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        startInForeground()
        if (pausedForCall) { stopSelf(); return START_NOT_STICKY }
        if (recognizer == null && ears == null) load()
        return START_STICKY
    }

    private fun setState(s: String) {
        state = s
        onState?.invoke()
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            try { nm.deleteNotificationChannel(OLD_CHANNEL) } catch (_: Exception) { }
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Wake name (quiet)", NotificationManager.IMPORTANCE_MIN).apply {
                setSound(null, null); enableVibration(false); enableLights(false); setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
                description = "Android requires this while Swype listens. Kept as quiet as Android allows."
            })
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        // Icon only: no title, no text, no action label, no time. Tapping it opens Swype (the off switch is there).
        val n = b.setSmallIcon(R.drawable.ic_mic)
            .setOngoing(true)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setContentIntent(open)
            .also {
                @Suppress("DEPRECATION") it.setPriority(Notification.PRIORITY_MIN)
                if (Build.VERSION.SDK_INT >= 31) it.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_DEFERRED)
            }
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(NOTE_ID, n)
        running = true
    }

    private var name = ""

    /** The offline engine first; Android's recognizer if it can't start. Never crashes if neither exists. */
    private fun load() {
        setState("loading")
        name = Prefs.wakeName(this)
        if (name.isBlank()) {
            StepLog.add("✗ No wake name yet: connect an AI or set a name in settings")
            setState("error"); stopSelf(); return
        }
        if (VoiceModels.bundled(this)) {
            val e = Ears(this, this).apply {
                partials = false
                lang = if (java.util.Locale.getDefault().language == "es") "es" else "en"
            }
            if (e.start()) {
                ears = e
                mode = "offline"
                listeningFor = name
                setState("listening")
                StepLog.add("🎙 Listening for \"" + name + "\" (offline)")
                return
            }
        }
        loadAndroid()
    }

    override fun onFinal(text: String, lang: String) { if (!stopping && text.isNotBlank()) check(text) }

    override fun onEarsError(message: String) {
        if (stopping) return
        try { ears?.release() } catch (_: Exception) { }
        ears = null
        loadAndroid()
    }

    private fun loadAndroid() {
        try {
            onDevice = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
            recognizer = when {
                onDevice -> SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
                SpeechRecognizer.isRecognitionAvailable(this) -> SpeechRecognizer.createSpeechRecognizer(this)
                else -> null
            }
        } catch (e: Throwable) { recognizer = null }
        if (recognizer == null) {
            StepLog.add("✗ No speech recognizer on this phone, so the wake name can't listen")
            setState("error"); stopSelf(); return
        }
        recognizer!!.setRecognitionListener(this)
        mode = if (onDevice) "on-device" else "system"
        listeningFor = name
        setState("listening")
        StepLog.add("🎙 Listening for \"" + name + "\" (" + mode + " speech recognizer)")
        listenSoon(200)
    }

    private fun listenSoon(delay: Long) {
        main.removeCallbacks(listenRun)
        if (!stopping) main.postDelayed(listenRun, delay)
    }

    private val listenRun = Runnable {
        if (stopping || pausedForCall) return@Runnable
        val r = recognizer ?: return@Runnable
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, onDevice)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        try { r.startListening(i) } catch (e: Exception) { listenSoon(1500) }
    }

    private fun heard(b: Bundle?): String? {
        val list = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return null
        return list.firstOrNull { MiniCall.heardName(it, name) } ?: list.firstOrNull()
    }

    private fun check(text: String?): Boolean {
        if (pausedForCall || text == null) return false
        val currentName = Prefs.wakeName(this).ifBlank { name }
        if (currentName != name && currentName.isNotBlank()) { name = currentName; listeningFor = currentName }
        if (!MiniCall.heardName(text, name)) return false
        val now = System.currentTimeMillis()
        if (now - lastWake < 4000) return true
        lastWake = now
        StepLog.add("🎙 Heard \"" + name + "\" · opening " + Prefs.miniLabel(this))
        // The mini is the default. Saying the name opens the conversation with the mini in Swype.
        pausedForCall = true
        // Free the microphone first, so the call's own listener gets it.
        try { ears?.release() } catch (_: Exception) { }
        ears = null
        openMiniCall(this, MiniCall.requestAfterName(text, name))
        stopSelf()
        return true
    }

    override fun onPartialResults(partialResults: Bundle?) { heard(partialResults)?.let { if (MiniCall.heardName(it, name)) check(it) } }
    override fun onResults(results: Bundle?) { errors = 0; if (!check(heard(results))) listenSoon(150) }
    override fun onError(error: Int) {
        if (stopping) return
        if (onDevice && !fellBack && error in setOf(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, 12, 13)) {
            // On-device recognition has no language pack here: use the phone's default recognizer instead.
            fellBack = true; onDevice = false
            try { recognizer?.destroy() } catch (_: Exception) { }
            recognizer = try { SpeechRecognizer.createSpeechRecognizer(this).also { it.setRecognitionListener(this) } } catch (_: Throwable) { null }
            mode = "system"
            if (recognizer == null) { setState("error"); stopSelf(); return }
            listenSoon(200); return
        }
        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
            StepLog.add("✗ Wake name needs the microphone"); setState("error"); stopSelf(); return
        }
        errors++
        // No speech / timeout are normal while nobody talks. Back off a little if errors keep coming.
        listenSoon(if (errors > 5) 1500 else 250)
    }
    override fun onReadyForSpeech(params: Bundle?) {}
    override fun onBeginningOfSpeech() {}
    override fun onRmsChanged(rmsdB: Float) {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {}
    override fun onEvent(eventType: Int, params: Bundle?) {}

    override fun onDestroy() {
        stopping = true
        main.removeCallbacks(listenRun)
        running = false
        mode = ""; listeningFor = ""
        try { recognizer?.cancel(); recognizer?.destroy() } catch (_: Exception) { }
        recognizer = null
        try { ears?.release() } catch (_: Exception) { }
        ears = null
        setState("off")
        super.onDestroy()
    }
}
