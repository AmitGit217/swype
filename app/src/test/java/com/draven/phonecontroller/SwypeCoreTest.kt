package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SwypeCoreTest {

    @Test
    fun parseActionMatchesKotlinFallbackOnJvm() {
        val tap = SwypeCore.parseAction("""{"action":"tap","index":4,"label":"Send"}""")
        assertEquals(AgentAction.Tap(4, "Send"), tap)
        val back = AgentProtocol.parse("""{"action":"back"}""")
        assertEquals(AgentAction.Back, back)
    }

    @Test
    fun validatePlanAcceptsValidMultiStepPlan() {
        val plan = """{"steps":[{"action":"tap","index":2},{"action":"type","index":2,"text":"hello"},{"action":"done","answer":"sent"}]}"""
        val res = SwypeCore.validatePlan(plan, screenLen = 10)
        assertTrue(res.ok)
        assertEquals(3, res.steps.size)
        assertEquals(AgentAction.Tap(2, null), res.steps[0])
        assertEquals(AgentAction.Type(2, "hello"), res.steps[1])
        assertEquals(AgentAction.Done("sent"), res.steps[2])
    }

    @Test
    fun validatePlanRejectsUnsafeOrLoosePlans() {
        assertFalse(SwypeCore.validatePlan("""Sure! {"action":"back"}""").ok)
        assertFalse(SwypeCore.validatePlan("""{"action":"tap","index":15}""", screenLen = 10).ok)
        assertFalse(SwypeCore.validatePlan("""{"action":"tap","index":1,"extra":true}""", screenLen = 10).ok)
        assertFalse(SwypeCore.validatePlan("""[{"action":"done","answer":"hi"},{"action":"back"}]""").ok)
        val tooLong = (1..21).joinToString(prefix = "[", postfix = "]") { """{"action":"back"}""" }
        assertFalse(SwypeCore.validatePlan(tooLong).ok)
    }

    @Test
    fun decodesRustFfiJsonContracts() {
        val action = SwypeCore.decodeActionJson("""{"action":"open","app":"WhatsApp","describe":"Open WhatsApp"}""")
        assertEquals(AgentAction.Open("WhatsApp"), action)

        val plan = SwypeCore.decodePlanCheckJson(
            """{"ok":true,"steps":[{"action":"scroll","direction":"down"},{"action":"done","answer":"ok"}],"errors":[]}"""
        )
        assertNotNull(plan)
        assertTrue(plan!!.ok)
        assertEquals(2, plan.steps.size)

        val pruned = SwypeCore.decodePrunedScreenJson(
            """{"kept":[{"index":0,"orig":3,"kind":"btn","label":"Send","score":120}],"map":[3],"text":"[0] btn Send\n","stats":{"input":12,"kept":1}}"""
        )
        assertNotNull(pruned)
        assertEquals(listOf(3), pruned!!.indexMap)
        assertEquals(12, pruned.inputCount)
        assertEquals(1, pruned.keptCount)

        val rel = SwypeCore.decodeReleaseJson(
            """{"version":"0.3.18","apkUrl":"https://github.com/AmitGit217/swype/releases/download/v0.3.18/Swype-0.3.18.apk","apkName":"Swype-0.3.18.apk","size":22500000,"newer":true}"""
        )
        assertNotNull(rel)
        assertEquals(UpdateChecker.Version(0, 3, 18), rel!!.version)
        assertNull(SwypeCore.decodeReleaseJson("null"))
    }

    @Test
    fun sha256MatchesStandardVectors() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", SwypeCore.sha256Hex(""))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", SwypeCore.sha256Hex("abc"))
    }

    @Test
    fun updateCheckerDelegatesCleanly() {
        assertEquals(UpdateChecker.Version(0, 3, 18), SwypeCore.parseVersion("v0.3.18"))
        assertNull(SwypeCore.parseVersion("models-v1"))
    }
}
