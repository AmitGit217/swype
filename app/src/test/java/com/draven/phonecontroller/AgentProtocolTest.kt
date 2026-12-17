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
}
