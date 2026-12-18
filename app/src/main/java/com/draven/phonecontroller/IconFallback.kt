package com.draven.phonecontroller

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Pure-JVM rectangle so spatial icon fallback is unit-tested off-device without Android imports. */
data class RectBox(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val isEmpty: Boolean get() = width <= 0 || height <= 0
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f
    fun contains(x: Float, y: Float): Boolean = !isEmpty && x >= left && x <= right && y >= top && y <= bottom
}

/** Snapshot of one accessibility node for unlabeled-icon matching. */
data class IconNode(
    val index: Int,
    val cls: String,
    val id: String,
    val clickable: Boolean,
    val hasLabel: Boolean,
    val bounds: RectBox,
)

/** Screen dimensions and optional focused editable field for spatial reasoning. */
data class ScreenBox(
    val width: Int,
    val height: Int,
    val focusedField: RectBox? = null,
)

/**
 * Vision & spatial fallback for unlabeled Android icon buttons (pure JVM, zero paid APIs).
 *
 * When a clickable ImageButton/ImageView has no text or contentDescription, standard label search misses it.
 * IconFallback resolves it in three ways:
 *  1. Direct normalized coordinate tags (`@91%,7%`) that Qwen can pick from compact screen descriptions.
 *  2. Resource-id and EN/ES intent-to-region heuristics (top-left back/menu, top-right search/more/settings,
 *     near-input send/search/attach, bottom-right FAB).
 *  3. Lightweight on-device visual saliency check ([hasVisualContent]) on cropped screenshot luminance samples
 *     so real icons beat empty transparent containers.
 */
object IconFallback {
    private val COORD_RE = Regex("@\\s*(\\d{1,3})\\s*%\\s*,\\s*(\\d{1,3})\\s*%")

    /** Parses `@88%,8%` or `top-right @88%,8%` into normalized `(0f..1f, 0f..1f)` coordinates. */
    fun parseCoordTag(label: String): Pair<Float, Float>? {
        val m = COORD_RE.find(label) ?: return null
        val x = m.groupValues[1].toIntOrNull() ?: return null
        val y = m.groupValues[2].toIntOrNull() ?: return null
        if (x !in 0..100 || y !in 0..100) return null
        return (x / 100f) to (y / 100f)
    }

    /** True if a node is a plausible unlabeled clickable icon (not tiny noise, not a full-screen container). */
    fun isUnlabeledIcon(n: IconNode, screen: ScreenBox): Boolean {
        if (!n.clickable || n.hasLabel || n.bounds.isEmpty) return false
        if (screen.width <= 0 || screen.height <= 0) return false
        val wRatio = n.bounds.width.toFloat() / screen.width
        val hRatio = n.bounds.height.toFloat() / screen.height
        if (n.bounds.width < 16 || n.bounds.height < 16) return false
        if (wRatio > 0.60f || hRatio > 0.45f) return false
        return true
    }

    /** Human-readable region tag + normalized percentage coordinates for Qwen screen prompts. */
    fun regionTag(b: RectBox, screen: ScreenBox): String {
        val cx = (b.centerX / screen.width).coerceIn(0f, 1f)
        val cy = (b.centerY / screen.height).coerceIn(0f, 1f)
        val px = (cx * 100f).roundToInt()
        val py = (cy * 100f).roundToInt()
        val nearField = screen.focusedField?.let { f ->
            !f.isEmpty && abs(b.centerY - f.centerY) <= maxOf(f.height * 1.2f, screen.height * 0.06f)
        } == true
        val region = when {
            nearField && screen.focusedField != null && b.centerX >= screen.focusedField.right - screen.focusedField.width * 0.15f -> "near-input-right"
            nearField && screen.focusedField != null && b.centerX <= screen.focusedField.left + screen.focusedField.width * 0.15f -> "near-input-left"
            cy < 0.16f && cx < 0.25f -> "top-left"
            cy < 0.16f && cx > 0.72f -> "top-right"
            cy < 0.16f -> "top"
            cy > 0.75f && cx > 0.72f -> "bottom-right"
            cy > 0.75f && cx < 0.25f -> "bottom-left"
            cy > 0.75f -> "bottom"
            else -> "mid"
        }
        return "$region @$px%,$py%"
    }

