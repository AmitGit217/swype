package com.draven.phonecontroller

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Pure-JVM resilient model downloader:
 *  - Follows GitHub Release 302 redirects (to objects.githubusercontent.com)
 *  - Resumes partial downloads with HTTP Range headers on .part files
 *  - Verifies exact byte length + SHA-256 before atomic rename / zip extraction
 *  - Reuses any valid Qwen3-1.7B model already unpacked in filesDir/models/ by Swype 0.3.9-0.3.12
 */
class ModelPackEngine(
    private val filesDir: File,
    private val client: OkHttpClient = defaultClient(),
    private val maxAttempts: Int = 3,
    private val retryDelayMs: Long = 1_500L,
    private val freeSpaceHeadroomBytes: Long = 100_000_000L,
) {
    interface Progress {
        fun onProgress(pack: ModelPacks.Pack, downloadedBytes: Long, totalBytes: Long, percent: Int)
    }

    fun isVoiceReady(): Boolean {
        val dir = ModelPacks.voiceDir(filesDir)
        val stamp = ModelPacks.stampFile(filesDir, ModelPacks.VOICE)
        if (!stamp.isFile || stamp.readText().trim() != ModelPacks.VOICE.sha256) return false
        return ModelPacks.VOICE_REQUIRED_FILES.all { File(dir, it).let { f -> f.isFile && f.length() > 0 } }
    }

    fun isQwenReady(pack: ModelPacks.Pack = ModelPacks.QWEN): Boolean {
        val target = File(ModelPacks.modelsDir(filesDir), pack.fileName)
        if (!target.isFile || target.length() != pack.bytes) return false
        val stamp = ModelPacks.stampFile(filesDir, pack)
        return stamp.isFile && stamp.readText().trim() == pack.sha256
    }

    /**
     * Checks if an existing unpacked file (e.g. Qwen from Swype 0.3.9-0.3.12) is already valid on disk.
     * If its byte size and SHA-256 match, writes the stamp file and returns true without downloading.
     */
    fun tryReuseExisting(pack: ModelPacks.Pack): Boolean {
        if (pack.isZip) return isVoiceReady()
        if (isQwenReady(pack)) return true
        val target = File(ModelPacks.modelsDir(filesDir), pack.fileName)
        if (!target.isFile || target.length() != pack.bytes) return false
        val actual = sha256(target)
        if (actual.equals(pack.sha256, ignoreCase = true)) {
            ModelPacks.stampFile(filesDir, pack).writeText(pack.sha256)
            return true
        }
        // Corrupt file of matching length: remove so we download a clean copy.
        target.delete()
        return false
    }

    /** Ensures one pack is downloaded, SHA-256 verified, and installed atomically. */
    fun ensurePack(pack: ModelPacks.Pack, progress: Progress? = null) {
        if (pack.isZip && isVoiceReady()) {
            progress?.onProgress(pack, pack.bytes, pack.bytes, 100)
            return
        }
        if (!pack.isZip && tryReuseExisting(pack)) {
            progress?.onProgress(pack, pack.bytes, pack.bytes, 100)
            return
        }

        val dir = ModelPacks.modelsDir(filesDir).apply { mkdirs() }
        val part = File(dir, pack.fileName + ".part")

        var lastError: Throwable? = null
        for (attempt in 1..maxAttempts) {
            try {
                downloadToPart(pack, part, dir, progress)
                if (part.length() != pack.bytes) {
                    part.delete()
                    throw IOException("incomplete download (${part.length()} / ${pack.bytes})")
                }
                val hash = sha256(part)
                if (!hash.equals(pack.sha256, ignoreCase = true)) {
                    part.delete()
                    throw IOException("checksum mismatch")
                }
                if (pack.isZip) {
                    extractVoiceZipAtomically(part, dir, pack)
                    part.delete()
                } else {
                    val target = File(dir, pack.fileName)
                    if (target.exists()) target.delete()
                    if (!part.renameTo(target)) throw IOException("couldn't save ${pack.fileName}")
                    ModelPacks.stampFile(filesDir, pack).writeText(pack.sha256)
                }
                progress?.onProgress(pack, pack.bytes, pack.bytes, 100)
                return
            } catch (t: Throwable) {
                lastError = t
                if (attempt < maxAttempts && retryDelayMs > 0) {
                    try { Thread.sleep(retryDelayMs * attempt) } catch (_: InterruptedException) { break }
                }
            }
        }
        throw (lastError as? IOException) ?: IOException(lastError?.message ?: "download failed", lastError)
    }

    private fun downloadToPart(pack: ModelPacks.Pack, part: File, dir: File, progress: Progress?) {
        var existing = if (part.isFile) part.length() else 0L
        if (existing > pack.bytes) {
            part.delete()
            existing = 0L
        }
        if (existing == pack.bytes) {
            progress?.onProgress(pack, existing, pack.bytes, 100)
            return
        }

        val needed = (pack.bytes - existing) + (if (pack.isZip) pack.bytes else 0L) + freeSpaceHeadroomBytes
        if (dir.usableSpace > 0 && dir.usableSpace < needed) {
            throw IOException("not enough free space")
        }

        val reqBuilder = Request.Builder()
            .url(pack.url)
            .header("User-Agent", "Swype-Android/0.3.13")
        if (existing > 0L) {
            reqBuilder.header("Range", "bytes=$existing-")
        }

        client.newCall(reqBuilder.build()).execute().use { resp ->
            val code = resp.code
            if (code == 416) {
                if (part.length() == pack.bytes) return
                part.delete()
                throw IOException("range rejected (416)")
            }
            if (code != 200 && code != 206) {
                throw IOException("HTTP $code")
            }
            val append = (code == 206 && existing > 0L)
            var downloaded = if (append) existing else 0L
            val body = resp.body ?: throw IOException("empty response")
            val buf = ByteArray(1 shl 16)
            var lastPct = -1

            body.byteStream().use { input ->
                FileOutputStream(part, append).use { out ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        val pct = if (pack.bytes > 0) ((downloaded * 100L) / pack.bytes).toInt().coerceIn(0, 99) else 0
                        if (pct != lastPct) {
                            lastPct = pct
                            progress?.onProgress(pack, downloaded, pack.bytes, pct)
                        }
                    }
                    out.fd.sync()
                }
            }
        }
    }

    private fun extractVoiceZipAtomically(zipFile: File, modelsDir: File, pack: ModelPacks.Pack) {
        val tmp = File(modelsDir, "voice.tmp")
        val target = File(modelsDir, "voice")
        val old = File(modelsDir, "voice.old")
        tmp.deleteRecursively()
        tmp.mkdirs()

        unzipSafe(zipFile, tmp)

        // Unpack espeak-ng-data.zip inside voice.tmp/espeak-ng-data so Piper is instant on first call.
        val espeakZip = File(tmp, "espeak-ng-data.zip")
        if (espeakZip.isFile) {
            val espeakOut = File(tmp, "espeak-ng-data")
            espeakOut.mkdirs()
            unzipSafe(espeakZip, espeakOut)
            File(tmp, VoiceModels.ESPEAK_STAMP).writeText("ok")
            espeakZip.delete()
        }

        val missing = ModelPacks.VOICE_REQUIRED_FILES.filterNot { File(tmp, it).let { f -> f.isFile && f.length() > 0 } }
        if (missing.isNotEmpty()) {
            tmp.deleteRecursively()
            throw IOException("voice pack missing: ${missing.first()}")
        }

        old.deleteRecursively()
        if (target.exists() && !target.renameTo(old)) {
            target.deleteRecursively()
        }
        if (!tmp.renameTo(target)) {
            if (old.exists()) old.renameTo(target)
            tmp.deleteRecursively()
            throw IOException("couldn't install voice pack")
        }
        old.deleteRecursively()
        ModelPacks.stampFile(filesDir, pack).writeText(pack.sha256)
    }

    companion object {
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()

        fun sha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(1 shl 16)
            file.inputStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        fun unzipSafe(zipFile: File, destDir: File) {
            val destCanonical = destDir.canonicalPath + File.separator
            ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    val out = File(destDir, e.name)
                    if (!out.canonicalPath.startsWith(destCanonical)) continue
                    if (e.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        out.outputStream().use { zip.copyTo(it) }
                    }
                }
            }
        }
    }
}

