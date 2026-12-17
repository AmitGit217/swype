package com.draven.phonecontroller

/**
 * Conversation for the mini call, on the phone only. No model, no network.
 *
 * Decides, for each thing the user says, whether it is
 * - conversation the mini answers itself (greetings, identity and name questions even with speech mistakes,
 *   follow-ups, time and date, unclear small talk),
 * - a phone command (tap, open, scroll, taught skills), which the mini runs on the phone, or
 * - a big request (writing, research, planning, messages...), which is sent to the connected bot.
 * It remembers the last few turns of this call so follow-ups make sense, varies its replies, and answers in
 * English or Spanish depending on what was said.
 */
class MiniTalk(private val seed: Int = 0) {
    /**
     * CHAT: say [Out.say]. COMMAND: a phone action ([Out.action]) or plain steps to run ([Out.script] when set, else the text).
     * BIG: send it to the connected AI. MODEL: ask the on-device model ([LocalModel.decide]), which may act, send it on,
     * read the screen or answer. HANGUP: say goodbye and end.
     */
    enum class Kind { CHAT, COMMAND, BIG, HANGUP, MODEL }
    data class Out(val kind: Kind, val say: String = "", val lang: String = "en", val hangup: Boolean = false, val intent: String = "",
                /** Local phone action decided here: "search" (arg = query, "" opens Google) or "open" (arg = app). */
                val action: String = "", val arg: String = "",
                /** For COMMAND without an action: the plain task [Planner.plan] runs offline (wake name and polite words removed). */
                val script: String = "")

    private data class Turn(val user: String, val kind: Kind, val intent: String, val reply: String)
    private val turns = ArrayDeque<Turn>()
    private var lastLang = "en"
    private var counter = seed
    /** Last phone command in this call, for short follow-ups ("and WhatsApp", "search again"). */
    private var lastCmdKind = ""
    private var lastCmdTarget = ""
    /** What to search when the user says "yes" to "Should I search it on Google?". */
    private var pendingSearch = ""

    private fun command(user: String, lang: String, action: String, arg: String, kindName: String = action.ifEmpty { "command" }): Out {
        lastLang = lang
        if (action.isNotEmpty()) { lastCmdKind = action; lastCmdTarget = arg }
        remember(user, Kind.COMMAND, kindName, "")
        return Out(Kind.COMMAND, lang = lang, intent = kindName, action = action, arg = arg)
    }

    fun history(): List<String> = turns.map { it.user + " -> " + it.reply }

    /**
     * What was really said back for the last turn (the model's answer, or how a phone task ended), so follow-ups
     * like "why?", "now scroll down" or "actually send it to Mom" have the full thread (0.3.11).
     */
    fun noteReply(reply: String) {
        val last = turns.removeLastOrNull() ?: return
        turns.addLast(last.copy(reply = reply.take(200)))
    }

    // ---------- language ----------

    private val ES = setOf("hola", "qué", "que", "cómo", "como", "estás", "estas", "eres", "quién", "quien", "gracias",
        "adiós", "adios", "buenas", "tal", "tú", "sí", "yo", "bien", "vale", "oye", "dime", "sabes", "puedes", "llamas",
        "nombre", "español", "por", "favor", "hablas", "entiendes", "repite", "otra", "vez", "hora", "día", "dia",
        "escribe", "investiga", "busca", "abre", "toca", "soy", "te", "me", "y", "el", "la", "los", "las", "mi", "tu",
        "estoy", "muy", "también", "tambien", "nada", "luego", "hasta", "chao", "bueno", "claro", "verdad", "genial")
    private val EN = setOf("hello", "hi", "hey", "how", "are", "you", "what", "who", "is", "the", "thanks", "thank", "your",
        "name", "yes", "no", "good", "fine", "and", "do", "can", "tell", "me", "repeat", "again", "time",
        "really", "why", "write", "research", "open", "tap", "i", "am", "it", "that", "this", "so", "bye", "nice", "cool")

