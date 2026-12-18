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
    val password: Boolean, val bounds: Rect,
    val tooltip: String = "", val stateDesc: String = "",
) {
    fun label(): String = AccessibilityTree.extractBestLabel(text, desc, hint, tooltip, stateDesc, id)
    fun safetyText(): String = listOf(text, desc, tooltip, hint, stateDesc, id.substringAfterLast('/')).filter { it.isNotBlank() }.joinToString(" ")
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
        val tooltip = (if (android.os.Build.VERSION.SDK_INT >= 28) n.tooltipText?.toString()?.trim() else null) ?: ""
        val stateDesc = (if (android.os.Build.VERSION.SDK_INT >= 30) n.stateDescription?.toString()?.trim() else null) ?: ""
        val hasClickAction = n.isClickable || try {
            n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
        } catch (_: Exception) { false }
        val hasScrollAction = n.isScrollable || try {
            n.actionList.any {
                it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD || it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }
        } catch (_: Exception) { false }
        return UiElement(
            n, n.text?.toString()?.trim() ?: "", n.contentDescription?.toString()?.trim() ?: "",
            (if (android.os.Build.VERSION.SDK_INT >= 26) n.hintText?.toString()?.trim() else null) ?: "",
            n.viewIdResourceName ?: "", n.className?.toString() ?: "",
            hasClickAction, n.isEditable, hasScrollAction, n.isPassword, r,
            tooltip = tooltip, stateDesc = stateDesc,
        )
    }

    fun snapshot(limit: Int = AccessibilityTree.MAX_ELEMENTS): List<UiElement> {
        val out = ArrayList<UiElement>()
        val dm = svc.resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > AccessibilityTree.MAX_WALK_DEPTH || out.size >= limit) return
            if (n.isVisibleToUser) {
                val el = toElement(n)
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
                walk(child, depth + 1)
            }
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
            for (c in listOf(e.text, e.desc, e.tooltip, e.hint, e.stateDesc).map { it.lowercase() }.filter { it.isNotEmpty() }) {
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
        if (best != null || editableOnly) return best
        return findUnlabeledIcon(label, els)
    }

    /**
     * Vision & spatial fallback for unlabeled clickable icons (e.g. ImageButton with blank text/desc)
     * and Qwen spatial coordinate tags (`@91%,7%`). On Android 11+ (API 30+), uses on-device
     * AccessibilityService.takeScreenshot to score visual contrast when multiple unlabeled icons compete.
     */
    private fun findUnlabeledIcon(label: String, els: List<UiElement>): UiElement? {
        val dm = svc.resources.displayMetrics
        if (dm.widthPixels <= 0 || dm.heightPixels <= 0) return null
        val focused = focusedInput()?.bounds?.let { RectBox(it.left, it.top, it.right, it.bottom) }
        val screen = ScreenBox(dm.widthPixels, dm.heightPixels, focused)
        val nodes = els.mapIndexed { idx, e ->
            IconNode(
                index = idx,
                cls = e.cls,
                id = e.id,
                clickable = e.clickable,
                hasLabel = e.text.isNotBlank() || e.desc.isNotBlank() || e.tooltip.isNotBlank() || e.hint.isNotBlank(),
                bounds = RectBox(e.bounds.left, e.bounds.top, e.bounds.right, e.bounds.bottom),
            )
        }
        val unlabeledCount = nodes.count { IconFallback.isUnlabeledIcon(it, screen) }
        val bmp = if (unlabeledCount > 1 && IconFallback.parseCoordTag(label) == null) captureScreenBitmap() else null
        try {
            val hit = IconFallback.findUnlabeled(
                query = label,
                nodes = nodes,
                screen = screen,
                visualScore = if (bmp != null) { n -> visualSaliencyScore(bmp, n.bounds) } else null,
            )
            return hit?.let { els.getOrNull(it.index) }
        } finally {
            try { bmp?.recycle() } catch (_: Throwable) { }
        }
    }

    /** Non-blocking on-device screenshot capture on API 30+ (Samsung S23+ Android 14). Returns null on older APIs or timeout. */
    private fun captureScreenBitmap(): android.graphics.Bitmap? {
        if (android.os.Build.VERSION.SDK_INT < 30) return null
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return null
        return try {
            val latch = CountDownLatch(1)
            var out: android.graphics.Bitmap? = null
            svc.takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                svc.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        try {
                            val hw = android.graphics.Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                            out = hw?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                            hw?.recycle()
                        } catch (_: Throwable) { } finally {
                            try { result.hardwareBuffer.close() } catch (_: Throwable) { }
                            latch.countDown()
                        }
                    }
                    override fun onFailure(errorCode: Int) { latch.countDown() }
                }
            )
            latch.await(400, TimeUnit.MILLISECONDS)
            out
        } catch (_: Throwable) { null }
    }

    /**
     * Samples an inset 12x12 grayscale crop inside [b] (10% inset to avoid button border noise)
     * and returns a continuous 0..100 visual saliency score via [IconFallback.cropSaliencyScore].
     */
    private fun visualSaliencyScore(bmp: android.graphics.Bitmap, b: RectBox): Int {
        val padX = (b.width * 0.10f).toInt()
        val padY = (b.height * 0.10f).toInt()
        val left = (b.left + padX).coerceIn(0, bmp.width - 1)
        val top = (b.top + padY).coerceIn(0, bmp.height - 1)
        val right = (b.right - padX).coerceIn(left + 1, bmp.width)
        val bottom = (b.bottom - padY).coerceIn(top + 1, bmp.height)
        val gridSize = 12
        val samples = IntArray(gridSize * gridSize)
        var k = 0
        for (gy in 0 until gridSize) {
            val py = (top + ((bottom - top) * (gy + 0.5f) / gridSize).toInt()).coerceIn(top, bottom - 1)
            for (gx in 0 until gridSize) {
                val px = (left + ((right - left) * (gx + 0.5f) / gridSize).toInt()).coerceIn(left, right - 1)
                val c = bmp.getPixel(px, py)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val bl = c and 0xFF
                samples[k++] = (r * 299 + g * 587 + bl * 114) / 1000
            }
        }
        return IconFallback.cropSaliencyScore(samples, gridSize, gridSize)
    }

    /**
     * Finds [label] on the current screen, scrolling down up to [maxScrolls] times if it is below the fold.
     * Stops early when the visible screen labels stop changing (reached the bottom of the list).
     */
    fun findWithScroll(
        label: String,
        maxScrolls: Int = 3,
        editableOnly: Boolean = false,
        stop: () -> Boolean = { false },
    ): UiElement? {
        var els = snapshot()
        find(label, els, editableOnly)?.let { return it }
        if (els.none { it.scrollable }) return null
        var attempt = 0
        while (attempt < maxScrolls && !stop()) {
            val beforeLabels = els.map { it.label() }.filter { it.isNotBlank() }
            if (!scroll(down = true)) break
            Thread.sleep(380)
            els = snapshot()
            find(label, els, editableOnly)?.let { return it }
            attempt++
            val afterLabels = els.map { it.label() }.filter { it.isNotBlank() }
            if (!AccessibilityTree.shouldContinueScroll(beforeLabels, afterLabels, attempt, maxScrolls)) break
        }
        return null
    }

    fun click(e: UiElement): Boolean {
        var n: AccessibilityNodeInfo? = e.node
        var depth = 0
        while (n != null && depth < 8) {
            if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                // Ripple only where a tap was really sent (the click action returned true).
                if (!e.bounds.isEmpty) svc.overlay.ripple(e.bounds.exactCenterX(), e.bounds.exactCenterY())
                return true
            }
            n = n.parent
            depth++
        }
        if (e.bounds.isEmpty) return false
        return tapAt(e.bounds.exactCenterX(), e.bounds.exactCenterY())
    }

    fun tapAt(x: Float, y: Float): Boolean {
        val p = Path()
        p.moveTo(x, y)
        val ok = gesture(GestureDescription.StrokeDescription(p, 0, HumanTouch.TAP_MS))
        if (ok) svc.overlay.ripple(x, y)
        return ok
    }

    private fun gesture(stroke: GestureDescription.StrokeDescription): Boolean {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return false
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

    /**
     * Scrolls like a thumb (0.3.11): a curved flick inside the list that is really there (or the screen), with a
     * fingertip trail on the overlay, so the content glides and flings the way it does under a real finger.
     * The accessibility scroll action (an instant page jump) is now only the fallback.
     */
    fun scroll(down: Boolean): Boolean {
        val s = snapshot().filter { it.scrollable }.maxByOrNull { it.bounds.width().toLong() * it.bounds.height() }
        val dm = svc.resources.displayMetrics
        val area = s?.bounds?.takeIf { it.width() > dm.widthPixels / 3 && it.height() > dm.heightPixels / 4 }
        val sw = if (area != null) HumanTouch.swipe(down, area.left.toFloat(), area.top.toFloat(), area.right.toFloat(), area.bottom.toFloat())
            else HumanTouch.swipe(down, 0f, dm.heightPixels * 0.05f, dm.widthPixels.toFloat(), dm.heightPixels * 0.95f)
        val p = Path()
        p.moveTo(sw.x0, sw.y0)
        p.quadTo(sw.cx, sw.cy, sw.x1, sw.y1)
        svc.overlay.swipe(sw)
        if (gesture(GestureDescription.StrokeDescription(p, 0, HumanTouch.SWIPE_MS))) return true
        val action = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        return s != null && s.node.performAction(action)
    }

    fun back() = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    fun home() = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)

    /** An installed app that matches a spoken name: its label, package and launcher activity. */
    data class AppHit(val label: String, val pkg: String, val activity: String)

    fun findApp(name: String): AppHit? {
        val pm = svc.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, 0).map { it to it.loadLabel(pm).toString() }
        val q = name.trim().lowercase()
        val hit = apps.firstOrNull { it.first.activityInfo.packageName.lowercase() == q }
            ?: apps.firstOrNull { it.second.lowercase() == q }
            ?: apps.firstOrNull { it.second.lowercase().startsWith(q) }
            ?: apps.firstOrNull { it.second.lowercase().contains(q) }
            ?: apps.firstOrNull { it.first.activityInfo.packageName.lowercase().contains(q.replace(" ", "")) }
            ?: return null
        return AppHit(hit.second, hit.first.activityInfo.packageName, hit.first.activityInfo.name)
    }

    /** Launches an installed app by its name without checking. Returns the matched name, or null. */
    fun openApp(name: String): String? {
        val hit = findApp(name) ?: return null
        launch(hit)
        return hit.label
    }

    private fun launch(hit: AppHit, viaPackage: Boolean = false) {
        val i = if (viaPackage) svc.packageManager.getLaunchIntentForPackage(hit.pkg) ?: return
        else Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClassName(hit.pkg, hit.activity)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        svc.startActivity(i)
    }

    /**
     * Opens an app and checks that it really came to the front. Android can silently drop a launch that
     * comes from the background (startActivity returns as if it worked), and the old code logged "opened"
     * right after the call without looking. Now: launcher activity, check; package launch intent, check;
     * then go home and tap the icon like a person would, check. Returns the result and the app in front.
     */
    fun openAppVerified(name: String, waitMs: Long = 2500): Pair<String?, String> {
        val hit = findApp(name) ?: return Pair("No app called \"" + name + "\"", foregroundApp())
        if (foregroundApp() == hit.pkg) return Pair(null, hit.pkg)
        for (attempt in 0..2) {
            try {
                when (attempt) {
                    0 -> launch(hit)
                    1 -> launch(hit, viaPackage = true)
                    else -> {
                        home(); Thread.sleep(700)
                        val icon = find(hit.label) ?: continue
                        click(icon)
                    }
                }
            } catch (e: Exception) { StepLog.add("  launch try " + (attempt + 1) + " failed: " + (e.message ?: "")) }
            if (waitForeground(hit.pkg, waitMs)) return Pair(null, hit.pkg)
            StepLog.add("  " + hit.label + " is not in front (front: " + foregroundApp() + "), trying another way")
        }
        return Pair(hit.label + " did not stay open; in front: " + foregroundApp(), foregroundApp())
    }

    fun waitForeground(pkg: String, ms: Long): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (foregroundApp() == pkg) {
                Thread.sleep(180) // still there a moment later?
                if (foregroundApp() == pkg) return true
            }
            Thread.sleep(80)
        }
        return false
    }

    /** Package of the app the user sees: the focused application window, not our overlay or the keyboard. */
    fun foregroundApp(): String {
        try {
            val apps = svc.windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            val w = apps.firstOrNull { it.isFocused } ?: apps.firstOrNull { it.isActive } ?: apps.maxByOrNull { it.layer }
            w?.root?.packageName?.toString()?.let { return it }
        } catch (_: Exception) { }
        return svc.rootInActiveWindow?.packageName?.toString() ?: ""
    }

    fun longPress(x: Float, y: Float): Boolean {
        val p = Path()
        p.moveTo(x, y)
        return gesture(GestureDescription.StrokeDescription(p, 0, 700))
    }

    /**
     * Opens a Google search in the browser (Chrome when asked and installed), else the Google app / any browser.
     * No model is used.
     */
    fun webSearch(query: String, chrome: Boolean): String? {
        val url = if (query.isBlank()) "https://www.google.com" else "https://www.google.com/search?q=" + java.net.URLEncoder.encode(query, "UTF-8")
        val view = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val tries = ArrayList<Intent>()
        if (chrome) tries.add(Intent(view).setPackage("com.android.chrome"))
        tries.add(view)
        if (query.isNotBlank()) tries.add(Intent(Intent.ACTION_WEB_SEARCH).putExtra(android.app.SearchManager.QUERY, query).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        for (i in tries) try { svc.startActivity(i); return null } catch (_: Exception) { }
        return "Couldn't open the browser"
    }

    /**
     * Opens a search inside an app through its direct link (YouTube, Spotify, Maps, Play Store, Amazon, Netflix...).
     * Returns null when it was opened, else why not (then the caller opens the app and uses its Search box).
     */
    fun appSearchDirect(app: String, query: String): String? {
        val t = AppSearch.direct(app, query) ?: return "No direct search for " + app
        val view = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(t.uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val tries = ArrayList<Intent>()
        if (t.pkg != null) tries.add(Intent(view).setPackage(t.pkg))
        // A web link still works in the browser when the app isn't installed; app-only schemes (spotify:, market:) don't.
        if (t.pkg == null || t.uri.startsWith("http") || t.uri.startsWith("geo:")) tries.add(view)
        for (i in tries) try { svc.startActivity(i); return null } catch (_: Exception) { }
        return "Couldn't open " + app + " search"
    }

    /** The search button or box on the screen, in English or Spanish (also an icon described as "Search"). */
    fun findSearchBox(els: List<UiElement> = snapshot()): UiElement? {
        els.firstOrNull { it.editable && listOf(it.hint, it.text, it.desc).any { l -> AppSearch.SEARCH_LABELS.any { s -> l.startsWith(s, true) } } }?.let { return it }
        for (l in AppSearch.SEARCH_LABELS) find(l, els)?.let { return it }
        return els.firstOrNull { it.id.substringAfterLast('/').contains("search", true) && (it.clickable || it.editable) }
    }

    /** Presses the keyboard's action key (Send / Search / Go) in the focused field. Android 11+. */
    fun enter(): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 30) return false
        val f = focusedInput() ?: return false
        return f.node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    }

    fun readScreen(): String {
        val seen = LinkedHashSet<String>()
        for (e in snapshot()) {
            val t = listOf(e.text, e.desc).firstOrNull { it.isNotBlank() } ?: continue
            seen.add(if (e.password) "(password field)" else t)
        }
        return if (seen.isEmpty()) "(nothing readable)" else seen.joinToString("\n").take(4000)
    }

    class ScreenRead(val appPackage: String, val appLabel: String, val lines: List<String>, val onlyThisApp: Boolean)

    /**
     * Reads what is on the screen for the mini call. The call screen itself is usually in front, so when another
     * app's window is visible behind or beside it, that app is read instead. Password fields are never read.
     */
    fun readScreenForCall(): ScreenRead {
        val wins = ArrayList<Pair<String, AccessibilityNodeInfo>>()
        try {
            svc.windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .sortedWith(compareByDescending<AccessibilityWindowInfo> { it.layer })
                .forEach { w -> w.root?.let { r -> wins.add((r.packageName?.toString() ?: "") to r) } }
        } catch (_: Exception) { }
        if (wins.isEmpty()) svc.rootInActiveWindow?.let { wins.add((it.packageName?.toString() ?: "") to it) }
        val me = svc.packageName
        val others = wins.filter { it.first != me && it.first.isNotBlank() }
        val pick = if (others.isNotEmpty()) others else wins
        val lines = ArrayList<String>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 45 || lines.size >= 200) return
            if (n.isVisibleToUser) {
                val t = n.text?.toString()?.trim().orEmpty()
                val d = n.contentDescription?.toString()?.trim().orEmpty()
                val v = if (t.isNotBlank()) t else d
                if (v.isNotBlank()) lines.add(if (n.isPassword) "(password field)" else v)
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        pick.forEach { walk(it.second, 0) }
        val pkg = pick.firstOrNull()?.first ?: ""
        val label = try {
            val pm = svc.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) { pkg }
        return ScreenRead(pkg, label, lines, others.isEmpty() && pkg == me)
    }

    /** Label of the app in front (not this call, when another app window is visible). */
    fun foregroundAppLabel(): String = readScreenForCall().appLabel

    fun describeForModel(els: List<UiElement>, task: String = ""): String =
        describeForModelPruned(els, task = task).first

    /**
     * Task-aware screen description powered by Rust [SwypeCore.pruneNodes], returning both the
     * numbered prompt text and the indexMap from prompt index -> original [els] index.
     * Appends unlabeled spatial icon fallbacks so icon-only controls remain tappable by index.
     */
    fun describeForModelPruned(els: List<UiElement>, task: String = "", limit: Int = 150): Pair<String, List<Int>> {
        if (els.isEmpty()) return "" to emptyList()
        val dm = svc.resources.displayMetrics
        val focused = focusedInput()?.bounds?.let { RectBox(it.left, it.top, it.right, it.bottom) }
        val screen = if (dm.widthPixels > 0 && dm.heightPixels > 0) ScreenBox(dm.widthPixels, dm.heightPixels, focused) else null
        val pruneNodes = els.map { e ->
            SwypeCore.PruneNode(
                text = e.text,
                desc = e.desc.ifBlank { e.tooltip.ifBlank { e.stateDesc } },
                hint = e.hint,
                id = e.id,
                cls = e.cls,
                clickable = e.clickable,
                editable = e.editable,
                scrollable = e.scrollable,
                password = e.password,
                bounds = intArrayOf(e.bounds.left, e.bounds.top, e.bounds.right, e.bounds.bottom),
            )
        }
        val pruned = SwypeCore.pruneNodes(
            nodes = pruneNodes,
            task = task,
            limit = limit,
            screenW = dm.widthPixels,
            screenH = dm.heightPixels,
        )
        if (pruned != null && pruned.indexMap.isNotEmpty()) {
            val sb = StringBuilder(pruned.text)
            val indexMap = ArrayList<Int>(pruned.indexMap)
            if (screen != null && indexMap.size < limit) {
                val keptSet = indexMap.toHashSet()
                val iconNodes = els.mapIndexed { idx, e ->
                    IconNode(
                        index = idx, cls = e.cls, id = e.id, clickable = e.clickable,
                        hasLabel = e.text.isNotBlank() || e.desc.isNotBlank() || e.tooltip.isNotBlank() || e.hint.isNotBlank(),
                        bounds = RectBox(e.bounds.left, e.bounds.top, e.bounds.right, e.bounds.bottom),
                    )
                }
                val bars = IconFallback.detectIconBars(iconNodes, screen)
                var addedIcons = 0
                for (i in els.indices) {
                    if (addedIcons >= 4 || indexMap.size >= limit) break
                    if (i in keptSet) continue
                    if (IconFallback.isUnlabeledIcon(iconNodes[i], screen)) {
                        val promptIdx = indexMap.size
                        indexMap.add(i)
                        val tag = "icon: " + IconFallback.regionTag(iconNodes[i].bounds, screen, bars[i])
                        sb.append('[').append(promptIdx).append("] ").append(els[i].kind())
                            .append(" \"").append(tag).append("\"\n")
                        addedIcons++
                    }
                }
            }
            return sb.toString() to indexMap
        }
        val sb = StringBuilder()
        val indexMap = ArrayList<Int>()
        val iconNodes = if (screen != null) els.mapIndexed { idx, e ->
            IconNode(
                index = idx, cls = e.cls, id = e.id, clickable = e.clickable,
                hasLabel = e.text.isNotBlank() || e.desc.isNotBlank() || e.tooltip.isNotBlank() || e.hint.isNotBlank(),
                bounds = RectBox(e.bounds.left, e.bounds.top, e.bounds.right, e.bounds.bottom),
            )
        } else emptyList()
        val bars = if (screen != null) IconFallback.detectIconBars(iconNodes, screen) else emptyMap()
        els.take(limit).forEachIndexed { i, e ->
            val rawLabel = if (e.password) "(password field)" else e.label().take(80)
            val displayLabel = if (rawLabel.isBlank() && screen != null && i < iconNodes.size && IconFallback.isUnlabeledIcon(iconNodes[i], screen)) {
                "icon: " + IconFallback.regionTag(iconNodes[i].bounds, screen, bars[i])
            } else rawLabel
            indexMap.add(i)
            sb.append('[').append(i).append("] ").append(e.kind()).append(' ')
            sb.append('"').append(displayLabel).append('"')
            if (e.editable && e.hint.isNotBlank() && e.hint != e.label()) sb.append(" hint=\"").append(e.hint.take(40)).append('"')
            if (e.scrollable) sb.append(" scrollable")
            sb.append('\n')
        }
        return sb.toString() to indexMap
    }
}
