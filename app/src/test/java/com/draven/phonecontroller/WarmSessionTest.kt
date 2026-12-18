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
}
