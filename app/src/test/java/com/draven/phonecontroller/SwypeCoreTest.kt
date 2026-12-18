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

    @Test
    fun pruneNodesPrioritizesTaskMatchesAndMapsIndices() {
        val nodes = ArrayList<SwypeCore.PruneNode>()
        // Off-screen node should be dropped
        nodes.add(SwypeCore.PruneNode("Hidden", "", "", "", "android.widget.Button", true, false, false, false, intArrayOf(0, -100, 100, -10)))
        // Empty non-interactive node should be dropped
        nodes.add(SwypeCore.PruneNode("", "", "", "", "android.view.View", false, false, false, false, intArrayOf(0, 0, 100, 100)))
        // Duplicate static text rows
        for (i in 1..6) {
            nodes.add(SwypeCore.PruneNode("Feed item", "", "", "", "android.widget.TextView", false, false, false, false, intArrayOf(0, i * 100, 1000, i * 100 + 80)))
        }
        // Unrelated clickable rows
        for (i in 1..5) {
            nodes.add(SwypeCore.PruneNode("Row " + i, "", "", "", "android.widget.TextView", true, false, false, false, intArrayOf(0, i * 100, 1000, i * 100 + 80)))
        }
        // Target button at the end (orig index 13)
        val targetOrig = nodes.size
        nodes.add(SwypeCore.PruneNode("Send", "", "", "btn_send", "android.widget.Button", true, false, false, false, intArrayOf(800, 1800, 1000, 1900)))

        val json = SwypeCore.buildPruneInputJson(nodes, task = "tap send", limit = 4, screenW = 1080, screenH = 2340)
        assertTrue(json.contains("\"task\":\"tap send\""))

        val pruned = SwypeCore.pruneNodes(nodes, task = "tap send", limit = 4, screenW = 1080, screenH = 2340)
        assertNotNull(pruned)
        assertEquals(4, pruned!!.keptCount)
        assertTrue(pruned.text.contains("Send"))
        assertTrue(pruned.indexMap.contains(targetOrig))
        val promptIdx = pruned.indexMap.indexOf(targetOrig)
        assertEquals(targetOrig, SwypeCore.resolvePrunedIndex(pruned.indexMap, promptIdx))
        assertNull(SwypeCore.resolvePrunedIndex(pruned.indexMap, -1))
        assertNull(SwypeCore.resolvePrunedIndex(pruned.indexMap, pruned.indexMap.size))
    }
}
