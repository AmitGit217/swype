package com.draven.phonecontroller

import android.os.Handler
import android.os.HandlerThread
import android.view.accessibility.AccessibilityEvent
import org.json.JSONArray
import org.json.JSONObject

/**
 * The live session: while Draven watches, the phone pushes what changes on screen (including text being
 * typed, before it is sent), task results and Confirm / Cancel questions, by itself. Draven acts with
 * direct commands (see [DirectActions]) and gets the new screen back in the same reply.
 *
 * Watching is a lease: it ends by itself unless Draven renews it, and it only exists while the user has
 * turned remote control on.
 */
class LiveSession(private val svc: ControllerService, private val link: () -> RemoteLink?) {
    private val thread = HandlerThread("swype-watch").also { it.start() }
    private val h = Handler(thread.looper)
    @Volatile var watchUntil = 0L
        private set
    private val throttle = EventThrottle(RELAY_INTERVAL_MS, RELAY_DAILY_CAP)
    private var lastApp: String? = null
    private var lastLines: List<String>? = null
    private var scheduled = false
    private val pendingLog = ArrayList<String>()
    @Volatile private var typing: String? = null
    @Volatile private var budgetWarned = false

    fun watching() = System.currentTimeMillis() < watchUntil

    /** Start or renew. Returns the reply for the watch tool, with the full current screen. */
    fun watch(seconds: Int, direct: String?): JSONObject {
        val wasWatching = watching()
        watchUntil = System.currentTimeMillis() + seconds.coerceIn(10, 1800) * 1000L
        link()?.connectDirect(direct)
        if (!wasWatching) StepLog.add("👁 " + Prefs.botLabel(svc).replaceFirstChar { it.uppercase() } + " is watching live")
        val (app, lines) = capture()
        synchronized(this) { lastApp = app; lastLines = lines }
        return JSONObject().put("watching", true).put("until", watchUntil).put("app", app)
            .put("lines", JSONArray(lines)).put("direct", link()?.directUp == true)
            .put("relay_events_left", RELAY_DAILY_CAP - throttle.sentToday)
    }

    fun unwatch(reason: String = "stopped") {
        if (watchUntil == 0L) return
        watchUntil = 0L
        link()?.event("bye", JSONObject().put("reason", reason))
        link()?.connectDirect(null)
        StepLog.add("👁 " + Prefs.botLabel(svc).replaceFirstChar { it.uppercase() } + " stopped watching")
    }

    fun onDirect(up: Boolean) {
        throttle.minIntervalMs = if (up) DIRECT_INTERVAL_MS else RELAY_INTERVAL_MS
        throttle.dailyCap = if (up) Int.MAX_VALUE else RELAY_DAILY_CAP
        StepLog.add(if (up) "⚡ Live link to " + Prefs.botLabel(svc) else "🌐 Live link closed, using the relay")
    }

    /** Called for every accessibility event. Cheap: it only schedules a capture. */
    fun onAccessibilityEvent(e: AccessibilityEvent) {
        if (!watching()) return
        if (e.packageName?.toString() == svc.packageName && e.eventType != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) return
        if (e.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            val src = e.source
            typing = if (e.isPassword || src?.isPassword == true) "(password field)" else e.text?.joinToString("")?.take(500)
        }
        schedule()
    }

    /** Step lines and results ride along with the next screen event (saves relay messages). */
    fun log(line: String) {
        if (!watching()) return
        synchronized(pendingLog) { pendingLog.add(line); while (pendingLog.size > 30) pendingLog.removeAt(0) }
        schedule()
    }

    /** Things the user must see now go out at once: Confirm / Cancel questions, answers, wake word. */
    fun urgent(kind: String, data: JSONObject) {
        if (!watching() && kind !in ALWAYS) return
        h.post { link()?.event(kind, data); throttle.sent(System.currentTimeMillis()) }
    }

    @Synchronized
    private fun schedule() {
        if (scheduled) return
        val now = System.currentTimeMillis()
        val wait = throttle.delayFor(now)
        if (wait == null) {
            if (!budgetWarned) { budgetWarned = true; StepLog.add("⚠ Relay event budget used up for today; the bot can still ask") }
            return
        }
        scheduled = true
        h.postDelayed({ flush() }, maxOf(wait, if (link()?.directUp == true) 120L else 400L))
    }

    private fun flush() {
        synchronized(this) { scheduled = false }
        if (!watching()) { if (watchUntil != 0L) unwatch("lease ended"); return }
        val (app, lines) = capture()
        val payload = synchronized(this) { ScreenDiff.diff(lastApp, lastLines, app, lines).also { lastApp = app; lastLines = lines } }
        val logs = synchronized(pendingLog) { pendingLog.toList().also { pendingLog.clear() } }
        val t = typing.also { typing = null }
        if (payload == null && logs.isEmpty() && t == null) return
        val ev = payload ?: JSONObject().put("mode", "same").put("app", app)
        if (logs.isNotEmpty()) ev.put("log", JSONArray(logs))
        if (t != null) ev.put("typing", t)
        link()?.event("screen", ev)
        throttle.sent(System.currentTimeMillis())
    }

    private fun capture(): Pair<String, List<String>> {
        val act = PhoneActions(svc)
        val lines = act.describeForModel(act.snapshot()).lines().filter { it.isNotBlank() }
        return Pair(act.foregroundApp(), lines)
    }

    fun shutdown() { watchUntil = 0L; thread.quitSafely() }

    companion object {
        const val RELAY_INTERVAL_MS = 1200L
        /** Of ntfy.sh's ~250 free messages a day, leave room for replies. */
        const val RELAY_DAILY_CAP = 170
        const val DIRECT_INTERVAL_MS = 150L
        /** Rare events the bot needs even when it is not watching: wake word, work kept for it, job results. */
        val ALWAYS = setOf("wake", "for_bot", "job")
    }
}
