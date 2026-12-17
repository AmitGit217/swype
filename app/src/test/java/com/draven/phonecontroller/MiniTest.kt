package com.draven.phonecontroller

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniTest {
    private val mom = Skill("call mom", listOf("call mom", "llama a mamá"), "open WhatsApp, tap \"Mamá\", tap \"Llamada de voz\"")

    @Test fun skillMatchesForgivingly() {
        assertEquals(mom, MiniMatch.best("Call Mom please", listOf(mom)))
        assertEquals(mom, MiniMatch.best("llama a mama", listOf(mom)))
        assertNull(MiniMatch.best("call the bank", listOf(mom)))
        assertNull(MiniMatch.best("book a table for two", listOf(mom)))
    }

    @Test fun brainUsesSkillThenPlannerThenHandsBack() {
        val a = MiniBrains.plan("call mom", listOf(mom))
        assertTrue(a is MiniPlan.Run && a.via == "skill:call mom" && a.script == mom.steps)
        val b = MiniBrains.plan("open WhatsApp, tap Search", emptyList())
        assertTrue(b is MiniPlan.Run && b.via == "planner")
        assertTrue(MiniBrains.plan("book me a table for two tonight", emptyList()) is MiniPlan.ForBot)
    }

    @Test fun extraBrainCanBeAddedLater() {
        val fake = object : MiniBrain {
            override val label = "on-device-model"
            override fun plan(task: String, skills: List<Skill>) = MiniPlan.Run("open Maps", label)
        }
        val p = MiniBrains.plan("plan my weekend trip", emptyList(), listOf(RuleBrain, fake))
        assertEquals(MiniPlan.Run("open Maps", "on-device-model"), p)
    }

    @Test fun skillsMustRunOffline() {
        assertNull(Skill.check(mom.steps))
        assertNotNull(Skill.check("open WhatsApp, reply nicely to everyone"))
        assertNull(Skill.fromJson(JSONObject().put("name", "x")))
        val back = MiniQueue.parseSkills(MiniQueue.skillsJson(listOf(mom)))
        assertEquals("call mom", back.single().name)
        assertTrue(back.single().phrases.contains("llama a mamá"))
    }

    @Test fun handoffQueueAndRepeat() {
        val now = 1_000_000L
        var n = 0
        val j1 = MiniQueue.fromHandoff(JSONObject().put("task", "open Chrome"), now) { "id" + (++n) } as Job
        val j2 = MiniQueue.fromHandoff(JSONObject().put("task", "go home").put("in_seconds", 60).put("repeat_minutes", 30), now) { "id" + (++n) } as Job
        assertEquals("repeat_minutes must be 15 or more", MiniQueue.fromHandoff(JSONObject().put("task", "x").put("repeat_minutes", 5), now) { "z" })
        assertEquals("missing task", MiniQueue.fromHandoff(JSONObject(), now) { "z" })
        var q = MiniQueue.add(MiniQueue.add(emptyList(), j1), j2)
        assertEquals("id1", MiniQueue.next(q, now)?.id)
        q = MiniQueue.finish(q, "id1", true, "✓ Done", now)
        assertNull(MiniQueue.next(q, now))            // j2 is not due yet
        assertEquals("id2", MiniQueue.next(q, now + 60_000)?.id)
        q = MiniQueue.finish(q, "id2", true, "✓ Done", now + 61_000)
        val again = q.first { it.id == "id2" }
        assertEquals(Job.QUEUED, again.status)        // repeating job goes back in the queue
        assertEquals(now + 61_000 + 30 * 60_000L, again.runAt)
        assertEquals(q, MiniQueue.parse(MiniQueue.toJson(q)))
    }

    @Test fun queueStaysBounded() {
        var q = emptyList<Job>()
        for (i in 0 until 100) q = MiniQueue.add(q, Job("j$i", "go home", "bot", Job.DONE, "", i.toLong(), 0, 0))
        assertEquals(MiniQueue.MAX, q.size)
        assertEquals("j99", q.last().id)
    }

    @Test fun callButtonOnGrokChat() {
        val labels = listOf("Nuevo chat", "Ajustes", "Iniciar un chat de voz", "Enviar", "Detener chat de voz")
        val click = listOf(true, true, true, true, true)
        assertEquals(2, CallButton.pick(labels, click))
        assertEquals(1, CallButton.pick(listOf("Send", "Start voice chat"), listOf(true, true)))
        assertEquals(-1, CallButton.pick(listOf("Mute", "Hang up", "End voice chat"), listOf(true, true, true)))
        // Prefers a clickable match.
        assertEquals(1, CallButton.pick(listOf("Voice chat", "Voice chat"), listOf(false, true)))
    }

    @Test fun phoneHostLinkIsNotAdoptedByThePhoneItself() {
        val link = PairBootstrap.hostLink("ab".repeat(16), "https://ntfy.sh")
        assertTrue(link.startsWith("swype://pair?t=") && link.contains("from=phone") && !link.contains("r="))
        assertTrue(PairBootstrap.hostLink("ab".repeat(16), "https://relay.example").contains("r=https%3A%2F%2Frelay.example"))
    }
}
