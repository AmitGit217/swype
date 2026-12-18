package com.draven.phonecontroller

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ModelDownloaderTest {

    private data class HttpReq(val path: String, val headers: Map<String, String>)
    private data class HttpResp(
        val code: Int,
        val headers: Map<String, String> = emptyMap(),
        val body: ByteArray = ByteArray(0),
    )

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Minimal zero-dependency HTTP/1.1 server on 127.0.0.1:0 for JVM unit tests. */
    private fun withServer(handler: (HttpReq, Int) -> HttpResp, block: (String) -> Unit) {
        val srv = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port = srv.localPort
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val t = Thread({
            while (running.get()) {
                val sock = try { srv.accept() } catch (_: IOException) { break }
                try {
                    sock.soTimeout = 5000
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                    val reqLine = reader.readLine() ?: continue
                    val path = reqLine.split(" ").getOrElse(1) { "/" }
                    val hdrs = HashMap<String, String>()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val idx = line.indexOf(':')
                        if (idx > 0) hdrs[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                    }
                    val resp = handler(HttpReq(path, hdrs), port)
                    val out = sock.getOutputStream()
                    val statusText = when (resp.code) {
                        200 -> "OK"; 206 -> "Partial Content"; 302 -> "Found"; 503 -> "Service Unavailable"; else -> "Error"
                    }
                    val sb = StringBuilder()
                    sb.append("HTTP/1.1 ${resp.code} $statusText\r\n")
                    sb.append("Content-Length: ${resp.body.size}\r\n")
                    sb.append("Connection: close\r\n")
                    for ((k, v) in resp.headers) sb.append("$k: $v\r\n")
                    sb.append("\r\n")
                    out.write(sb.toString().toByteArray(Charsets.US_ASCII))
                    if (resp.body.isNotEmpty()) out.write(resp.body)
                    out.flush()
                } catch (_: Throwable) {
                } finally {
                    try { sock.close() } catch (_: Throwable) {}
                }
            }
        }, "test-http")
        t.isDaemon = true
        t.start()
        try {
            block("http://127.0.0.1:$port")
        } finally {
            running.set(false)
            try { srv.close() } catch (_: Throwable) {}
        }
    }

    private fun makeVoiceZipBytes(): ByteArray {
        val espeakBytes = ByteArrayOutputStream().use { bos ->
            ZipOutputStream(bos).use { z ->
                z.putNextEntry(ZipEntry("phontab"))
                z.write("phoneme-data".toByteArray())
                z.closeEntry()
            }
            bos.toByteArray()
        }
        return ByteArrayOutputStream().use { bos ->
            ZipOutputStream(bos).use { z ->
                for (rel in ModelPacks.VOICE_REQUIRED_FILES) {
                    z.putNextEntry(ZipEntry(rel))
                    z.write(("data-for-$rel").toByteArray())
                    z.closeEntry()
                }
                z.putNextEntry(ZipEntry("espeak-ng-data.zip"))
                z.write(espeakBytes)
                z.closeEntry()
            }
            bos.toByteArray()
        }
    }

    @Test
    fun follows302RedirectAndVerifiesSha256() {
        val payload = ByteArray(128 * 1024) { (it * 31 % 251).toByte() }
        val hash = sha256(payload)
        val tmp = Files.createTempDirectory("swype-dl-redir").toFile()
        try {
            withServer({ req, port ->
                when (req.path) {
                    "/release" -> HttpResp(302, mapOf("Location" to "http://127.0.0.1:$port/cdn/model.bin"))
                    "/cdn/model.bin" -> HttpResp(200, body = payload)
                    else -> HttpResp(404)
                }
            }) { baseUrl ->
                val pack = ModelPacks.Pack(
                    id = "qwen-test", label = "AI brain", url = "$baseUrl/release",
                    fileName = "test.litertlm", bytes = payload.size.toLong(), sha256 = hash,
                    stampName = "test.ok", isZip = false,
                )
                val engine = ModelPackEngine(tmp, maxAttempts = 2, retryDelayMs = 10, freeSpaceHeadroomBytes = 0)
                engine.ensurePack(pack)

                val saved = File(ModelPacks.modelsDir(tmp), "test.litertlm")
                assertTrue(saved.isFile)
                assertArrayEquals(payload, saved.readBytes())
                assertEquals(hash, ModelPacks.stampFile(tmp, pack).readText().trim())
                assertFalse(File(ModelPacks.modelsDir(tmp), "test.litertlm.part").exists())
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun resumesPartialDownloadWithHttpRange() {
        val payload = ByteArray(100_000) { ((it * 17 + 7) % 256).toByte() }
        val hash = sha256(payload)
        val split = 40_000
        val sawRange = AtomicInteger(0)
        val tmp = Files.createTempDirectory("swype-dl-range").toFile()
        try {
            val modelsDir = ModelPacks.modelsDir(tmp).apply { mkdirs() }
            File(modelsDir, "resume.bin.part").writeBytes(payload.copyOfRange(0, split))

            withServer({ req, _ ->
                if (req.headers["range"] == "bytes=$split-") {
                    sawRange.incrementAndGet()
                    val rest = payload.copyOfRange(split, payload.size)
                    HttpResp(206, mapOf("Content-Range" to "bytes $split-${payload.size - 1}/${payload.size}"), rest)
                } else {
                    HttpResp(200, body = payload)
                }
            }) { baseUrl ->
                val pack = ModelPacks.Pack(
                    id = "resume", label = "AI brain", url = "$baseUrl/resume.bin",
                    fileName = "resume.bin", bytes = payload.size.toLong(), sha256 = hash,
                    stampName = "resume.ok", isZip = false,
                )
                val engine = ModelPackEngine(tmp, maxAttempts = 2, retryDelayMs = 10, freeSpaceHeadroomBytes = 0)
                engine.ensurePack(pack)

                assertEquals(1, sawRange.get())
                val saved = File(modelsDir, "resume.bin")
                assertArrayEquals(payload, saved.readBytes())
                assertTrue(engine.isQwenReady(pack))
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun rejectsCorruptPayloadAndDeletesPart() {
        val good = ByteArray(16_384) { (it % 251).toByte() }
        val bad = ByteArray(16_384) { ((it + 5) % 251).toByte() }
        val tmp = Files.createTempDirectory("swype-dl-corrupt").toFile()
        try {
            withServer({ _, _ -> HttpResp(200, body = bad) }) { baseUrl ->
                val pack = ModelPacks.Pack(
                    id = "bad", label = "AI brain", url = "$baseUrl/bad.bin",
                    fileName = "bad.bin", bytes = good.size.toLong(), sha256 = sha256(good),
                    stampName = "bad.ok", isZip = false,
                )
                val engine = ModelPackEngine(tmp, maxAttempts = 1, retryDelayMs = 0, freeSpaceHeadroomBytes = 0)
                var threw = false
                try {
                    engine.ensurePack(pack)
                } catch (e: IOException) {
                    threw = true
                    assertTrue(e.message!!.contains("checksum"))
                }
                assertTrue(threw)
                assertFalse(File(ModelPacks.modelsDir(tmp), "bad.bin").exists())
                assertFalse(File(ModelPacks.modelsDir(tmp), "bad.bin.part").exists())
                assertFalse(ModelPacks.stampFile(tmp, pack).exists())
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun reusesExistingUnpackedQwenWithoutDownloading() {
        val payload = ByteArray(32_768) { ((it * 13) % 251).toByte() }
        val hash = sha256(payload)
        val hits = AtomicInteger(0)
        val tmp = Files.createTempDirectory("swype-dl-reuse").toFile()
        try {
            val modelsDir = ModelPacks.modelsDir(tmp).apply { mkdirs() }
            // Simulate existing Qwen unpacked by Swype 0.3.9-0.3.12 (no stamp file yet)
            File(modelsDir, LocalModel.FILE).writeBytes(payload)

            withServer({ _, _ ->
                hits.incrementAndGet()
                HttpResp(500)
            }) { baseUrl ->
                val pack = ModelPacks.Pack(
                    id = "qwen", label = "AI brain", url = "$baseUrl/qwen",
                    fileName = LocalModel.FILE, bytes = payload.size.toLong(), sha256 = hash,
                    stampName = ModelPacks.QWEN.stampName, isZip = false,
                )
                val engine = ModelPackEngine(tmp, maxAttempts = 1, retryDelayMs = 0, freeSpaceHeadroomBytes = 0)
                engine.ensurePack(pack)

                assertEquals(0, hits.get())
                assertTrue(engine.isQwenReady(pack))
                assertEquals(hash, ModelPacks.stampFile(tmp, pack).readText().trim())
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun extractsVoiceZipAtomicallyAndUnpacksEspeak() {
        val zipBytes = makeVoiceZipBytes()
        val hash = sha256(zipBytes)
        val tmp = Files.createTempDirectory("swype-dl-voice").toFile()
        try {
            withServer({ _, _ -> HttpResp(200, body = zipBytes) }) { baseUrl ->
                val pack = ModelPacks.Pack(
                    id = "voice", label = "voice", url = "$baseUrl/voice.zip",
                    fileName = "swype-voice-pack-v1.zip", bytes = zipBytes.size.toLong(), sha256 = hash,
                    stampName = ModelPacks.VOICE.stampName, isZip = true,
                )
                val engine = ModelPackEngine(tmp, maxAttempts = 1, retryDelayMs = 0, freeSpaceHeadroomBytes = 0)
                engine.ensurePack(pack)

                assertTrue(VoiceModels.hasDownloadedFiles(tmp))
                val voiceDir = ModelPacks.voiceDir(tmp)
                assertTrue(File(voiceDir, "espeak-ng-data/phontab").isFile)
                assertTrue(File(voiceDir, VoiceModels.ESPEAK_STAMP).isFile)
                assertFalse(File(voiceDir, "espeak-ng-data.zip").exists())
                assertFalse(File(ModelPacks.modelsDir(tmp), "swype-voice-pack-v1.zip.part").exists())
                assertEquals(hash, ModelPacks.stampFile(tmp, pack).readText().trim())
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun retriesOnTransientHttpError() {
        val payload = "hello-swype-model".toByteArray()
        val hash = sha256(payload)
        val attempts = AtomicInteger(0)
        val tmp = Files.createTempDirectory("swype-dl-retry").toFile()
        try {
            withServer({ _, _ ->
                if (attempts.incrementAndGet() == 1) HttpResp(503) else HttpResp(200, body = payload)
            }) { baseUrl ->
                val pack = ModelPacks.Pack(
                    id = "flaky", label = "AI brain", url = "$baseUrl/flaky",
                    fileName = "flaky.bin", bytes = payload.size.toLong(), sha256 = hash,
                    stampName = "flaky.ok", isZip = false,
                )
                val engine = ModelPackEngine(tmp, maxAttempts = 3, retryDelayMs = 10, freeSpaceHeadroomBytes = 0)
                engine.ensurePack(pack)

                assertEquals(2, attempts.get())
                assertArrayEquals(payload, File(ModelPacks.modelsDir(tmp), "flaky.bin").readBytes())
            }
        } finally {
            tmp.deleteRecursively()
        }
    }
}
