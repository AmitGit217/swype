package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SwypeTileLogicTest {

    @Test fun setupNeededWhenControllerOff() {
        val spec = SwypeTileLogic.evaluate(
            SwypeTileLogic.Snapshot(controllerOn = false, taskBusy = false, callOpen = false, wakeRunning = false)
        )
        assertEquals(SwypeTileLogic.Mode.SETUP_NEEDED, spec.mode)
        assertEquals(SwypeTileLogic.STATE_INACTIVE, spec.tileState)
        assertEquals("Swype", spec.label)
        assertEquals("Setup", spec.subtitle)
        assertEquals(SwypeTileLogic.Action.OPEN_SETUP, spec.onTap)
    }

    @Test fun readyWhenControllerOnAndIdle() {
        val spec = SwypeTileLogic.evaluate(
            SwypeTileLogic.Snapshot(controllerOn = true, taskBusy = false, callOpen = false, wakeRunning = false)
        )
        assertEquals(SwypeTileLogic.Mode.READY, spec.mode)
        assertEquals(SwypeTileLogic.STATE_INACTIVE, spec.tileState)
        assertEquals("Ready", spec.subtitle)
        assertEquals(SwypeTileLogic.Action.LAUNCH_CALL, spec.onTap)
    }

    @Test fun activeWhenWakeRunningAndIdle() {
        val spec = SwypeTileLogic.evaluate(
            SwypeTileLogic.Snapshot(controllerOn = true, taskBusy = false, callOpen = false, wakeRunning = true)
        )
        assertEquals(SwypeTileLogic.Mode.READY, spec.mode)
        assertEquals(SwypeTileLogic.STATE_ACTIVE, spec.tileState)
        assertEquals("Wake on", spec.subtitle)
        assertEquals(SwypeTileLogic.Action.LAUNCH_CALL, spec.onTap)
    }

    @Test fun listeningWhenCallOpen() {
        val spec = SwypeTileLogic.evaluate(
            SwypeTileLogic.Snapshot(controllerOn = true, taskBusy = false, callOpen = true, wakeRunning = false)
        )
        assertEquals(SwypeTileLogic.Mode.LISTENING, spec.mode)
        assertEquals(SwypeTileLogic.STATE_ACTIVE, spec.tileState)
        assertEquals("Listening", spec.subtitle)
        assertEquals(SwypeTileLogic.Action.LAUNCH_CALL, spec.onTap)
    }

    @Test fun runningTakesPriorityOverCallAndStopsOnTap() {
        val spec = SwypeTileLogic.evaluate(
            SwypeTileLogic.Snapshot(controllerOn = true, taskBusy = true, callOpen = true, wakeRunning = true)
        )
        assertEquals(SwypeTileLogic.Mode.RUNNING, spec.mode)
        assertEquals(SwypeTileLogic.STATE_ACTIVE, spec.tileState)
        assertEquals("Running", spec.subtitle)
        assertEquals(SwypeTileLogic.Action.STOP_TASK, spec.onTap)
    }

    @Test fun subtitlesStayShortAndIconFirst() {
        val cases = listOf(
            SwypeTileLogic.Snapshot(false, false, false, false),
            SwypeTileLogic.Snapshot(true, false, false, false),
            SwypeTileLogic.Snapshot(true, false, false, true),
            SwypeTileLogic.Snapshot(true, false, true, false),
            SwypeTileLogic.Snapshot(true, true, false, false),
        )
        for (c in cases) {
            val spec = SwypeTileLogic.evaluate(c)
            assertEquals("Swype", spec.label)
            assertTrue("Subtitle too long: " + spec.subtitle, spec.subtitle.length <= 12)
            assertTrue("Content description empty", spec.contentDescription.isNotBlank())
        }
    }
}
