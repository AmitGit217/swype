package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveLoopTest {
    private fun sig(seq: Long, at: Long, pkg: String = "a", lines: List<String> = listOf("x"), f: String? = null) = ScreenSig(seq, at, pkg, lines, f)

    @Test fun stopWordsActAtOnce() {
        assertTrue(LiveLoop.isStop("stop"))
        assertTrue(LiveLoop.isStop("Para"))
        assertTrue(LiveLoop.isStop("cancel it"))
        assertTrue(LiveLoop.isStop("espera"))
        assertFalse(LiveLoop.isStop("open chrome"))
        assertFalse(LiveLoop.isStop("para que sirve esto y lo otro"))
        assertTrue(LiveLoop.hear("stop") is LiveLoop.Heard.Stop)
    }

    @Test fun correctionsDropTheLeadWords() {
        assertEquals("open Chrome", LiveLoop.correctionText("No, open Chrome"))
        assertEquals("open WhatsApp", LiveLoop.correctionText("actually open WhatsApp"))
        assertEquals("abre Chrome", LiveLoop.correctionText("mejor abre Chrome"))
        assertEquals("open Chrome", LiveLoop.correctionText("no no, wait, open Chrome"))
        assertEquals("open Chrome", LiveLoop.correctionText("open Chrome"))
        assertEquals(LiveLoop.Heard.Redirect("tap Ana"), LiveLoop.hear("no, tap Ana"))
        assertNull(LiveLoop.hear(""))
    }

    @Test fun resumeSkipsOnlyStepsAlreadyDoneTheSameWay() {
        val done = listOf("Open \"WhatsApp\"")
        assertEquals(1, LiveLoop.resumeIndex(done, listOf("Open \"WhatsApp\"", "Tap \"Ana\"")))
        assertEquals(0, LiveLoop.resumeIndex(done, listOf("Open \"Chrome\"")))
        assertEquals(0, LiveLoop.resumeIndex(emptyList(), listOf("Open \"Chrome\"")))
        assertEquals(0, LiveLoop.resumeIndex(listOf("a", "b"), listOf("a", "c")))
    }

    @Test fun partialThatGrewIsTheSameTask() {
        assertTrue(LiveLoop.extends("open whatsapp", "Open WhatsApp, tap Ana"))
        assertFalse(LiveLoop.extends("open whatsapp", "open chrome"))
    }

    @Test fun staleScreenNeverVerifies() {
        val before = sig(5, 1000, lines = listOf("old"))
        val stale = sig(5, 900, lines = listOf("new"))
        assertEquals(Verdict.NOT_YET, LiveLoop.verify(Expect.ScreenChanges, before, stale, 1000))
        val fresh = sig(7, 1200, lines = listOf("new"))
        assertEquals(Verdict.VERIFIED, LiveLoop.verify(Expect.ScreenChanges, before, fresh, 1000))
        val same = sig(7, 1200, lines = listOf("old"))
        assertEquals(Verdict.NOT_YET, LiveLoop.verify(Expect.ScreenChanges, before, same, 1000))
    }

    @Test fun eachActionHasItsOwnCheck() {
        val b = sig(1, 10, pkg = "launcher")
        assertEquals(Verdict.VERIFIED, LiveLoop.verify(Expect.AppInFront("chrome"), b, sig(2, 20, pkg = "chrome"), 15))
        assertEquals(Verdict.NOT_YET, LiveLoop.verify(Expect.AppInFront("chrome"), b, sig(2, 20, pkg = "launcher"), 15))
        assertEquals(Verdict.VERIFIED, LiveLoop.verify(Expect.FieldHas("hola"), b, sig(2, 20, f = "hola"), 15))
        assertEquals(Verdict.NOT_YET, LiveLoop.verify(Expect.FieldHas("hola"), b, sig(2, 20, f = ""), 15))
        assertEquals(Verdict.VERIFIED, LiveLoop.verify(Expect.Nothing, b, b, 15))
        assertTrue(LiveLoop.expect(Step.Type("hi", null)) is Expect.FieldHas)
        assertTrue(LiveLoop.expect(Step.Open("Chrome"), "com.android.chrome") is Expect.AppInFront)
    }

    @Test fun retriesAreBoundedAndSafe() {
        assertTrue(LiveLoop.retryable(Step.Tap("Next"), risky = false))
        assertFalse(LiveLoop.retryable(Step.Tap("Send"), risky = true))
        assertFalse(LiveLoop.retryable(Step.Back, risky = false))
        assertFalse(LiveLoop.retryable(Step.Home, risky = false))
        assertTrue(LiveLoop.retryable(Step.Type("x", null), risky = false))
        assertEquals(1, LiveLoop.MAX_RETRIES)
    }

    @Test fun taskStateKeepsIntendedSentAndVerifiedApart() {
        val t = LiveTask("open chrome")
        val r = t.record("Open \"chrome\"", 1)
        assertEquals("intended", r.state())
        r.sent = true
        assertEquals("sent, not verified", r.state())
        assertTrue(t.verifiedSteps(0).isEmpty())
        r.verified = true
        assertEquals(listOf("Open \"chrome\""), t.verifiedSteps(0))
        assertEquals(1, t.redirect("open whatsapp"))
        assertEquals("open whatsapp", t.takeRedirect())
        assertNull(t.takeRedirect())
        assertEquals("open whatsapp", t.objective)
        assertEquals(2, t.instructions.size)
    }

    @Test fun bargeInIgnoresItsOwnVoiceAndClicks() {
        val said = "Searching Google for penguins."
        assertFalse(LiveLoop.isBargeIn("searching google", said))
        assertFalse(LiveLoop.isBargeIn("uh", said))
        assertTrue(LiveLoop.isBargeIn("no open chrome", said))
        assertTrue(LiveLoop.isBargeIn("stop", said))
    }

    @Test fun pillUsesIconsNotSentences() {
        assertEquals("👆", LiveLoop.icon(Step.Tap("OK")))
        assertEquals("🚀", LiveLoop.icon(Step.Open("Chrome")))
        assertTrue(LiveLoop.short(Step.Tap("a very long label that goes on and on")).length <= 18)
    }

    @Test fun watchAndActRecoveryPolicyIsSafeAndBounded() {
        assertTrue(LiveLoop.canReplan(Step.Tap("Send"), risky = false))
        assertFalse(LiveLoop.canReplan(Step.Tap("Send"), risky = true))
        assertTrue(LiveLoop.canReplan(Step.Type("hi", null), risky = false))
        assertFalse(LiveLoop.canReplan(Step.Back, risky = false))

        val failedTap = Step.Tap("Settings")
        val tried = setOf(failedTap.describe(), Step.Scroll(true).describe())
        val filtered = LiveLoop.filterRecoverySteps(
            failed = failedTap,
            candidates = listOf(Step.Scroll(true), Step.Tap("Ajustes"), Step.Home, Step.Tap("Wi-Fi"), Step.Back),
            tried = tried,
            maxSteps = 2,
        )
        assertEquals(listOf(Step.Tap("Ajustes"), Step.Tap("Wi-Fi")), filtered)

        assertTrue(LiveLoop.shouldRetryOriginalAfterRecovery(failedTap, listOf(Step.Scroll(true))))
        assertFalse(LiveLoop.shouldRetryOriginalAfterRecovery(failedTap, listOf(Step.Tap("Ajustes"))))
        assertTrue(LiveLoop.shouldRetryOriginalAfterRecovery(Step.Type("hi", null), listOf(Step.Tap("Message"))))
    }
}
