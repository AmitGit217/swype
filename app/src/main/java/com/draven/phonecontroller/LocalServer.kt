package com.draven.phonecontroller

import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Optional endpoint for other agents on the same phone (Termux, Tasker, a local agent) or via
 * "adb forward tcp:8765 tcp:8765". Bound to 127.0.0.1 only and every call needs the token header.
 */
class LocalServer(private val svc: ControllerService, private val port: Int = PORT) : Thread("draven-endpoint") {
    companion object { const val PORT = 8765 }

    @Volatile private var running = true
    private var ss: ServerSocket? = null

    override fun run() {
        try {
            ss = ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"))
            StepLog.add("🔌 Local endpoint on http://127.0.0.1:" + port)
        } catch (e: Exception) {
            StepLog.add("✗ Local endpoint failed: " + e.message)
            return
        }
        while (running) {
            val s = try { ss!!.accept() } catch (e: Exception) { break }
            try { handle(s) } catch (_: Exception) { } finally { try { s.close() } catch (_: Exception) { } }
        }
    }

    fun shutdown() {
        running = false
        try { ss?.close() } catch (_: Exception) { }
    }

    private fun readLine(i: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 8192) {
            val c = i.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
        return sb.toString()
    }

    private fun handle(s: Socket) {
        s.soTimeout = 5000
        val input = s.getInputStream().buffered()
        val out = s.getOutputStream()
        val requestLine = readLine(input) ?: return
        val headers = HashMap<String, String>()
        while (true) {
            val l = readLine(input) ?: break
            if (l.isEmpty()) break
            val i = l.indexOf(':')
            if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        val len = (headers["content-length"]?.toIntOrNull() ?: 0).coerceIn(0, 65536)
        val body = ByteArray(len)
        var read = 0
        while (read < len) { val n = input.read(body, read, len - read); if (n < 0) break; read += n }
        val parts = requestLine.split(" ")
        val method = parts.getOrElse(0) { "" }
        val path = parts.getOrElse(1) { "/" }.substringBefore('?')
        val token = headers["authorization"]?.removePrefix("Bearer")?.trim() ?: headers["x-token"]
        if (token == null || token != Prefs.token(svc)) return respond(out, 401, JSONObject().put("error", "bad or missing token"))
        when {
            method == "GET" && path == "/status" -> respond(out, 200, JSONObject()
                .put("busy", svc.isBusy()).put("log", StepLog.text().lines().takeLast(25).joinToString("\n")))
            method == "POST" && path == "/task" -> {
                val text = String(body, 0, read, Charsets.UTF_8)
                val task = try { JSONObject(text).optString("task", "") } catch (_: Exception) { text }.trim()
                if (task.isBlank()) return respond(out, 400, JSONObject().put("error", "missing task"))
                val ok = svc.runTask(task, "agent · local endpoint")
                respond(out, if (ok) 202 else 409, JSONObject().put("accepted", ok))
            }
            method == "POST" && path == "/stop" -> { svc.stopTask(); respond(out, 200, JSONObject().put("stopped", true)) }
            method == "GET" && path == "/screen" -> respond(out, 200, JSONObject().put("screen", PhoneActions(svc).readScreen()))
            else -> respond(out, 404, JSONObject().put("error", "use GET /status, POST /task, POST /stop, GET /screen"))
        }
    }

    private fun respond(out: OutputStream, code: Int, json: JSONObject) {
        val b = json.toString().toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 " + code + " X\r\nContent-Type: application/json\r\nContent-Length: " + b.size + "\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(b)
        out.flush()
    }
}
