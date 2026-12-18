package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayThemeTest {

    @Test fun selectsDarkAndLightFromUiMode() {
        assertTrue(OverlayTheme.isDarkUiMode(OverlayTheme.UI_MODE_NIGHT_YES))
        assertEquals(OverlayTheme.DARK, OverlayTheme.forNightMode(OverlayTheme.UI_MODE_NIGHT_YES))
        assertEquals(OverlayTheme.DARK, OverlayTheme.forNightMode(0x21)) // night + normal type

        assertFalse(OverlayTheme.isDarkUiMode(0x10)) // UI_MODE_NIGHT_NO
        assertEquals(OverlayTheme.LIGHT, OverlayTheme.forNightMode(0x10))
        assertEquals(OverlayTheme.LIGHT, OverlayTheme.forNightMode(0x00)) // undefined defaults to light
    }

    @Test fun darkPaletteMeetsContrastAndHasBorderForOled() {
        val p = OverlayTheme.DARK
        // Pill composited over pure OLED black (#000000) and white (#FFFFFF)
        val bgOnBlack = OverlayTheme.compositeOver(p.pillBg, 0x000000)
        val bgOnWhite = OverlayTheme.compositeOver(p.pillBg, 0xFFFFFF)

        // Primary text must exceed WCAG AA (4.5:1)
        assertTrue("Dark text on black bg contrast too low", OverlayTheme.contrastRatio(p.textPrimary, bgOnBlack) >= 4.5)
        assertTrue("Dark text on white bg contrast too low", OverlayTheme.contrastRatio(p.textPrimary, bgOnWhite) >= 4.5)

        // Accent icon, stop icon, confirm & cancel glyphs must exceed WCAG UI contrast (3.0:1)
        assertTrue("Dark accent contrast too low", OverlayTheme.contrastRatio(p.accent, bgOnBlack) >= 3.0)
        assertTrue("Dark stop glyph contrast too low", OverlayTheme.contrastRatio(p.stopGlyph, bgOnBlack) >= 3.0)
        assertTrue("Dark confirm glyph contrast too low", OverlayTheme.contrastRatio(p.confirmGlyph, bgOnBlack) >= 3.0)
        assertTrue("Dark cancel glyph contrast too low", OverlayTheme.contrastRatio(p.cancelGlyph, bgOnBlack) >= 3.0)

        // Must have a non-transparent hairline border so it separates from OLED black
        assertTrue("Dark pill needs hairline stroke", ((p.pillStroke ushr 24) and 0xFF) > 0)
    }

    @Test fun lightPaletteMeetsContrastAndHasBorderForWhiteApps() {
        val p = OverlayTheme.LIGHT
        val bgOnWhite = OverlayTheme.compositeOver(p.pillBg, 0xFFFFFF)
        val bgOnBlack = OverlayTheme.compositeOver(p.pillBg, 0x000000)

        // Primary text must exceed WCAG AA (4.5:1)
        assertTrue("Light text on white bg contrast too low", OverlayTheme.contrastRatio(p.textPrimary, bgOnWhite) >= 4.5)
        assertTrue("Light text on black bg contrast too low", OverlayTheme.contrastRatio(p.textPrimary, bgOnBlack) >= 4.5)

        // Accent, stop, confirm & cancel glyphs must exceed WCAG UI contrast (3.0:1)
        assertTrue("Light accent contrast too low", OverlayTheme.contrastRatio(p.accent, bgOnWhite) >= 3.0)
        assertTrue("Light stop glyph contrast too low", OverlayTheme.contrastRatio(p.stopGlyph, bgOnWhite) >= 3.0)
        assertTrue("Light confirm glyph contrast too low", OverlayTheme.contrastRatio(p.confirmGlyph, bgOnWhite) >= 3.0)
        assertTrue("Light cancel glyph contrast too low", OverlayTheme.contrastRatio(p.cancelGlyph, bgOnWhite) >= 3.0)

        // Must have a non-transparent hairline border so it separates from pure white apps
        assertTrue("Light pill needs hairline stroke", ((p.pillStroke ushr 24) and 0xFF) > 0)
        assertNotEquals(OverlayTheme.DARK.pillBg, OverlayTheme.LIGHT.pillBg)
    }

    @Test fun compactStatusStaysIconFirstAndShort() {
        assertEquals("", OverlayTheme.formatCompactStatus("   \n  "))
        assertEquals("Opening Maps", OverlayTheme.formatCompactStatus("  Opening\n  Maps  "))
        assertEquals("Tap Send message b", OverlayTheme.formatCompactStatus("Tap Send message button now", maxChars = 18))
        assertEquals("Short", OverlayTheme.formatCompactStatus("Short", maxChars = 18))
        assertEquals("", OverlayTheme.formatCompactStatus("anything", maxChars = 0))
    }
}
