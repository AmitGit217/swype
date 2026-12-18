package com.draven.phonecontroller

/**
 * Pure-JVM helpers for hardening Android Accessibility tree traversal across Jetpack Compose,
 * WebView, and RecyclerView apps (unit-testable off-device, zero Android imports).
 */
object AccessibilityTree {
    /** Deep Compose/WebView hierarchies routinely exceed 45 levels; cap at 70 to stay fast and safe. */
    const val MAX_WALK_DEPTH = 70
    const val MAX_ELEMENTS = 300

    /**
     * Returns true when a node carries useful label/state or interactivity and should be kept in the snapshot.
     * Catches Compose/WebView nodes that only expose hintText, tooltipText, stateDescription, or ACTION_CLICK.
     */
    fun isInterestingNode(
        text: String,
        desc: String,
        hint: String,
        tooltip: String,
        stateDesc: String,
        clickable: Boolean,
        editable: Boolean,
        scrollable: Boolean,
        hasClickAction: Boolean,
    ): Boolean {
        if (clickable || editable || scrollable || hasClickAction) return true
        return text.isNotBlank() || desc.isNotBlank() || hint.isNotBlank() || tooltip.isNotBlank() || stateDesc.isNotBlank()
    }

    /**
     * Filters out empty or completely off-screen phantom nodes (common in RecyclerView/Compose/WebView)
     * while preserving scrollable containers whose bounds may span the viewport.
     */
    fun isBoundsVisibleOnScreen(bounds: RectBox, screenW: Int, screenH: Int, scrollable: Boolean): Boolean {
        if (bounds.isEmpty) return scrollable
        if (screenW <= 0 || screenH <= 0) return true
        if (bounds.right <= 0 || bounds.bottom <= 0) return false
        if (bounds.left >= screenW || bounds.top >= screenH) return false
        return true
    }

    /** Picks the best human-readable label for a node across standard Views, Compose, and WebView semantics. */
    fun extractBestLabel(
        text: String,
        desc: String,
        hint: String = "",
        tooltip: String = "",
        stateDesc: String = "",
        viewId: String = "",
    ): String {
        val candidates = listOf(text, desc, tooltip, hint, stateDesc)
        for (c in candidates) {
            val trimmed = c.trim()
            if (trimmed.isNotEmpty()) return trimmed
        }
        return viewId.substringAfterLast('/').trim()
    }

    /** Computes a lightweight fingerprint of visible labels to detect when a scroll hits the end of a list. */
    fun screenSignature(labels: List<String>): Int {
        var h = labels.size * 31
        for (l in labels) {
            val t = l.trim()
            if (t.isNotEmpty()) h = h * 31 + t.hashCode()
        }
        return h
    }

    /**
     * Decides whether scroll-to-find should perform another scroll gesture.
     * Stops early when the screen labels did not change (reached bottom of list) or budget is exhausted.
     */
    fun shouldContinueScroll(
        beforeLabels: List<String>,
        afterLabels: List<String>,
        attempt: Int,
        maxScrolls: Int,
    ): Boolean {
        if (attempt >= maxScrolls) return false
        if (afterLabels.isEmpty()) return false
        return screenSignature(beforeLabels) != screenSignature(afterLabels)
    }
}
