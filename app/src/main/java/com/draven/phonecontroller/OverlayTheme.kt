package com.draven.phonecontroller

import kotlin.math.pow

/**
 * Adaptive dark/light contrast palette for Swype's floating overlay pill and ink layer.
 *
 * Pure Kotlin (no Android runtime dependency) so every palette pair can be verified for
 * WCAG AA legibility in JVM unit tests and switched live on Configuration night-mode changes.
 */
object OverlayTheme {
    /** Matches android.content.res.Configuration.UI_MODE_NIGHT_MASK / UI_MODE_NIGHT_YES. */
    const val UI_MODE_NIGHT_MASK = 0x30
    const val UI_MODE_NIGHT_YES = 0x20

    data class Palette(
        val isDark: Boolean,
        val pillBg: Int,
        val pillStroke: Int,
        val textPrimary: Int,
        val accent: Int,
        val stopBg: Int,
        val stopGlyph: Int,
        val confirmBg: Int,
        val confirmStroke: Int,
        val confirmGlyph: Int,
        val cancelBg: Int,
        val cancelStroke: Int,
        val cancelGlyph: Int,
    )

    /** Deep frosted obsidian with a crisp hairline so it stays distinct on OLED black apps. */
    val DARK = Palette(
        isDark = true,
        pillBg = 0xF212151C.toInt(),
        pillStroke = 0x2EFFFFFF.toInt(),
        textPrimary = 0xFFF7F4EE.toInt(),
        accent = 0xFFFF8A4C.toInt(),
        stopBg = 0x26FFFFFF.toInt(),
        stopGlyph = 0xFFFF8A8A.toInt(),
        confirmBg = 0x2E16A34A.toInt(),
        confirmStroke = 0x5916A34A.toInt(),
        confirmGlyph = 0xFF22C55E.toInt(),
        cancelBg = 0x1FFFFFFF.toInt(),
        cancelStroke = 0x26FFFFFF.toInt(),
        cancelGlyph = 0xFFF87171.toInt(),
    )

    /** Calm frosted alabaster with a subtle slate hairline so it stays distinct on white apps. */
    val LIGHT = Palette(
        isDark = false,
        pillBg = 0xF5FBFBFD.toInt(),
        pillStroke = 0x240F172A.toInt(),
        textPrimary = 0xFF111827.toInt(),
        accent = 0xFFC2410C.toInt(),
        stopBg = 0x140F172A.toInt(),
        stopGlyph = 0xFFB91C1C.toInt(),
        confirmBg = 0x1F15803D.toInt(),
        confirmStroke = 0x4D15803D.toInt(),
        confirmGlyph = 0xFF15803D.toInt(),
        cancelBg = 0x120F172A.toInt(),
        cancelStroke = 0x240F172A.toInt(),
        cancelGlyph = 0xFFB91C1C.toInt(),
    )

    fun isDarkUiMode(uiMode: Int): Boolean = (uiMode and UI_MODE_NIGHT_MASK) == UI_MODE_NIGHT_YES

    fun forNightMode(uiMode: Int): Palette = if (isDarkUiMode(uiMode)) DARK else LIGHT

    /**
     * Keeps the floating pill icon-first and calm: collapses newlines/spaces and caps to a short phrase.
     */
    fun formatCompactStatus(words: String, maxChars: Int = 18): String {
        if (maxChars <= 0) return ""
        val collapsed = words.trim().replace(Regex("\\s+"), " ")
        if (collapsed.isEmpty()) return ""
        return if (collapsed.length <= maxChars) collapsed else collapsed.take(maxChars).trimEnd()
    }

    /** Composites a translucent ARGB foreground color over an opaque RGB background color. */
    fun compositeOver(fgArgb: Int, bgRgb: Int): Int {
        val a = ((fgArgb ushr 24) and 0xFF) / 255.0
        val fr = (fgArgb ushr 16) and 0xFF
        val fg = (fgArgb ushr 8) and 0xFF
        val fb = fgArgb and 0xFF
        val br = (bgRgb ushr 16) and 0xFF
        val bg = (bgRgb ushr 8) and 0xFF
        val bb = bgRgb and 0xFF
        val r = (fr * a + br * (1.0 - a) + 0.5).toInt().coerceIn(0, 255)
        val g = (fg * a + bg * (1.0 - a) + 0.5).toInt().coerceIn(0, 255)
        val b = (fb * a + bb * (1.0 - a) + 0.5).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** WCAG 2.1 relative luminance for an opaque sRGB color. */
    fun relativeLuminance(rgb: Int): Double {
        fun channel(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        val r = channel((rgb ushr 16) and 0xFF)
        val g = channel((rgb ushr 8) and 0xFF)
        val b = channel(rgb and 0xFF)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    /** WCAG 2.1 contrast ratio between a (possibly translucent) foreground and an opaque background. */
    fun contrastRatio(fgArgb: Int, bgRgb: Int): Double {
        val blendedFg = compositeOver(fgArgb, bgRgb)
        val l1 = relativeLuminance(blendedFg)
        val l2 = relativeLuminance(bgRgb)
        val lighter = maxOf(l1, l2)
        val darker = minOf(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }
}
