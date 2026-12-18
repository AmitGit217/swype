package com.draven.phonecontroller

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/**
 * The live voice call with the assistant (named after whichever AI connected; "Swype" before any did).
 *
 * 0.3.9, a live talking engine that works offline and feels like a phone call:
 * - Ears: one always-open raw microphone stream (voice-call source + echo canceller + noise suppressor),
 *   Silero VAD and Whisper (English + Spanish, language detected per turn), all on the phone.
 * - Mouth: Piper neural voices, spoken sentence by sentence through the voice-call stream.
 * - Instant barge-in: when the user starts talking, the voice stops at once. If it was only noise or the
 *   phone's own echo, it picks up where it stopped.
 * - Answers are decided on the phone (rules, the bundled Qwen3 model, taught skills); big work goes to the
 *   connected AI. Phone tasks run while the call keeps listening, so the user can stop or correct them.
 * If the neural engine can't load, Android's recognizer and TextToSpeech are used as a fallback.
 */
class MiniCallActivity : Activity(), RecognitionListener, Ears.Listener {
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
        private val RULE_ONLY_CHAT = setOf("time", "date", "profile", "empty", "name_only")
        private val EARLY_INTENTS = setOf("greeting", "how_are_you", "identity", "thanks", "there", "time", "date", "capabilities")
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var title: TextView
    private lateinit var stateLine: TextView
    private lateinit var transcript: TextView
    private lateinit var typed: EditText
    private lateinit var typeRow: View
    private lateinit var liveLine: TextView
    private lateinit var orb: View
    private var orbAnim: ValueAnimator? = null
    private var orbBaseScale = 0.92f
    private var orbEnergy = 0f
    private var orbMode = "idle"

    // Neural engine (default) and Android fallback.
    private var ears: Ears? = null
    private lateinit var mouth: Mouth
    private var recognizer: SpeechRecognizer? = null
    private var onDevice = false
    private var fellBack = false