    /** Formats up to [maxIcons] unlabeled clickable icons as `("icon" to "top-right @91%,7%")` pairs for Qwen. */
    fun describeUnlabeled(nodes: List<IconNode>, screen: ScreenBox, maxIcons: Int = 6): List<Pair<String, String>> {
        if (screen.width <= 0 || screen.height <= 0) return emptyList()
        val out = ArrayList<Pair<String, String>>()
        val seen = HashSet<String>()
        for (n in nodes) {
            if (out.size >= maxIcons) break
            if (!isUnlabeledIcon(n, screen)) continue
            val tag = regionTag(n.bounds, screen)
            if (!seen.add(tag)) continue
            out.add("icon" to tag)
        }
        return out
    }

    private enum class Region { TOP_LEFT, TOP_RIGHT, BOTTOM_RIGHT, BOTTOM_LEFT, NEAR_INPUT_RIGHT, NEAR_INPUT_LEFT }

    private data class IntentRule(val words: Set<String>, val idHints: Set<String>, val regions: List<Region>)

    private val INTENT_RULES = listOf(
        IntentRule(
            words = setOf("back", "navigate up", "up", "atras", "atrás", "volver"),
            idHints = setOf("back", "up", "nav", "return"),
            regions = listOf(Region.TOP_LEFT),
        ),
        IntentRule(
            words = setOf("menu", "menú", "drawer", "hamburger", "sidebar"),
            idHints = setOf("menu", "drawer", "nav"),
            regions = listOf(Region.TOP_LEFT, Region.TOP_RIGHT),
        ),
        IntentRule(
            words = setOf("close", "dismiss", "cerrar", "x"),
            idHints = setOf("close", "dismiss", "cancel", "clear"),
            regions = listOf(Region.TOP_RIGHT, Region.TOP_LEFT),
        ),
        IntentRule(
            words = setOf("search", "find", "buscar", "lupa"),
            idHints = setOf("search", "find", "query", "magnify"),
            regions = listOf(Region.NEAR_INPUT_RIGHT, Region.TOP_RIGHT),
        ),
        IntentRule(
            words = setOf("more", "options", "overflow", "dots", "mas", "más", "opciones", "tres puntos"),
            idHints = setOf("more", "overflow", "option", "menu"),
            regions = listOf(Region.TOP_RIGHT),
        ),
        IntentRule(
            words = setOf("settings", "gear", "cog", "ajustes", "configuracion", "configuración"),
            idHints = setOf("setting", "gear", "config", "pref"),
            regions = listOf(Region.TOP_RIGHT),
        ),
        IntentRule(
            words = setOf("send", "enviar", "mandar", "submit", "go"),
            idHints = setOf("send", "submit", "post", "go"),
            regions = listOf(Region.NEAR_INPUT_RIGHT, Region.BOTTOM_RIGHT),
        ),
        IntentRule(
            words = setOf("add", "new", "compose", "create", "plus", "camera", "nuevo", "nueva", "crear", "agregar", "anadir", "añadir", "camara", "cámara"),
            idHints = setOf("fab", "add", "new", "compose", "create", "plus", "camera"),
            regions = listOf(Region.BOTTOM_RIGHT, Region.TOP_RIGHT),
        ),
        IntentRule(
            words = setOf("attach", "clip", "emoji", "sticker", "adjuntar"),
            idHints = setOf("attach", "clip", "emoji", "media"),
            regions = listOf(Region.NEAR_INPUT_LEFT, Region.BOTTOM_LEFT),
        ),
        IntentRule(
            words = setOf("home", "inicio"),
            idHints = setOf("home", "tab_home"),
            regions = listOf(Region.BOTTOM_LEFT),
        ),
        IntentRule(
            words = setOf("share", "compartir"),
            idHints = setOf("share", "forward"),
            regions = listOf(Region.TOP_RIGHT, Region.BOTTOM_RIGHT),
        ),
    )

