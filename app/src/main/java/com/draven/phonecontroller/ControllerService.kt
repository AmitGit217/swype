package com.draven.phonecontroller

import android.accessibilityservice.AccessibilityService
import android.content.Intent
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
    }

    lateinit var overlay: Overlay
        private set
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var runner: Runner? = null
    private var server: LocalServer? = null
    private var remote: RemoteLink? = null
    private var remoteCode: String? = null
    private var remoteRelay: String? = null
    @Volatile var lastTask = ""
        private set
    @Volatile var lastResult = ""
        private set
    @Volatile var taskCount = 0
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        overlay = Overlay(this)
        overlay.onStop = { stopTask() }
        instance = this
        StepLog.add("✅ Controller is on")
        refreshServer()
        refreshRemote()
        if (Prefs.setupPending(this)) {
            Prefs.setSetupPending(this, false)
            // Bring the user straight back to the setup checklist after they flip the switch.
            try { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() { stopTask() }

    override fun onDestroy() {
        instance = null
        stopTask()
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
        lastResult = ""
        taskCount++
        r.start()
        return true
    }

    fun stopTask() { runner?.requestStop() }

    @Synchronized
    fun onRunnerDone(r: Runner) {
        lastResult = r.result
        if (runner === r) runner = null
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
            remote?.shutdown(); remote = null; remoteCode = null; remoteRelay = null
            setRemoteState("off")
            StepLog.add("🌐 Remote control off")
        }
        if (want && remote == null) {
            remoteCode = code
            remoteRelay = relay
            remote = RemoteLink(relay, code, ::handleRemote, ::setRemoteState).also { it.start() }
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
            StepLog.add("🌐 Draven connected")
            main.post { onRemoteState?.invoke() }
        }
        return remoteTool(req)
    }

    private fun remoteTool(req: RemoteProtocol.Request): JSONObject = when (req.tool) {
        "ping" -> JSONObject().put("app", "Swype").put("version", BuildConfig.VERSION_NAME).put("controller", true)
        "observe" -> {
            val act = PhoneActions(this)
            val els = act.snapshot()
            StepLog.add("👁 Draven read the screen")
            JSONObject().put("app", rootInActiveWindow?.packageName?.toString() ?: "").put("busy", isBusy())
                .put("waiting_for_user_confirm", waitingForUser())
                .put("elements", act.describeForModel(els))
                .put("screen", act.readScreen())
        }
        "run_task" -> {
            val task = req.args.optString("task", "").trim()
            if (task.isBlank()) throw IllegalArgumentException("missing task")
            val ok = runTask(task, "Draven · remote")
            JSONObject().put("accepted", ok).put("task_number", taskCount).put("busy", isBusy())
                .put("note", if (ok) "running; poll task_status" else "busy with another task")
        }
        "task_status" -> statusJson()
        "stop_task" -> { stopTask(); JSONObject().put("stopped", true) }
        else -> throw IllegalArgumentException("unknown tool")
    }

    private fun waitingForUser() = isBusy() && this::overlay.isInitialized && overlay.asking

    fun statusJson(): JSONObject {
        val log = StepLog.text().lines().filter { it.isNotBlank() }.takeLast(20)
        val waiting = waitingForUser()
        return JSONObject().put("busy", isBusy()).put("task_number", taskCount).put("task", lastTask)
            .put("result", lastResult).put("waiting_for_user_confirm", waiting).put("log", log.joinToString("\n"))
    }
}
