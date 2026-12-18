package com.draven.phonecontroller

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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
    @Volatile var activeBrain: Brain = Brain.QWEN_1_7B
        private set
    @Volatile var fallbackReason: String = ""
        private set

    private var engine: Engine? = null
    private val lock = Any()
    private val sessionLock = Any()
    private var warmConv: Conversation? = null
    private val warmTracker = WarmSessionTracker()
    private val activeStreamId = AtomicLong(0L)
    @Volatile private var streamInFlight = false

    const val TURN_TIMEOUT_MS = 14_000L
    const val COLD_LOAD_TIMEOUT_MS = 25_000L

    private val llmWatchdog = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "local-model-watchdog").apply { isDaemon = true }
    }
    private val llmWorker = Executors.newCachedThreadPool { r ->
        Thread(r, "local-model-worker").apply { isDaemon = true }
    }

    fun dir(c: Context) = File(c.filesDir, "models")
    fun file(c: Context) = File(dir(c), FILE)
    private fun part(c: Context) = File(dir(c), FILE + ".part")

    /** The model is present in files/models (downloaded once or kept from 0.3.9–0.3.12) and complete. */
    fun isExtracted(c: Context): Boolean = file(c).let { it.isFile && it.length() == BYTES }

    /** True only for optional bundled (-PbundleModels=true) APKs that carry the model in assets/. */
    fun hasBundledAsset(c: Context): Boolean = try {
        c.assets.openFd(ASSET).close(); true
    } catch (_: Throwable) { false }

    /** Ready on disk or bundled in the APK. */
    fun isAvailable(c: Context): Boolean = isExtracted(c) || hasBundledAsset(c)

    /** Optional Qwen3-4B (INT4) is downloaded and complete in files/models. */
    fun is4bAvailable(c: Context): Boolean =
        ModelPacks.qwen4bFile(c.filesDir).let { it.isFile && it.length() == ModelPacks.QWEN4B.bytes }

    fun isReady(): Boolean = engine?.isInitialized() == true

    fun status(c: Context): String = when {
        isReady() -> activeBrain.label + (if (fallbackReason.isNotBlank()) " (" + fallbackReason + ")" else " · ready, offline")
        preparing -> "Preparing " + NAME + " " + (copied * 100 / BYTES) + "%"
        loading -> "Loading " + NAME + "…"
        loadError.isNotBlank() -> NAME + " · " + loadError
        isExtracted(c) -> NAME + " · on this phone"
        hasBundledAsset(c) -> NAME + " · included in the app"
        else -> NAME + " · downloading once"
    }

    /** Ensures the model file is in files/models (reuses existing/downloaded copy, or extracts from APK assets if bundled). */
    fun ensureExtracted(c: Context): Boolean {
        if (isExtracted(c)) return true
        if (!hasBundledAsset(c)) {
            loadError = "AI brain still setting up"
            return false
        }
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

    private fun initEngine(path: String, cache: String): Engine? {
        for (backend in listOf<Backend>(Backend.GPU(), Backend.CPU())) {
            val f = llmWorker.submit<Engine> {
                val e = Engine(EngineConfig(modelPath = path, backend = backend, maxNumTokens = 2048, cacheDir = cache))
                e.initialize()
                e
            }
            try {
                val e = f.get(COLD_LOAD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                loadError = ""
                return e
            } catch (_: TimeoutException) {
                f.cancel(true)
                loadError = "model load timed out"
            } catch (t: Throwable) {
                f.cancel(true)
                val cause = t.cause ?: t
                loadError = (cause.message ?: cause.javaClass.simpleName).take(80)
            }
        }
        return null
    }

    private fun closeEngineLocked() {
        resetSession()
        try { engine?.close() } catch (_: Throwable) { }
        engine = null
    }

    /** Loads the engine once (seconds), choosing Qwen3-4B when opted-in and RAM permits, else Qwen3-1.7B. */
    fun load(c: Context): Boolean {
        synchronized(lock) {
            if (isReady()) return true
            val app = c.applicationContext
            // Native OOM crash detector: if the previous process died while initializing 4B, trip circuit breaker.
            if (Prefs.bigBrainLoading(app)) {
                val fails = Prefs.bigBrainFailures(app) + 1
                Prefs.setBigBrainFailures(app, fails)
                if (fails >= BrainPicker.MAX_FAILURES) {
                    Prefs.setBigBrainBlockedUntil(app, System.currentTimeMillis() + BrainPicker.BLOCK_DURATION_MS)
                }
                Prefs.setBigBrainLoading(app, false)
            }
            val pick = BrainPicker.pick(
                optIn = Prefs.bigBrainEnabled(app),
                fourBReady = is4bAvailable(app),
                mem = BrainPicker.readMemInfo(app),
                failures = Prefs.bigBrainFailures(app),
                blockedUntil = Prefs.bigBrainBlockedUntil(app),
            )
            loading = true
            try {
                val cache = File(app.cacheDir, "litertlm").apply { mkdirs() }.absolutePath
                if (pick.brain == Brain.QWEN_4B) {
                    closeEngineLocked()
                    Prefs.setBigBrainLoading(app, true)
                    val fourB = initEngine(ModelPacks.qwen4bFile(app.filesDir).absolutePath, cache)
                    Prefs.setBigBrainLoading(app, false)
                    if (fourB != null) {
                        engine = fourB
                        activeBrain = Brain.QWEN_4B
                        fallbackReason = ""
                        Prefs.setBigBrainFailures(app, 0)
                        return true
                    }
                    // Circuit breaker on failure -> seamless fallback to 1.7B
                    val fails = Prefs.bigBrainFailures(app) + 1
                    Prefs.setBigBrainFailures(app, fails)
                    if (fails >= BrainPicker.MAX_FAILURES) {
                        Prefs.setBigBrainBlockedUntil(app, System.currentTimeMillis() + BrainPicker.BLOCK_DURATION_MS)
                    }
                    fallbackReason = "4B fallback: " + loadError.ifBlank { "low RAM" }
                } else {
                    fallbackReason = if (Prefs.bigBrainEnabled(app) && pick.reason != "default") pick.reason else ""
                }

                if (!ensureExtracted(app)) return false
                closeEngineLocked()
                val base = initEngine(file(app).absolutePath, cache) ?: return false
                engine = base
                activeBrain = Brain.QWEN_1_7B
                return true
            } finally { loading = false }
        }
    }

    /** Closes the active engine and reloads with the user's updated brain preference (runs off main thread). */
    fun switchBrain(c: Context) {
        val app = c.applicationContext
        Thread({
            synchronized(lock) { closeEngineLocked() }
            load(app)
        }, "local-model-switch").apply { isDaemon = true }.start()
    }

    /** Runtime memory-pressure guard: drop Qwen3-4B back to 1.7B if Android reports low memory. */
    fun onLowMemory(c: Context) {
        if (activeBrain != Brain.QWEN_4B) return
        val app = c.applicationContext
        fallbackReason = "low RAM · using 1.7B"
        Thread({
            synchronized(lock) {
                if (activeBrain != Brain.QWEN_4B) return@synchronized
                closeEngineLocked()
            }
            if (ensureExtracted(app)) {
                synchronized(lock) {
                    if (engine == null) {
                        val cache = File(app.cacheDir, "litertlm").apply { mkdirs() }.absolutePath
                        engine = initEngine(file(app).absolutePath, cache)
                        activeBrain = Brain.QWEN_1_7B
                    }
                }
            }
        }, "local-model-trim").apply { isDaemon = true }.start()
    }

    /**
     * One answer from the on-device model. Null if the model isn't ready or fails.
     * [screen] is the real screen text when the phone could read it, so the model can talk about it.
     * With [actions] the reply may be one action line (see [ModelActions]); by default only talk, as before.
     */
    fun answer(mini: String, bot: String, history: List<String>, user: String, lang: String, screen: String?, appLabel: String?,
               actions: Boolean = false, memoryHint: String? = null): String? =
        raw(mini, bot, history, user, lang, screen, appLabel, actions, memoryHint)?.let { HumanTouch.humanize(clean(it)) }?.ifBlank { null }

    /** Closes the persistent warm Qwen conversation (e.g. on call end or error). */
    fun resetSession() {
        activeStreamId.incrementAndGet()
        streamInFlight = false
        synchronized(sessionLock) {
            try { warmConv?.close() } catch (_: Exception) { }
            warmConv = null
            warmTracker.onReset()
        }
    }

    /** Immediately cancels any in-flight streaming LLM turn (orb tap, barge-in, watchdog). */
    fun cancelActiveTurn() {
        activeStreamId.incrementAndGet()
        if (streamInFlight) {
            streamInFlight = false
            // Reset warm session off-caller-thread so closing a stalled native conv never blocks the UI thread.
            llmWorker.execute {
                synchronized(sessionLock) {
                    try { warmConv?.close() } catch (_: Exception) { }
                    warmConv = null
                    warmTracker.onReset()
                }
            }
        }
    }

    /**
     * Pre-warms a persistent LiteRT-LM conversation with the static system prompt so the first
     * voice turn skips ~300 tokens of system-prompt prefill. Safe to call on a background thread.
     */
    fun warmUp(mini: String, bot: String, lang: String, actions: Boolean = true): Boolean {
        val e = engine ?: return false
        if (!e.isInitialized()) return false
        return synchronized(sessionLock) {
            acquireWarmConversation(e, mini, bot, lang, emptyList(), actions) != null
        }
    }

    private fun acquireWarmConversation(
        e: Engine, mini: String, bot: String, lang: String, history: List<String>, actions: Boolean,
        incomingChars: Int = 0,
    ): Conversation? {
        val key = WarmSessionKey(mini, bot, lang, actions)
        val existing = warmConv
        if (existing != null && warmTracker.shouldReuse(key, incomingChars)) return existing
        try { existing?.close() } catch (_: Exception) { }
        warmConv = null
        warmTracker.onReset()
        return try {
            val sys = systemPrompt(mini, bot, lang, screen = null, appLabel = null, history = history, actions = actions)
            val conv = e.createConversation(ConversationConfig(
                systemInstruction = Contents.of(sys),
                thinkingConfig = ThinkingConfig(enableThinking = false),
                maxOutputToken = 160,
            ))
            warmConv = conv
            warmTracker.onOpened(key, sys.length)
            conv
        } catch (_: Throwable) { null }
    }

    /** The model's reply as it came (lines kept), or null. Bounded by [TURN_TIMEOUT_MS] so it can never hang. */
    private fun raw(mini: String, bot: String, history: List<String>, user: String, lang: String, screen: String?, appLabel: String?,
                    actions: Boolean, memoryHint: String? = null): String? {
        val e = engine ?: return null
        if (!e.isInitialized()) return null
        val f = llmWorker.submit<String?> {
            synchronized(sessionLock) {
                val turnMsg = WarmSessionTracker.formatTurnMessage(user, screen, appLabel, memoryHint)
                val conv = acquireWarmConversation(e, mini, bot, lang, history, actions, turnMsg.length) ?: return@synchronized null
                try {
                    val msg = conv.sendMessage(turnMsg)
                    val out = msg.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                    warmTracker.onTurnCompleted(turnMsg.length, out.length)
                    out.ifBlank { null }
                } catch (_: Throwable) {
                    resetSession()
                    null
                }
            }
        }
        return try {
            f.get(TURN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            f.cancel(true)
            cancelActiveTurn()
            null
        }
    }

    /**
     * Asks the on-device model and reads its reply as a decision: run phone steps ([ModelActions.Decision.Act]),
     * send the task to the connected AI ([ModelActions.Decision.Big]), read the screen, or just say something.
     * Null when the model isn't ready or fails.
     */
    fun decide(mini: String, bot: String, history: List<String>, user: String, lang: String, screen: String?, appLabel: String?,
               memoryHint: String? = null): ModelActions.Decision? {
        val out = raw(mini, bot, history, user, lang, screen, appLabel, actions = true, memoryHint = memoryHint) ?: return null
        return ModelActions.parse(out).takeUnless { it is ModelActions.Decision.Say && it.text.isBlank() }
    }

    /**
     * Streaming version of [decide] for the voice call: reuses the warm persistent session so the system
     * prompt is prefilled once instead of every turn. Plain talk streams sentence-by-sentence to [onSpeech];
     * action lines and structured JSON plans (`{...}`) are held back until complete.
     */
    fun decideStream(mini: String, bot: String, history: List<String>, user: String, lang: String, screen: String?, appLabel: String?,
                     onSpeech: (String) -> Unit, onDone: (ModelActions.Decision?, Boolean) -> Unit,
                     memoryHint: String? = null) {
        val e = engine
        if (e == null || !e.isInitialized()) { onDone(null, false); return }
        if (streamInFlight) cancelActiveTurn()
        val myStream = activeStreamId.incrementAndGet()
        val finished = AtomicBoolean(false)
        var timeoutTask: ScheduledFuture<*>? = null

        fun finishOnce(d: ModelActions.Decision?, spoke: Boolean) {
            if (!finished.compareAndSet(false, true)) return
            timeoutTask?.cancel(false)
            if (activeStreamId.get() == myStream) streamInFlight = false
            onDone(d, spoke)
        }

        val turnMsg = WarmSessionTracker.formatTurnMessage(user, screen, appLabel, memoryHint)
        val conv = synchronized(sessionLock) {
            acquireWarmConversation(e, mini, bot, lang, history, actions = true, incomingChars = turnMsg.length)
        }
        if (conv == null) { finishOnce(null, false); return }
        streamInFlight = true
        timeoutTask = llmWatchdog.schedule({
            if (finished.compareAndSet(false, true)) {
                streamInFlight = false
                resetSession()
                onDone(null, false)
            }
        }, TURN_TIMEOUT_MS, TimeUnit.MILLISECONDS)

        val full = StringBuilder()
        var spokenUpTo = 0
        var talk: Boolean? = null // null until the first token shows whether this is an action line or JSON plan
        try {
            conv.sendMessageAsync(turnMsg, object : com.google.ai.edge.litertlm.MessageCallback {
                override fun onMessage(message: com.google.ai.edge.litertlm.Message) {
                    if (finished.get() || activeStreamId.get() != myStream) return
                    full.append(message.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text })
                    val visible = clean(full.toString())
                    if (talk == null) {
                        val trimmed = visible.trimStart()
                        val first = trimmed.split(Regex("[\\s:]+")).firstOrNull()?.uppercase()?.trim('"', '*') ?: ""
                        if (trimmed.startsWith("{")) {
                            talk = false
                        } else if (visible.length >= 12 || visible.contains(' ')) {
                            talk = first.isNotEmpty() && first !in ModelActions.KEYWORDS && first != "ACTION"
                        }
                    }
                    if (talk == true) {
                        val parts = VoiceText.sentences(visible.substring(minOf(spokenUpTo, visible.length)))
                        if (parts.size > 1) {
                            val ready = parts.dropLast(1).joinToString(" ")
                            onSpeech(HumanTouch.humanize(ready))
                            spokenUpTo = visible.indexOf(parts.last(), spokenUpTo).takeIf { it >= 0 } ?: visible.length
                        }
                    }
                }
                override fun onDone() {
                    if (activeStreamId.get() != myStream) { finishOnce(null, false); return }
                    synchronized(sessionLock) { warmTracker.onTurnCompleted(turnMsg.length, full.length) }
                    val visible = clean(full.toString())
                    if (talk == true) {
                        val rest = visible.substring(minOf(spokenUpTo, visible.length)).trim()
                        if (rest.isNotEmpty()) onSpeech(HumanTouch.humanize(rest))
                        finishOnce(ModelActions.Decision.Say(HumanTouch.humanize(visible)), spokenUpTo > 0 || rest.isNotEmpty())
                    } else {
                        val d = if (full.isBlank()) null else ModelActions.parse(full.toString()).takeUnless { it is ModelActions.Decision.Say && it.text.isBlank() }
                        if (d is ModelActions.Decision.Say && d.text.isNotBlank()) { onSpeech(HumanTouch.humanize(d.text)); finishOnce(d, true) } else finishOnce(d, false)
                    }
                }
                override fun onError(throwable: Throwable) {
                    resetSession()
                    finishOnce(null, false)
                }
            })
        } catch (_: Throwable) {
            resetSession()
            finishOnce(null, false)
        }
    }

    fun systemPrompt(mini: String, bot: String, lang: String, screen: String?, appLabel: String?, history: List<String>,
                     actions: Boolean = true): String {
        val sb = StringBuilder()
        sb.append("You are ").append(mini).append(", the voice on the user's Android phone. ")
        sb.append(PERSONA)
        sb.append(if (lang == "es") "The user is speaking Spanish: answer in natural Spain Spanish (tú, vale, genial). "
            else "Answer in the language the user speaks, English or Spanish. ")
        if (actions) {
            sb.append("Reply in ONE of two ways.\n")
            sb.append("1) If the user wants something done on the phone, reply with exactly one action line and nothing else:\n")
            sb.append("OPEN <app>\nSCROLL DOWN\nSCROLL UP\nOPEN_SCROLL <app>\nTAP <label>\nTYPE <text>\nBACK\nHOME\nSEARCH <query>\nSEARCH <query> IN <app>\n")
            sb.append("For a 2-4 step phone chain, reply with compact JSON: {\"steps\":[{\"action\":\"open\",\"app\":\"WhatsApp\"},{\"action\":\"tap\",\"label\":\"Ana\"}]}\n")
            sb.append("If the user asks you to see, look at, read or describe the screen, reply with exactly SCREEN and nothing else.\n")
            sb.append("If the task needs several steps or big work (sending messages, writing, research, translation, shopping, booking), ")
            sb.append("reply with exactly BIG followed by the whole task, and ").append(bot).append(" will do it.\n")
            sb.append("2) Otherwise just talk: one or two short spoken sentences, like a friend would say them. No lists, no markup.\n")
            sb.append("Examples:\n")
            sb.append("User: can you scroll Instagram -> OPEN_SCROLL Instagram\n")
            sb.append("User: abre WhatsApp -> OPEN WhatsApp\n")
            sb.append("User: go back -> BACK\n")
            sb.append("User: pon flamenco en YouTube -> SEARCH flamenco IN YouTube\n")
            sb.append("User: search penguins -> SEARCH penguins\n")
            sb.append("User: toca Ajustes -> TAP Ajustes\n")
            sb.append("User: what's on my screen -> SCREEN\n")
            sb.append("User: send a WhatsApp to mom saying hi -> BIG send a WhatsApp to mom saying hi\n")
            sb.append("User: how are you -> Pretty good! You?\n")
            sb.append("User: qué tal -> ¡Muy bien! ¿Y tú qué tal?\n")
            sb.append("User: tell me a joke -> Why don't skeletons fight? They don't have the guts.\n")
            sb.append("Be honest: if you don't know, say so. Never say you are listening or ask the user to tell you more instead of answering.\n")
        } else {
            sb.append("Keep answers short: one or two sentences, easy to say aloud. ")
            sb.append("Be honest: if you don't know, say so. Never say you are listening or ask the user to tell you more instead of answering. ")
            sb.append("For big work like long writing, research or sending messages, say ").append(bot).append(" can do it. ")
            sb.append("If the user asks you to see, look at, read or describe the screen, reply with exactly SCREEN and nothing else. ")
            sb.append("If the request needs big work like long writing, research, translation or sending a message, reply with exactly BIG and nothing else. ")
            sb.append("You cannot tap or open apps yourself in this reply.\n")
        }
        if (screen != null) {
            sb.append("The phone just read the screen")
            if (!appLabel.isNullOrBlank()) sb.append(" (app: ").append(appLabel).append(")")
            sb.append(". Visible on screen: \"").append(screen.take(900)).append("\"\n")
            if (actions) sb.append("If the user refers to something on screen (e.g. \"tap the second one\", \"hit send\", \"open that\"), pick the exact visible label from above and reply with TAP <label>.\n")
        }
        if (history.isNotEmpty()) {
            sb.append("The conversation so far (oldest first; use it for follow-ups like \"why?\" or \"now scroll down\"):\n")
            history.takeLast(MiniTalk.MAX_TURNS).forEach { sb.append(it.take(200)).append('\n') }
        }
        return sb.toString()
    }

    /**
     * Fast heuristic (0.3.12): true when the user is referring to something currently visible on screen
     * ("tap the second one", "hit send", "open that message", "toca el primero") so we pass compact
     * numbered screen elements to Qwen immediately instead of guessing blind.
     */
    fun needsScreenContext(text: String): Boolean {
        val t = MiniMatch.norm(text)
        if (t.isEmpty()) return false
        val words = t.split(' ').filter { it.isNotEmpty() }.toSet()
        if (words.any { it in SCREEN_REF_WORDS }) return true
        return SCREEN_REF_PHRASES.any { t.contains(it) }
    }

    private val SCREEN_REF_WORDS = setOf(
        // English
        "this", "that", "here", "first", "second", "third", "top", "bottom",
        "button", "option", "tap", "click", "press", "select", "choose", "hit",
        "send", "reply", "confirm", "accept", "allow", "dismiss", "skip", "close",
        "cancel", "next", "play", "like", "subscribe", "follow", "result", "item",
        // Spanish
        "esto", "eso", "aqui", "primero", "primera", "segundo", "segunda", "tercero", "tercera",
        "boton", "opcion", "toca", "pulsa", "dale", "elige", "selecciona",
        "enviar", "responder", "confirmar", "aceptar", "permitir", "cerrar",
        "cancelar", "siguiente", "reproducir", "resultado"
    )

    private val SCREEN_REF_PHRASES = listOf(
        "the one", "that one", "this one", "on screen", "on my screen",
        "en pantalla", "ese boton", "esa opcion", "el de arriba", "el de abajo"
    )

    /** Pure-Kotlin formatter for compact numbered screen elements (kept under ~700 chars for fast Qwen inference). */
    fun compactItems(items: List<Pair<String, String>>, max: Int = 25, maxChars: Int = 700): String {
        val sb = StringBuilder()
        var n = 0
        for ((kind, rawLabel) in items) {
            if (n >= max) break
            val label = rawLabel.replace(Regex("\\s+"), " ").trim().take(40)
            if (label.isEmpty()) continue
            val entry = "[${n + 1}] $kind \"$label\""
            if (sb.isNotEmpty() && sb.length + entry.length + 3 > maxChars) break
            if (sb.isNotEmpty()) sb.append(" | ")
            sb.append(entry)
            n++
        }
        return sb.toString()
    }

    /** Formats live accessibility elements compactly, prioritizing interactive items plus unlabeled spatial icons. */
    fun compactElements(
        els: List<UiElement>,
        max: Int = 25,
        screenW: Int = 0,
        screenH: Int = 0,
        focusedField: RectBox? = null,
        task: String = "",
    ): String {
        val items = ArrayList<Pair<String, String>>()
        val pruned = if (els.isNotEmpty()) {
            val nodes = els.map { e ->
                SwypeCore.PruneNode(
                    text = e.text,
                    desc = e.desc.ifBlank { e.tooltip.ifBlank { e.stateDesc } },
                    hint = e.hint,
                    id = e.id,
                    cls = e.cls,
                    clickable = e.clickable,
                    editable = e.editable,
                    scrollable = e.scrollable,
                    password = e.password,
                    bounds = intArrayOf(e.bounds.left, e.bounds.top, e.bounds.right, e.bounds.bottom),
                )
            }
            SwypeCore.pruneNodes(nodes, task = task, limit = max, screenW = screenW, screenH = screenH)
        } else null
        if (pruned != null && pruned.indexMap.isNotEmpty()) {
            val seen = HashSet<String>()
            for (origIdx in pruned.indexMap) {
                val e = els.getOrNull(origIdx) ?: continue
                val lbl = if (e.password) "(password field)" else e.label().trim()
                if (lbl.isEmpty() || !seen.add(lbl.lowercase())) continue
                items.add(e.kind() to lbl)
                if (items.size >= max) break
            }
        }
        if (items.isEmpty()) {
            val prioritized = els.filter { it.clickable || it.editable } + els.filter { !it.clickable && !it.editable }
            val seen = HashSet<String>()
            for (e in prioritized) {
                val lbl = if (e.password) "(password field)" else e.label().trim()
                if (lbl.isEmpty() || !seen.add(lbl.lowercase())) continue
                items.add(e.kind() to lbl)
                if (items.size >= max) break
            }
        }
        if (screenW > 0 && screenH > 0 && items.size < max) {
            val iconNodes = els.mapIndexed { idx, e ->
                IconNode(
                    index = idx,
                    cls = e.cls,
                    id = e.id,
                    clickable = e.clickable,
                    hasLabel = e.text.isNotBlank() || e.desc.isNotBlank() || e.hint.isNotBlank(),
                    bounds = RectBox(e.bounds.left, e.bounds.top, e.bounds.right, e.bounds.bottom),
                )
            }
            val icons = IconFallback.describeUnlabeled(iconNodes, ScreenBox(screenW, screenH, focusedField), maxIcons = minOf(4, max - items.size))
            items.addAll(icons)
        }
        return compactItems(items, max)
    }

    /** System prompt for local watch-and-act recovery when a tap or type wasn't found or didn't change the screen. */
    fun replanPrompt(
        failedAction: String,
        reason: String,
        screenElements: String,
        appLabel: String?,
        triedSteps: Collection<String> = emptyList(),
        memoryHint: String? = null,
    ): String {
        val sb = StringBuilder()
        sb.append("A phone action failed. Pick the best recovery step (or 2-step JSON plan) from the live screen.\n")
        sb.append("Failed action: ").append(failedAction).append("\n")
        sb.append("Reason: ").append(reason).append("\n")
        if (!appLabel.isNullOrBlank()) sb.append("Current app: ").append(appLabel).append("\n")
        if (!memoryHint.isNullOrBlank()) sb.append("User memory: ").append(memoryHint.take(220)).append("\n")
        if (triedSteps.isNotEmpty()) sb.append("Already tried (do NOT repeat): ").append(triedSteps.take(4).joinToString(", ")).append("\n")
        sb.append("Visible elements on screen now: ").append(screenElements.take(800)).append("\n")
        sb.append("Reply with ONE action line or compact 2-step JSON ({\"steps\":[...]}) and nothing else:\n")
        sb.append("TAP <exact visible label>\nSCROLL DOWN\nSCROLL UP\nBACK\nNONE\n")
        sb.append("Pick the closest matching visible label (or @x%,y% icon) for what the user wanted, or NONE if nothing fits.")
        return sb.toString()
    }

    /**
     * Asks Qwen3-1.7B for a 1-2 step recovery plan using the fresh live screen elements when a local step fails.
     * Returns a Decision.Act, or null if the model isn't ready or says NONE.
     */
    fun replan(
        failedAction: String,
        reason: String,
        screenElements: String,
        appLabel: String?,
        triedSteps: Collection<String> = emptyList(),
        memoryHint: String? = null,
    ): ModelActions.Decision.Act? {
        val e = engine ?: return null
        if (!e.isInitialized() || screenElements.isBlank()) return null
        return try {
            val sys = replanPrompt(failedAction, reason, screenElements, appLabel, triedSteps, memoryHint)
            val conv = e.createConversation(ConversationConfig(
                systemInstruction = Contents.of(sys),
                thinkingConfig = ThinkingConfig(enableThinking = false),
                maxOutputToken = 96,
            ))
            val f = llmWorker.submit<String> {
                try {
                    val msg = conv.sendMessage("Pick the single best recovery action.")
                    msg.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }.trim()
                } finally { try { conv.close() } catch (_: Exception) { } }
            }
            val rawOut = try {
                f.get(TURN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {
                f.cancel(true)
                try { conv.close() } catch (_: Exception) { }
                return null
            }
            val cleaned = clean(rawOut)
            if (cleaned.isBlank() || cleaned.uppercase().startsWith("NONE")) return null
            val dec = ModelActions.parse(cleaned)
            dec as? ModelActions.Decision.Act
        } catch (_: Throwable) { null }
    }

    /** How the mini sounds (0.3.11): a warm, quick, human friend, never a corporate bot. */
    const val PERSONA = "Talk like a sharp, warm, funny friend on a phone call: relaxed, quick, natural contractions, a little humor when it fits. " +
        "Never sound like a corporate bot: never say \"Certainly\", \"As an AI\", \"I will now\", \"Action completed\" or \"How can I assist you\". " +
        "Don't narrate steps or read checklists; when you do something just say it simply. "

    /** Removes thinking blocks and markup the model may add. */
    fun clean(text: String): String {
        var s = text
        s = s.replace(Regex("(?s)<think>.*?</think>"), "")
        s = s.replace(Regex("(?s)<think>.*"), "")
        s = s.replace(Regex("[*_#`]"), "")
        return s.replace(Regex("\\s+"), " ").trim()
    }
}
