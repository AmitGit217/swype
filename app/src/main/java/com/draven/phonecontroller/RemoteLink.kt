package com.draven.phonecontroller

import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Remote control over the internet with no inbound port on the phone.
 *
 * Relay path: the phone keeps one outbound HTTPS stream open to a free ntfy relay (default https://ntfy.sh),
 * listening on a random topic derived from the pair code, and posts sealed replies and events to a second
 * topic over a kept-alive connection.
 *
 * Direct path (live session): when Draven starts watching it may hand the phone a WebSocket URL. The phone
 * dials out to it; replies, commands and pushed screen events then flow over that one socket with no
 * per-message setup and no daily message limit. Everything on it is sealed with the same pair-code key, so
 * the URL alone gives nobody access. If the socket drops, everything falls back to the relay.
 *
 * Pure JVM (no Android classes) so it can be tested off the phone.
 */
class RemoteLink(
    private val relay: String,
    private val code: String,
    private val handler: (RemoteProtocol.Request) -> JSONObject,
    private val onState: (String) -> Unit = {},
    private val onDirect: (Boolean) -> Unit = {},
) : Thread("swype-remote") {
    @Volatile private var running = true
    @Volatile private var conn: HttpURLConnection? = null
    private val guard = ReplayGuard()
    private val base = relay.trim().trimEnd('/')
    private val cmdTopic = RelayCrypto.commandTopic(code)
    private val replyTopic = RelayCrypto.replyTopic(code)
    private val outbox = LinkedBlockingQueue<String>()
    private val seq = AtomicLong(0)
    /** Slow tools (they may wait for the user's Confirm) run here so ping / status / stop stay instant. */
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "swype-act").apply { isDaemon = true } }
    private val http by lazy {
        OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS)
            .connectTimeout(10, TimeUnit.SECONDS).build()
    }
    @Volatile private var ws: WebSocket? = null
    @Volatile private var directUrl: String? = null
    @Volatile var directUp = false
        private set

    private val sender = Thread({
        while (running) {
            val body = try { outbox.poll(5, TimeUnit.SECONDS) } catch (_: InterruptedException) { break } ?: continue
            try { post(body) } catch (_: Exception) {
                try { sleep(1000); post(body) } catch (_: Exception) { } // one retry, then drop
            }
        }
    }, "swype-sender").apply { isDaemon = true }

    init { isDaemon = true }

    fun shutdown() {
        running = false
        connectDirect(null)
        try { conn?.disconnect() } catch (_: Exception) { }
        worker.shutdownNow()
        sender.interrupt()
        interrupt()
    }

    override fun run() {
        sender.start()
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

    /** Dials (or, with null, hangs up) the direct WebSocket Draven offered. Only ws:// and wss:// URLs. */
    @Synchronized
    fun connectDirect(url: String?) {
        val u = url?.trim()?.takeIf { it.startsWith("wss://") || it.startsWith("ws://") }
        if (u != null && u == directUrl && ws != null) return
        ws?.close(1000, "bye"); ws = null; directUrl = null
        if (directUp) { directUp = false; onDirect(false) }
        if (u == null || !running) return
        directUrl = u
        val req = okhttp3.Request.Builder().url(u).header("User-Agent", "Swype").build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(RelayCrypto.seal(code, JSONObject().put("type", "hello").put("ts", System.currentTimeMillis()).toString()))
                directUp = true
                onDirect(true)
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val plain = RelayCrypto.open(code, text) ?: return
                handle(plain)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = dropped(webSocket)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = dropped(webSocket)
        })
    }

    private fun dropped(w: WebSocket) {
        synchronized(this) {
            if (ws !== w) return
            ws = null; directUrl = null
        }
        if (directUp) { directUp = false; onDirect(false) }
    }

    /** Pushes an event to Draven without being asked. Adds type, seq and ts. */
    fun event(kind: String, data: JSONObject = JSONObject()) {
        data.put("type", "event").put("kind", kind).put("seq", seq.incrementAndGet()).put("ts", System.currentTimeMillis())
        send(data.toString())
    }

    private fun handle(plain: String) {
        val req = RemoteProtocol.parse(plain)
        if (req !is RemoteProtocol.Request) {
            val id = try { JSONObject(plain).optString("id", "") } catch (_: Exception) { "" }
            if (id.isNotBlank() && req != RemoteProtocol.NOT_A_REQUEST) send(RemoteProtocol.error(id, req.toString()))
            return
        }
        if (!guard.firstTime(req.id)) return
        val job = Runnable {
            val reply = try { RemoteProtocol.ok(req.id, handler(req)) } catch (e: Exception) {
                RemoteProtocol.error(req.id, e.message ?: e.javaClass.simpleName)
            }
            send(reply)
        }
        if (req.tool in RemoteProtocol.SLOW_TOOLS) {
            try { worker.execute(job) } catch (_: Exception) { send(RemoteProtocol.error(req.id, "shutting down")) }
        } else job.run()
    }

    private fun send(plain: String) {
        val sealed = RelayCrypto.seal(code, plain)
        val w = ws
        if (directUp && w != null && w.send(sealed)) return
        for (f in RelayCrypto.frames(UUID.randomUUID().toString().take(12), sealed)) outbox.offer(f)
    }

    /** Keeps the HTTPS connection alive between posts (no disconnect), so each reply skips the TLS setup. */
    private fun post(body: String) {
        val c = URL(base + "/" + replyTopic).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 15000
        c.readTimeout = 15000
        c.setRequestProperty("User-Agent", "Swype")
        c.setRequestProperty("Cache", "yes")
        c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = c.responseCode
        try { (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes() } } catch (_: Exception) { }
        if (code >= 400) throw RuntimeException("relay HTTP " + code)
    }
}
