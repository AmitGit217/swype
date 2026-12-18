package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentProtocolTest {
    @Test fun parsesActions() {
        assertEquals(AgentAction.Tap(3, null), AgentProtocol.parse("{\"action\":\"tap\",\"index\":3}"))
        assertEquals(AgentAction.Type(5, "hola"), AgentProtocol.parse("Sure! {\"action\":\"type\",\"index\":5,\"text\":\"hola\"}"))
        assertEquals(AgentAction.Scroll(false), AgentProtocol.parse("{\"action\":\"scroll\",\"direction\":\"up\"}"))
        assertEquals(AgentAction.Back, AgentProtocol.parse("{\"action\":\"back\"}"))
        assertEquals(AgentAction.Open("Maps"), AgentProtocol.parse("```json\n{\"action\":\"open\",\"app\":\"Maps\"}\n```"))
        assertEquals(AgentAction.Done("Sent"), AgentProtocol.parse("{\"action\":\"done\",\"answer\":\"Sent\"}"))
        assertEquals(AgentAction.Wait(30), AgentProtocol.parse("{\"action\":\"wait\",\"seconds\":99}"))
    }
    @Test fun rejectsGarbage() {
        assertTrue(AgentProtocol.parse("no idea") is AgentAction.Invalid)
        assertTrue(AgentProtocol.parse("{\"action\":\"fly\"}") is AgentAction.Invalid)
        assertTrue(AgentProtocol.parse("{\"action\":\"tap\"}") is AgentAction.Invalid)
    }
    @Test fun promptHasTaskAndScreen() {
        val p = AgentProtocol.userPrompt("say hi", "[0] button \"Send\"", listOf("Tap [1] → ok"))
        assertTrue(p.contains("say hi") && p.contains("[0] button") && p.contains("Tap [1]"))
    }

    @Test fun parsePlanValidatesMultiStepAndEnforcesBounds() {
        val multi = AgentProtocol.parsePlan(
            """[{"action":"type","index":1,"text":"hola"},{"action":"tap","index":2}]""",
            screenLen = 5,
        )
        assertTrue(multi.ok)
        assertEquals(2, multi.steps.size)
        assertEquals(AgentAction.Type(1, "hola"), multi.steps[0])
        assertEquals(AgentAction.Tap(2, null), multi.steps[1])

        // Out-of-bounds index must fail
        val oob = AgentProtocol.parsePlan("""{"action":"tap","index":9}""", screenLen = 5)
        assertTrue(!oob.ok)

        // Prose-wrapped single action still works when index is in bounds, but fails when out of bounds
        val chattyOk = AgentProtocol.parsePlan("""Sure! {"action":"tap","index":3}""", screenLen = 5)
        assertTrue(chattyOk.ok)
        assertEquals(listOf(AgentAction.Tap(3, null)), chattyOk.steps)

        val chattyOob = AgentProtocol.parsePlan("""Sure! {"action":"tap","index":8}""", screenLen = 5)
        assertTrue(!chattyOob.ok)
    }
}