    fun language(text: String): String {
        val raw = text.lowercase()
        val w = MiniCall.words(raw)
        var es = w.count { it in ES }
        var en = w.count { it in EN }
        if (raw.any { it in "¿¡ñáéíóú" }) es += 2
        // Words shared by both ("me", "no", "a") count little; only a clear lead switches.
        return when {
            es > en -> "es"
            en > es -> "en"
            else -> lastLang
        }
    }

    // ---------- names ----------

    private fun strip(s: String) = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

    private fun lev(a: String, b: String): Int {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length)
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        return d[a.length][b.length]
    }

    /** Does a heard word sound like this name? "raven", "driven", "darvin" for "draven". */
    fun nameLike(word: String, name: String): Boolean {
        val w = strip(word).filter { it.isLetter() }
        val n = strip(name).filter { it.isLetter() }.removePrefix("mini")
        if (w.length < 3 || n.length < 3 || w == "mini") return false
        if (w == n) return true
        if (WakeMatcher.key(w) == WakeMatcher.key(n)) return true
        val maxDist = if (n.length >= 6) 2 else 1
        if (lev(w, n) <= maxDist) return true
        // Dropped first sound: "raven" for "draven".
        if (n.length >= 5 && lev(w, n.drop(1)) <= 1) return true
        return false
    }

    private fun mentionsName(w: List<String>, bot: String, mini: String): Boolean {
        val names = listOf(bot, mini.removePrefix("Mini ").removePrefix("mini ")).filter { it.isNotBlank() }
        return w.any { x -> names.any { nameLike(x, it) } }
    }

    // ---------- variety ----------

    private fun pick(options: List<String>): String {
        val last = turns.lastOrNull()?.reply
        val start = Math.floorMod(counter++, options.size)
        for (k in options.indices) {
            val o = options[(start + k) % options.size]
            if (o != last || options.size == 1) return o
        }
        return options[start]
    }

    private fun remember(user: String, kind: Kind, intent: String, reply: String) {
        turns.addLast(Turn(user, kind, intent, reply))
        while (turns.size > MAX_TURNS) turns.removeFirst()
    }

    private fun chat(user: String, intent: String, lang: String, reply: String): Out {
        lastLang = lang
        remember(user, Kind.CHAT, intent, reply)
        return Out(Kind.CHAT, reply, lang, intent = intent)
    }

    // ---------- main ----------

    private fun names(mini: String, bot: String) =
        listOf(bot, mini.removePrefix("Mini ").removePrefix("mini ")).filter { it.isNotBlank() }.distinctBy { it.lowercase() }

    /** Removes a (misheard) wake name said first: "the raven open WhatsApp" -> "open WhatsApp". */
    private fun stripName(text: String, mini: String, bot: String): String {
        for (n in names(mini, bot)) {
            val s = NameVariants.strip(text, n)
            if (s != text.trim()) return s
        }
        // Said at the end ("open WhatsApp Draven"): dropped only when what is left is a clear command,
        // so "are you Draven" stays a question about the name.
        for (n in names(mini, bot)) {
            val s = NameVariants.stripTrailing(text, n)
            if (s != text.trim() && PhoneCommands.natural(s)?.let { st -> st.isNotEmpty() && st.none { it is Step.NeedsModel } } == true) return s
        }
        return text
    }

    /** Plain runnable steps for a natural command, also with the name said at the end ("open WhatsApp Draven"). */
    private fun natural(text: String, mini: String, bot: String): String? {
        fun ok(t: String): Boolean = t.isNotBlank() && PhoneCommands.natural(t).let { it != null && it.isNotEmpty() && it.none { s -> s is Step.NeedsModel } }
        if (ok(text)) return text.trim()
        for (n in names(mini, bot)) {
            val s = NameVariants.stripTrailing(text, n)
            if (s != text.trim() && ok(s)) return s
        }
        return null
    }

    /**
     * @param phoneCanRun true when the mini can run this on the phone itself (taught skill or exact command).
     * @param modelReady the on-device model is loaded: anything the rules can't place becomes [Kind.MODEL].
     * @param aiConnected the connected AI is reachable: without a model, anything unplaced becomes [Kind.BIG].
     */
    fun respond(text: String, mini: String, bot: String, phoneCanRun: Boolean, profile: String = "",
                now: java.util.Calendar = java.util.Calendar.getInstance(),
                modelReady: Boolean = false, aiConnected: Boolean = false): Out {
        // A misheard wake name first ("the raven", "brave in") is not part of the request.
        val heard = text
        @Suppress("NAME_SHADOWING") val text = stripName(heard, mini, bot)
        val namedOnly = text != heard.trim() && MiniCall.words(text).none { it !in NameVariants.FILLERS }
        @Suppress("NAME_SHADOWING") val phoneCanRun = phoneCanRun || (text != heard.trim() && Planner.plan(text).let { p -> p.isNotEmpty() && p.none { it is Step.NeedsModel } })
        val w = MiniCall.words(text)
        val t = w.joinToString(" ")
        val lang = language(text)
        val es = lang == "es"
        fun L(en: String, sp: String) = if (es) sp else en

        if (namedOnly) return chat(heard, "name_only", lang, pick(if (es) listOf("¿Sí?", "Sí, dime.", "Aquí estoy, dime.") else listOf("Yes?", "Yes, I'm here.", "Hi, what can I do?")))
        if (t.isEmpty()) return chat(text, "empty", lang, L("Yes? I'm listening.", "¿Sí? Te escucho."))

        // A question the mini asked last turn ("What's your name?").
        if (turns.lastOrNull()?.intent == "ask_name" && w.size <= 4 && !phoneCanRun) {
            val name = w.filter { it !in setOf("i", "am", "i'm", "im", "my", "name", "is", "me", "llamo", "soy", "mi", "es", "me") }
                .joinToString(" ") { it.replaceFirstChar { c -> c.uppercase() } }
            if (name.isNotBlank()) return chat(text, "got_name", lang, L("Nice to meet you, " + name + ".", "Encantado, " + name + "."))
        }

        if (MiniCall.isHangup(text)) {
            val r = pick(if (es) listOf("Hasta luego.", "Adiós, hablamos luego.", "Vale, aquí estoy si me necesitas.")
                else listOf("Bye, talk soon.", "See you later.", "Okay, I'm here if you need me."))
            remember(text, Kind.HANGUP, "hangup", r)
            return Out(Kind.HANGUP, r, lang, hangup = true)
        }

        val set = w.toSet()

        // Questions the phone answers from what it can read itself: the screen, the open app, the battery.
        // Checked before identity and small talk, so "Kenia screen" is never small talk.
        if (ScreenAsk.isScreenQuestion(text)) return command(text, lang, "read_screen", "", "read_screen")
        if (ScreenAsk.isOpenAppQuestion(text)) return command(text, lang, "open_app", "", "open_app")
        if (ScreenAsk.isBatteryQuestion(text)) return command(text, lang, "battery", "", "battery")

        val hasMini = set.any { it in setOf("mini", "mini's", "minidraven") }
        val hasName = mentionsName(w, bot, mini)
        val question = text.contains('?') || set.any { it in setOf("are", "is", "who", "what", "so", "eres", "quién", "quien", "cuál", "cual", "cómo", "como") }

        // Identity and name questions, even with speech mistakes ("So You de Mini Raven").
        val identityPhrase = listOf("who are you", "what are you", "your name", "who am i talking", "quién eres", "quien eres",
            "cómo te llamas", "como te llamas", "tu nombre", "con quién hablo", "con quien hablo").any { t.contains(it) }
        val areYou = Regex("\\b(are you|r u|you are|is this|is that|eres|sos)\\b").containsMatchIn(t) ||
            Regex("^so (you|u)\\b").containsMatchIn(t) || (set.contains("you") && (hasMini || hasName))
        val aboutSelf = Regex("\\b(are you|r u|you are|eres)\\b.*\\b(robot|ai|human|real|person|alive|bot|machine|un robot|una ia|humano|real|persona)\\b").containsMatchIn(t)
        if (aboutSelf && !phoneCanRun) {
            return chat(text, "identity", lang, L("I'm " + mini + ", a small assistant that lives on your phone. Not a person, but I'm happy to talk.",
                "Soy " + mini + ", un pequeño asistente que vive en tu teléfono. No soy una persona, pero me encanta charlar."))
        }
        val doing = Regex("\\bwhat are you (doing|up to)\\b|\\bqué haces\\b|\\bque haces\\b").containsMatchIn(t)
        if (doing && !phoneCanRun) return chat(text, "doing", lang, pick(if (es) listOf("Aquí, charlando contigo. ¿Y tú?", "Esperando a ver qué me cuentas.") else listOf("Just here, talking with you. What about you?", "Waiting to hear what you'd like.")))
        if (identityPhrase || ((hasMini || hasName) && (areYou || question) && w.size <= 8 && !phoneCanRun) ||
            (hasMini && w.size <= 5 && !phoneCanRun)) {
            val asksBot = hasName && !hasMini && set.none { it in setOf("mini") }
            val r = if (asksBot && !identityPhrase) {
                pick(if (es) listOf("No, soy " + mini + ", la versión pequeña de " + bot + " en tu teléfono. " + bot + " solo entra cuando hace falta algo grande.",
                        "Casi: soy " + mini + ". Vivo aquí en el teléfono y llamo a " + bot + " solo para lo grande.")
                    else listOf("Not quite, I'm " + mini + ", the small one on your phone. I only call " + bot + " when something big comes up.",
                        "Close! I'm " + mini + ". I live here on the phone, and " + bot + " helps with the big stuff."))
            } else pick(if (es) listOf("Sí, soy " + mini + ". ¿Qué tal?", "El mismo, soy " + mini + ". Aquí en tu teléfono.",
                    "Sí, soy " + mini + ". Hablo contigo desde el teléfono.")
                else listOf("Yes, I'm " + mini + ". How's it going?", "That's me, " + mini + ". Right here on your phone.",
                    "Yes, " + mini + " here, talking with you from your phone."))
            return chat(text, "identity", lang, r)
        }

        // A search inside an app ("busca flamenco en YouTube", "play flamenco on YouTube"): plain steps on the phone.
        PhoneCommands.appSearch(text)?.let { st ->
            lastCmdKind = ""; lastCmdTarget = ""; lastLang = lang
            remember(text, Kind.COMMAND, "app_search", "")
            return Out(Kind.COMMAND, lang = lang, intent = "app_search", script = ModelActions.script(listOf(st)))
        }

        // Web searches are phone actions, also mixed English/Spanish and with speech mistakes.
        // Follow-ups first, so "search again for cats" is not a search for "again for cats".
        PhoneCommands.followUp(text, lastCmdKind, lastCmdTarget)?.let { return command(text, lang, it.kind, it.text, "follow_" + it.kind) }

        PhoneCommands.search(text)?.let { return command(text, lang, "search", it.query) }

        if (phoneCanRun) {
            val open = Planner.plan(PhoneCommands.stripPolite(text)).singleOrNull() as? Step.Open
            if (open != null) { lastCmdKind = "open"; lastCmdTarget = open.app }
            remember(text, Kind.COMMAND, "command", ""); return Out(Kind.COMMAND, lang = lang, script = text.trim())
        }

        // Polite or mixed English/Spanish commands the plain check missed ("can you open Chrome", "puedes go back").
        PhoneCommands.command(text)?.takeIf { st -> st.none { it is Step.Type } || !isBig(t, set) }?.let { st ->
            val open = st.singleOrNull() as? Step.Open
            if (open != null) { lastCmdKind = "open"; lastCmdTarget = open.app }
            remember(text, Kind.COMMAND, "command", "")
            return Out(Kind.COMMAND, lang = lang, intent = "polite_command", script = ModelActions.script(st))
        }

        // Follow-ups that depend on the last turns.
        val prev = turns.lastOrNull()
        if (t in setOf("repeat", "repeat that", "say that again", "what did you say", "pardon", "sorry what", "come again",
                "repite", "repite eso", "qué dijiste", "que dijiste", "cómo", "como dices", "otra vez")) {
            val last = turns.lastOrNull { it.reply.isNotBlank() }?.reply
            return chat(text, "repeat", lang, last ?: L("I haven't said anything yet.", "Todavía no he dicho nada."))
        }
        if (t in setOf("why", "why not", "and why", "por qué", "porque", "y por qué", "y porque")) {
            val r = if (prev?.kind == Kind.BIG) L("Because that one needs " + bot + ". I only do small things here.", "Porque eso lo necesita " + bot + ". Yo aquí solo hago cosas pequeñas.")
                else L("Just talking with you. Ask me anything small, or tell me what to tap.", "Por nada, solo charlo contigo. Pídeme algo pequeño o dime qué tocar.")
            return chat(text, "why", lang, r)
        }
        if (t in setOf("and you", "what about you", "you", "y tú", "y tu", "¿y tú")) {
            return chat(text, "and_you", lang, pick(if (es) listOf("Yo bien, gracias por preguntar.", "Muy bien, aquí contigo.") else listOf("I'm good, thanks for asking.", "Doing well, just here with you.")))
        }
        if (t in setOf("really", "are you sure", "seriously", "de verdad", "en serio", "seguro")) {
            return chat(text, "really", lang, L("Yes, really.", "Sí, de verdad."))
        }
        // "Should I search it on Google?" -> "yes".
        if (prev?.intent == "clarify" && pendingSearch.isNotBlank() && t in setOf("yes", "yeah", "yep", "ok", "okay", "sure", "please",
                "yes please", "do it", "go ahead", "sí", "si", "vale", "claro", "sí por favor", "si por favor", "dale", "venga", "hazlo")) {
            val q = pendingSearch; pendingSearch = ""
            return command(text, lang, "search", q)
        }
        if (t in setOf("yes", "yeah", "yep", "ok", "okay", "sure", "sí", "si", "vale", "claro", "no", "nope")) {
            val yes = t !in setOf("no", "nope")
            val r = when {
                prev?.intent == "how_are_you" && yes -> L("Glad to hear it. What are you up to?", "Me alegro. ¿Qué estás haciendo?")
                !yes -> pick(if (es) listOf("Vale, sin problema.", "Entendido.") else listOf("Okay, no problem.", "Got it."))
                else -> pick(if (es) listOf("Vale.", "Perfecto.", "Genial.") else listOf("Okay.", "Alright.", "Cool."))
            }
            return chat(text, "ack", lang, r)
        }

        // Greetings.
        if (set.any { it in setOf("hello", "hi", "hey", "hola", "buenas", "ey") } && w.size <= 4) {
            val again = turns.any { it.intent == "greeting" }
            val r = if (again) pick(if (es) listOf("¡Hola otra vez!", "Aquí sigo.") else listOf("Hey again!", "Still here."))
                else pick(if (es) listOf("¡Hola! ¿Qué tal?", "¡Hola! Aquí estoy.", "¡Buenas! Dime.") else listOf("Hi! How are you?", "Hey there! I'm here.", "Hello! What's up?"))
            return chat(text, "greeting", lang, r)
        }
        if (set.any { it in setOf("morning", "afternoon", "evening", "night", "días", "dias", "tardes", "noches") } &&
            set.any { it in setOf("good", "buenos", "buenas") }) {
            return chat(text, "greeting", lang, L("Hi! Good to hear you.", "¡Buenas! Qué gusto oírte."))
        }

        if (t.contains("how are you") || t.contains("how's it going") || t.contains("hows it going") || t.contains("how are you doing") ||
            t.contains("cómo estás") || t.contains("como estas") || t.contains("qué tal") || t.contains("que tal") || t.contains("cómo vas") || t.contains("como vas")) {
            return chat(text, "how_are_you", lang, pick(if (es) listOf("Bien, gracias. ¿Y tú?", "Muy bien, aquí contigo. ¿Tú qué tal?", "Todo bien por aquí. ¿Y tú cómo estás?")
                else listOf("I'm good, thanks. How about you?", "Pretty good, just here with you. And you?", "Doing well! How's your day?")))
        }
        if (t in setOf("good", "fine", "i'm good", "im good", "i am good", "not bad", "great", "bien", "muy bien", "estoy bien", "todo bien") ||
            Regex("^(i'm|im|i am|estoy) (good|fine|great|well|bien|ok|okay)$").matches(t)) {
            return chat(text, "user_good", lang, pick(if (es) listOf("¡Me alegro!", "Qué bien. ¿En qué andas?") else listOf("Glad to hear it!", "Nice. What are you up to?")))
        }
        if (t.contains("thank") || set.contains("gracias")) return chat(text, "thanks", lang, pick(if (es) listOf("De nada.", "Con gusto.", "Para eso estoy.") else listOf("You're welcome.", "Anytime.", "Happy to help.")))
        if (t in setOf("are you there", "you there", "can you hear me", "do you hear me", "estás ahí", "estas ahi", "me oyes", "me escuchas")) {
            return chat(text, "there", lang, pick(if (es) listOf("Sí, aquí estoy.", "Sí, te oigo.") else listOf("Yes, I'm here.", "Yes, I can hear you.")))
        }
        if (t.contains("what can you do") || t.contains("qué puedes hacer") || t.contains("que puedes hacer") || t.contains("what do you do")) {
            return chat(text, "capabilities", lang, L("I can tap, type, scroll, go back or home, open apps, read the screen, and chat with you. Big things I pass to " + bot + ".",
                "Puedo tocar, escribir, deslizar, volver, ir a inicio, abrir apps, leer la pantalla y charlar contigo. Lo grande se lo paso a " + bot + "."))
        }
        if (t.contains("instructions") || t.contains("instrucciones") || t.contains("your profile")) {
            return chat(text, "profile", lang, profile.ifBlank { L(bot + " hasn't given me instructions yet.", bot + " todavía no me ha dado instrucciones.") })
        }
        if (set.contains("joke") || set.contains("chiste")) {
            return chat(text, "joke", lang, pick(if (es) listOf("¿Qué le dice un semáforo a otro? No me mires, me estoy cambiando.", "¿Por qué el libro de matemáticas estaba triste? Porque tenía muchos problemas.")
                else listOf("Why did the phone go to school? To improve its contacts.", "I'm reading a book about anti-gravity. It's impossible to put down.")))
        }
        if (t.contains("your voice") || t.contains("tu voz") || t.contains("sound like")) {
            return chat(text, "voice", lang, L("This is the voice your phone has built in. It works offline.", "Esta es la voz que trae tu teléfono. Funciona sin internet."))
        }
        if ((set.contains("time") && set.any { it in setOf("what", "whats", "what's", "tell", "is", "it") }) || t.contains("qué hora") || t.contains("que hora") || t.contains("la hora")) {
            val h = now.get(java.util.Calendar.HOUR_OF_DAY); val m = now.get(java.util.Calendar.MINUTE)
            val r = if (es) "Son las " + (if (h % 12 == 0) 12 else h % 12) + ":" + m.toString().padStart(2, '0') + "."
                else "It's " + (if (h % 12 == 0) 12 else h % 12) + ":" + m.toString().padStart(2, '0') + (if (h < 12) " AM." else " PM.")
            return chat(text, "time", lang, r)
        }
        if ((set.contains("date") || set.contains("day")) && set.any { it in setOf("what", "whats", "what's", "which", "today", "is") } || t.contains("qué día") || t.contains("que dia") || t.contains("fecha")) {
            val loc = if (es) java.util.Locale("es", "ES") else java.util.Locale.US
            val d = java.text.SimpleDateFormat("EEEE, d MMMM", loc).format(now.time)
            return chat(text, "date", lang, L("Today is " + d + ".", "Hoy es " + d + "."))
        }
        if (t.contains("do you know my name") || t.contains("sabes mi nombre") || t.contains("sabes cómo me llamo") || t.contains("sabes como me llamo")) {
            return chat(text, "ask_name", lang, L("I don't know it yet. What's your name?", "Todavía no lo sé. ¿Cómo te llamas?"))
        }

        // Big requests: only things that really need the full AI.
        if (isBig(t, set)) {
            remember(text, Kind.BIG, "big", "")
            lastLang = lang
            return Out(Kind.BIG, lang = lang)
        }

        // Nothing above matched. Never a dead end: a natural phone command, else the on-device model, else the
        // connected AI, else one short question back.
        natural(text, mini, bot)?.let { script ->
            val st = PhoneCommands.natural(script)
            val open = st?.singleOrNull() as? Step.Open
            if (open != null) { lastCmdKind = "open"; lastCmdTarget = open.app }
            lastLang = lang
            remember(text, Kind.COMMAND, "natural_command", "")
            return Out(Kind.COMMAND, lang = lang, intent = "natural_command", script = st?.let { ModelActions.script(it) } ?: script)
        }
        if (modelReady) {
            lastLang = lang
            remember(text, Kind.MODEL, "model", "")
            return Out(Kind.MODEL, lang = lang, intent = "model")
        }
        if (aiConnected) {
            lastLang = lang
            remember(text, Kind.BIG, "big", "")
            return Out(Kind.BIG, lang = lang, intent = "big")
        }
        val asks = text.contains('?') || set.any { it in setOf("what", "whats", "what's", "who", "why", "how", "where", "when", "which",
            "does", "is", "are", "que", "qué", "quien", "quién", "como", "cómo", "donde", "dónde", "cuando", "cuándo", "cual", "cuál", "sabes") }
        if (asks) {
            pendingSearch = text.trim().trimEnd('?', '.', '!').trimStart('¿', '¡').trim()
            return chat(text, "clarify", lang, pick(if (es) listOf("Eso no lo sé sin internet. ¿Lo busco en Google?", "No lo sé desde aquí. ¿Quieres que lo busque en Google?")
                else listOf("I don't know that offline. Should I search it on Google?", "I can't tell from here. Want me to search it on Google?")))
        }
        pendingSearch = ""
        return chat(text, "clarify", lang, pick(if (es) listOf("¿Quieres que abra una app, deslice o busque algo?", "¿Abro una app, deslizo o busco algo?")
            else listOf("Do you want me to open an app, scroll, or search?", "Should I open an app, scroll, or search for something?")))
    }

    companion object {
        /** Exchanges kept for this call (a sliding window, oldest dropped first). */
        const val MAX_TURNS = 8
        private val BIG_WORDS = setOf(
            "research", "summarize", "summarise", "summary", "translate", "explain", "analyze", "analyse", "analysis", "plan",
            "draft", "compose", "essay", "article", "email", "emails", "report", "recommend", "recommendation", "compare",
            "calculate", "code", "program", "recipe", "itinerary", "schedule", "news", "weather", "investiga", "investigar",
            "resume", "resumen", "traduce", "traducir", "explica", "explicar", "analiza", "planifica", "redacta", "redactar",
            "correo", "informe", "recomienda", "compara", "calcula", "noticias", "tiempo", "clima", "receta")
        private val BIG_PHRASES = listOf("write me", "write a", "write an", "write the", "write some", "look up", "search for",
            "search the web", "find out", "tell me about", "what is the", "what's the", "who is", "who was", "how do i", "how to",
            "send a message", "send an email", "send a whatsapp", "book a", "order a", "order me", "make a list", "give me ideas",
            "escríbeme", "escribeme", "escribe un", "escribe una", "busca información", "busca informacion", "qué es", "que es",
            "quién es", "quien es", "cómo se", "como se", "manda un mensaje", "envía un", "envia un", "reserva", "hazme una lista")

        fun isBig(t: String, set: Set<String> = t.split(" ").toSet()): Boolean =
            set.any { it in BIG_WORDS } || BIG_PHRASES.any { (" " + t + " ").contains(" " + it + " ") || t.startsWith(it) }
    }
}
