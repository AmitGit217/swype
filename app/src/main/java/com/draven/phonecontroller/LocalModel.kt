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

/**
 * The mini's offline model: Qwen3-1.7B (dynamic INT4) run by Google LiteRT-LM, on the phone only.
 * Since 0.3.7 the model is bundled inside the APK as an uncompressed asset (assets/FILE), so there is no
 * separate download and no button. LiteRT-LM needs a real file path, so on first use the model is copied
 * once, automatically and with no user action, from the APK into the app's own storage (files/models/FILE).
 * Later starts reuse that copy. If the copy fails (for example not enough free space), the mini uses its
 * offline rules and never pretends the model is loaded.
 */
object LocalModel {
    const val NAME = "Qwen3-1.7B (INT4)"
    const val FILE = "Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm"
    const val ASSET = FILE
    const val BYTES = 977_184_032L

    @Volatile var preparing = false
        private set
    @Volatile var copied = 0L
        private set
    @Volatile var loading = false
        private set
    @Volatile var loadError = ""
        private set

    private var engine: Engine? = null
    private val lock = Any()

    fun dir(c: Context) = File(c.filesDir, "models")
    fun file(c: Context) = File(dir(c), FILE)
    private fun part(c: Context) = File(dir(c), FILE + ".part")

    /** The model has been copied out of the APK into the app's storage and is complete. */
    fun isExtracted(c: Context): Boolean = file(c).let { it.isFile && it.length() == BYTES }

    fun isReady(): Boolean = engine?.isInitialized() == true

    fun status(c: Context): String = when {
        isReady() -> NAME + " · ready, offline"
        preparing -> "Preparing " + NAME + " " + (copied * 100 / BYTES) + "%"
        loading -> "Loading " + NAME + "…"
        loadError.isNotBlank() -> NAME + " · " + loadError
        isExtracted(c) -> NAME + " · on this phone"
        else -> NAME + " · included in the app"
    }

    /** Copies the bundled model from the APK into files/models once. Returns true when the file is ready. */
    fun ensureExtracted(c: Context): Boolean {
        if (isExtracted(c)) return true
        preparing = true; copied = 0
        val p = part(c)
        return try {
            dir(c).mkdirs()
            p.delete()
            if (dir(c).usableSpace < BYTES + 100_000_000L) throw IllegalStateException("not enough free space")
            c.assets.open(ASSET).use { input ->
                p.outputStream().use { out ->
                    val buf = ByteArray(1 shl 20)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        copied += n
                    }
                }
            }
            if (p.length() != BYTES) throw IllegalStateException("bundled model copy incomplete")
            file(c).delete()
            if (!p.renameTo(file(c))) throw IllegalStateException("couldn't save the model")
            loadError = ""
            true
        } catch (t: Throwable) {
            p.delete()
            loadError = (t.message ?: t.javaClass.simpleName).take(80)
            false
        } finally { preparing = false }
    }

    /** Loads the engine once (seconds), copying the bundled model out first if needed. GPU first, CPU if the GPU can't. */
    fun load(c: Context): Boolean {
        synchronized(lock) {
            if (isReady()) return true
            if (!ensureExtracted(c)) return false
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
