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

    @Test fun detectsScreenReferencesInEnglishAndSpanish() {
        assertTrue(LocalModel.needsScreenContext("tap the second one"))
        assertTrue(LocalModel.needsScreenContext("hit send"))
        assertTrue(LocalModel.needsScreenContext("open that message"))
        assertTrue(LocalModel.needsScreenContext("toca el primero"))
        assertTrue(LocalModel.needsScreenContext("pulsa enviar"))
        assertFalse(LocalModel.needsScreenContext("tell me a joke"))
        assertFalse(LocalModel.needsScreenContext("qué tal estás"))
    }

    @Test fun formatsCompactNumberedScreenElementsWithinBudget() {
        val items = listOf("button" to "Send", "field" to "Message", "clickable" to "", "clickable" to "Alex")
        val out = LocalModel.compactItems(items, max = 10, maxChars = 200)
        assertEquals("[1] button \"Send\" | [2] field \"Message\" | [3] clickable \"Alex\"", out)
        val capped = LocalModel.compactItems((1..40).map { "button" to "Option number $it" }, max = 25, maxChars = 120)
        assertTrue(capped.length <= 120)
    }

    @Test fun screenAwareSystemPromptInstructsExactTapLabel() {
        val p = LocalModel.systemPrompt("Mini Draven", "Draven", "en", "[1] button \"Send\"", "WhatsApp", emptyList(), actions = true)
        assertTrue(p.contains("WhatsApp"))
        assertTrue(p.contains("[1] button \"Send\""))
        assertTrue(p.contains("TAP <label>"))
    }

    @Test fun replanPromptIncludesFailureContextAndVisibleElements() {
        val p = LocalModel.replanPrompt("tap Send", "Can't see \"Send\" on the screen", "[1] button \"Enviar\"", "WhatsApp")
        assertTrue(p.contains("Failed action: tap Send"))
        assertTrue(p.contains("Current app: WhatsApp"))
        assertTrue(p.contains("[1] button \"Enviar\""))
        assertTrue(p.contains("TAP <exact visible label>"))
        assertTrue(p.contains("NONE"))
    }

    @Test fun replanPromptIncludesTriedStepsAndMultiStepJsonOption() {
        val p = LocalModel.replanPrompt(
            failedAction = "tap Send",
            reason = "not found",
            screenElements = "[1] button \"Enviar\"",
            appLabel = "WhatsApp",
            triedSteps = listOf("tap Send", "scroll down"),
        )
        assertTrue(p.contains("Already tried (do NOT repeat): tap Send, scroll down"))
        assertTrue(p.contains("2-step JSON"))
        val sys = LocalModel.systemPrompt("Mini Draven", "Draven", "en", null, null, emptyList(), actions = true)
        assertTrue(sys.contains("\"steps\""))
    }

    @Test fun replanPromptIncludesOptionalPhoneMemoryHint() {
        val withHint = LocalModel.replanPrompt(
            failedAction = "tap mom",
            reason = "not found",
            screenElements = "[1] clickable \"Maria\"",
            appLabel = "WhatsApp",
            triedSteps = listOf("tap mom"),
            memoryHint = "mom -> Maria (WhatsApp)",
        )
        assertTrue(withHint.contains("User memory: mom -> Maria (WhatsApp)"))

        val withoutHint = LocalModel.replanPrompt(
            failedAction = "tap mom",
            reason = "not found",
            screenElements = "[1] clickable \"Maria\"",
            appLabel = "WhatsApp",
        )
        assertFalse(withoutHint.contains("User memory:"))
    }
}
