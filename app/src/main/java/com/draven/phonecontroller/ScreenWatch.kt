package com.draven.phonecontroller

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Continuous screen watch (0.3.8). Every accessibility event bumps a counter and marks only the window it
 * came from as changed, so the next read walks just the windows that changed and reuses the rest
 * (no full re-read when only the keyboard or one window moved). While a task runs, a short repeating
 * refresh also catches apps that change without sending events.
 */
class ScreenWatch(private val svc: ControllerService) {
    @Volatile var seq = 0L
        private set
    @Volatile var lastEventAt = 0L
        private set
    private val lock = Object()
    private val cache = HashMap<Int, List<UiElement>>()
    private val dirty = HashSet<Int>()
    @Volatile private var allDirty = true
    @Volatile private var cachedAt = -1L
    private var cachedList: List<UiElement> = emptyList()
    @Volatile private var lastFingerprint = 0

    fun onEvent(e: AccessibilityEvent) {
        // Our own overlay and call screen don't count as the screen changing under the task.
        if (e.packageName?.toString() == svc.packageName && e.eventType != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) return
        synchronized(lock) {
            when (e.eventType) {
                AccessibilityEvent.TYPE_WINDOWS_CHANGED, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> allDirty = true
                else -> if (e.windowId >= 0) dirty.add(e.windowId) else allDirty = true
            }
            seq++
            lastEventAt = System.currentTimeMillis()
            lock.notifyAll()
        }
    }

    private fun walk(root: AccessibilityNodeInfo, act: PhoneActions, out: ArrayList<UiElement>, limit: Int) {
        val dm = svc.resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        fun w(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > AccessibilityTree.MAX_WALK_DEPTH || out.size >= limit) return
            if (n.isVisibleToUser) {
                val el = act.toElement(n)
                val keep = AccessibilityTree.isInterestingNode(
                    text = el.text, desc = el.desc, hint = el.hint,
                    tooltip = el.tooltip, stateDesc = el.stateDesc,
                    clickable = el.clickable, editable = el.editable,
                    scrollable = el.scrollable, hasClickAction = el.clickable,
                )
                if (keep && AccessibilityTree.isBoundsVisibleOnScreen(
                        RectBox(el.bounds.left, el.bounds.top, el.bounds.right, el.bounds.bottom),
                        sw, sh, el.scrollable
                    )) {
                    out.add(el)
                }
            }
            val count = try { n.childCount } catch (_: Exception) { 0 }
            for (i in 0 until count) {
                val child = try { n.getChild(i) } catch (_: Exception) { null }
                w(child, depth + 1)
            }
        }
        w(root, 0)
    }

    /** The newest screen. Only windows that changed since the last read are walked again. */
    fun elements(): List<UiElement> {
        val act = PhoneActions(svc)
        synchronized(lock) {
            if (cachedAt == seq && !allDirty && dirty.isEmpty()) return cachedList
            val atSeq = seq
            val wins = try {
                svc.windows.filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
                    .sortedWith(compareByDescending<AccessibilityWindowInfo> { it.isActive }.thenByDescending { it.layer })
            } catch (_: Exception) { emptyList() }
            val out = ArrayList<UiElement>()
            val keep = HashSet<Int>()
            if (wins.isEmpty()) {
                svc.rootInActiveWindow?.let { walk(it, act, out, 300) }
                cache.clear()
            } else for (w in wins) {
                keep.add(w.id)
                val reuse = !allDirty && w.id !in dirty && cache.containsKey(w.id)
                val part = if (reuse) cache[w.id]!! else ArrayList<UiElement>().also { l -> w.root?.let { walk(it, act, l, 300) } }
                cache[w.id] = part
                out.addAll(part.take(300 - out.size))
                if (out.size >= 300) break
            }
            cache.keys.retainAll(keep)
            dirty.clear(); allDirty = false
            cachedList = out; cachedAt = atSeq
            return out
        }
    }

    fun sig(): ScreenSig {
        val els = elements()
        val act = PhoneActions(svc)
        val focused = try { act.focusedInput()?.let { if (it.password) "(password)" else it.text } } catch (_: Exception) { null }
        // The status bar clock and notifications are not "the screen reacting" to an action.
        val lines = els.filter { it.node.packageName?.toString() != "com.android.systemui" }.map { if (it.password) "(password)" else it.label() + "|" + it.bounds.flattenToString() }
        return ScreenSig(seq, System.currentTimeMillis(), act.foregroundApp(), lines, focused)
    }

    /**
     * Waits for the screen to react to an action: something changed after [afterSeq], then no events for
     * [LiveLoop.QUIET_MS]; or until [maxMs]. Returns early if [stop] says so. Event-driven, with a 120 ms poll.
     */
    fun awaitSettle(afterSeq: Long, maxMs: Long, stop: () -> Boolean = { false }): Boolean {
        val end = System.currentTimeMillis() + maxMs
        synchronized(lock) {
            while (true) {
                if (stop()) return false
                val now = System.currentTimeMillis()
                if (now >= end) return seq > afterSeq
                if (seq > afterSeq && now - lastEventAt >= LiveLoop.QUIET_MS) return true
                lock.wait(minOf(120L, end - now).coerceAtLeast(1L))
            }
        }
    }

    /** Short repeating refresh while a task runs: apps that redraw without events still count as a change. */
    fun refreshTick() {
        if (System.currentTimeMillis() - lastEventAt < 700) return   // events are flowing; nothing to catch
        synchronized(lock) { allDirty = true }
        val fp = try { elements().let { l -> l.size * 31 + l.joinToString("") { it.label() }.hashCode() } } catch (_: Exception) { return }
        val f2 = fp xor (try { PhoneActions(svc).foregroundApp().hashCode() } catch (_: Exception) { 0 })
        if (lastFingerprint != 0 && f2 != lastFingerprint) synchronized(lock) { allDirty = true; seq++; lastEventAt = System.currentTimeMillis(); lock.notifyAll() }
        lastFingerprint = f2
    }

    /** Wakes waiters (stop, correction). */
    fun poke() { synchronized(lock) { lock.notifyAll() } }
}
