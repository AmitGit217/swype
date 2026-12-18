package com.draven.phonecontroller

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.res.Configuration
import org.json.JSONObject
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent

/** The accessibility service: the only part that can see and touch other apps. */
class ControllerService : AccessibilityService() {
    companion object {
        @Volatile var instance: ControllerService? = null
            private set
        /** "off", "connecting", "connected" or "offline: why". Shown in the app. */
        @Volatile var remoteState: String = "off"
            private set
        @Volatile var onRemoteState: (() -> Unit)? = null
        /** True while the direct live link to Draven is up. */
        @Volatile var directUp = false
            private set
    }

    lateinit var overlay: Overlay
        private set
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var runner: Runner? = null
    private var server: LocalServer? = null
    private var remote: RemoteLink? = null
    private var remoteCode: String? = null
    private var remoteRelay: String? = null
    lateinit var live: LiveSession
        private set
    val mini: MiniAgent by lazy { MiniAgent(this) }
    /** Continuous screen watch from accessibility events (0.3.8). */
    val watch: ScreenWatch by lazy { ScreenWatch(this) }
    /** Short repeating refresh while a task runs, for apps that change without events. */
    private val refresher = object : Runnable {
        override fun run() { if (runner != null) { Thread({ try { watch.refreshTick() } catch (_: Exception) { } }, "swype-refresh").start(); main.postDelayed(this, 700) } }
    }
    @Volatile var lastTask = ""
    @Volatile var lastSource = ""
        private set
    @Volatile var lastResult = ""
        private set
    @Volatile var taskCount = 0
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        overlay = Overlay(this)
        overlay.onStop = { stopTask() }
        overlay.screenSeq = { watch.seq }
        instance = this
        live = LiveSession(this) { remote }
        mini.start()
        hostPairing()
        StepLog.sink = { line -> live.log(line) }
        // Hear typing and scrolling too (live view), even if the installed XML config is the old one.
        try {
            serviceInfo = serviceInfo.apply {
                eventTypes = eventTypes or AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or
                    AccessibilityEvent.TYPE_VIEW_SCROLLED or AccessibilityEvent.TYPE_WINDOWS_CHANGED
                notificationTimeout = 50
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
        } catch (_: Exception) { }
        StepLog.add("✅ Controller is on")
        Prefs.autoRemote(this)
        refreshServer()
        refreshRemote()
        SwypeTileService.requestSync(this)
        if (Prefs.setupPending(this)) {
            Prefs.setSetupPending(this, false)
            // Bring the user straight back to the setup checklist after they flip the switch.
            try { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        try { watch.onEvent(event) } catch (_: Exception) { }
        if (this::live.isInitialized) live.onAccessibilityEvent(event)
    }
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (this::overlay.isInitialized) overlay.refreshTheme()
    }

    override fun onInterrupt() { stopTask() }

    override fun onDestroy() {
        instance = null
        StepLog.sink = null
        stopTask()
        SwypeTileService.requestSync(this)
        if (this::live.isInitialized) live.shutdown()
        mini.shutdown()
        server?.shutdown(); server = null
        remote?.shutdown(); remote = null; setRemoteState("off")
        if (this::overlay.isInitialized) overlay.hide()
        StepLog.add("⏻ Controller is off")
        super.onDestroy()
    }

    fun isBusy() = runner != null

    @Synchronized
    fun runTask(task: String, source: String): Boolean {
        if (task.isBlank()) return false
        if (runner != null) { StepLog.add("⏳ Busy — ignored task from " + source); return false }
        val r = Runner(this, task.trim(), source)
        runner = r
        lastTask = task.trim()
        lastSource = source
        lastResult = ""
        taskCount++
        r.start()
        main.removeCallbacks(refresher); main.postDelayed(refresher, 700)
        SwypeTileService.requestSync(this)
        return true
    }

    fun stopTask() {
        val r = runner
        r?.requestStop()
        if (this::overlay.isInitialized) overlay.clearTarget()
        SwypeTileService.requestSync(this)
        if (r != null) {
            main.postDelayed({
                synchronized(this) {
                    if (runner === r && !r.isAlive) {
                        runner = null
                        if (this::overlay.isInitialized) overlay.hide()
                        SwypeTileService.requestSync(this)
                    }
                }
            }, 1_500L)
        }
    }

    /**
     * The user corrected the running task (spoke again mid-task). The runner drops its old steps and goes on
     * from the current screen with the new task. Returns false when nothing is running.
     */
    @Synchronized
    fun redirectTask(task: String, source: String): Boolean {
        val r = runner ?: return false
        if (task.isBlank()) return false
        lastTask = task.trim(); lastSource = source
        r.redirect(task.trim())
        watch.poke()
        return true
    }

    @Synchronized
    fun onRunnerDone(r: Runner) {
        lastResult = r.result
        live.urgent("task", JSONObject().put("task", lastTask).put("task_number", taskCount).put("result", r.result))
        if (runner === r) runner = null
        SwypeTileService.requestSync(this)
        main.post { mini.onTaskDone(r.result) }
        if (lastSource.endsWith(" · remote")) { val t = lastTask; val res = r.result; main.post { mini.onBotTaskDone(t, res) } }
        overlay.status(r.result)
        main.postDelayed({ if (runner == null) overlay.hide() }, 3500)
    }

    /** Starts or stops the optional localhost endpoint to match the setting. */
    fun refreshServer() {
        val want = Prefs.localServer(this)
        if (want && server == null) server = LocalServer(this).also { it.start() }
        if (!want && server != null) { server?.shutdown(); server = null; StepLog.add("🔌 Local endpoint off") }
    }

    /** Starts, restarts or stops the internet relay to match the setting and the current pair code. */
    @Synchronized
    fun refreshRemote() {
        val want = Prefs.remote(this)
        val code = Prefs.token(this)
        val relay = Prefs.relay(this)
        if (remote != null && (!want || code != remoteCode || relay != remoteRelay)) {
            live.unwatch("remote control turned off")
            remote?.shutdown(); remote = null; remoteCode = null; remoteRelay = null
            setRemoteState("off")
            StepLog.add("🌐 Remote control off")
        }
        if (want && remote == null) {
            remoteCode = code
            remoteRelay = relay
            remote = RemoteLink(relay, code, ::handleRemote, ::setRemoteState, { up -> directUp = up; live.onDirect(up); main.post { onRemoteState?.invoke() } }).also { it.start() }
            StepLog.add("🌐 Remote control on")
        }
    }

    private fun setRemoteState(s: String) {
        val changed = s != remoteState
        remoteState = s
        if (changed) main.post { onRemoteState?.invoke() }
    }

    /** The Freefall-style tools Draven calls. Risky taps and password typing still stop for Confirm / Cancel. */
    private fun handleRemote(req: RemoteProtocol.Request): JSONObject {
        if (!Prefs.remoteUsed(this)) {
            Prefs.setRemoteUsed(this, true)
            StepLog.add("🌐 " + Prefs.botLabel(this).replaceFirstChar { it.uppercase() } + " connected")
            main.post { onRemoteState?.invoke() }
        }
        return remoteTool(req)
    }

    private fun remoteTool(req: RemoteProtocol.Request): JSONObject {
        learnBotName(req.args)
        return remoteToolInner(req)
    }

    private fun remoteToolInner(req: RemoteProtocol.Request): JSONObject = when (req.tool) {
        "ping" -> JSONObject().put("app", "Swype").put("version", BuildConfig.VERSION_NAME).put("controller", true)
            .put("tools", org.json.JSONArray(RemoteProtocol.TOOLS)).put("watching", live.watching())
            .put("wake", wakeJson())
        "observe" -> {
            val act = PhoneActions(this)
            val els = act.snapshot()
            StepLog.add("👁 " + Prefs.botLabel(this).replaceFirstChar { it.uppercase() } + " read the screen")
            JSONObject().put("app", act.foregroundApp()).put("busy", isBusy())
                .put("waiting_for_user_confirm", waitingForUser())
                .put("elements", act.describeForModel(els))
                .put("screen", act.readScreen())
        }
        "run_task" -> {
            val task = req.args.optString("task", "").trim()
            if (task.isBlank()) throw IllegalArgumentException("missing task")
            val ok = runTask(task, Prefs.botLabel(this) + " · remote")
            JSONObject().put("accepted", ok).put("task_number", taskCount).put("busy", isBusy())
                .put("note", if (ok) "running; poll task_status" else "busy with another task")
        }
        "task_status" -> statusJson()
        "stop_task" -> { stopTask(); overlay.cancelPending(); JSONObject().put("stopped", true) }
        "act" -> DirectActions(this).run(req.args)
        "watch" -> live.watch(req.args.optInt("seconds", 300), req.args.optString("direct", "").ifBlank { null })
            .also { main.post { onRemoteState?.invoke() } }
        "set_wake_name" -> {
            // The bot changes the name it answers to. The user's own override in Swype wins, and listening
            // itself stays under the user's control (this never turns the microphone on).
            val n = WakeMatcher.cleanName(req.args.optString("name", ""))
            if (n.isBlank()) throw IllegalArgumentException("name is required")
            Prefs.setBotName(this, n)
            if (req.args.has("call")) Prefs.setWakeCall(this, req.args.optBoolean("call", true))
            req.args.optString("chat_app", "").trim().takeIf { it.matches(Regex("[A-Za-z0-9_.]{3,100}")) }?.let { Prefs.setChatApp(this, it) }
            StepLog.add("🤝 Wake name set by the bot: \"" + n + "\"")
            if (Prefs.wakeNameOverride(this).isBlank()) WakeWordService.restartIfRunning(this)
            main.post { onRemoteState?.invoke() }
            wakeJson()
        }
        "handoff" -> mini.handoff(req.args)
        "teach" -> mini.teach(req.args)
        "forget" -> mini.forget(req.args)
        "mini" -> mini.status()
        "mini_profile" -> mini.profile(req.args)
        "cancel_job" -> mini.cancel(req.args)
        "claim" -> mini.claim(req.args)
        "escalations" -> mini.escalations(req.args)
        "say", "say_append" -> {
            val text = req.args.optString("text", "").trim()
            if (text.isBlank()) throw IllegalArgumentException("text is required")
            val id = req.args.optString("escalation_id", "").trim()
            val seq = req.args.optInt("seq", 0)
            val done = req.args.optBoolean("done", req.tool == "say")
            val lang = req.args.optString("lang", "").trim()
            val delivered = CallSpeechBus.deliver(CallSpeechBus.Chunk(id, seq, text, done, lang))
            StepLog.add("🗣 " + Prefs.botLabel(this).replaceFirstChar { it.uppercase() } + " spoke (" + delivered + "): " + text.take(50))
            JSONObject()
                .put("delivered", delivered)
                .put("escalation_id", id)
                .put("seq", seq)
                .put("done", done)
                .put("call_open", MiniCallActivity.open)
        }
        "unwatch" -> { live.unwatch(); main.post { onRemoteState?.invoke() }; JSONObject().put("watching", false) }
        else -> throw IllegalArgumentException("unknown tool")
    }

    /** Asks the user Confirm / Cancel on the phone and tells a watching Draven right away (both ways). */
    fun confirmFromRemote(question: String): Boolean {
        live.urgent("confirm", JSONObject().put("question", question))
        val ok = overlay.ask(question)
        live.urgent("answer", JSONObject().put("question", question).put("confirmed", ok))
        return ok
    }

    /** The wake word was heard: tell Draven at once, open its chat app, and start a voice chat if that is on. */
    fun onWake() { if (this::live.isInitialized) live.urgent("wake", JSONObject().put("name", Prefs.wakeName(this))) }

    /**
     * Opens the bot's chat app (verified, with fallbacks) and, if wake-call is on, taps its "start voice chat"
     * button (Grok Bot: "Iniciar un chat de voz"). Reports what really happened in the log and to the bot.
     */
    fun comeUpAndCall(pkg: String, call: Boolean) {
        Thread({
            val act = PhoneActions(this)
            val (err, front) = act.openAppVerified(pkg)
            if (err != null) { StepLog.add("✗ Wake: " + err); return@Thread }
            if (!call) { StepLog.add("🎙 Opened " + front); return@Thread }
            val end = System.currentTimeMillis() + 5000
            while (System.currentTimeMillis() < end) {
                if (act.foregroundApp() != pkg) { StepLog.add("🎙 " + pkg + " left the screen; no voice chat"); return@Thread }
                val els = act.snapshot()
                val i = CallButton.pick(els.map { it.label() }, els.map { it.clickable })
                if (i >= 0) {
                    val ok = act.click(els[i])
                    StepLog.add(if (ok) "📞 Tapped \"" + els[i].label().take(40) + "\"" else "✗ Couldn't tap the voice chat button")
                    if (this::live.isInitialized) live.urgent("wake", JSONObject().put("name", Prefs.wakeName(this)).put("voice_chat_tapped", ok))
                    return@Thread
                }
                try { Thread.sleep(400) } catch (_: InterruptedException) { return@Thread }
            }
            StepLog.add("🎙 Opened the chat, but no voice chat button was on screen")
        }, "swype-wake").start()
    }

    @Volatile private var hosting: Thread? = null

    /**
     * A phone no agent has paired yet may have shared a one-time link with its agent ("Send to your agent").
     * Wait here, in the long-lived service, for the agent to join; then adopt the derived code and connect.
     */
    @Synchronized
    fun hostPairing() {
        val token = Prefs.hostToken(this)
        if (token.isEmpty() || hosting?.isAlive == true) return
        val relay = Prefs.relay(this)
        val since = Prefs.hostSince(this)
        hosting = Thread({
            val r = try { PairBootstrap.host(relay, token, since, stop = { Prefs.hostToken(this) != token }) } catch (_: Exception) { null }
            if (r == null || Prefs.hostToken(this) != token) return@Thread
            Prefs.setToken(this, r.first)
            if (r.second.isNotEmpty()) Prefs.setBotName(this, r.second)
            Prefs.setHostToken(this, "")
            Prefs.setRemoteOff(this, false)
            Prefs.setRemote(this, true)
            StepLog.add("🤝 Paired with " + Prefs.botLabel(this) + " · it joined from your link")
            main.post { refreshRemote(); onRemoteState?.invoke() }
        }, "swype-host-pair").also { it.isDaemon = true; it.start() }
    }

    /** Work the mini agent kept for the full bot: push it now (the bot also sees it in the mini tool). */
    fun pushForBot(job: Job) { if (this::live.isInitialized) live.urgent("for_bot", mini.escalationPayload(job)) }
    fun pushJobEvent(job: Job?) { if (job != null && this::live.isInitialized) live.urgent("job", job.toJson().put("mini", mini.name())) }

    /** The paired bot tells the phone its name (the default wake name). */
    private fun learnBotName(args: JSONObject) {
        val n = WakeMatcher.cleanName(args.optString("bot_name", ""))
        if (n.isBlank() || n == Prefs.botName(this)) return
        Prefs.setBotName(this, n)
        StepLog.add("🤝 Paired bot is called \"" + n + "\"")
        if (Prefs.wakeNameOverride(this).isBlank()) WakeWordService.restartIfRunning(this)
        main.post { onRemoteState?.invoke() }
    }

    private fun wakeJson() = JSONObject().put("on", WakeWordService.running).put("state", WakeWordService.state)
        .put("name", Prefs.wakeName(this)).put("bot_name", Prefs.botName(this))
        .put("user_override", Prefs.wakeNameOverride(this)).put("mode", WakeWordService.mode).put("chat_app", Prefs.chatApp(this)).put("call", Prefs.wakeCall(this))

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            LocalModel.onLowMemory(this)
        }
    }

    private fun waitingForUser() = isBusy() && this::overlay.isInitialized && overlay.asking

    fun statusJson(): JSONObject {
        val log = StepLog.text().lines().filter { it.isNotBlank() }.takeLast(20)
        val waiting = waitingForUser()
        return JSONObject().put("busy", isBusy()).put("task_number", taskCount).put("task", lastTask)
            .put("result", lastResult).put("waiting_for_user_confirm", waiting).put("log", log.joinToString("\n"))
    }
}