/**
 * App-wide coordinator for one-time model setup.
 * Downloads voice (~129 MB) first, then Qwen3-1.7B (~932 MB, skipped if already unpacked from 0.3.9-0.3.12).
 */
object ModelDownloader {
    enum class State { IDLE, DOWNLOADING, READY, ERROR }

    @Volatile var state: State = State.IDLE
        private set
    @Volatile var activeLabel: String = ""
        private set
    @Volatile var percent: Int = 0
        private set
    @Volatile var error: String = ""
        private set

    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private var lastNotifyMs = 0L

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }

    fun isDownloading(): Boolean = state == State.DOWNLOADING

    fun allReady(c: Context): Boolean = VoiceModels.ready(c) && LocalModel.isAvailable(c)

    fun statusLine(): String = when (state) {
        State.DOWNLOADING -> "Setting up ${activeLabel.ifBlank { "models" }} (once)… $percent%"
        State.ERROR -> "Model setup paused · Tap to retry"
        else -> ""
    }

    fun ensureAll(c: Context) {
        val app = c.applicationContext
        if (allReady(app)) {
            if (state != State.READY) {
                state = State.READY; percent = 100; error = ""; activeLabel = ""
                notifyListeners(force = true)
            }
            return
        }
        synchronized(lock) {
            if (state == State.DOWNLOADING) return
            state = State.DOWNLOADING
            error = ""
            percent = 0
            activeLabel = if (!VoiceModels.ready(app)) ModelPacks.VOICE.label else ModelPacks.QWEN.label
        }
        notifyListeners(force = true)
        startForegroundGuard(app)

        Thread({
            val engine = ModelPackEngine(app.filesDir)
            try {
                if (!VoiceModels.ready(app)) {
                    activeLabel = ModelPacks.VOICE.label
                    percent = 0
                    notifyListeners(force = true)
                    engine.ensurePack(ModelPacks.VOICE, object : ModelPackEngine.Progress {
                        override fun onProgress(pack: ModelPacks.Pack, downloadedBytes: Long, totalBytes: Long, pct: Int) {
                            activeLabel = pack.label
                            percent = pct
                            notifyListeners(force = false)
                        }
                    })
                    VoiceModels.warm(app)
                }
                if (!LocalModel.isAvailable(app)) {
                    activeLabel = ModelPacks.QWEN.label
                    percent = 0
                    notifyListeners(force = true)
                    engine.ensurePack(ModelPacks.QWEN, object : ModelPackEngine.Progress {
                        override fun onProgress(pack: ModelPacks.Pack, downloadedBytes: Long, totalBytes: Long, pct: Int) {
                            activeLabel = pack.label
                            percent = pct
                            notifyListeners(force = false)
                        }
                    })
                }
                state = State.READY
                percent = 100
                error = ""
                activeLabel = ""
                notifyListeners(force = true)
            } catch (t: Throwable) {
                state = State.ERROR
                error = (t.message ?: t.javaClass.simpleName).take(80)
                notifyListeners(force = true)
            }
        }, "swype-model-download").start()
    }

    fun retry(c: Context) {
        if (state == State.DOWNLOADING) return
        state = State.IDLE
        ensureAll(c)
    }

    private fun startForegroundGuard(app: Context) {
        try {
            val i = Intent(app, ModelDownloadService::class.java)
            if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(i) else app.startService(i)
        } catch (_: Throwable) {
            // Background FGS restriction: in-process thread still downloads while app is open.
        }
    }

    private fun notifyListeners(force: Boolean) {
        val now = try { SystemClock.uptimeMillis() } catch (_: Throwable) { System.currentTimeMillis() }
        if (!force && now - lastNotifyMs < 150L) return
        lastNotifyMs = now
        for (l in listeners) try { l() } catch (_: Throwable) {}
    }
}
