package com.draven.phonecontroller

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A visible thing on screen. */
class UiElement(
    val node: AccessibilityNodeInfo, val text: String, val desc: String, val hint: String, val id: String,
    val cls: String, val clickable: Boolean, val editable: Boolean, val scrollable: Boolean,
    val password: Boolean, val bounds: Rect
) {
    fun label(): String = listOf(text, desc, hint).firstOrNull { it.isNotBlank() } ?: id.substringAfterLast('/')
    fun safetyText(): String = listOf(text, desc, hint, id.substringAfterLast('/')).filter { it.isNotBlank() }.joinToString(" ")
    fun kind(): String = when {
        editable -> "field"
        cls.endsWith("Button") || cls.endsWith("ImageButton") -> "button"
        cls.endsWith("CheckBox") || cls.endsWith("Switch") -> "toggle"
        clickable -> "clickable"
        scrollable -> "list"
        else -> "text"
    }
}

/** Reads the screen and acts on it through the accessibility service. */
class PhoneActions(private val svc: ControllerService) {

    fun roots(): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        try {
            svc.windows.filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
                .sortedWith(compareByDescending<AccessibilityWindowInfo> { it.isActive }.thenByDescending { it.layer })
                .forEach { w -> w.root?.let { r -> if (out.none { it == r }) out.add(r) } }
        } catch (_: Exception) { }
        if (out.isEmpty()) svc.rootInActiveWindow?.let { out.add(it) }
        return out
    }

    fun toElement(n: AccessibilityNodeInfo): UiElement {
        val r = Rect()
        n.getBoundsInScreen(r)
        return UiElement(
            n, n.text?.toString()?.trim() ?: "", n.contentDescription?.toString()?.trim() ?: "",
            (if (android.os.Build.VERSION.SDK_INT >= 26) n.hintText?.toString()?.trim() else null) ?: "",
            n.viewIdResourceName ?: "", n.className?.toString() ?: "",
            n.isClickable, n.isEditable, n.isScrollable, n.isPassword, r
        )
    }

    fun snapshot(limit: Int = 300): List<UiElement> {
        val out = ArrayList<UiElement>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 45 || out.size >= limit) return
            if (n.isVisibleToUser) {
                val hasText = !n.text.isNullOrBlank() || !n.contentDescription.isNullOrBlank()
                if (hasText || n.isClickable || n.isEditable || n.isScrollable) out.add(toElement(n))
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        roots().forEach { walk(it, 0) }
        return out
    }

    /** Best match for a label: exact > starts with > contains; clickable and editable win ties. */
    fun find(label: String, els: List<UiElement> = snapshot(), editableOnly: Boolean = false): UiElement? {
        val q = label.trim().lowercase()
        if (q.isEmpty()) return null
        var best: UiElement? = null
        var bestScore = 0
        for (e in els) {
            if (editableOnly && !e.editable) continue
            var s = 0
            for (c in listOf(e.text, e.desc, e.hint).map { it.lowercase() }.filter { it.isNotEmpty() }) {
                s = maxOf(s, when {
                    c == q -> 100
                    c.startsWith(q) -> 60
                    c.contains(q) -> 40
                    c.length >= 3 && q.contains(c) -> 20
                    else -> 0
                })
            }
            if (s == 0 && e.id.isNotEmpty() && e.id.substringAfterLast('/').lowercase().contains(q.replace(' ', '_'))) s = 15
            if (s == 0) continue
            if (e.clickable || e.editable) s += 5
            if (s > bestScore) { best = e; bestScore = s }
        }
        return best
    }

    fun click(e: UiElement): Boolean {
        var n: AccessibilityNodeInfo? = e.node
        var depth = 0
        while (n != null && depth < 8) {
            if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            n = n.parent
            depth++
        }
        if (e.bounds.isEmpty) return false
        return tapAt(e.bounds.exactCenterX(), e.bounds.exactCenterY())
    }

    fun tapAt(x: Float, y: Float): Boolean {
        val p = Path()
        p.moveTo(x, y)
        return gesture(GestureDescription.StrokeDescription(p, 0, 60))
    }

    private fun gesture(stroke: GestureDescription.StrokeDescription): Boolean {
        svc.overlay.passThrough(true)
        try {
            val latch = CountDownLatch(1)
            var ok = false
            val g = GestureDescription.Builder().addStroke(stroke).build()
            val sent = svc.dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) { ok = true; latch.countDown() }
                override fun onCancelled(d: GestureDescription?) { latch.countDown() }
            }, null)
            if (!sent) return false
            latch.await(3, TimeUnit.SECONDS)
            return ok
        } finally {
            svc.overlay.passThrough(false)
        }
    }

    fun focusedInput(): UiElement? {
        for (r in roots()) {
            val f = r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: continue
            if (f.isEditable) return toElement(f)
        }
        return null
    }

    fun typeInto(e: UiElement, text: String): Boolean {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        e.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        if (e.node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true
        click(e)
        Thread.sleep(400)
        val f = focusedInput() ?: return false
        return f.node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun scroll(down: Boolean): Boolean {
        val s = snapshot().filter { it.scrollable }.maxByOrNull { it.bounds.width().toLong() * it.bounds.height() }
        val action = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        if (s != null && s.node.performAction(action)) return true
        val dm = svc.resources.displayMetrics
        val x = dm.widthPixels / 2f
        val low = dm.heightPixels * 0.72f
        val high = dm.heightPixels * 0.30f
        val p = Path()
        p.moveTo(x, if (down) low else high)
        p.lineTo(x, if (down) high else low)
        return gesture(GestureDescription.StrokeDescription(p, 0, 350))
    }

    fun back() = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    fun home() = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)

    /** Launches an installed app by its name. Returns the matched name, or null. */
    fun openApp(name: String): String? {
        val pm = svc.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, 0).map { it to it.loadLabel(pm).toString() }
        val q = name.trim().lowercase()
        val hit = apps.firstOrNull { it.second.lowercase() == q }
            ?: apps.firstOrNull { it.second.lowercase().startsWith(q) }
            ?: apps.firstOrNull { it.second.lowercase().contains(q) }
            ?: return null
        val ai = hit.first.activityInfo
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(ai.packageName, ai.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        svc.startActivity(i)
        return hit.second
    }

    fun readScreen(): String {
        val seen = LinkedHashSet<String>()
        for (e in snapshot()) {
            val t = listOf(e.text, e.desc).firstOrNull { it.isNotBlank() } ?: continue
            seen.add(if (e.password) "(password field)" else t)
        }
        return if (seen.isEmpty()) "(nothing readable)" else seen.joinToString("\n").take(4000)
    }

    fun describeForModel(els: List<UiElement>): String {
        val sb = StringBuilder()
        els.take(150).forEachIndexed { i, e ->
            sb.append('[').append(i).append("] ").append(e.kind()).append(' ')
            sb.append('"').append(if (e.password) "(password field)" else e.label().take(80)).append('"')
            if (e.editable && e.hint.isNotBlank() && e.hint != e.label()) sb.append(" hint=\"").append(e.hint.take(40)).append('"')
            if (e.scrollable) sb.append(" scrollable")
            sb.append('\n')
        }
        return sb.toString()
    }
}
