package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IconFallbackTest {
    private val screen = ScreenBox(width = 1080, height = 2340)

    private fun icon(
        index: Int,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        cls: String = "android.widget.ImageButton",
        id: String = "",
        clickable: Boolean = true,
        hasLabel: Boolean = false,
    ) = IconNode(index, cls, id, clickable, hasLabel, RectBox(left, top, right, bottom))

    @Test fun parsesCoordinateTags() {
        val c = IconFallback.parseCoordTag("top-right @91%,7%")
        assertNotNull(c)
        assertEquals(0.91f, c!!.first, 0.001f)
        assertEquals(0.07f, c.second, 0.001f)
        assertNull(IconFallback.parseCoordTag("Settings"))
        assertNull(IconFallback.parseCoordTag("@150%,10%"))
    }

    @Test fun resolvesCoordinateTagToMatchingClickableIcon() {
        val topRight = icon(0, 920, 100, 1040, 220)
        val fab = icon(1, 880, 1950, 1030, 2100)
        val hit = IconFallback.findUnlabeled("@91%,7%", listOf(topRight, fab), screen)
        assertEquals(0, hit?.index)
        val fabHit = IconFallback.findUnlabeled("bottom-right @88%,87%", listOf(topRight, fab), screen)
        assertEquals(1, fabHit?.index)
    }

    @Test fun resolvesEnglishAndSpanishIconIntentsByRegionAndInputProximity() {
        val backBtn = icon(0, 24, 96, 144, 216)
        val searchBtn = icon(1, 920, 96, 1040, 216)
        val fab = icon(2, 880, 1960, 1030, 2110)
        val nodes = listOf(backBtn, searchBtn, fab)

        assertEquals(0, IconFallback.findUnlabeled("back", nodes, screen)?.index)
        assertEquals(0, IconFallback.findUnlabeled("atrás", nodes, screen)?.index)
        assertEquals(1, IconFallback.findUnlabeled("buscar", nodes, screen)?.index)
        assertEquals(2, IconFallback.findUnlabeled("nuevo", nodes, screen)?.index)

        val fieldScreen = ScreenBox(1080, 2340, focusedField = RectBox(120, 1300, 900, 1420))
        val sendIcon = icon(3, 920, 1305, 1040, 1415)
        assertEquals(3, IconFallback.findUnlabeled("enviar", listOf(backBtn, searchBtn, sendIcon), fieldScreen)?.index)
    }

    @Test fun skipsOversizedContainersAndLabeledNodesInDescription() {
        val giant = icon(0, 0, 0, 1080, 2000, cls = "android.widget.FrameLayout")
        val labeled = icon(1, 920, 96, 1040, 216, hasLabel = true)
        val realIcon = icon(2, 920, 96, 1040, 216, hasLabel = false)
        val tags = IconFallback.describeUnlabeled(listOf(giant, labeled, realIcon), screen)
        assertEquals(1, tags.size)
        assertEquals("icon", tags[0].first)
        assertTrue(tags[0].second.startsWith("top-right @"))
    }

    @Test fun visualSaliencyPrefersRealIconOverBlankTransparentBox() {
        val blank = IntArray(64) { 245 }
        assertFalse(IconFallback.hasVisualContent(blank))

        val glyph = IntArray(64) { i -> if (i % 4 == 0) 30 else 245 }
        assertTrue(IconFallback.hasVisualContent(glyph))

        val emptyOverlay = icon(0, 900, 96, 1020, 216, cls = "android.widget.ImageButton")
        val realGear = icon(1, 920, 96, 1040, 216, cls = "android.widget.ImageButton")
        val hit = IconFallback.findUnlabeled(
            query = "settings",
            nodes = listOf(emptyOverlay, realGear),
            screen = screen,
            visualScore = { n -> if (n.index == 1) 80 else 0 },
        )
        assertEquals(1, hit?.index)
    }
}
