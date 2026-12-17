package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.3.11: Swype moves and talks like a person, not a robot checking boxes. */
class HumanTouchTest {
    @Test fun curvesStartAndEndInPlace() {
        for (f in listOf<(Float) -> Float>({ HumanTouch.easeInOut(it) }, { HumanTouch.easeOut(it) }, { HumanTouch.spring(it) })) {
            assertEquals(0f, f(0f), 1e-4f)
            assertEquals(1f, f(1f), 1e-4f)
        }
        // ease-in-out is slow at both ends and fast in the middle (not constant speed)
        assertTrue(HumanTouch.easeInOut(0.1f) < 0.1f)
        assertTrue(HumanTouch.easeInOut(0.9f) > 0.9f)
        assertEquals(0.5f, HumanTouch.easeInOut(0.5f), 1e-4f)
    }

    @Test fun springOvershootsOnlyALittle() {
        val peak = (1..100).maxOf { HumanTouch.spring(it / 100f) }
        assertTrue("springy", peak > 1.0f)
        assertTrue("but soft", peak < 1.08f)
    }

    @Test fun swipeIsACurvedThumbArcNotARuler() {
        val s = HumanTouch.swipe(down = true, left = 0f, top = 0f, right = 1000f, bottom = 2000f)
        assertTrue("scroll down = finger moves up", s.y1 < s.y0)
        assertTrue("travels a real distance", s.y0 - s.y1 > 700f)
        assertNotEquals("drifts sideways", s.x0, s.x1, 1f)
        val (mx, _) = s.at(0.5f)
        val straight = (s.x0 + s.x1) / 2f
        assertTrue("bows outwards", mx > straight + 10f)
        val up = HumanTouch.swipe(down = false, left = 0f, top = 0f, right = 1000f, bottom = 2000f)
        assertTrue(up.y1 > up.y0)
        assertEquals(s.x0, s.at(0f).first, 1e-3f); assertEquals(s.y1, s.at(1f).second, 1e-3f)
    }

    @Test fun timingIsHumanAndNotADeadPause() {
        assertTrue(HumanTouch.ACTION_LEAD_MS < 220)
        assertTrue(HumanTouch.TAP_MS in 70..110)
        assertTrue(HumanTouch.SWIPE_MS in 250..450)
    }

    @Test fun cuesAndResultsVaryAndSpeakBothLanguages() {
        val en = (0 until 6).map { HumanTouch.done("en", it) }.toSet()
        assertTrue(en.size >= 5)
        assertEquals("Done.", HumanTouch.done("en", 0))
        assertEquals("Listo.", HumanTouch.done("es", 0))
        assertNotEquals(HumanTouch.ack("en", 0), HumanTouch.ack("en", 1))
        assertTrue(HumanTouch.ack("es", 0) in setOf("Voy.", "Vale.", "Claro.", "Ahora mismo.", "Dame un segundo.", "Vale, voy."))
        assertTrue(HumanTouch.opening("WhatsApp", "es", 1).contains("WhatsApp"))
    }

    @Test fun resultsAreSaidLikeAPersonNeverAsSymbols() {
        assertEquals("Done.", HumanTouch.sayResult("✓ Done", "en", 0))
        assertEquals("Done.", HumanTouch.sayResult("✓ Done · 1 step not confirmed on screen", "en", 0))
        assertEquals("Hmm, I can't find Send on the screen.", HumanTouch.sayResult("✗ Can't see \"Send\" on the screen", "en", 0))
        assertEquals("Mmm, no encuentro Enviar en la pantalla.", HumanTouch.sayResult("✗ Can't see \"Enviar\" on the screen", "es", 0))
        assertEquals("Okay, stopped.", HumanTouch.sayResult("■ Stopped", "en", 0))
        assertEquals("Okay, I won't.", HumanTouch.sayResult("✖ Cancelled by you", "en", 0))
        assertTrue(HumanTouch.sayResult("✗ Tap failed", "en", 0).startsWith("Oops"))
        for (r in listOf("✓ Done", "✗ Tap failed", "■ Stopped", "✗ \"Maps\" didn't come to the front"))
            assertFalse(HumanTouch.sayResult(r, "en", 3).any { it in "✓✗■✖" })
    }

    @Test fun pickedOnlyForJobsThatTakeAMoment() {
        assertTrue(HumanTouch.wantsAck(Planner.plan("open WhatsApp")))
        assertFalse(HumanTouch.wantsAck(Planner.plan("go back")))
    }

    @Test fun corporateFillerIsRemoved() {
        assertEquals("I'd love to. Opening it.", HumanTouch.humanize("Certainly! I'd love to. Opening it."))
        assertEquals("Paris is the capital of France.", HumanTouch.humanize("As an AI, Paris is the capital of France."))
        assertEquals("Done!", HumanTouch.humanize("Done! Is there anything else I can help you with today?"))
        assertEquals("Hola, ¿qué tal?", HumanTouch.humanize("Hola, ¿qué tal?"))
        assertEquals("Certainly!", HumanTouch.humanize("Certainly!"))
    }
}