    private var ended = false
    private var listening = false
    private var busyTurn = false
    private var pendingEscalationId: String? = null
    private var pendingEscalationTask: String = ""
    private var pendingEscalationLang: String = "en"
    private var remoteSpoke: Boolean = false
    private val remoteFullText = StringBuilder()
    private var escalationTimeoutTask: Runnable? = null
    private var escalationIdleTask: Runnable? = null
    private var turn = 0
    private var afterSpeak: (() -> Unit)? = null
    private var pendingFirst: String? = null
    private var lastPartial = ""
    private val partialCommit = Runnable { commitPartial() }
    private var speechNote = ""
    private val talk = MiniTalk()
    // 0.3.8 continuous call: the task this call started, the speech that started it early, and what is being spoken.
    @Volatile private var callTask = -1
    private var partialTask: String? = null
    private var speakingText = ""
    private var speakingLang = "en"
    private var resumed = false
    /** Barge-in: what the voice hadn't said yet when the user started talking, in case it was only noise. */
    private var held: Triple<String, String, (() -> Unit)?>? = null
    private var heardLang = ""
    private val lines = ArrayDeque<String>()
    private val watchdog = CallStateWatchdog()
    private val watchdogTick = object : Runnable {
        override fun run() {
            if (ended) return
            val now = System.currentTimeMillis()
            if (watchdog.checkDuckExpiry(now)) mouth.duck(false)
            val stall = watchdog.checkStall(now)
            if (stall != null) recoverFromStall(stall)
            main.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        open = true
        SwypeTileService.requestSync(this)
        WakeWordService.pausedForCall = true
        WakeWordService.stop(this)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        buildUi()
        // The voice plays on the call stream: the volume keys must change that one, not the media volume.
        volumeControlStream = android.media.AudioManager.STREAM_VOICE_CALL
        pendingFirst = intent?.getStringExtra(EXTRA_REQUEST)?.trim()?.ifBlank { null }
        warmModel()
        if (!VoiceModels.ready(this)) {
            ModelDownloader.ensureAll(this)
            android.widget.Toast.makeText(this, "Finishing one-time model setup… " + ModelDownloader.percent + "%", android.widget.Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        VoiceModels.warm(this)
        CallMicService.start(this)
        CallAudio.begin(this)
        mouth = Mouth(this).apply { onAudioLevel = { lvl -> if (orbMode == "speaking") { watchdog.noteProgress(System.currentTimeMillis()); updateOrbEnergy(lvl) } } }
        main.postDelayed(watchdogTick, 1_000L)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC)
        else setupEars()
        ControllerService.instance?.mini?.callContext = { talkLang() to talk.history().takeLast(EscalationContext.MAX_TURNS) }
        CallSpeechBus.sink = { chunk -> main.post { onBotSpeech(chunk) } }
        main.post {
            val queued = CallSpeechBus.drainPending()
            if (queued != null && pendingFirst == null) onBotSpeech(queued) else greet()
        }
    }

    private fun greet() {
        val first = pendingFirst
        pendingFirst = null
        if (first != null) { addLine("You", first); handle(first); return }
        val es = Locale.getDefault().language == "es"
        speak(if (es) "Hola, aquí estoy." else "Hi, I'm here.", if (es) "es" else "en") { listen() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val req = intent.getStringExtra(EXTRA_REQUEST)?.trim()?.ifBlank { null } ?: return
        handle(req)
    }

    private fun mini() = Prefs.miniLabel(this)
    /** The connected AI's name, or "your AI" before one has connected (the assistant itself is then "Swype"). */
    private fun bot() = if (Prefs.botName(this).isBlank()) "your AI" else Prefs.botLabel(this).replaceFirstChar { it.uppercase() }
    private fun aiConnected() = Prefs.remote(this) && ControllerService.remoteState == "connected"

    /** Can the mini run this on the phone itself (taught skill or exact command)? */
    private fun phoneCanRun(t: String): Boolean {
        val svc = ControllerService.instance ?: return false
        return try { svc.mini.canRunOffline(t) } catch (_: Exception) { false }
    }

    /** Commands the mini would run if Accessibility were on. */
    private fun looksLikeCommand(t: String): Boolean {
        val steps = Planner.plan(t)
        return steps.isNotEmpty() && steps.none { it is Step.NeedsModel }
    }

    // ---------- screen: logo, a breathing orb, live captions, three icons ----------

    private fun buildUi() {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.page))
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(ImageView(this).apply { setImageResource(R.drawable.ic_logo) }, LinearLayout.LayoutParams(dp(36), dp(36)))
        val names = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), 0, 0, 0) }
        title = TextView(this).apply { setTextAppearance(R.style.T_Title); text = mini(); textSize = 19f }
        stateLine = TextView(this).apply { setTextAppearance(R.style.T_Label); text = "…" }
        names.addView(title); names.addView(stateLine)
        head.addView(names)
        root.addView(head)

        // The orb: breathes while listening, swells while speaking, still while thinking.
        val orbBox = FrameLayout(this)
        // Soft radial glow: a warm core that melts into the page, no hard edge.
        orb = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                gradientType = GradientDrawable.RADIAL_GRADIENT
                colors = intArrayOf(0xFFFF9A62.toInt(), 0xF2FF8A4C.toInt(), 0x80FF8A4C.toInt(), 0x1FFF8A4C, 0x00FF8A4C)
                gradientRadius = dp(CallIcons.ORB_DP) * 0.5f
            }
            alpha = 0.9f
            contentDescription = "Tap to stop or reset"
            setOnClickListener { interruptOrbTap() }
        }
        orbBox.addView(orb, FrameLayout.LayoutParams(dp(CallIcons.ORB_DP), dp(CallIcons.ORB_DP), Gravity.CENTER))
        root.addView(orbBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        liveLine = TextView(this).apply {
            setTextAppearance(R.style.T_Row); textSize = 17f; gravity = Gravity.CENTER; setTextColor(getColor(R.color.muted))
            minLines = 1; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        root.addView(liveLine, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // The conversation, tucked away: kept up to date, never drawn, so one calm caption line owns the space under the orb.
        transcript = TextView(this).apply { setTextAppearance(R.style.T_Row); textSize = 15f; gravity = Gravity.CENTER; maxLines = 6; visibility = View.GONE }
        root.addView(transcript, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10); bottomMargin = dp(14) })

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = getDrawable(R.drawable.bg_field); setPadding(dp(6), dp(4), dp(6), dp(4)); visibility = View.GONE }
        typed = EditText(this).apply {
            hint = "…"; background = null; setPadding(dp(10), 0, dp(8), 0); setTextColor(getColor(R.color.ink)); isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, _, _ -> sendTyped(); true }
        }
        row.addView(typed, LinearLayout.LayoutParams(0, dp(46), 1f))
        row.addView(ImageButton(this).apply {
            setImageResource(R.drawable.ic_arrow_up); background = getDrawable(R.drawable.btn_send); contentDescription = "Send"
            scaleType = ImageView.ScaleType.FIT_CENTER; setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener { sendTyped() }
        }, LinearLayout.LayoutParams(dp(42), dp(42)))
        typeRow = row
        root.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) })

        val icons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; clipChildren = false; clipToPadding = false; setPadding(0, dp(8), 0, dp(8)) }
        // 0.3.10: side buttons are white discs with a hairline edge and a soft shadow (they vanished into the page
        // before), each with a 24dp icon centred in a 56dp target; the end button's square is white on red.
        fun round(icon: Int, color: Int?, desc: String, size: Int, click: () -> Unit) = ImageButton(this).apply {
            setImageResource(icon); contentDescription = desc; scaleType = ImageView.ScaleType.FIT_CENTER
            val pad = dp((size - CallIcons.ICON_DP) / 2)
            setPadding(pad, pad, pad, pad)
            background = if (color == null) getDrawable(R.drawable.btn_round_side) else GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
            if (color != null) imageTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.card))
            elevation = dp(if (color == null) 1 else 3).toFloat()
            setOnClickListener { Haptics.tap(this); click() }
        }.also { icons.addView(it, LinearLayout.LayoutParams(dp(size), dp(size)).apply { marginStart = dp(CallIcons.GAP_DP); marginEnd = dp(CallIcons.GAP_DP) }) }
        round(R.drawable.ic_keyboard, null, "Type", CallIcons.SIDE_DP) {
            row.visibility = if (row.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            if (row.visibility == View.VISIBLE) typed.requestFocus()
        }
        round(R.drawable.ic_end_call, getColor(R.color.red), "End", CallIcons.END_DP) { finish() }
        round(R.drawable.ic_eye, null, "Read the screen", CallIcons.SIDE_DP) { handle(if (heardLang == "es") "qué hay en la pantalla" else "what's on my screen") }
        root.addView(icons)
        setContentView(root)
        orbState("idle")
    }

    private fun sendTyped() {
        val t = typed.text.toString().trim()
        if (t.isEmpty()) return
        typed.setText("")
        addLine("You", t)
        handle(t)
    }

    private fun orbColors(s: String): IntArray = when (s) {
        "speaking" -> intArrayOf(0xFFFF8C52.toInt(), 0xF5FF7A38.toInt(), 0x8CFF7A38.toInt(), 0x26FF7A38, 0x00FF7A38)
        "thinking" -> intArrayOf(0xFFFFC168.toInt(), 0xE6F5A623.toInt(), 0x66F5A623, 0x1AF5A623, 0x00F5A623)
        else -> intArrayOf(0xFFFF9A62.toInt(), 0xF2FF8A4C.toInt(), 0x80FF8A4C.toInt(), 0x1FFF8A4C, 0x00FF8A4C)
    }

    private fun applyOrbScale() {
        val boost = when (orbMode) {
            "speaking" -> orbEnergy * 0.24f
            "listening", "hearing" -> orbEnergy * 0.20f
            else -> 0f
        }
        val scale = (orbBaseScale + boost).coerceIn(0.75f, 1.32f)
        orb.scaleX = scale
        orb.scaleY = scale
        if (orbMode == "speaking" || orbMode == "listening" || orbMode == "hearing") {
            orb.alpha = (0.86f + orbEnergy * 0.14f).coerceAtMost(1f)
        }
    }

    private fun updateOrbEnergy(level: Float) {
        if (ended) return
        val clamped = level.coerceIn(0f, 1f)
        orbEnergy = orbEnergy * 0.62f + clamped * 0.38f
        if (orbEnergy < 0.01f) orbEnergy = 0f
        applyOrbScale()
    }

    override fun onAudioLevel(level: Float) {
        if (orbMode == "listening" || orbMode == "hearing") updateOrbEnergy(level)
    }

    private var orbShownColors = orbColors("idle").copyOf()

    /**
     * Smooth orb state change: colours cross-fade and the breathing range/tempo eases from wherever the orb is
     * now (no jump, no restart flash) into listening / speaking / thinking.
     */
    private fun orbState(s: String) {
        val changed = s != orbMode
        orbMode = s
        if (s == "thinking" || s == "idle") orbEnergy = 0f
        val (from, to, ms) = when (s) {
            "listening" -> Triple(0.86f, 0.98f, 1500L)
            "hearing" -> Triple(0.96f, 1.06f, 340L)
            "speaking" -> Triple(0.94f, 1.06f, 520L)
            "thinking" -> Triple(0.80f, 0.88f, 800L)
            else -> Triple(0.80f, 0.80f, 1000L)
        }
        val targetAlpha = when (s) { "idle" -> 0.58f; "thinking" -> 0.85f; else -> 0.90f }
        orbAnim?.cancel()
        if (!changed) {
            (orb.background as? GradientDrawable)?.colors = orbColors(s)
            orbShownColors = orbColors(s).copyOf()
            orb.alpha = targetAlpha
            orbAnim = breathe(from, to, ms)
            return
        }
        val startColors = orbShownColors.copyOf()
        val endColors = orbColors(s)
        val startScale = orbBaseScale
        val startAlpha = orb.alpha
        val began = android.os.SystemClock.uptimeMillis()
        val ease = 280L
        orbAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                val t = it.animatedValue as Float
                val k = ((android.os.SystemClock.uptimeMillis() - began).toFloat() / ease).coerceIn(0f, 1f)
                val e = 1f - (1f - k) * (1f - k) * (1f - k) // ease-out cubic
                if (k < 1f) {
                    val mixed = IntArray(endColors.size) { i -> blend(startColors[i], endColors[i], e) }
                    orbShownColors = mixed
                    (orb.background as? GradientDrawable)?.colors = mixed
                    orb.alpha = startAlpha + (targetAlpha - startAlpha) * e
                } else if (!orbShownColors.contentEquals(endColors)) {
                    orbShownColors = endColors.copyOf()
                    (orb.background as? GradientDrawable)?.colors = endColors
                    orb.alpha = targetAlpha
                }
                val breath = from + (to - from) * t
                orbBaseScale = startScale + (breath - startScale) * e
                applyOrbScale()
            }
            start()
        }
    }

    private fun breathe(from: Float, to: Float, ms: Long) = ValueAnimator.ofFloat(from, to).apply {
        duration = ms; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE
        addUpdateListener { orbBaseScale = it.animatedValue as Float; applyOrbScale() }
        start()
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        fun ch(shift: Int) = (((a ushr shift) and 0xFF) + ((((b ushr shift) and 0xFF) - ((a ushr shift) and 0xFF)) * t)).toInt().coerceIn(0, 255)
        return (ch(24) shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    private fun addLine(who: String, text: String) {
        lines.addLast((if (who == "You") "› " else "") + text)
        while (lines.size > 4) lines.removeFirst()
        transcript.text = lines.joinToString("\n")
        // Nothing being said right now: the caption shows the last thing said, one quiet line.
        if (who == "You") liveLine.text = ""
        if (liveLine.text.isBlank()) showLastLine()
    }

    private fun showLive(text: String) { if (text.isBlank()) showLastLine() else liveLine.text = "$text …" }

    private fun showLastLine() { liveLine.text = lines.lastOrNull()?.removePrefix("› ") ?: "" }

    private fun state(s: String) {
        stateLine.text = s // engine notes ("basic voice", "type instead") stay out of the user-facing status
        watchdog.enter(CallStateWatchdog.phaseFromLabel(s), System.currentTimeMillis())
        orbState(when (s) { "Listening" -> "listening"; "Speaking" -> "speaking"; "Thinking", "Working", "Changing course" -> "thinking"; else -> "idle" })
    }

    /** 1-tap instant reset on the orb: hard-cancels any active speech, LLM turn, or action loop in <50ms. */
    private fun interruptOrbTap() {
        if (ended) return
        val wasActive = busyTurn || speakingText.isNotEmpty() || callTaskRunning() || orbMode == "thinking" || orbMode == "speaking"
        Haptics.confirm(orb)
        resetActiveTurnToListening(countAsRecovery = false)
        if (!wasActive && ears == null) listen()
    }

    /** Automatic stall recovery from [CallStateWatchdog]: breaks any frozen state cleanly back to Listening. */
    private fun recoverFromStall(stall: CallStateWatchdog.Stall) {
        if (ended) return
        StepLog.add("↻ Auto-recovered from ${stall.reason}")
        Haptics.tick(orb)
        resetActiveTurnToListening(countAsRecovery = true)
    }

    private fun resetActiveTurnToListening(countAsRecovery: Boolean) {
        turn++
        main.removeCallbacks(partialCommit)
        cancelPendingEscalation()
        busyTurn = false
        cancelPendingEscalation()
        CallSpeechBus.sink = null
        ControllerService.instance?.mini?.callContext = null
        LocalModel.cancelActiveTurn()
        if (callTaskRunning()) ControllerService.instance?.stopTask()
        callTask = -1
        partialTask = null
        mouth.stop()
        mouth.duck(false)
        speakingText = ""
        afterSpeak = null
        held = null
        ears?.echoGuard = false
        showLive("")
        watchdog.markRecovered(System.currentTimeMillis(), CallStateWatchdog.Phase.LISTENING, countAsRecovery)
        state("Listening")
        listen()
    }

    // ---------- speech out ----------

    private fun speak(text: String, lang: String = "", then: (() -> Unit)? = null) {
        if (ended) return
        held = null
        val l = lang.ifBlank { heardLang.ifBlank { if (Locale.getDefault().language == "es") "es" else "en" } }
        val fallbackMic = ears == null
        if (fallbackMic && !headphones()) stopListening()
        showLive("")
        addLine(mini(), text)
        speakingText = text
        speakingLang = l
        afterSpeak = then
        state("Speaking")
        Haptics.confirm(orb)
        ears?.echoGuard = !headphones()
        CallAudio.route(getSystemService(AUDIO_SERVICE) as android.media.AudioManager)
        mouth.speak(text, l) { spoken() }
        // Fallback recognizer with headphones: keep the microphone open while it speaks (barge-in).
        if (fallbackMic && headphones() && !listening) main.postDelayed({ if (speakingText.isNotEmpty()) listen() }, 250)
    }

    private fun headphones(): Boolean = CallAudio.headphones(getSystemService(AUDIO_SERVICE) as android.media.AudioManager)

    /** You started talking: cut the voice at once and keep listening. */
    private fun bargeIn() {
        if (speakingText.isEmpty()) return
        cancelPendingEscalation()
        val left = mouth.stop()
        held = Triple(left, speakingLang, afterSpeak)
        speakingText = ""
        afterSpeak = null
        ears?.echoGuard = false
        state("Listening")
    }

    /** The "interruption" was only noise or the phone's own echo: carry on where the voice stopped. */
    private fun resumeHeld(): Boolean {
        val h = held ?: return false
        held = null
        if (h.first.isBlank()) { h.third?.invoke() ?: listen(); return true }
        speakingText = h.first; speakingLang = h.second; afterSpeak = h.third
        state("Speaking")
        ears?.echoGuard = !headphones()
        mouth.speak(h.first, h.second) { spoken() }
        return true
    }

    /** True while a task this call started is still running. */
    private fun callTaskRunning(): Boolean {
        val svc = ControllerService.instance ?: return false
        return svc.isBusy() && callTask == svc.taskCount
    }

    private fun spoken() {
        if (ended) return
        speakingText = ""
        ears?.echoGuard = false
        val f = afterSpeak
        afterSpeak = null
        if (f != null) f() else if (!busyTurn) listen()
    }

    // ---------- speech in: the offline engine ----------

    private fun setupEars() {
        val app = applicationContext
        val initLang = if (Locale.getDefault().language == "es") "es" else "en"
        Thread({
            if (ended) return@Thread
            if (VoiceModels.bundled(app)) {
                val e = Ears(app, this@MiniCallActivity)
                e.lang = initLang
                if (e.start()) {
                    main.post {
                        if (ended) { e.release(); return@post }
                        ears = e
                        speechNote = ""
                        if (!busyTurn && speakingText.isEmpty()) listen()
                    }
                    return@Thread
                }
            }
            main.post {
                if (ended) return@post
                setupRecognizer()
                if (!busyTurn && speakingText.isEmpty()) listen()
            }
        }, "swype-ears-init").start()
    }

    override fun onSpeechStart() {
        if (ended) return
        Haptics.tick(orb)
        // On the loudspeaker the "speech" is very often the phone's own voice: cutting here silenced Swype
        // after half a second, again and again. There the voice is cut only when the live captions show
        // words that aren't the reply (heardPartial / heardFinal).
        if (speakingText.isNotEmpty()) {
            if (VoicePolicy.cutOnSpeechStart(headphones())) bargeIn()
            else { watchdog.noteDuck(true, System.currentTimeMillis()); mouth.duck(true); return }
        }
        orbState("hearing")
        if (!resumed) ControllerService.instance?.overlay?.act("👂", "")
    }

    override fun onSpeechEnd() {
        watchdog.noteDuck(false, System.currentTimeMillis())
        if (!ended && speakingText.isNotEmpty()) mouth.duck(false)
    }

    override fun onPartial(text: String) { heardPartial(text) }

    override fun onFinal(text: String, lang: String) {
        if (ended) return
        if (text.isBlank()) { if (!resumeHeld()) state(if (busyTurn) "Thinking" else "Listening"); return }
        val h = held
        if (h != null && !LiveLoop.isBargeIn(text, h.first + " " + transcript.text)) { resumeHeld(); return }
        held = null
        heardLang = lang
        if (busyTurn) { busyTurn = false; turn++; LocalModel.cancelActiveTurn() } // a new turn replaces the answer being thought about
        listening = true
        heardFinal(text)
    }

    override fun onEarsError(message: String) {
        if (ended || ears == null) return
        // The offline engine failed (model or microphone): fall back to Android's recognizer.
        try { ears?.release() } catch (_: Exception) { }
        ears = null
        speechNote = "basic voice"
        setupRecognizer()
        if (!busyTurn && speakingText.isEmpty()) listen()
    }

    // ---------- speech in: Android recognizer (fallback only) ----------

    private fun setupRecognizer() {
        try {
            onDevice = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
            recognizer = when {
                onDevice -> SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
                SpeechRecognizer.isRecognitionAvailable(this) -> SpeechRecognizer.createSpeechRecognizer(this)
                else -> null
            }
        } catch (_: Throwable) { recognizer = null }
        speechNote = if (recognizer == null) "type instead" else "basic voice"
        recognizer?.setRecognitionListener(this)
    }

    private fun listen() {
        if (ended || busyTurn) return
        if (ears != null) {
            listening = true
            lastPartial = ""
            if (speakingText.isEmpty()) state("Listening")
            return
        }
        if (listening) return
        val r = recognizer ?: run { state("Type"); typeRow.visibility = View.VISIBLE; return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { state("Needs the microphone"); return }
        lastPartial = ""
        main.removeCallbacks(partialCommit)
        showLive("")
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, onDevice)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 600L)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 450L)
        try { r.startListening(i); listening = true; state("Listening") } catch (_: Exception) { state("Couldn't listen") }
    }

    private fun stopListening() {
        main.removeCallbacks(partialCommit)
        if (ears != null) { listening = false; return }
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

    /** Drop the wake name (or a misheard version of it) if the user says it inside the conversation. */
    private fun clean(text: String): String {
        val name = Prefs.wakeName(this)
        return if (name.isNotBlank() && MiniCall.heardName(text, name)) MiniCall.requestAfterName(text, name).ifBlank { text.trim() } else text.trim()
    }

    private fun commitPartial() {
        val p = lastPartial
        if (ended || busyTurn || !listening || p.isBlank() || !localOnly(p)) return
        // A phone task can start on partial speech: it begins acting while you are still talking, the
        // microphone stays open, and the rest of the sentence corrects or extends it (see heardFinal).
        val cp = clean(p)
        val svc = ControllerService.instance
        val early = if (svc != null && !svc.isBusy() && phoneCanRun(cp)) MiniTalk().respond(cp, mini(), bot(), true) else null
        if (early != null && early.kind == MiniTalk.Kind.COMMAND && early.action.isEmpty()) {
            partialTask = cp
            addLine("You", "$p …")
            startCallTask(early.script.ifBlank { cp })
            return
        }
        // Chat answered from a partial: with the offline engine the final transcript would repeat it, so wait for it.
        if (ears != null) return
        turn++
        stopListening()
        addLine("You", p)
        handle(p, heard = true)
    }

    private fun heardPartial(p: String) {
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

    private fun heardFinal(t: String) {
        listening = false
        main.removeCallbacks(partialCommit)
        showLive("")
        if (ended || busyTurn) return
        if (speakingText.isNotEmpty() && !LiveLoop.isBargeIn(t, speakingText)) { mouth.duck(false); watchdog.noteDuck(false, System.currentTimeMillis()); return } // its own voice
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

    override fun onPartialResults(partialResults: Bundle?) { best(partialResults)?.let { heardPartial(it) } }

    override fun onResults(results: Bundle?) {
        listening = false
        val t = best(results)
        if (t == null) { main.removeCallbacks(partialCommit); showLive(""); if (!ended && !busyTurn) listen(); return }
        heardFinal(t)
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
        }
        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) { state("Needs the microphone"); return }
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
        if (requestCode == MIC) { setupEars(); if (speakingText.isEmpty() && !busyTurn) listen() }
    }

    // ---------- the mini answers ----------

    private fun handle(raw: String, heard: Boolean = false) {
        if (ended) return
        turn++
        cancelPendingEscalation()
        stopListening()
        held = null
        if (speakingText.isNotEmpty()) { mouth.stop(); speakingText = ""; afterSpeak = null }
        val text = clean(raw)
        if (text.isBlank()) { speak("Yes? I'm listening.") { listen() }; return }
        if (callTaskRunning()) { whileRunning(text); return }
        val memCmd = PhoneMemory.parseCommand(text)?.takeUnless { cmd ->
            // Bare "delete/remove X" is a normal phone request unless X is something Swype remembers.
            cmd is MemoryCommand.Forget && !PhoneMemory.shouldHandleForget(
                try {
                    ControllerService.instance?.mini?.memory() ?: PhoneMemoryState.fromJson(Prefs.phoneMemory(this))
                } catch (_: Exception) { PhoneMemoryState.EMPTY },
                text, cmd)
        }
        memCmd?.let { cmd ->
            val lang = talkLang()
            val svc = ControllerService.instance
            val reply = if (svc != null) {
                svc.mini.handleMemoryCommand(cmd, lang)
            } else {
                val (next, msg) = PhoneMemory.applyCommand(PhoneMemoryState.fromJson(Prefs.phoneMemory(this)), cmd, lang, System.currentTimeMillis())
                Prefs.setPhoneMemory(this, next.toJson())
                msg
            }
            talk.noteReply(reply)
            speak(reply, lang) { listen() }
            return
        }
        val canRun = phoneCanRun(text) || (ControllerService.instance == null && looksLikeCommand(text))
        val out = talk.respond(text, mini(), bot(), canRun, Prefs.miniProfile(this),
            modelReady = LocalModel.isReady(), aiConnected = aiConnected())
        if (out.kind == MiniTalk.Kind.COMMAND && out.action.isNotEmpty()) { runLocalAction(out); return }
        when (out.kind) {
            MiniTalk.Kind.HANGUP -> { busyTurn = true; speak(out.say, out.lang) { finish() }; return }
            MiniTalk.Kind.CHAT -> {
                // With the on-device model loaded, it holds the conversation. Time and date stay exact from the phone clock.
                if (out.intent !in RULE_ONLY_CHAT && LocalModel.isReady()) { askModel(text, out); return }
                speak(out.say, out.lang) { listen() }; return
            }
            MiniTalk.Kind.BIG -> { sendBig(text, out.lang); return }
            MiniTalk.Kind.MODEL -> { askModel(text, out); return }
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
        val task = out.script.ifBlank { if (out.intent == "polite_command") PhoneCommands.stripPolite(text) else text }
        startCallTask(task)
    }

    /** Turns the varied human phrases ([HumanTouch]) so the same words don't repeat back to back. */
    private var humanN = 0
    private fun talkLang() = heardLang.ifBlank { if (Locale.getDefault().language == "es") "es" else "en" }

    /** Speaks [said] after what is being said now (the quick cue), or on its own if the voice is quiet. */
    private fun sayAfter(said: String, lang: String) {
        if (speakingText.isNotEmpty() && mouth.speaking) sayMore(said, lang) else speak(said, lang) { listen() }
    }

    /**
     * Starts a phone task and keeps the conversation open while it runs. 0.3.11: a job that takes a moment
     * (several steps, opening or searching) gets a quick, varied cue at once ("On it.", "Voy.") so there is no
     * dead air, never a step-by-step readout; the end is said like a person ("There you go.", "Listo.").
     * You can stop or correct it at any time.
     */
    private fun startCallTask(task: String, spokenUtterance: String? = null) {
        val svc = ControllerService.instance ?: return
        val connected = Prefs.remote(this) && ControllerService.remoteState == "connected"
        val outcome = svc.mini.askOnPhone(task, "call")
        if (outcome != "running") { partialTask = null; speak(MiniCall.reply(outcome, "", bot(), connected)) { listen() }; return }
        val number = svc.taskCount
        callTask = number
        state("Working")
        val lang = talkLang()
        if (HumanTouch.wantsAck(Planner.plan(task))) speak(HumanTouch.ack(lang, humanN++), lang) { listen() } else listen()
        Thread({
            val start = System.currentTimeMillis()
            Thread.sleep(120)
            while (svc.isBusy() && svc.taskCount == number && System.currentTimeMillis() - start < CallStateWatchdog.ACTING_MAX_MS) Thread.sleep(60)
            if (svc.isBusy() && svc.taskCount == number) svc.stopTask()
            if (svc.taskCount != number) return@Thread
            val result = svc.lastResult
            if (result.startsWith("✓") && !spokenUtterance.isNullOrBlank()) {
                try { svc.mini.onLocalTaskVerified(spokenUtterance, task) } catch (_: Exception) { }
            }
            val readOnly = Planner.plan(svc.lastTask).let { s -> s.isNotEmpty() && s.all { it is Step.ReadScreen } }
            val said = if (readOnly && result.startsWith("✓")) {
                val screen = try { PhoneActions(svc).readScreen() } catch (_: Exception) { "" }
                if (screen.isBlank()) "I can't read anything on the screen." else "The screen says: " + screen.replace("\n", ", ").take(300)
            } else MiniCall.reply("running", result, bot(), connected, lang, humanN++)
            main.post {
                if (ended || callTask != number) return@post
                callTask = -1
                partialTask = null
                talk.noteReply(said)
                sayAfter(said, lang)
            }
        }, "mini-call-wait").start()
    }

    /** "Stop" heard (even mid-sentence): stops the actions and the voice at once, then listens again. */
    private fun interruptNow() {
        cancelPendingEscalation()
        main.removeCallbacks(partialCommit)
        ControllerService.instance?.stopTask()
        mouth.stop()
        speakingText = ""; afterSpeak = null; held = null
        callTask = -1; partialTask = null
        addLine("You", lastPartial)
        stopListening()
        speak(if (talkLang() == "es") "Vale, paro." else "Okay, stopped.") { listen() }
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
            while (svc.isBusy() && svc.taskCount == number && System.currentTimeMillis() - start < CallStateWatchdog.ACTING_MAX_MS) Thread.sleep(60)
            if (svc.isBusy() && svc.taskCount == number) svc.stopTask()
            if (svc.taskCount != number) return@Thread
            val lang = talkLang()
            val said = MiniCall.reply("running", svc.lastResult, bot(), false, lang, humanN++)
            main.post { if (!ended && callTask == number) { callTask = -1; talk.noteReply(said); sayAfter(said, lang) } }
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
            speak(if (outcome == "running") HumanTouch.opening(out.arg, out.lang, humanN++) else MiniCall.reply(outcome, "", bot(), false, out.lang), out.lang) { listen() }
            return
        }
        speak(if (es) "No pude hacer eso." else "I couldn't do that.") { listen() }
    }

    /** Cancels any active Draven escalation timers and drops late chunks for that id. */
    private fun cancelPendingEscalation() {
        escalationTimeoutTask?.let { main.removeCallbacks(it) }
        escalationTimeoutTask = null
        escalationIdleTask?.let { main.removeCallbacks(it) }
        escalationIdleTask = null
        pendingEscalationId?.let { CallSpeechBus.cancel(it) }
        pendingEscalationId = null
        pendingEscalationTask = ""
        remoteSpoke = false
        remoteFullText.setLength(0)
    }

    /** Big work: kept for the connected AI (sent at once with live context) and awaits Draven's voice reply. */
    private fun sendBig(task: String, lang: String) {
        val svc = ControllerService.instance
        val (_, jobId) = svc?.mini?.askOnPhoneWithId(task, "call") ?: ("for_bot" to null)
        val connected = aiConnected()
        if (jobId != null && connected) {
            cancelPendingEscalation()
            pendingEscalationId = jobId
            pendingEscalationTask = task
            pendingEscalationLang = lang
            remoteSpoke = false
            remoteFullText.setLength(0)
            CallSpeechBus.beginEscalation(jobId)
            val myId = jobId
            val timer = Runnable {
                if (ended || pendingEscalationId != myId || remoteSpoke) return@Runnable
                cancelPendingEscalation()
                val es = lang == "es"
                if (LocalModel.isReady()) {
                    askModel(task, MiniTalk.Out(MiniTalk.Kind.MODEL, lang = lang, intent = "escalation_fallback"))
                } else {
                    val msg = if (es)
                        "Draven aún no ha contestado. Si quieres, dime qué abrir o buscar en el teléfono."
                    else
                        "Draven hasn't answered yet. Ask me to open or search something on the phone."
                    speak(msg, lang) { listen() }
                }
            }
            escalationTimeoutTask = timer
            main.postDelayed(timer, EscalationContext.DEFAULT_REPLY_TIMEOUT_MS.toLong())
        }
        speak(MiniCall.reply("for_bot", "", bot(), connected, lang), lang) { listen() }
    }

    /** Live speech pushed back by the paired full AI (Draven) via say / say_append. */
    private fun onBotSpeech(c: CallSpeechBus.Chunk) {
        if (ended) return
        val expected = pendingEscalationId
        if (expected != null && c.escalationId.isNotBlank() && c.escalationId != expected) return
        escalationTimeoutTask?.let { main.removeCallbacks(it) }
        escalationTimeoutTask = null
        escalationIdleTask?.let { main.removeCallbacks(it) }
        escalationIdleTask = null

        val cleaned = LocalModel.clean(c.text)
        if (cleaned.isBlank()) {
            if (c.done) {
                pendingEscalationId = null
                remoteSpoke = false
                if (speakingText.isEmpty()) listen()
            }
            return
        }
        val lang = c.lang.ifBlank { pendingEscalationLang.ifBlank { talkLang() } }
        if (remoteFullText.isNotEmpty()) remoteFullText.append(' ')
        remoteFullText.append(cleaned)
        watchdog.noteProgress(System.currentTimeMillis())

        if (!remoteSpoke) {
            remoteSpoke = true
            busyTurn = false
            speak(cleaned, lang) {
                if (c.done || pendingEscalationId == null) listen()
            }
        } else {
            sayMore(cleaned, lang)
        }

        if (c.done) {
            talk.noteReply(remoteFullText.toString())
            pendingEscalationId = null
            pendingEscalationTask = ""
            remoteSpoke = false
            remoteFullText.setLength(0)
        } else {
            val idAtChunk = pendingEscalationId
            val idle = Runnable {
                if (ended || pendingEscalationId != idAtChunk) return@Runnable
                if (remoteFullText.isNotEmpty()) talk.noteReply(remoteFullText.toString())
                pendingEscalationId = null
                remoteSpoke = false
                remoteFullText.setLength(0)
                if (speakingText.isEmpty()) listen()
            }
            escalationIdleTask = idle
            main.postDelayed(idle, 15_000L)
        }
    }

    /**
     * The on-device model decides: a phone action (parsed from its OPEN / SCROLL / ... line and run like any
     * command), big work for the connected AI, reading the screen, or a spoken answer. Spoken answers stream:
     * the first sentence is said while the model is still writing the next. A new turn from the user cancels it.
     */
    private fun askModel(text: String, out: MiniTalk.Out) {
        val myTurn = turn
        busyTurn = true
        state("Thinking")
        val history = talk.history().dropLast(1)
        val lang = out.lang
        var started = false
        Thread({
            var screenCtx: String? = null
            var appCtx: String? = null
            val svc = ControllerService.instance
            val memHint = try {
                svc?.mini?.memoryHint(text)
                    ?: PhoneMemory.promptHint(PhoneMemoryState.fromJson(Prefs.phoneMemory(this)), text)
            } catch (_: Exception) { null }
            if (LocalModel.needsScreenContext(text) && svc != null) {
                val dm = resources.displayMetrics
                val pa = PhoneActions(svc)
                val focused = try { pa.focusedInput()?.bounds?.let { RectBox(it.left, it.top, it.right, it.bottom) } } catch (_: Exception) { null }
                val compact = try {
                    LocalModel.compactElements(svc.watch.elements(), screenW = dm.widthPixels, screenH = dm.heightPixels, focusedField = focused)
                } catch (_: Exception) { "" }
                if (compact.isNotBlank()) {
                    screenCtx = compact
                    appCtx = try { pa.foregroundAppLabel() } catch (_: Exception) { null }
                }
            }
            LocalModel.decideStream(mini(), bot(), history, text, lang, screenCtx, appCtx,
                onSpeech = { piece ->
                    main.post {
                        if (ended || turn != myTurn) return@post
                        busyTurn = false
                        if (!started) { started = true; speak(piece, lang) { listen() } } else sayMore(piece, lang)
                    }
                },
                onDone = { d, spoke ->
                    main.post {
                        if (ended || turn != myTurn) return@post
                        busyTurn = false
                        if (spoke && d is ModelActions.Decision.Say) talk.noteReply(d.text)
                        if (!spoke) decided(text, lang, d, out.say)
                    }
                },
                memoryHint = memHint)
        }, "mini-model").start()
    }

    /** More of a streamed answer: joins the sentence being spoken, or starts speaking again if it already finished. */
    private fun sayMore(piece: String, lang: String) {
        if (speakingText.isNotEmpty() && mouth.speaking) {
            mouth.append(piece)
            speakingText += " " + piece
            if (lines.isNotEmpty()) { lines.addLast(lines.removeLast() + " " + piece); transcript.text = lines.joinToString("\n"); if (liveLine.text.isBlank()) showLastLine() }
        } else speak(piece, lang) { listen() }
    }

    private fun decided(text: String, lang: String, d: ModelActions.Decision?, ruleSay: String = "") {
        val es = lang == "es"
        when (d) {
            is ModelActions.Decision.Act -> {
                if (ControllerService.instance == null) speak(MiniCall.reply("no_controller", "", bot(), false, lang), lang) { listen() }
                else startCallTask(d.script, spokenUtterance = text)
            }
            is ModelActions.Decision.Big -> sendBig(d.task.ifBlank { text }, lang)
            is ModelActions.Decision.Screen -> answerScreen(lang)
            is ModelActions.Decision.Say -> { talk.noteReply(d.text); speak(d.text, lang) { listen() } }
            null -> if (ruleSay.isNotBlank()) speak(ruleSay, lang) { listen() } else if (aiConnected()) sendBig(text, lang)
                else speak(if (es) "Mmm, no te pillé. ¿Abro algo o lo busco?" else "Hmm, didn't catch that. Want me to open something or look it up?", lang) { listen() }
        }
    }

    /** Prepares the bundled model in the background: copies it out of the APK once, then loads it. No user action. */
    private fun warmModel() {
        val m = mini()
        val b = bot()
        val l = talkLang()
        if (LocalModel.isReady()) {
            Thread({ LocalModel.warmUp(m, b, l, actions = true) }, "mini-model-warm").start()
            return
        }
        if (LocalModel.loading || LocalModel.preparing) return
        Thread({
            if (LocalModel.load(this)) LocalModel.warmUp(m, b, l, actions = true)
        }, "mini-model-load").start()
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
        CallAudio.begin(this)
        if (!ended && !busyTurn && !listening && afterSpeak == null && speakingText.isEmpty()) main.postDelayed({ listen() }, 150)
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
        LocalModel.cancelActiveTurn()
        SwypeTileService.requestSync(this)
        main.removeCallbacksAndMessages(null)
        try { recognizer?.cancel(); recognizer?.destroy() } catch (_: Exception) { }
        try { ears?.release() } catch (_: Exception) { }
        ears = null
        try { mouth.release() } catch (_: Exception) { }
        CallAudio.end(this)
        CallMicService.stop(this)
        ControllerService.instance?.let { if (!it.isBusy()) it.overlay.hide() }
        WakeWordService.pausedForCall = false
        if (Prefs.wake(this)) try { WakeWordService.start(this) } catch (_: Exception) { }
        super.onDestroy()
    }
}
