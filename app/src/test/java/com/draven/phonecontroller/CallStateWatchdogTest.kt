package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallStateWatchdogTest {
    @Test
    fun thinkingStallTriggersAfterBudget() {
        val w = CallStateWatchdog(thinkingMaxMs = 15_000L)
        w.enter(CallStateWatchdog.Phase.THINKING, 1_000L)
        assertNull(w.checkStall(15_999L))
        val stall = w.checkStall(16_000L)
        assertNotNull(stall)
        assertEquals(CallStateWatchdog.Phase.THINKING, stall!!.phase)
        assertTrue(stall.reason.contains("thinking"))
    }

    @Test
    fun speakingProgressResetsSilenceStallButRespectsMaxCap() {
        val w = CallStateWatchdog(speakingMaxMs = 35_000L, speakingStallMs = 12_000L)
        w.enter(CallStateWatchdog.Phase.SPEAKING, 0L)
        w.noteProgress(10_000L)
        assertNull(w.checkStall(21_999L))
        // Silence stall after 12s without audio progress
        val stall = w.checkStall(22_000L)
        assertNotNull(stall)
        assertEquals(CallStateWatchdog.Phase.SPEAKING, stall!!.phase)

        // Even with continuous progress, hard 35s max cap still fires
        w.enter(CallStateWatchdog.Phase.SPEAKING, 0L)
        w.noteProgress(30_000L)
        val hard = w.checkStall(35_000L)
        assertNotNull(hard)
        assertTrue(hard!!.reason.contains("max"))
    }

    @Test
    fun actingStallTriggersAndRecoveryResetsState() {
        val w = CallStateWatchdog(actingMaxMs = 90_000L)
        w.enter(CallStateWatchdog.Phase.ACTING, 5_000L)
        assertNull(w.checkStall(94_999L))
        assertNotNull(w.checkStall(95_000L))

        w.markRecovered(95_000L, CallStateWatchdog.Phase.LISTENING, countAsRecovery = true)
        assertEquals(CallStateWatchdog.Phase.LISTENING, w.phase)
        assertEquals(1, w.recoveryCount)
        assertNull(w.checkStall(200_000L))
    }

    @Test
    fun orbTapInterruptResetsWithoutCountingAsStallRecovery() {
        val w = CallStateWatchdog()
        w.enter(CallStateWatchdog.Phase.THINKING, 1_000L)
        w.noteDuck(true, 1_200L)
        w.markRecovered(2_000L, CallStateWatchdog.Phase.LISTENING, countAsRecovery = false)
        assertEquals(CallStateWatchdog.Phase.LISTENING, w.phase)
        assertEquals(0, w.recoveryCount)
        assertEquals(0L, w.duckedAtMs)
    }

    @Test
    fun autoUnduckExpiresAfterBudget() {
        val w = CallStateWatchdog(duckMaxMs = 1_500L)
        assertFalse(w.checkDuckExpiry(1_000L))
        w.noteDuck(true, 1_000L)
        assertFalse(w.checkDuckExpiry(2_499L))
        assertTrue(w.checkDuckExpiry(2_500L))
        assertFalse(w.checkDuckExpiry(3_000L))
    }

    @Test
    fun phaseFromLabelMapsAllCallStates() {
        assertEquals(CallStateWatchdog.Phase.LISTENING, CallStateWatchdog.phaseFromLabel("Listening"))
        assertEquals(CallStateWatchdog.Phase.SPEAKING, CallStateWatchdog.phaseFromLabel("Speaking"))
        assertEquals(CallStateWatchdog.Phase.THINKING, CallStateWatchdog.phaseFromLabel("Thinking"))
        assertEquals(CallStateWatchdog.Phase.ACTING, CallStateWatchdog.phaseFromLabel("Working"))
        assertEquals(CallStateWatchdog.Phase.ACTING, CallStateWatchdog.phaseFromLabel("Changing course"))
        assertEquals(CallStateWatchdog.Phase.IDLE, CallStateWatchdog.phaseFromLabel("…"))
    }

    @Test
    fun kokoroPackAndSpeakerConstantsMatchRelease() {
        assertEquals("kokoro", ModelPacks.KOKORO.id)
        assertEquals("https://github.com/AmitGit217/swype/releases/download/models-v2/swype-kokoro-fp32-v1.zip", ModelPacks.KOKORO.url)
        assertEquals(328_392_776L, ModelPacks.KOKORO.bytes)
        assertEquals("deb9d423ae403d40fd740a52239782e2e02ad5e86a1605e81cfaa90fcb9998d7", ModelPacks.KOKORO.sha256)
        assertEquals(3, VoiceModels.kokoroSpeaker("en"))
        assertEquals(28, VoiceModels.kokoroSpeaker("es"))
        assertFalse(ModelPacks.ALL.contains(ModelPacks.KOKORO))
        assertTrue(ModelPacks.OPTIONAL.contains(ModelPacks.KOKORO))
    }
}
