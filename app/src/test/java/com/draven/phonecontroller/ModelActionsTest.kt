package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.draven.phonecontroller.ModelActions.Decision

class ModelActionsTest {
    private fun act(raw: String): Decision.Act {
        val d = ModelActions.parse(raw)
        assertTrue(raw + " -> " + d, d is Decision.Act)
        val a = d as Decision.Act
        val back = Planner.plan(a.script)
        assertTrue(a.script, back.none { it is Step.NeedsModel })
        assertEquals(a.script, a.steps, back)
        return a
    }

    @Test fun everyKeyword() {
        assertEquals(listOf(Step.Open("Instagram")), act("OPEN Instagram").steps)
        assertEquals(listOf(Step.Scroll(true)), act("SCROLL").steps)
        assertEquals(listOf(Step.Scroll(true)), act("SCROLL DOWN").steps)
        assertEquals(listOf(Step.Scroll(false)), act("SCROLL UP").steps)
        val os = act("OPEN_SCROLL Instagram")
        assertEquals(listOf(Step.Open("Instagram"), Step.Scroll(true)), os.steps)
        assertEquals("open Instagram, scroll down", os.script)
        assertEquals(listOf(Step.Tap("Wi-Fi")), act("TAP Wi-Fi").steps)
        assertEquals(listOf(Step.Type("hello there", null)), act("TYPE hello there").steps)
        assertEquals(listOf(Step.Back), act("BACK").steps)
        assertEquals(listOf(Step.Home), act("HOME").steps)
        assertEquals(listOf(Step.Search("penguins", false)), act("SEARCH penguins").steps)
        assertEquals(listOf(Step.Search("flamenco", false, "YouTube")), act("SEARCH flamenco IN YouTube").steps)
        assertEquals(listOf(Step.Search("flamenco", false, "YouTube")), act("search flamenco in youtube").steps)
        assertEquals(listOf(Step.Search("restaurants in Madrid", false)), act("search restaurants in Madrid").steps)
        assertEquals(listOf(Step.Search("cats", true)), act("SEARCH cats IN Chrome").steps)
        assertEquals(Decision.Screen, ModelActions.parse("SCREEN"))
        assertEquals(Decision.Big("send a WhatsApp to mom saying hi"), ModelActions.parse("BIG send a WhatsApp to mom saying hi"))
        assertEquals(Decision.Big(""), ModelActions.parse("BIG"))
    }

    @Test fun robustToFormatting() {
        assertEquals(listOf(Step.Open("WhatsApp")), act("Action: OPEN WhatsApp").steps)
        assertEquals(listOf(Step.Open("whatsapp")), act("\"open whatsapp.\"").steps)
        assertEquals(listOf(Step.Open("WhatsApp")), act("`OPEN WhatsApp`").steps)
        assertEquals(listOf(Step.Back), act("back.").steps)
        assertEquals(listOf(Step.Home), act("Home!").steps)
        assertEquals(listOf(Step.Open("Instagram"), Step.Scroll(true)), act("<think>the user wants to scroll</think>\nOPEN_SCROLL Instagram").steps)
        assertEquals(listOf(Step.Open("instagram"), Step.Scroll(true)), act("open scroll instagram").steps)
        assertEquals(listOf(Step.Open("Instagram"), Step.Scroll(true)), act("SCROLL Instagram").steps)
        assertEquals(Decision.Screen, ModelActions.parse("screen."))
        assertEquals(Decision.Screen, ModelActions.parse("Action: SCREEN"))
        assertEquals(Decision.Big("write a poem for my wife"), ModelActions.parse("big: write a poem for my wife"))
        assertEquals(listOf(Step.Open("Ajustes")), act("OPEN Ajustes").steps)
        assertEquals(listOf(Step.Open("Tom and Jerry")), act("OPEN Tom and Jerry").steps)
        assertEquals(listOf(Step.Tap("Save, then exit")), act("TAP Save, then exit").steps)
        assertEquals(listOf(Step.Type("hola, ¿qué tal?", null)), act("TYPE \"hola, ¿qué tal?\"").steps)
    }

    @Test fun multiLineTakesTheFirstActionLine() {
        assertEquals(listOf(Step.Open("YouTube")), act("Sure!\nOPEN YouTube\nSCROLL DOWN").steps)
        assertEquals(listOf(Step.Back), act("1. BACK\n2. HOME").steps)
    }

    @Test fun plainRepliesAndGarbageAreSaid() {
        assertEquals(Decision.Say("I'm good, thanks. How about you?"), ModelActions.parse("I'm good, thanks. How about you?"))
        assertEquals(Decision.Say("Hola, ¿qué tal?"), ModelActions.parse("<think>x</think>Hola, ¿qué tal?"))
        assertEquals(Decision.Say("FLY to the moon"), ModelActions.parse("FLY to the moon"))
        assertEquals(Decision.Say("Back in a moment I can help."), ModelActions.parse("Back in a moment I can help."))
        assertEquals(Decision.Say("@@@"), ModelActions.parse("@@@ ###"))
        assertEquals(Decision.Say(""), ModelActions.parse(""))
        assertTrue(ModelActions.parse("Home is where the heart is.") is Decision.Say)
    }

    @Test fun parsesStructuredMultiStepJsonPlans() {
        val json = """{"steps":[{"action":"open","app":"WhatsApp"},{"action":"tap","label":"Ana"},{"action":"type","text":"hola"}]}"""
        val a = act(json)
        assertEquals(listOf(Step.Open("WhatsApp"), Step.Tap("Ana"), Step.Type("hola", null)), a.steps)

        val strSteps = act("""<think>plan it</think>{"steps":["OPEN YouTube","SEARCH flamenco IN YouTube"]}""")
        assertEquals(listOf(Step.Open("YouTube"), Step.Search("flamenco", false, "YouTube")), strSteps.steps)

        assertEquals(Decision.Screen, ModelActions.parse("""{"action":"screen"}"""))
        assertEquals(Decision.Big("book a table"), ModelActions.parse("""{"action":"big","task":"book a table"}"""))
        assertEquals(Decision.Say("All set."), ModelActions.parse("""{"say":"All set."}"""))

        val coordTap = act("""{"steps":[{"action":"tap","label":"@91%,7%"}]}""")
        assertEquals(listOf(Step.Tap("@91%,7%")), coordTap.steps)

        // Malformed or oversized (> 6 steps) JSON is rejected instead of running garbage
        val tooMany = """{"steps":["BACK","BACK","BACK","BACK","BACK","BACK","BACK"]}"""
        assertTrue(ModelActions.parseJson(tooMany) == null)
        assertTrue(ModelActions.parseJson("""{"steps":[{"action":"delete_everything"}]}""") == null)
    }
}