    private fun matchesRegion(b: RectBox, screen: ScreenBox, region: Region): Boolean {
        val cx = b.centerX / screen.width
        val cy = b.centerY / screen.height
        val f = screen.focusedField
        return when (region) {
            Region.TOP_LEFT -> cx < 0.24f && cy < 0.16f
            Region.TOP_RIGHT -> cx > 0.70f && cy < 0.16f
            Region.BOTTOM_RIGHT -> cx > 0.70f && cy > 0.70f
            Region.BOTTOM_LEFT -> cx < 0.28f && cy > 0.75f
            Region.NEAR_INPUT_RIGHT -> f != null && !f.isEmpty &&
                abs(b.centerY - f.centerY) <= maxOf(f.height * 1.25f, screen.height * 0.06f) &&
                b.centerX >= f.right - f.width * 0.15f
            Region.NEAR_INPUT_LEFT -> f != null && !f.isEmpty &&
                abs(b.centerY - f.centerY) <= maxOf(f.height * 1.25f, screen.height * 0.06f) &&
                b.centerX <= f.left + f.width * 0.15f
        }
    }

    /**
     * Resolves an unlabeled icon from either a coordinate tag (`@91%,7%`) or an EN/ES spoken intent
     * ("search", "buscar", "send", "enviar", "settings", "back", "more", "add", etc.).
     * Optional [visualScore] callback lets Android pass on-device screenshot saliency (0..100) for tie-breaking.
     */
    fun findUnlabeled(
        query: String,
        nodes: List<IconNode>,
        screen: ScreenBox,
        visualScore: ((IconNode) -> Int)? = null,
    ): IconNode? {
        if (screen.width <= 0 || screen.height <= 0) return null
        val coord = parseCoordTag(query)
        if (coord != null) {
            val tx = coord.first * screen.width
            val ty = coord.second * screen.height
            val clickable = nodes.filter { it.clickable && !it.bounds.isEmpty }
            clickable.filter { it.bounds.contains(tx, ty) }
                .minByOrNull { it.bounds.width.toLong() * it.bounds.height.toLong() }
                ?.let { return it }
            val maxDist = hypot(screen.width.toDouble(), screen.height.toDouble()) * 0.09
            return clickable
                .map { it to hypot((it.bounds.centerX - tx).toDouble(), (it.bounds.centerY - ty).toDouble()) }
                .filter { it.second <= maxDist }
                .minByOrNull { it.second }
                ?.first
        }

        val q = query.trim().lowercase()
        if (q.isEmpty()) return null
        val candidates = nodes.filter { isUnlabeledIcon(it, screen) }
        if (candidates.isEmpty()) return null

        val rule = INTENT_RULES.firstOrNull { r ->
            q in r.words || r.words.any { w -> w.length >= 3 && q.contains(w) }
        } ?: return null

        var best: IconNode? = null
        var bestScore = 0
        for (n in candidates) {
            var score = 0
            val idTail = n.id.substringAfterLast('/').lowercase()
            if (idTail.isNotEmpty() && rule.idHints.any { idTail.contains(it) }) score += 60
            for ((idx, reg) in rule.regions.withIndex()) {
                if (matchesRegion(n.bounds, screen, reg)) {
                    score += (40 - idx * 10).coerceAtLeast(15)
                    break
                }
            }
            if (score == 0) continue
            val clsLow = n.cls.lowercase()
            if (clsLow.endsWith("imagebutton") || clsLow.endsWith("floatingactionbutton")) score += 10
            else if (clsLow.endsWith("imageview") || clsLow.endsWith("button")) score += 5
            if (visualScore != null) {
                val vs = visualScore(n)
                if (vs == 0) score -= 25 else score += (vs / 10).coerceIn(0, 10)
            }
            if (score > bestScore) {
                bestScore = score
                best = n
            }
        }
        return if (bestScore >= 15) best else null
    }

    /**
     * Pure-JVM visual saliency check on grayscale luminance samples (0..255) cropped from an icon's bounds.
     * Returns true when the region has real visual contrast (an icon/glyph) rather than a flat/transparent box.
     */
    fun hasVisualContent(lumaSamples: IntArray): Boolean {
        if (lumaSamples.size < 4) return false
        var minV = 255
        var maxV = 0
        var sum = 0L
        for (v in lumaSamples) {
            val c = v.coerceIn(0, 255)
            if (c < minV) minV = c
            if (c > maxV) maxV = c
            sum += c
        }
        if (maxV - minV < 28) return false
        val mean = sum.toDouble() / lumaSamples.size
        var varSum = 0.0
        for (v in lumaSamples) {
            val d = v.coerceIn(0, 255) - mean
            varSum += d * d
        }
        val variance = varSum / lumaSamples.size
        return variance >= 64.0
    }
}
