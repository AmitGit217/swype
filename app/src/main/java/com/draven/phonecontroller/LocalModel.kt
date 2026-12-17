package com.draven.phonecontroller

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * The mini's optional offline model: Qwen3-1.7B (dynamic INT4) run by Google LiteRT-LM, on the phone only.
 * The model is NOT in the APK. It is one separate file in the app's own storage, downloaded once from the free
 * public Hugging Face LiteRT community repo (no key, no paid service) when the user taps Download.
 * Until the file is there, the mini uses its offline rules and never pretends the model is loaded.
 */
object LocalModel {
    const val NAME = "Qwen3-1.7B (INT4)"
    const val FILE = "Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm"
    const val BYTES = 977_184_032L
    const val URL_ = "https://huggingface.co/litert-community/Qwen3-1.7B/resolve/main/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm"

    @Volatile var downloading = false
        private set
    @Volatile var downloaded = 0L
        private set
    @Volatile var lastError = ""
        private set
    @Volatile var loading = false
        private set
    @Volatile var loadError = ""
        private set
    @Volatile private var cancel = false

    private var engine: Engine? = null
    private val lock = Any()

    fun dir(c: Context) = File(c.filesDir, "models")
    fun file(c: Context) = File(dir(c), FILE)
    private fun part(c: Context) = File(dir(c), FILE + ".part")

    /** The model file is on the phone and complete. */
    fun isDownloaded(c: Context): Boolean = file(c).let { it.isFile && it.length() == BYTES }

    fun isReady(): Boolean = engine?.isInitialized() == true

    fun status(c: Context): String = when {
        downloading -> "Downloading " + (downloaded * 100 / BYTES) + "%"
        isReady() -> NAME + " · ready, offline"
        loading -> "Loading " + NAME + "…"
        isDownloaded(c) -> NAME + " · downloaded" + if (loadError.isNotBlank()) " · " + loadError else ""
        lastError.isNotBlank() -> "Not downloaded · " + lastError
        else -> "Not downloaded (about 977 MB, once)"
    }

    /** Downloads the model once, on a background thread. Resumes nothing: a failed download starts over. */
    fun download(c: Context, onChange: () -> Unit) {
        if (downloading || isDownloaded(c)) return
        downloading = true; cancel = false; downloaded = 0; lastError = ""
        val app = c.applicationContext
        Thread({
            try {
                dir(app).mkdirs()
                val free = dir(app).usableSpace
                if (free < BYTES + 200_000_000L) throw IllegalStateException("not enough free space")
                val p = part(app)
                var url = URL(URL_)
                var conn: HttpURLConnection
                var hops = 0
                while (true) {
                    conn = url.openConnection() as HttpURLConnection
                    conn.connectTimeout = 20000; conn.readTimeout = 60000
                    conn.instanceFollowRedirects = false
                    val code = conn.responseCode
                    if (code in 300..399 && hops < 6) {
                        val loc = conn.getHeaderField("Location") ?: throw IllegalStateException("redirect without location")
                        conn.disconnect(); url = URL(url, loc); hops++; continue
                    }
                    if (code !in 200..299) throw IllegalStateException("HTTP " + code)
                    break
                }
                conn.inputStream.use { input ->
                    p.outputStream().use { out ->
                        val buf = ByteArray(1 shl 16)
                        var last = 0L
                        while (true) {
                            if (cancel) throw InterruptedException("cancelled")
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            downloaded += n
                            val now = System.currentTimeMillis()
                            if (now - last > 500) { last = now; onChange() }
                        }
                    }
                }
                conn.disconnect()
                if (p.length() != BYTES) throw IllegalStateException("incomplete download")
                file(app).delete()
                if (!p.renameTo(file(app))) throw IllegalStateException("couldn't save the file")
            } catch (e: Throwable) {
                part(app).delete()
                lastError = if (cancel) "" else (e.message ?: e.javaClass.simpleName).take(80)
            } finally {
                downloading = false
                onChange()
            }
        }, "swype-model-download").start()
        onChange()
    }

