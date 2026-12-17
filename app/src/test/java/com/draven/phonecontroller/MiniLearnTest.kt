package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniLearnTest {
    @Test fun remembersAndCaps() {
        var p = emptyList<String>()
        for (i in 1..25) p = MiniLearn.remember(p, "do thing number word" + ('a' + i % 26) + "x".repeat(i % 3))
        assertTrue(p.size <= MiniLearn.MAX)
        p = MiniLearn.remember(p, "show my flamenco playlist")
        p = MiniLearn.remember(p, "Show my flamenco playlist!")
        assertEquals(1, p.count { MiniMatch.norm(it) == "show my flamenco playlist" })
    }

    @Test fun neverStoresSecrets() {
        for (s in listOf("my password is hunter", "the pair code", "token abc", "call 612345678", "mi contraseña"))
            assertFalse(s, MiniLearn.safe(s))
        assertEquals(emptyList<String>(), MiniLearn.remember(emptyList(), "tell me the pair code"))
        assertTrue(MiniLearn.safe("show my flamenco playlist"))
    }

    @Test fun taughtSkillGetsUsersWording() {
        val pending = listOf("pon mi lista de flamenco", "show my flamenco playlist")
        val skill = Skill("flamenco playlist", listOf("flamenco playlist"), "open YouTube")
        val (s, rest) = MiniLearn.onTaught(pending, skill)
        assertTrue(s.phrases.contains("show my flamenco playlist"))
        assertFalse(rest.contains("show my flamenco playlist"))
        assertTrue(rest.contains("pon mi lista de flamenco"))
        assertEquals(skill, MiniLearn.onTaught(listOf("book a flight"), skill).first)
    }

    @Test fun botRunBecomesSkillOnlyWhenPlannerCanRunIt() {
        val pending = listOf("show my flamenco playlist")
        val (ok, rest) = MiniLearn.onBotRan(pending, "open YouTube, tap Library", true)
        assertEquals("show my flamenco playlist", ok!!.phrases.first())
        assertTrue(rest.isEmpty())
        assertNull(MiniLearn.onBotRan(pending, "open YouTube", false).first)
        assertNull(MiniLearn.onBotRan(pending, "book me a table for two tonight", true).first)
        assertNull(MiniLearn.onBotRan(emptyList(), "open YouTube", true).first)
        // Learned skill then runs offline through the normal skill match.
        assertEquals(ok, MiniMatch.best("show my flamenco playlist", listOf(ok)))
    }
}
