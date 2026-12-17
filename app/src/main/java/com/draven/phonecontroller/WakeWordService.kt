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
import android.os.IBinder
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService

/**
 * Wake word, fully on the phone: the name of the bot this phone is paired with ("Draven" for Amit).
 * Off until the user turns it on.
 *
 * Uses Vosk (Apache 2.0) with a small offline English model bundled in the app. When the name is in the
 * model's dictionary the recognizer only knows the name (precise); otherwise it listens free-form and
 * matches a sound-alike key (less precise). Audio never leaves the phone and no service is paid. While it
 * runs there is a persistent notification with a Stop button (and Android's own green microphone dot).
 * When it hears the name it opens the bot's chat app (default: Grok Bot) and tells a watching bot.
 */
class WakeWordService : Service(), RecognitionListener {
    companion object {
        @Volatile var running = false
            private set
        @Volatile var state = "off"
            private set
        @Volatile var onState: (() -> Unit)? = null
        /** "precise" (name in the dictionary) or "approximate" (sound-alike matching), once listening. */
        @Volatile var mode = ""
            private set
        @Volatile var listeningFor = ""
            private set
        /** Minimum-importance channel: silent, no status-bar icon, folded at the bottom of the shade. A new id
         *  because Android never lowers the importance of a channel that already exists ("wake" was LOW). */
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
    }

    /** Direct binding to Vosk's dictionary lookup (not exposed by the Java wrapper). */
    private interface VoskDict : com.sun.jna.Library {
        fun vosk_model_find_word(model: com.sun.jna.Pointer, word: String): Int
    }

    private var model: Model? = null
    private var speech: SpeechService? = null
    private var lastWake = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Prefs.setWake(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        startInForeground()
        if (speech == null && model == null) load()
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
        // Android / One UI may still print the app name in the header, or its own "Swype is running" line.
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

    private fun load() {
        setState("loading")
        try { LibVosk.setLogLevel(LogLevel.WARNINGS) } catch (_: Throwable) { }
        StorageService.unpack(this, "model-en-us", "model",
            { m -> model = m; listen() },
            { e -> StepLog.add("✗ Wake word model failed: " + (e.message ?: "")); setState("error"); stopSelf() })
    }

    private var name = ""
    private var precise = true

    private fun inDictionary(m: Model, words: List<String>): Boolean = try {
        val lib = com.sun.jna.Native.load("vosk", VoskDict::class.java)
        words.all { lib.vosk_model_find_word(m.pointer, it) >= 0 }
    } catch (_: Throwable) { true } // can't check: assume yes (grammar mode)

    private fun listen() {
        name = Prefs.wakeName(this)
        if (name.isBlank()) {
            StepLog.add("✗ No wake name yet: pair with your bot or set a name in settings")
            setState("error"); stopSelf(); return
        }
        try {
            val m = model!!
            precise = inDictionary(m, WakeMatcher.words(name))
            val rec = if (precise) Recognizer(m, 16000f, WakeMatcher.grammar(name)) else Recognizer(m, 16000f)
            rec.setWords(true)
            speech = SpeechService(rec, 16000f).also { it.startListening(this) }
            mode = if (precise) "precise" else "approximate"
            listeningFor = name
            setState("listening")
            StepLog.add("🎙 Listening for \"" + name + "\"" + if (precise) "" else " (approximate: name not in the offline dictionary)")
        } catch (e: Exception) {
            StepLog.add("✗ Can't use the microphone: " + (e.message ?: ""))
            setState("error")
            stopSelf()
        }
    }

    override fun onResult(hypothesis: String?) { check(hypothesis) }
    override fun onFinalResult(hypothesis: String?) { check(hypothesis) }
    override fun onPartialResult(hypothesis: String?) {}
    override fun onError(exception: Exception?) { StepLog.add("✗ Wake word: " + (exception?.message ?: "error")); setState("error") }
    override fun onTimeout() {}

    private fun check(h: String?) {
        if (h == null) return
        val hit = if (precise) WakeMatcher.isWake(h, name)
        else WakeMatcher.soundsLike(try { org.json.JSONObject(h).optString("text") } catch (_: Exception) { "" }, name)
        if (!hit) return
        val now = System.currentTimeMillis()
        if (now - lastWake < 4000) return
        lastWake = now
        StepLog.add("🎙 Heard \"" + name + "\"")
        ControllerService.instance?.onWake()
        comeUp()
    }

    /**
     * Opens the bot's chat app (default Grok Bot). With the controller on, it opens it verified and taps the
     * app's "start voice chat" button if wake-call is on. Otherwise it only launches it (or Swype itself).
     */
    private fun comeUp() {
        val svc = ControllerService.instance
        if (svc != null && packageManager.getLaunchIntentForPackage(Prefs.chatApp(this)) != null) {
            svc.comeUpAndCall(Prefs.chatApp(this), Prefs.wakeCall(this)); return
        }
        val i = packageManager.getLaunchIntentForPackage(Prefs.chatApp(this)) ?: Intent(this, MainActivity::class.java)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        try { startActivity(i) } catch (e: Exception) { StepLog.add("✗ Couldn't open the chat: " + (e.message ?: "")) }
    }

    override fun onDestroy() {
        running = false
        mode = ""; listeningFor = ""
        try { speech?.stop(); speech?.shutdown() } catch (_: Exception) { }
        speech = null
        try { model?.close() } catch (_: Exception) { }
        model = null
        setState("off")
        StepLog.add("🎙 Stopped listening")
        super.onDestroy()
    }
}
