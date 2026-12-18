package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityTreeTest {

    @Test fun keepsComposeAndWebViewSemanticNodes() {
        assertTrue(AccessibilityTree.isInterestingNode("", "", "", "Settings", "", false, false, false, false))
        assertTrue(AccessibilityTree.isInterestingNode("", "", "", "", "Selected", false, false, false, false))
        assertTrue(AccessibilityTree.isInterestingNode("", "", "Search...", "", "", false, false, false, false))
        assertTrue(AccessibilityTree.isInterestingNode("", "", "", "", "", false, false, false, true))
        assertFalse(AccessibilityTree.isInterestingNode("", "", "", "", "", false, false, false, false))
    }

    @Test fun filtersOffScreenAndEmptyNodesExceptScrollables() {
        assertTrue(AccessibilityTree.isBoundsVisibleOnScreen(RectBox(10, 10, 200, 100), 1080, 2340, false))
        assertFalse(AccessibilityTree.isBoundsVisibleOnScreen(RectBox(0, 0, 0, 0), 1080, 2340, false))
        assertTrue(AccessibilityTree.isBoundsVisibleOnScreen(RectBox(0, 0, 0, 0), 1080, 2340, true))
        assertFalse(AccessibilityTree.isBoundsVisibleOnScreen(RectBox(-200, 100, -10, 200), 1080, 2340, false))
        assertFalse(AccessibilityTree.isBoundsVisibleOnScreen(RectBox(100, 2400, 300, 2500), 1080, 2340, false))
    }

    @Test fun extractsBestLabelWithComposePriority() {
        assertEquals("Send", AccessibilityTree.extractBestLabel("Send", "Send button", "Hint", "Tooltip", "Enabled", "id/btn"))
        assertEquals("Close", AccessibilityTree.extractBestLabel("", "Close", "Hint", "Tooltip", "", "id/btn"))
        assertEquals("More options", AccessibilityTree.extractBestLabel("", "", "Hint", "More options", "", "id/btn"))
        assertEquals("Search", AccessibilityTree.extractBestLabel("", "", "Search", "", "Off", "id/btn"))
        assertEquals("Checked", AccessibilityTree.extractBestLabel("", "", "", "", "Checked", "id/btn"))
        assertEquals("btn_search", AccessibilityTree.extractBestLabel("", "", "", "", "", "com.app:id/btn_search"))
    }

    @Test fun scrollToFindStopsOnStallOrBudget() {
        val page1 = listOf("Wi-Fi", "Bluetooth", "Display")
        val page2 = listOf("Sound", "Notifications", "Battery")
        assertTrue(AccessibilityTree.shouldContinueScroll(page1, page2, attempt = 1, maxScrolls = 3))
        assertFalse(AccessibilityTree.shouldContinueScroll(page2, page2, attempt = 1, maxScrolls = 3))
        assertFalse(AccessibilityTree.shouldContinueScroll(page1, page2, attempt = 3, maxScrolls = 3))
        assertFalse(AccessibilityTree.shouldContinueScroll(page1, emptyList(), attempt = 1, maxScrolls = 3))
    }
}
