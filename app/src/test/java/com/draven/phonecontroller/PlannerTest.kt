package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlannerTest {
    @Test fun chainOfCommands() {
        assertEquals(
            listOf(Step.Open("WhatsApp"), Step.Tap("Search"), Step.Type("Mom", null), Step.Tap("Mom")),
            Planner.plan("open WhatsApp, tap Search, type \"Mom\", tap Mom")
        )
    }
    @Test fun thenSplitsAndQuotesKeepCommas() {
        assertEquals(listOf(Step.Home, Step.Type("hi, there", null)), Planner.plan("home then type \"hi, there\""))
    }
    @Test fun typeInto() { assertEquals(Step.Type("flamenco", "Search"), Planner.parseOne("type \"flamenco\" into Search")) }
    @Test fun scrollBackHome() {
        assertEquals(Step.Scroll(true), Planner.parseOne("scroll down"))
        assertEquals(Step.Scroll(false), Planner.parseOne("scroll up"))
        assertEquals(Step.Scroll(true), Planner.parseOne("scroll"))
        assertEquals(Step.Back, Planner.parseOne("press back"))
        assertEquals(Step.Back, Planner.parseOne("go back"))
        assertEquals(Step.Home, Planner.parseOne("go home"))
        assertEquals(Step.Tap("home"), Planner.parseOne("tap home"))
    }
    @Test fun openWaitRead() {
        assertEquals(Step.Open("camera"), Planner.parseOne("open the camera app"))
        assertEquals(Step.Wait(3), Planner.parseOne("wait 3 seconds"))
        assertEquals(Step.ReadScreen, Planner.parseOne("read screen"))
        assertEquals(Step.ReadScreen, Planner.parseOne("lee la pantalla"))
    }
    @Test fun spanish() {
        assertEquals(listOf(Step.Open("WhatsApp"), Step.Tap("Buscar")), Planner.plan("abre WhatsApp y luego toca Buscar"))
        assertEquals(Step.Back, Planner.parseOne("atrás"))
    }
    @Test fun freeFormNeedsModel() {
        assertTrue(Planner.parseOne("book me a table for two tonight") is Step.NeedsModel)
    }
}
