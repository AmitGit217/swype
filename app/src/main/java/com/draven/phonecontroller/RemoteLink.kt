package com.draven.phonecontroller

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Remote control over the internet with no inbound port on the phone.
 *
 * The phone opens an outbound HTTPS stream to a free ntfy relay (default https://ntfy.sh), listens on a
 * random topic derived from the pair code, runs each sealed command through [handler], and posts the
 * sealed reply to a second topic. Pure JVM (no Android classes) so it can be tested off the phone.
 */
class RemoteLink(
    private val relay: String,
    private val code: String,
    private val handler: (RemoteProtocol.Request) -> JSONObject,
    private val onState: (String) -> Unit = {},
) : Thread("swype-remote") {
    @Volatile private var running = true
    @Volatile private var conn: HttpURLConnection? = null
    private val guard = ReplayGuard()
    private val base = relay.trim().trimEnd('/')
    private val cmdTopic = RelayCrypto.commandTopic(code)
    private val replyTopic = RelayCrypto.replyTopic(code)

    init { isDaemon = true }

    fun shutdown() {
        running = false
        try { conn?.disconnect() } catch (_: Exception) { }
        interrupt()
    }

    override fun run() {
        var backoff = 2000L
        var since = ((System.currentTimeMillis() / 1000) - 10).toString()
        while (running) {
            try {
                onState("connecting")
                val c = URL(base + "/" + cmdTopic + "/json?since=" + since).openConnection() as HttpURLConnection
                c.connectTimeout = 15000
                c.readTimeout = 90000 // ntfy sends a keepalive about every 45 s
                c.setRequestProperty("User-Agent", "Swype")
                conn = c
                if (c.responseCode != 200) throw RuntimeException("relay HTTP " + c.responseCode)
                onState("connected")
                backoff = 2000L
                val asm = FrameAssembler()
                BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8)).use { r ->
                    while (running) {
                        val line = r.readLine() ?: break
                        val ev = try { JSONObject(line) } catch (_: Exception) { continue }
                        if (ev.optString("event") != "message") continue
                        ev.optString("id").takeIf { it.isNotBlank() }?.let { since = it }
                        val sealed = asm.add(ev.optString("message")) ?: continue
                        val plain = RelayCrypto.open(code, sealed) ?: continue // not ours: ignore silently
                        handle(plain)
                    }
                }
            } catch (e: Exception) {
                if (!running) break
                onState("offline: " + (e.message ?: e.javaClass.simpleName).take(60))
            } finally {
                try { conn?.disconnect() } catch (_: Exception) { }
            }
            if (!running) break
            try { sleep(backoff) } catch (_: InterruptedException) { break }
            backoff = (backoff * 2).coerceAtMost(30000L)
        }
        onState("off")
    }

    private fun handle(plain: String) {
        val req = RemoteProtocol.parse(plain)
        if (req !is RemoteProtocol.Request) {
            val id = try { JSONObject(plain).optString("id", "") } catch (_: Exception) { "" }
            if (id.isNotBlank()) send(RemoteProtocol.error(id, req.toString()))
            return
        }
        if (!guard.firstTime(req.id)) return
        val reply = try { RemoteProtocol.ok(req.id, handler(req)) } catch (e: Exception) {
            RemoteProtocol.error(req.id, e.message ?: e.javaClass.simpleName)
        }
        send(reply)
    }

    private fun send(plain: String) {
        val sealed = RelayCrypto.seal(code, plain)
        for (f in RelayCrypto.frames(UUID.randomUUID().toString().take(12), sealed)) post(f)
    }

    private fun post(body: String) {
        val c = URL(base + "/" + replyTopic).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.connectTimeout = 15000
            c.readTimeout = 15000
            c.setRequestProperty("User-Agent", "Swype")
            c.setRequestProperty("Cache", "yes")
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            c.responseCode
        } finally { c.disconnect() }
    }
}
