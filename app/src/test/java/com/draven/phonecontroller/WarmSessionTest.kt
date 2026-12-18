package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WarmSessionTest {
    @Test fun reusesSessionUntilKeyChangesOrTurnCapHit() {
        val t = WarmSessionTracker(maxTurns = 3)
        val en = WarmSessionKey("Mini Draven", "Draven", "en", actions = true)
        val es = WarmSessionKey("Mini Draven", "Draven", "es", actions = true)

        assertFalse(t.shouldReuse(en))
        t.onOpened(en)
        assertTrue(t.shouldReuse(en))
        assertFalse(t.shouldReuse(es))

        t.onTurnCompleted()
        t.onTurnCompleted()
        assertTrue(t.shouldReuse(en))
        t.onTurnCompleted()
        assertFalse(t.shouldReuse(en)) // hit maxTurns = 3, rotates cleanly

        t.onReset()
        assertEquals(0, t.turnCount)
        assertFalse(t.shouldReuse(en))
    }

    @Test fun formatsCompactTurnDeltaWithOptionalScreenContext() {
        assertEquals("open WhatsApp", WarmSessionTracker.formatTurnMessage("open WhatsApp", null, null))
        val withScreen = WarmSessionTracker.formatTurnMessage("hit send", "[1] button \"Send\"", "WhatsApp")
        assertEquals("[Screen · WhatsApp: [1] button \"Send\"]\nhit send", withScreen)
    }

    @Test fun rotatesSessionBeforeKvTokenBudgetOverflows() {
        val t = WarmSessionTracker(maxTurns = 8, maxContextTokens = 600)
        val k = WarmSessionKey("Mini Draven", "Draven", "en", actions = true)
        t.onOpened(k, systemPromptChars = 1050) // ~300 tokens
        assertTrue(t.shouldReuse(k, incomingChars = 140)) // +40 +160 headroom = 500 <= 600
        t.onTurnCompleted(userChars = 420, replyChars = 70) // +140 +12 = 452
        assertFalse(t.shouldReuse(k, incomingChars = 350)) // +100 +160 headroom = 712 > 600 -> rotate
        t.onReset()
        assertEquals(0, t.estimatedTokens)
    }

    @Test fun formatsPerTurnMemoryDeltaWithoutTouchingSystemPrompt() {
        val memOnly = WarmSessionTracker.formatTurnMessage("text mom", null, null, memoryHint = "Contacts: mom=María (WhatsApp)")
        assertEquals("[Memory: Contacts: mom=María (WhatsApp)]\ntext mom", memOnly)

        val both = WarmSessionTracker.formatTurnMessage("hit send", "[1] button \"Send\"", "WhatsApp", memoryHint = "Top apps: WhatsApp")
        assertEquals("[Memory: Top apps: WhatsApp]\n[Screen · WhatsApp: [1] button \"Send\"]\nhit send", both)
    }
}
