package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalModelTest {
    @Test fun cleansThinkingAndMarkup() {
        assertEquals("Hello there.", LocalModel.clean("<think>hmm\nmaybe</think>Hello **there**."))
        assertEquals("Hola.", LocalModel.clean("  Hola.\n "))
        assertEquals("", LocalModel.clean("<think>cut off"))
    }

    @Test fun promptKeepsScreenHonest() {
        val p = LocalModel.systemPrompt("Mini Draven", "Draven", "en", "Settings, Wi-Fi", "Settings", listOf("hi -> Hi!"))
        assertTrue(p.contains("Settings, Wi-Fi"))
        assertTrue(p.contains("reply with exactly SCREEN"))
        assertTrue(p.contains("reply with exactly BIG"))
        val q = LocalModel.systemPrompt("Mini Draven", "Draven", "en", null, null, emptyList())
        assertFalse(q.contains("Text on the screen"))
    }

    @Test fun modelIsSeparateFromApk() {
        assertEquals(977_184_032L, LocalModel.BYTES)
        assertTrue(LocalModel.URL_.startsWith("https://huggingface.co/litert-community/"))
    }
}
