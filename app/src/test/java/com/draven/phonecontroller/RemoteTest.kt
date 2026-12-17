package com.draven.phonecontroller

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteTest {
    private val code = "0123456789abcdef0123456789abcdef"

    @Test fun topicsMatchTheAgentTool() {
        // Same values tools/swype.py computes for this code.
        assertEquals("swype-3b1eea4153383c6ede01ba9863e946a8", RelayCrypto.commandTopic(code))
        assertEquals("swype-dfe2697b06b2c22ae504fedd30b8dccc", RelayCrypto.replyTopic(code))
    }

    @Test fun opensWhatThePythonAgentSealed() {
        val fromPython = "AAECAwQFBgcICQoLUzt9vcM6UOO1DN/IyJ4jBfMi4T7zPFvG2W3bV56cHoiNnlZTTvm16zxsG8gKbNvsdOVtdwUT+Tw="
        assertEquals("{\"hello\":\"mundo ñ\"}", RelayCrypto.open(code, fromPython))
    }

    @Test fun sealRoundTripAndWrongCodeFails() {
        val s = RelayCrypto.seal(code, "screen text")
        assertEquals("screen text", RelayCrypto.open(code, s))
        assertNull(RelayCrypto.open("ffffffffffffffffffffffffffffffff", s))
        val tampered = s.substring(0, 20) + (if (s[20] == 'A') 'B' else 'A') + s.substring(21)
        assertNull(RelayCrypto.open(code, tampered))
    }

    @Test fun bigMessagesSplitAndReassemble() {
        val big = (1..3000).joinToString("\n") { "[" + it + "] button \"" + java.util.UUID.randomUUID() + "\"" }
        val f = RelayCrypto.frames("m1", RelayCrypto.seal(code, big))
        assertTrue(f.size > 1 && f.all { it.length <= RelayCrypto.CHUNK + 40 })
        val asm = FrameAssembler()
        var out: String? = null
        for (x in f.reversed()) out = asm.add(x) ?: out
        assertEquals(big, RelayCrypto.open(code, out!!))
        assertNull(FrameAssembler().add("garbage"))
    }

    @Test fun protocolRefusesStaleUnknownAndReplayed() {
        val now = 1_000_000_000L
        val ok = RemoteProtocol.parse(RemoteProtocol.request("a1", "observe", ts = now), now)
        assertTrue(ok is RemoteProtocol.Request)
        assertEquals("stale or future command", RemoteProtocol.parse(RemoteProtocol.request("a2", "observe", ts = now - 600_000), now))
        assertTrue(RemoteProtocol.parse(RemoteProtocol.request("a3", "format_phone", ts = now), now) is String)
        assertTrue(RemoteProtocol.parse("not json", now) is String)
        val run = RemoteProtocol.parse(RemoteProtocol.request("a4", "run_task", JSONObject().put("task", "open Maps"), now), now) as RemoteProtocol.Request
        assertEquals("open Maps", run.args.getString("task"))
        val g = ReplayGuard()
        assertTrue(g.firstTime("x"))
        assertFalse(g.firstTime("x"))
    }

    /**
     * Live relay check, skipped unless SWYPE_LIVE_CODE is set. Runs the real RemoteLink as a fake phone
     * (fake screen, no Android) until it receives stop_task or 150 s pass.
     */
    @Test fun liveRelayAsFakePhone() {
        val live = System.getenv("SWYPE_LIVE_CODE") ?: return
        val relay = System.getenv("SWYPE_RELAY") ?: Prefs.DEFAULT_RELAY
        val seen = java.util.Collections.synchronizedList(ArrayList<String>())
        val done = java.util.concurrent.CountDownLatch(1)
        var tasks = 0
        val link = RemoteLink(relay, live, { req ->
            seen.add(req.tool)
            println("fake phone (Kotlin RemoteLink) got " + req.tool)
            when (req.tool) {
                "observe" -> JSONObject().put("app", "com.whatsapp").put("busy", false)
                    .put("screen", (0..600).joinToString("\n") { "[" + it + "] text \"row " + it + "\"" })
                "run_task" -> { tasks++; JSONObject().put("accepted", true).put("task_number", tasks) }
                "task_status" -> JSONObject().put("busy", false).put("task_number", tasks).put("result", "✓ Done").put("waiting_for_user_confirm", false)
                "stop_task" -> { done.countDown(); JSONObject().put("stopped", true) }
                else -> JSONObject().put("app", "Swype (Kotlin test)").put("controller", true)
            }
        }, { println("relay state: " + it) })
        link.start()
        val finished = done.await(150, java.util.concurrent.TimeUnit.SECONDS)
        Thread.sleep(3000) // let the last reply go out
        link.shutdown()
        println("fake phone saw: " + seen)
        assertTrue("never got stop_task; saw " + seen, finished)
    }

    /**
     * Interop with tools/swype.py's live session, skipped unless SWYPE_INTEROP_CODE is set (run by
     * tools/tests/interop_kotlin.py). The real RemoteLink plays the phone: it dials the direct WebSocket
     * the bot offers, answers act with a new screen, and pushes typing events by itself.
     */
    @Test fun liveSessionInteropAsFakePhone() {
        val code = System.getenv("SWYPE_INTEROP_CODE") ?: return
        val relay = System.getenv("SWYPE_RELAY") ?: return
        val done = java.util.concurrent.CountDownLatch(1)
        val links = arrayOfNulls<RemoteLink>(1)
        var lines = listOf("[0] clickable \"WhatsApp\"")
        val link = RemoteLink(relay, code, { req ->
            println("kotlin phone got " + req.tool + " bot_name=" + req.args.optString("bot_name"))
            when (req.tool) {
                "watch" -> {
                    links[0]!!.connectDirect(req.args.optString("direct", "").ifBlank { null })
                    JSONObject().put("watching", true).put("app", "com.sec.android.app.launcher").put("lines", org.json.JSONArray(lines))
                }
                "act" -> {
                    lines = listOf("[0] button \"Search\"", "[1] field \"\"")
                    Thread {
                        Thread.sleep(200)
                        for (t in listOf("Ho", "Hola", "Hola mamá")) {
                            val d = ScreenDiff.diff("com.whatsapp", lines, "com.whatsapp", listOf(lines[0], "[1] field \"" + t + "\""))!!
                            lines = listOf(lines[0], "[1] field \"" + t + "\"")
                            links[0]!!.event("screen", d.put("typing", t))
                            Thread.sleep(100)
                        }
                    }.start()
                    JSONObject().put("ok", true).put("app", "com.whatsapp").put("lines", org.json.JSONArray(lines))
                }
                "unwatch" -> { done.countDown(); JSONObject().put("watching", false) }
                else -> JSONObject().put("app", "Swype (Kotlin interop)").put("direct", links[0]!!.directUp)
            }
        }, { println("relay state: " + it) }, { println("direct link: " + it) })
        links[0] = link
        link.start()
        val token = System.getenv("SWYPE_INTEROP_TOKEN")
        if (token != null) {
            val r = PairBootstrap.run(relay, token, 30_000)
            println("kotlin pair result: " + (r?.let { "code_sha=" + RelayCrypto.hexSha(it.first).take(12) + " bot=" + it.second } ?: "none"))
        }
        val hostToken = System.getenv("SWYPE_INTEROP_HOST_TOKEN")
        if (hostToken != null) {
            val r = PairBootstrap.host(relay, hostToken, System.currentTimeMillis() / 1000 - 30, 40_000)
            println("kotlin host result: " + (r?.let { "code_sha=" + RelayCrypto.hexSha(it.first).take(12) + " bot=" + it.second } ?: "none"))
        }
        val finished = done.await(90, java.util.concurrent.TimeUnit.SECONDS)
        Thread.sleep(1500)
        link.shutdown()
        assertTrue("never got unwatch", finished)
    }
}
