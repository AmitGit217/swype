package com.draven.phonecontroller

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

/**
 * Voice conversation with the mini agent, inside Swype. The mini is the default: this is where saying the
 * connected bot's name takes the user, and where the Call button leads.
 *
 * Low delay, on the phone:
 * - Speech comes from Android's recognizer (on-device when the phone has it). Partial results are used: when a
 *   partial is already something the mini can answer by itself and stays the same for a moment, the mini acts
 *   without waiting for the recognizer's end-of-speech silence.
 * - Answers are decided on the phone (small talk, taught skills, exact commands) and spoken at once with the
 *   phone's text-to-speech, preferring a voice stored on the phone.
 * - The connected bot is contacted only when the mini can't do the request itself; then it says so right away.
 * No cloud AI is called for the conversation, and no model is bundled.
 */
class MiniCallActivity : Activity(), RecognitionListener {
    companion object {
        const val EXTRA_REQUEST = "request"
        @Volatile var open = false
            private set
        private const val MIC = 11
        /** A partial result that the mini understands and that doesn't change for this long is acted on. */
        private const val PARTIAL_STABLE_MS = 300L
        /** Searches and phone commands can keep growing ("search Google" ... "penguins"), so wait a bit longer. */
        private const val PARTIAL_COMMAND_MS = 900L
        /** Chat the rules answer exactly, never handed to the model. */
        private val RULE_ONLY_CHAT = setOf("time", "date", "profile", "empty")
        private val EARLY_INTENTS = setOf("greeting", "how_are_you", "identity", "thanks", "there", "time", "date", "capabilities")
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var title: TextView
    private lateinit var stateLine: TextView
    private lateinit var transcript: TextView
    private lateinit var scroll: ScrollView
    private lateinit var typed: EditText
    private lateinit var liveLine: TextView

    private var recognizer: SpeechRecognizer? = null
    private var onDevice = false
    private var fellBack = false
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ended = false
    private var listening = false
    private var busyTurn = false
    private var turn = 0
    private var utteranceSeq = 0
    private var afterSpeak: (() -> Unit)? = null
    private var pendingFirst: String? = null
    private var lastPartial = ""
    private val partialCommit = Runnable { commitPartial() }
    private var speechNote = ""
    private val talk = MiniTalk()
    private var voiceLang = ""
    private var offlineVoice = false
    // 0.3.8 continuous call: the task this call started, the speech that started it early, and what is being spoken.
    @Volatile private var callTask = -1
    private var partialTask: String? = null
    private var speakingText = ""
    private var resumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        open = true
        WakeWordService.pausedForCall = true
        WakeWordService.stop(this)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        buildUi()
        pendingFirst = intent?.getStringExtra(EXTRA_REQUEST)?.trim()?.ifBlank { null }
        warmModel()
        CallMicService.start(this)
        tts = TextToSpeech(this) { st -> main.post { onTtsReady(st) } }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC)
        else setupRecognizer()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val req = intent.getStringExtra(EXTRA_REQUEST)?.trim()?.ifBlank { null } ?: return
        handle(req)
    }

    private fun mini() = Prefs.miniLabel(this)
    private fun bot() = Prefs.botLabel(this).replaceFirstChar { it.uppercase() }

    /** Can the mini run this on the phone itself (taught skill or exact command)? */
    private fun phoneCanRun(t: String): Boolean {
        val svc = ControllerService.instance ?: return false
        return try { MiniBrains.plan(t, svc.mini.skills()) is MiniPlan.Run } catch (_: Exception) { false }
    }

    /** Commands the mini would run if Accessibility were on. */
    private fun looksLikeCommand(t: String): Boolean {
        val steps = Planner.plan(t)
        return steps.isNotEmpty() && steps.none { it is Step.NeedsModel }
    }

    private fun buildUi() {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.page))
            setPadding(dp(20), dp(24), dp(20), dp(20))
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(ImageView(this).apply { setImageResource(R.drawable.ic_logo) }, LinearLayout.LayoutParams(dp(44), dp(44)))
        val names = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0) }
        title = TextView(this).apply { setTextAppearance(R.style.T_Title); text = mini(); textSize = 22f }
        stateLine = TextView(this).apply { setTextAppearance(R.style.T_Label); text = "Starting…" }
        names.addView(title); names.addView(stateLine)
        head.addView(names)
        root.addView(head)

        transcript = TextView(this).apply { setTextAppearance(R.style.T_Row); textSize = 16f; setLineSpacing(dp(4).toFloat(), 1f) }
        scroll = ScrollView(this).apply { addView(transcript) }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(18) })

        // Live captions: his words appear here while he is still speaking.
        liveLine = TextView(this).apply { setTextAppearance(R.style.T_Row); textSize = 16f; setTextColor(getColor(R.color.muted)); visibility = View.GONE }
        root.addView(liveLine, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = getDrawable(R.drawable.bg_field); setPadding(dp(6), dp(4), dp(6), dp(4)) }
        typed = EditText(this).apply { hint = "Or type"; background = null; setPadding(dp(10), 0, dp(8), 0); setTextColor(getColor(R.color.ink)) }
        row.addView(typed, LinearLayout.LayoutParams(0, dp(46), 1f))
        row.addView(Button(this).apply {
            text = "Send"; setTextAppearance(R.style.Btn_Soft); background = getDrawable(R.drawable.btn_soft)
            setOnClickListener { val t = typed.text.toString().trim(); if (t.isNotEmpty()) { typed.setText(""); handle(t) } }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)))
        root.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "End"; setTextAppearance(R.style.Btn_Primary); background = getDrawable(R.drawable.btn_stop)
            setTextColor(getColor(R.color.red))
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(12) })
        setContentView(root)
    }

    private fun addLine(who: String, text: String) {
        transcript.append((if (transcript.text.isEmpty()) "" else "\n\n") + who + ": " + text)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun showLive(text: String) {
        if (text.isBlank()) { liveLine.text = ""; liveLine.visibility = View.GONE }
        else { liveLine.text = "You: " + text + " …"; liveLine.visibility = View.VISIBLE }
    }

    private fun state(s: String) { stateLine.text = s + if (speechNote.isBlank()) "" else " · " + speechNote }

    // ---------- speech out ----------

    private fun onTtsReady(st: Int) {
        ttsReady = st == TextToSpeech.SUCCESS
        if (ttsReady) {
            val t = tts!!
            useVoice(if (Locale.getDefault().language == "es") "es" else "en")
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { main.post { spoken(id) } }
                @Deprecated("Deprecated in Java") override fun onError(id: String?) { main.post { spoken(id) } }
            })
        }
        val first = pendingFirst
        pendingFirst = null
        if (first != null) { addLine("You", first); handle(first) }
        else speak("Hi, I'm " + mini() + ". I'm here.") { listen() }
    }

    /**
     * Best voice Android text-to-speech already has on the phone for this language: stored on the device
     * (no network), installed, highest quality, then lowest delay. Never an online or paid voice.
     */
    private fun useVoice(lang: String) {
        val t = tts ?: return
        if (!ttsReady || lang == voiceLang) return
        voiceLang = lang
        try {
            val locale = if (lang == "es") Locale("es", "ES") else Locale.US
            if (t.setLanguage(locale) < 0) t.setLanguage(Locale.getDefault())
            val voices = t.voices ?: return
            fun installed(v: Voice) = !v.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
            val sameLang = voices.filter { it.locale.language == lang && installed(it) }
            val local = sameLang.filter { !it.isNetworkConnectionRequired }
                .sortedWith(compareByDescending<Voice> { it.locale.country == locale.country }.thenByDescending { it.quality }.thenBy { it.latency })
                .firstOrNull()
            offlineVoice = local != null
            if (local != null) t.voice = local
            // No offline voice for this language: keep the engine default rather than pick an online voice.
        } catch (_: Exception) { }
    }

    private fun speak(text: String, lang: String = "", then: (() -> Unit)? = null) {
        if (ended) return
        val barge = headphones()
        if (!barge) stopListening()
        showLive("")
        addLine(mini(), text)
        speakingText = text
        if (lang.isNotBlank()) useVoice(lang)
        afterSpeak = then
        if (!ttsReady) { main.postDelayed({ spoken(null) }, 300); return }
        val id = "u" + (++utteranceSeq)
        state("Speaking")
        if (tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) { spoken(id); return }
        // With headphones the microphone stays open while it speaks, so you can talk over it (barge-in).
        if (barge && !listening) main.postDelayed({ if (speakingText.isNotEmpty()) listen() }, 250)
    }

    /** Headphones or a headset: the phone's own voice doesn't reach the microphone, so barge-in is safe. */
    private fun headphones(): Boolean = try {
        val am = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
        val kinds = setOf(3, 4, 7, 8, 22, 26, 27) // wired headset/headphones, BT SCO/A2DP, USB headset, BLE headset/speaker
        am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).any { it.type in kinds }
    } catch (_: Exception) { false }

    /** You started talking: cut the voice and keep listening. */
    private fun bargeIn() {
        speakingText = ""
        afterSpeak = null
        try { tts?.stop() } catch (_: Exception) { }
        state("Listening")
    }

    /** True while a task this call started is still running. */
    private fun callTaskRunning(): Boolean {
        val svc = ControllerService.instance ?: return false
        return svc.isBusy() && callTask == svc.taskCount
    }

    private fun spoken(id: String?) {
        if (ended) return
        speakingText = ""
        val f = afterSpeak
        afterSpeak = null
        if (f != null) f() else if (!busyTurn) listen()
    }

    // ---------- speech in ----------

    private fun setupRecognizer() {
        try {
            onDevice = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
            recognizer = when {
                onDevice -> SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
                SpeechRecognizer.isRecognitionAvailable(this) -> SpeechRecognizer.createSpeechRecognizer(this)
                else -> null
            }
        } catch (_: Throwable) { recognizer = null }
        speechNote = when { recognizer == null -> "no speech recognizer, type instead"; onDevice -> "on-device speech"; else -> "phone speech service" }
        recognizer?.setRecognitionListener(this)
    }

    private fun listen() {
        if (ended || busyTurn || listening) return
        val r = recognizer ?: run { state("Type your request"); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { state("Needs the microphone"); return }
        lastPartial = ""
        main.removeCallbacks(partialCommit)
        showLive("")
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, onDevice)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            // Shorter silence before the recognizer decides the user finished (a hint; the recognizer may ignore it).
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 600L)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 450L)
        try { r.startListening(i); listening = true; state("Listening") } catch (_: Exception) { state("Couldn't listen") }
    }

    private fun stopListening() {
        main.removeCallbacks(partialCommit)
        if (listening) { try { recognizer?.cancel() } catch (_: Exception) { } }
        listening = false
    }

    private fun best(b: Bundle?): String? = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.ifBlank { null }

    /** True when the mini can answer this by itself, so it is safe to act on a partial result. */
    private fun localOnly(text: String): Boolean {
        val t = clean(text)
        if (t.isBlank()) return false
        val o = MiniTalk().respond(t, mini(), bot(), phoneCanRun(t))
        if (o.kind == MiniTalk.Kind.COMMAND && o.action == "search") return o.arg.isNotBlank()
        if (o.kind == MiniTalk.Kind.COMMAND && o.action in setOf("read_screen", "open_app", "battery")) return true
        return o.kind == MiniTalk.Kind.HANGUP || (o.kind == MiniTalk.Kind.CHAT && MiniCall.words(t).size <= 4 && o.intent in EARLY_INTENTS) ||
            phoneCanRun(t) || (o.kind == MiniTalk.Kind.COMMAND && PhoneCommands.command(t) != null)
    }

    /** Drop the wake name if the user repeats it inside the conversation. */
    private fun clean(text: String): String {
        val name = Prefs.wakeName(this)
        return if (name.isNotBlank() && MiniCall.heardName(text, name)) MiniCall.requestAfterName(text, name) else text.trim()
    }

    private fun commitPartial() {
        val p = lastPartial
        if (ended || busyTurn || !listening || p.isBlank() || !localOnly(p)) return
        // A phone task can start on partial speech: it begins acting while you are still talking, the
        // microphone stays open, and the rest of the sentence corrects or extends it (see onResults).
        val cp = clean(p)
        val svc = ControllerService.instance
        if (svc != null && !svc.isBusy() && phoneCanRun(cp) && MiniTalk().respond(cp, mini(), bot(), true).let { it.kind == MiniTalk.Kind.COMMAND && it.action.isEmpty() }) {
            partialTask = cp
            addLine("You", p + " …")
            startCallTask(cp)
            return
        }
        turn++
        stopListening()
        addLine("You", p)
        handle(p, heard = true)
    }

    override fun onPartialResults(partialResults: Bundle?) {
        val p = best(partialResults) ?: return
        if (busyTurn || ended) return
        if (speakingText.isNotEmpty()) { if (LiveLoop.isBargeIn(p, speakingText)) bargeIn() else return }
        showLive(p)
        if (!resumed) ControllerService.instance?.overlay?.act("👂", MiniCall.words(p).takeLast(3).joinToString(" "))
        // A task is running: "stop" acts at once on the partial; anything else waits for the end of the sentence.
        if (callTaskRunning()) {
            if (partialTask == null && LiveLoop.isStop(clean(p))) { lastPartial = p; interruptNow() }
            return
        }
        if (partialTask != null) return
        if (p == lastPartial) return
        lastPartial = p
        main.removeCallbacks(partialCommit)
        if (localOnly(p)) {
            val cmd = MiniTalk().respond(clean(p), mini(), bot(), phoneCanRun(clean(p))).kind == MiniTalk.Kind.COMMAND
            main.postDelayed(partialCommit, if (cmd) PARTIAL_COMMAND_MS else PARTIAL_STABLE_MS)
        }
    }

    override fun onResults(results: Bundle?) {
        listening = false
        main.removeCallbacks(partialCommit)
        showLive("")
        if (ended || busyTurn) return
        val t = best(results)
        if (t == null) { listen(); return }
        if (speakingText.isNotEmpty() && !LiveLoop.isBargeIn(t, speakingText)) { listen(); return } // its own voice
        val early = partialTask
        if (early != null) {
            partialTask = null
            val full = clean(t)
            addLine("You", t)
            // Same words as the early start: it is already doing it. More or different words: change course.
            if (MiniCall.words(full) == MiniCall.words(early)) { listen(); return }
            if (callTaskRunning()) { whileRunning(full); return }
            handle(t, heard = true); return
        }
        if (callTaskRunning()) { addLine("You", t); whileRunning(clean(t)); return }
        addLine("You", t)
        handle(t, heard = true)
    }

    override fun onError(error: Int) {
        listening = false
        main.removeCallbacks(partialCommit)
        showLive("")
        if (ended || busyTurn) return
        if (onDevice && !fellBack && error in setOf(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, 12, 13)) {
            fellBack = true; onDevice = false
            try { recognizer?.destroy() } catch (_: Exception) { }
            recognizer = try { SpeechRecognizer.createSpeechRecognizer(this).also { it.setRecognitionListener(this) } } catch (_: Throwable) { null }
            speechNote = if (recognizer == null) "no speech recognizer, type instead" else "phone speech service"
        }
        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) { state("Needs the microphone"); return }
        // Keep listening through the call: silence and no-match just start the next listen right away.
        main.postDelayed({ listen() }, if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 400 else 0)
    }

    override fun onReadyForSpeech(params: Bundle?) {}
    override fun onBeginningOfSpeech() {}
    override fun onRmsChanged(rmsdB: Float) {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {}
    override fun onEvent(eventType: Int, params: Bundle?) {}

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == MIC) setupRecognizer()
    }

    // ---------- the mini answers ----------

    private fun handle(raw: String, heard: Boolean = false) {
        if (ended) return
        turn++
        stopListening()
        try { tts?.stop() } catch (_: Exception) { }
        val text = clean(raw)
        if (text.isBlank()) { speak("Yes? I'm listening.") { listen() }; return }
        if (callTaskRunning()) { whileRunning(text); return }
        val canRun = phoneCanRun(text) || (ControllerService.instance == null && looksLikeCommand(text))
        val out = talk.respond(text, mini(), bot(), canRun, Prefs.miniProfile(this))
        if (out.kind == MiniTalk.Kind.COMMAND && out.action.isNotEmpty()) { runLocalAction(out); return }
        when (out.kind) {
            MiniTalk.Kind.HANGUP -> { busyTurn = true; speak(out.say, out.lang) { finish() }; return }
            MiniTalk.Kind.CHAT -> {
                // With the on-device model loaded, it holds the conversation. Time and date stay exact from the phone clock.
                if (out.intent !in RULE_ONLY_CHAT && LocalModel.isReady()) { askModel(text, out); return }
                speak(out.say, out.lang) { listen() }; return
            }
            MiniTalk.Kind.BIG -> {
                val svc = ControllerService.instance
                if (svc != null) svc.mini.askOnPhone(text, "call")
                val connected = Prefs.remote(this) && ControllerService.remoteState == "connected"
                speak(MiniCall.reply("for_bot", "", bot(), connected, out.lang), out.lang) { listen() }; return
            }
            MiniTalk.Kind.COMMAND -> { }
        }

        val svc = ControllerService.instance
        if (svc == null) {
            if (looksLikeCommand(text)) speak(MiniCall.reply("no_controller", "", bot(), false)) { listen() }
            else speak("I can't do that one on the phone.") { listen() }
            return
        }
        // On the phone only: taught skills and exact commands. Never a cloud model. Otherwise kept for the bot.
        // Polite commands run as their plain form ("can you open Chrome" -> "open Chrome").
        val task = if (out.intent == "polite_command") PhoneCommands.stripPolite(text) else text
        startCallTask(task)
    }

    /**
     * Starts a phone task and keeps the conversation open while it runs: no "working" speech, the microphone
     * stays on, and you can stop or correct it at any time. Only the final result is spoken.
     */
    private fun startCallTask(task: String) {
        val svc = ControllerService.instance ?: return
        val connected = Prefs.remote(this) && ControllerService.remoteState == "connected"
        val outcome = svc.mini.askOnPhone(task, "call")
        if (outcome != "running") { partialTask = null; speak(MiniCall.reply(outcome, "", bot(), connected)) { listen() }; return }
        val number = svc.taskCount
        callTask = number
        state("Working")
        listen()
        Thread({
            val start = System.currentTimeMillis()
            Thread.sleep(120)
            while (svc.isBusy() && svc.taskCount == number && System.currentTimeMillis() - start < 180_000) Thread.sleep(60)
            if (svc.taskCount != number) return@Thread
            val result = svc.lastResult
            val readOnly = Planner.plan(svc.lastTask).let { s -> s.isNotEmpty() && s.all { it is Step.ReadScreen } }
            val said = if (readOnly && result.startsWith("✓")) {
                val screen = try { PhoneActions(svc).readScreen() } catch (_: Exception) { "" }
                if (screen.isBlank()) "I can't read anything on the screen." else "The screen says: " + screen.replace("\n", ", ").take(300)
            } else MiniCall.reply("running", result, bot(), connected)
            main.post {
                if (ended || callTask != number) return@post
                callTask = -1
                partialTask = null
                speak(said) { listen() }
            }
        }, "mini-call-wait").start()
    }

    /** "Stop" heard (even mid-sentence): stops the actions and the voice at once, then listens again. */
    private fun interruptNow() {
        main.removeCallbacks(partialCommit)
        ControllerService.instance?.stopTask()
        try { tts?.stop() } catch (_: Exception) { }
        speakingText = ""; afterSpeak = null
        callTask = -1; partialTask = null
        addLine("You", lastPartial)
        stopListening()
        speak(if (Locale.getDefault().language == "es") "Parado." else "Stopped.") { listen() }
    }

    /** You spoke while a task runs: stop, or change course (old steps dropped). Questions are answered and it keeps going. */
    private fun whileRunning(text: String) {
        val svc = ControllerService.instance ?: return
        when (val h = LiveLoop.hear(text)) {
            null -> listen()
            LiveLoop.Heard.Stop -> { lastPartial = text; interruptNow() }
            is LiveLoop.Heard.Redirect -> {
                val canRun = phoneCanRun(h.task)
                val out = MiniTalk().respond(h.task, mini(), bot(), canRun, Prefs.miniProfile(this))
                if (!canRun && out.kind == MiniTalk.Kind.CHAT) {
                    // A question mid-task: answer it, the task keeps running.
                    speak(out.say, out.lang) { listen() }
                    return
                }
                val number = callTask
                state("Changing course")
                ControllerService.instance?.overlay?.act("↪", h.task.take(22))
                Thread({
                    val r = try { svc.mini.redirectOnPhone(h.task, "call") } catch (_: Exception) { "busy" }
                    main.post {
                        if (ended) return@post
                        when (r) {
                            "redirected" -> { callTask = svc.taskCount; listen() }
                            "running" -> { callTask = -1; startWatching(number) }
                            else -> {
                                callTask = -1
                                val connected = Prefs.remote(this) && ControllerService.remoteState == "connected"
                                speak(MiniCall.reply(r, "", bot(), connected)) { listen() }
                            }
                        }
                    }
                }, "mini-redirect").start()
            }
        }
    }

    /** The old task stopped and a new one started in its place: follow the new one. */
    private fun startWatching(@Suppress("UNUSED_PARAMETER") old: Int) {
        val svc = ControllerService.instance ?: return
        val number = svc.taskCount
        callTask = number
        listen()
        Thread({
            val start = System.currentTimeMillis()
            while (svc.isBusy() && svc.taskCount == number && System.currentTimeMillis() - start < 180_000) Thread.sleep(60)
            if (svc.taskCount != number) return@Thread
            val said = MiniCall.reply("running", svc.lastResult, bot(), false)
            main.post { if (!ended && callTask == number) { callTask = -1; speak(said) { listen() } } }
        }, "mini-call-wait").start()
    }

    /** Search or follow-up decided by the mini: done on the phone, never sent to the bot. */
    private fun runLocalAction(out: MiniTalk.Out) {
        val es = out.lang == "es"
        if (out.action == "search") {
            val err = webSearch(out.arg, PhoneCommands.search(out.arg) == null && false)
            val said = when {
                err != null -> if (es) "No pude abrir el navegador." else "I couldn't open the browser."
                out.arg.isBlank() -> if (es) "Abro Google." else "Opening Google."
                es -> "Buscando " + out.arg + " en Google."
                else -> "Searching Google for " + out.arg + "."
            }
            speak(said, out.lang) { listen() }
            return
        }
        if (out.action == "read_screen") { answerScreen(out.lang); return }
        if (out.action == "open_app") { answerOpenApp(out.lang); return }
        if (out.action == "battery") { answerBattery(out.lang); return }
        if (out.action == "open") {
            val svc = ControllerService.instance
            if (svc == null) { speak(MiniCall.reply("no_controller", "", bot(), false)) { listen() }; return }
            val outcome = svc.mini.askOnPhone("open " + out.arg, "call")
            speak(if (outcome == "running") (if (es) "Abriendo " else "Opening ") + out.arg + "." else MiniCall.reply(outcome, "", bot(), false, out.lang), out.lang) { listen() }
            return
        }
        speak(if (es) "No pude hacer eso." else "I couldn't do that.") { listen() }
    }

    /**
     * The rules didn't understand. If the on-device model is loaded, it answers on the phone.
     * If the model decides this is a screen question, the real screen is read. Big work goes to the bot.
     * If the model fails, the plain rule answer is spoken.
     */
    private fun askModel(text: String, out: MiniTalk.Out) {
        val myTurn = turn
        busyTurn = true
        state("Thinking")
        val history = talk.history().dropLast(1)
        Thread({
            val answer = LocalModel.answer(mini(), bot(), history, text, out.lang, null, null)
            main.post {
                if (ended || turn != myTurn) return@post
                busyTurn = false
                val tag = answer?.trim()?.trimEnd('.', '!')?.uppercase() ?: ""
                when {
                    answer == null -> speak(out.say, out.lang) { listen() }
                    tag == "SCREEN" || tag.startsWith("SCREEN") && tag.length < 12 -> answerScreen(out.lang)
                    tag == "BIG" -> {
                        val svc = ControllerService.instance
                        if (svc != null) svc.mini.askOnPhone(text, "call")
                        val connected = Prefs.remote(this) && ControllerService.remoteState == "connected"
                        speak(MiniCall.reply("for_bot", "", bot(), connected, out.lang), out.lang) { listen() }
                    }
                    else -> speak(answer, out.lang) { listen() }
                }
            }
        }, "mini-model").start()
    }

    /** Prepares the bundled model in the background: copies it out of the APK once, then loads it. No user action. */
    private fun warmModel() {
        if (LocalModel.isReady() || LocalModel.loading || LocalModel.preparing) return
        Thread({ LocalModel.load(this) }, "mini-model-load").start()
    }

    private fun accessibilityOff(es: Boolean) = if (es)
        "No puedo ver la pantalla: Swype está apagado en Accesibilidad. Actívalo y pregúntame otra vez."
    else "I can't see the screen: Swype is turned off in Accessibility. Turn it on and ask me again."

    /** Reads the real screen through the accessibility service and says what is on it. */
    private fun answerScreen(lang: String) {
        val es = lang == "es"
        val svc = ControllerService.instance
        if (svc == null) { speak(accessibilityOff(es), lang) { listen() }; return }
        val read = try { PhoneActions(svc).readScreenForCall() } catch (_: Exception) { null }
        val summary = read?.let { ScreenAsk.summarize(it.lines) } ?: ""
        val said = when {
            read == null -> if (es) "Intenté leer la pantalla, pero no pude." else "I tried to read the screen, but I couldn't."
            summary.isBlank() && read.onlyThisApp ->
                if (es) "Sí. Ahora mismo veo la pantalla de esta llamada, y no tiene más texto." else "Yes. Right now I see this call screen, and there is no other text on it."
            summary.isBlank() -> if (es) "Miré la pantalla, pero no hay texto que pueda leer." else "I looked at the screen, but there is no text I can read."
            read.onlyThisApp ->
                if (es) "Sí. Ahora mismo veo la pantalla de esta llamada. Dice: " + summary
                else "Yes, I can see the screen. Right now it is this call screen. It says: " + summary
            else -> (if (es) "Sí. En la pantalla, en " else "Yes, I can see the screen. In ") + read.appLabel +
                (if (es) ", pone: " else ", it says: ") + summary
        }
        speak(said, lang) { listen() }
    }

    private fun answerOpenApp(lang: String) {
        val es = lang == "es"
        val svc = ControllerService.instance
        if (svc == null) { speak(accessibilityOff(es), lang) { listen() }; return }
        val label = try { PhoneActions(svc).foregroundAppLabel() } catch (_: Exception) { "" }
        val said = if (label.isBlank()) (if (es) "No puedo saber qué app está abierta." else "I can't tell which app is open.")
            else (if (es) "La app abierta es " else "The open app is ") + label + "."
        speak(said, lang) { listen() }
    }

    private fun answerBattery(lang: String) {
        val es = lang == "es"
        val pct = try {
            (getSystemService(BATTERY_SERVICE) as android.os.BatteryManager).getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
        } catch (_: Exception) { -1 }
        val said = if (pct in 0..100) (if (es) "La batería está al " else "The battery is at ") + pct + "%" + "."
            else if (es) "No puedo leer la batería." else "I can't read the battery."
        speak(said, lang) { listen() }
    }

    /** Opens the Google results in Chrome if installed, otherwise the default browser or Google app. */
    private fun webSearch(query: String, chrome: Boolean): String? {
        val url = if (query.isBlank()) "https://www.google.com" else "https://www.google.com/search?q=" + java.net.URLEncoder.encode(query, "UTF-8")
        val view = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))
        val tries = listOf(Intent(view).setPackage("com.android.chrome"), view,
            Intent(Intent.ACTION_WEB_SEARCH).putExtra(android.app.SearchManager.QUERY, query.ifBlank { "google" }))
        for (i in tries) try { startActivity(i); return null } catch (_: Exception) { }
        return "no browser"
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        ControllerService.instance?.let { if (!it.isBusy()) it.overlay.hide() }
        // Back from the browser after a search: keep listening.
        if (ttsReady && !ended && !busyTurn && !listening && afterSpeak == null) main.postDelayed({ listen() }, 150)
    }

    override fun onPause() {
        // The call goes on while another app is in front (CallMicService keeps the microphone allowed).
        resumed = false
        if (!ended) ControllerService.instance?.overlay?.act("👂", "")
        super.onPause()
    }

    override fun onDestroy() {
        ended = true
        open = false
        main.removeCallbacksAndMessages(null)
        try { recognizer?.cancel(); recognizer?.destroy() } catch (_: Exception) { }
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) { }
        CallMicService.stop(this)
        ControllerService.instance?.let { if (!it.isBusy()) it.overlay.hide() }
        WakeWordService.pausedForCall = false
        if (Prefs.wake(this)) try { WakeWordService.start(this) } catch (_: Exception) { }
        super.onDestroy()
    }
}