    fun cancelDownload() { cancel = true }

    fun delete(c: Context) {
        synchronized(lock) { try { engine?.close() } catch (_: Exception) {}; engine = null }
        file(c).delete(); part(c).delete()
    }

    /** Loads the engine once (seconds). GPU first, CPU if the GPU can't. Returns true when ready. */
    fun load(c: Context): Boolean {
        synchronized(lock) {
            if (isReady()) return true
            if (!isDownloaded(c)) return false
            loading = true
            try {
                val path = file(c).absolutePath
                val cache = File(c.cacheDir, "litertlm").apply { mkdirs() }.absolutePath
                for (backend in listOf<Backend>(Backend.GPU(), Backend.CPU())) {
                    try {
                        val e = Engine(EngineConfig(modelPath = path, backend = backend, maxNumTokens = 2048, cacheDir = cache))
                        e.initialize()
                        engine = e
                        loadError = ""
                        return true
                    } catch (t: Throwable) {
                        loadError = (t.message ?: t.javaClass.simpleName).take(80)
                    }
                }
                return false
            } finally { loading = false }
        }
    }

    /**
     * One answer from the on-device model. Null if the model isn't ready or fails.
     * [screen] is the real screen text when the phone could read it, so the model can talk about it.
     */
    fun answer(mini: String, bot: String, history: List<String>, user: String, lang: String, screen: String?, appLabel: String?): String? {
        val e = engine ?: return null
        if (!e.isInitialized()) return null
        return try {
            val sys = systemPrompt(mini, bot, lang, screen, appLabel, history)
            val conv = e.createConversation(ConversationConfig(
                systemInstruction = Contents.of(sys),
                thinkingConfig = ThinkingConfig(enableThinking = false),
                maxOutputToken = 160,
            ))
            try {
                val msg = conv.sendMessage(user)
                val text = msg.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                clean(text).ifBlank { null }
            } finally { try { conv.close() } catch (_: Exception) { } }
        } catch (_: Throwable) { null }
    }

    fun systemPrompt(mini: String, bot: String, lang: String, screen: String?, appLabel: String?, history: List<String>): String {
        val sb = StringBuilder()
        sb.append("You are ").append(mini).append(", a small voice assistant on the user's Android phone. ")
        sb.append("Answer in the language the user speaks, English or Spanish. Keep answers short: one to three sentences, easy to say aloud. ")
        sb.append("Be honest: if you don't know, say so. Never say you are listening or ask the user to tell you more instead of answering. ")
        sb.append("For big work like long writing, research or sending messages, say ").append(bot).append(" can do it. ")
        sb.append("If the user asks you to see, look at, read or describe the screen, reply with exactly SCREEN and nothing else. ")
        sb.append("If the request needs big work like long writing, research, translation or sending a message, reply with exactly BIG and nothing else. ")
        sb.append("You cannot tap or open apps yourself in this reply.\n")
        if (screen != null) {
            sb.append("The phone just read the screen")
            if (!appLabel.isNullOrBlank()) sb.append(" (app: ").append(appLabel).append(")")
            sb.append(". Text on the screen: \"").append(screen.take(900)).append("\"\n")
        }
        if (history.isNotEmpty()) {
            sb.append("Earlier in this call:\n")
            history.takeLast(4).forEach { sb.append(it.take(200)).append('\n') }
        }
        return sb.toString()
    }

    /** Removes thinking blocks and markup the model may add. */
    fun clean(text: String): String {
        var s = text
        s = s.replace(Regex("(?s)<think>.*?</think>"), "")
        s = s.replace(Regex("(?s)<think>.*"), "")
        s = s.replace(Regex("[*_#`]"), "")
        return s.replace(Regex("\\s+"), " ").trim()
    }
}
