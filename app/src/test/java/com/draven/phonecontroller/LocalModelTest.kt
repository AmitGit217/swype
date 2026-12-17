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

    @Test fun modelIsBundledInApk() {
        assertEquals(977_184_032L, LocalModel.BYTES)
        assertEquals("Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm", LocalModel.ASSET)
    }

    // ---------- 0.3.11: a human, alive persona ----------

    @Test fun personaSoundsLikeAFriendNotACorporateBot() {
        val p = LocalModel.systemPrompt("Mini Draven", "Draven", "en", null, null, emptyList())
        assertTrue(p.contains(LocalModel.PERSONA))
        assertTrue(p.contains("friend"))
        assertTrue(p.contains("never say \"Certainly\""))
        assertTrue(p.contains("one or two short spoken sentences"))
        assertFalse(p.contains("one to three sentences"))
        // the action protocol is unchanged
        assertTrue(p.contains("OPEN <app>")); assertTrue(p.contains("reply with exactly BIG"))
        val es = LocalModel.systemPrompt("Mini Draven", "Draven", "es", null, null, emptyList())
        assertTrue(es.contains("Spain Spanish"))
    }

    @Test fun promptCarriesTheRecentConversation() {
        val h = (1..10).map { "turn " + it + " -> reply " + it }
        val p = LocalModel.systemPrompt("Mini Draven", "Draven", "en", null, null, h)
        assertTrue(p.contains("turn 10 -> reply 10"))
        assertTrue(p.contains("turn 3 -> reply 3"))      // last 8 kept (was 4)
        assertFalse(p.contains("turn 2 -> reply 2"))
    }
}
