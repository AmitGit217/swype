package com.draven.phonecontroller

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent

/** The accessibility service: the only part that can see and touch other apps. */
class ControllerService : AccessibilityService() {
    companion object {
        @Volatile var instance: ControllerService? = null
            private set
    }

    lateinit var overlay: Overlay
        private set
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var runner: Runner? = null
    private var server: LocalServer? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        overlay = Overlay(this)
        overlay.onStop = { stopTask() }
        instance = this
        StepLog.add("✅ Controller is on")
        refreshServer()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() { stopTask() }

    override fun onDestroy() {
        instance = null
        stopTask()
        server?.shutdown(); server = null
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
        r.start()
        return true
    }

    fun stopTask() { runner?.requestStop() }

    @Synchronized
    fun onRunnerDone(r: Runner) {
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
}
