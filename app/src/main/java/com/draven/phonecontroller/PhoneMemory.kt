package com.draven.phonecontroller

import org.json.JSONArray
import org.json.JSONObject

/**
 * 100% offline, on-phone personal memory & shortcuts (pure JVM, zero cloud, zero paid APIs).
 * Remembers frequently used apps, contacts/aliases, typed phrases, and personal shortcuts.
 * Every stored string passes [MiniLearn.safe] so secrets/PINs/passwords/tokens are never saved.
 */
data class ContactEntry(
    val alias: String,
    val name: String,
    val app: String = "",
    val count: Int = 1,
    val lastUsed: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("alias", alias).put("name", name).put("app", app)
        .put("count", count).put("last_used", lastUsed)

    companion object {
        fun fromJson(j: JSONObject): ContactEntry? {
            val alias = j.optString("alias", "").trim().take(40)
            val name = j.optString("name", "").trim().take(60)
            if (alias.isEmpty() || name.isEmpty()) return null
            return ContactEntry(
                alias = alias,
                name = name,
                app = j.optString("app", "").trim().take(40),
                count = j.optInt("count", 1).coerceAtLeast(1),
                lastUsed = j.optLong("last_used", 0L),
            )
        }
    }
}

data class AppEntry(
    val name: String,
    val count: Int = 1,
    val lastUsed: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("name", name).put("count", count).put("last_used", lastUsed)

    companion object {
        fun fromJson(j: JSONObject): AppEntry? {
            val name = j.optString("name", "").trim().take(40)
            if (name.isEmpty()) return null
            return AppEntry(name, j.optInt("count", 1).coerceAtLeast(1), j.optLong("last_used", 0L))
        }
    }
}

data class ShortcutEntry(
    val trigger: String,
    val script: String,
    val hits: Int = 1,
    val pinned: Boolean = false,
    val lastUsed: Long = 0L,
) {
    fun isActive(): Boolean = pinned || hits >= PhoneMemory.AUTO_PROMOTE_HITS

    fun toJson(): JSONObject = JSONObject()
        .put("trigger", trigger).put("script", script)
        .put("hits", hits).put("pinned", pinned).put("last_used", lastUsed)

    companion object {
        fun fromJson(j: JSONObject): ShortcutEntry? {
            val trigger = j.optString("trigger", "").trim().take(80)
            val script = j.optString("script", "").trim().take(500)
            if (trigger.isEmpty() || script.isEmpty()) return null
            return ShortcutEntry(
                trigger = trigger,
                script = script,
                hits = j.optInt("hits", 1).coerceAtLeast(1),
                pinned = j.optBoolean("pinned", false),
                lastUsed = j.optLong("last_used", 0L),
            )
        }
    }
}

data class PhraseEntry(
    val text: String,
    val count: Int = 1,
    val lastUsed: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("text", text).put("count", count).put("last_used", lastUsed)

    companion object {
        fun fromJson(j: JSONObject): PhraseEntry? {
            val text = j.optString("text", "").trim().take(80)
            if (text.isEmpty()) return null
            return PhraseEntry(text, j.optInt("count", 1).coerceAtLeast(1), j.optLong("last_used", 0L))
        }
    }
}

data class PhoneMemoryState(
    val apps: List<AppEntry> = emptyList(),
    val contacts: List<ContactEntry> = emptyList(),
    val shortcuts: List<ShortcutEntry> = emptyList(),
    val phrases: List<PhraseEntry> = emptyList(),
) {
    fun toJson(): String = JSONObject()
        .put("apps", JSONArray(apps.map { it.toJson() }))
        .put("contacts", JSONArray(contacts.map { it.toJson() }))
        .put("shortcuts", JSONArray(shortcuts.map { it.toJson() }))
        .put("phrases", JSONArray(phrases.map { it.toJson() }))
        .toString()

    fun summaryJson(): JSONObject = JSONObject()
        .put("apps", apps.size)
        .put("contacts", contacts.size)
        .put("active_shortcuts", shortcuts.count { it.isActive() })
        .put("phrases", phrases.size)

    /** Compact personal facts for Draven escalations (already scrubbed by MiniLearn.safe). */
    fun factsJson(maxItems: Int = 8): JSONObject {
        val cap = maxItems.coerceIn(1, 20)
        return JSONObject()
            .put("apps", JSONArray(apps.sortedByDescending { it.count }.take(cap).map { it.name }))
            .put(
                "contacts",
                JSONArray(
                    contacts.sortedByDescending { it.count }.take(cap).map { c ->
                        JSONObject().put("alias", c.alias).put("name", c.name).apply {
                            if (c.app.isNotBlank()) put("app", c.app)
                        }
                    },
                ),
            )
            .put(
                "shortcuts",
                JSONArray(
                    shortcuts.filter { it.isActive() }.sortedByDescending { it.hits }.take(cap).map { s ->
                        JSONObject().put("trigger", s.trigger).put("script", s.script.take(120))
                    },
                ),
            )
            .put("phrases", JSONArray(phrases.sortedByDescending { it.count }.take(cap).map { it.text }))
    }

    companion object {
        val EMPTY = PhoneMemoryState()

        fun fromJson(raw: String): PhoneMemoryState = try {
            val o = JSONObject(raw)
            fun <T> readArr(key: String, parse: (JSONObject) -> T?): List<T> {
                val a = o.optJSONArray(key) ?: return emptyList()
                return (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let(parse) }
            }
            PhoneMemoryState(
                apps = readArr("apps", AppEntry::fromJson).take(PhoneMemory.MAX_APPS),
                contacts = readArr("contacts", ContactEntry::fromJson).take(PhoneMemory.MAX_CONTACTS),
                shortcuts = readArr("shortcuts", ShortcutEntry::fromJson).take(PhoneMemory.MAX_SHORTCUTS),
                phrases = readArr("phrases", PhraseEntry::fromJson).take(PhoneMemory.MAX_PHRASES),
            )
        } catch (_: Throwable) {
            EMPTY
        }
    }
}

sealed class MemoryCommand {
    data class SaveShortcut(val trigger: String, val script: String) : MemoryCommand()
    data class SaveContact(val alias: String, val name: String, val app: String) : MemoryCommand()
    data class Forget(val key: String) : MemoryCommand()
    object Recall : MemoryCommand()
}

object PhoneMemory {
    const val MAX_APPS = 30
    const val MAX_CONTACTS = 40
    const val MAX_SHORTCUTS = 40
    const val MAX_PHRASES = 20
    const val AUTO_PROMOTE_HITS = 2
    const val SHORTCUT_MATCH_MIN = 0.78

    private val MESSAGING_APPS = setOf(
        "whatsapp", "telegram", "messages", "mensajes", "signal", "instagram", "messenger", "discord", "slack",
    )

    private val NON_CONTACT_TAPS = setOf(
        "send", "enviar", "back", "atras", "search", "buscar", "new", "nuevo", "chats", "calls", "llamadas",
        "settings", "ajustes", "menu", "more", "mas", "ok", "cancel", "cancelar", "allow", "permitir", "close",
        "cerrar", "done", "listo", "next", "siguiente", "skip", "omitir", "reply", "responder", "delete", "borrar",
    )

    private val SHORTCUT_CMD = Regex(
        "^(?:remember|save|add|create|guarda|guardar|recuerda|crea)\\s+(?:a\\s+|un\\s+)?(?:shortcut|atajo)\\s+(.+?)\\s*(?::|=|\\bas\\b|\\bcomo\\b|\\bto\\b|\\bpara\\b)\\s*(.+)$",
        RegexOption.IGNORE_CASE,
    )

    private val CONTACT_CMD = Regex(
        "^(?:remember(?:\\s+that)?|recuerda(?:\\s+que)?)\\s+(?:my\\s+|mi\\s+)?([\\p{L}0-9 _-]{1,28}?)\\s+(?:is|es)\\s+([\\p{L}0-9 ._-]{1,40}?)(?:\\s+(?:on|in|en)\\s+([\\p{L}0-9 ]{2,24}))?$",
        RegexOption.IGNORE_CASE,
    )

    private val FORGET_CMD = Regex(
        "^(?:forget|delete|remove|olvida|borra|elimina)\\s+(?:the\\s+|my\\s+|el\\s+|mi\\s+)?(?:shortcut\\s+|atajo\\s+|contact\\s+|contacto\\s+)?(.+)$",
        RegexOption.IGNORE_CASE,
    )

    private val RECALL_PHRASES = setOf(
        "what do you remember", "show my memory", "my shortcuts", "list shortcuts", "show shortcuts",
        "que recuerdas", "mis atajos", "ver atajos", "mostrar atajos", "mi memoria",
    )

    /** Parses explicit EN/ES voice or text memory commands. Returns null for normal requests. */
    fun parseCommand(raw: String): MemoryCommand? {
        val text = raw.trim().trimEnd('.', '!', '?').trim()
        if (text.isEmpty()) return null
        val norm = MiniMatch.norm(text)
        if (norm in RECALL_PHRASES) return MemoryCommand.Recall

        SHORTCUT_CMD.find(text)?.let { m ->
            val trigger = m.groupValues[1].trim().trim('"', '\'', '“', '”')
            val script = m.groupValues[2].trim().trim('"', '\'', '“', '”')
            if (trigger.isNotEmpty() && script.isNotEmpty()) {
                return MemoryCommand.SaveShortcut(trigger, script)
            }
        }
        CONTACT_CMD.find(text)?.let { m ->
            val alias = m.groupValues[1].trim().trim('"', '\'', '“', '”')
            val name = m.groupValues[2].trim().trim('"', '\'', '“', '”')
            val app = m.groupValues[3].trim().let { if (it.isEmpty()) "" else PhoneCommands.openName(it) }
            if (alias.isNotEmpty() && name.isNotEmpty()) {
                return MemoryCommand.SaveContact(alias, name, app)
            }
        }
        FORGET_CMD.find(text)?.let { m ->
            val key = m.groupValues[1].trim().trim('"', '\'', '“', '”')
            if (key.isNotEmpty() && key.split(' ').size <= 5) {
                return MemoryCommand.Forget(key)
            }
        }
        return null
    }

    /**
     * "delete"/"remove"/"borra" are everyday phone verbs ("delete that photo", "borra el mensaje").
     * A bare [MemoryCommand.Forget] is only treated as a memory command when the user names memory
     * (shortcut/atajo/contact/contacto/memory/memoria) or the key matches something actually saved;
     * otherwise the utterance falls through to normal handling.
     */
    fun shouldHandleForget(state: PhoneMemoryState, raw: String, cmd: MemoryCommand.Forget): Boolean {
        val words = MiniMatch.words(raw)
        if (words.any { it in MEMORY_WORDS }) return true
        val k = MiniMatch.norm(cmd.key)
        if (k.isEmpty()) return false
        return state.shortcuts.any { MiniMatch.norm(it.trigger) == k } ||
            state.contacts.any { MiniMatch.norm(it.alias) == k || MiniMatch.norm(it.name) == k } ||
            state.phrases.any { MiniMatch.norm(it.text) == k }
    }

    private val MEMORY_WORDS = setOf("shortcut", "shortcuts", "atajo", "atajos", "contact", "contacts",
        "contacto", "contactos", "memory", "memoria")

    /** Executes a parsed [MemoryCommand] against [state], returning updated state + spoken reply (EN/ES). */
    fun applyCommand(state: PhoneMemoryState, cmd: MemoryCommand, lang: String, now: Long): Pair<PhoneMemoryState, String> {
        val es = lang == "es"
        return when (cmd) {
            is MemoryCommand.SaveShortcut -> {
                if (!MiniLearn.safe(cmd.trigger) || !MiniLearn.safe(cmd.script)) {
                    return state to (if (es) "No guardo contraseñas ni códigos en memoria." else "I don't store passwords or codes in memory.")
                }
                val resolvedScript = PhoneCommands.stripPolite(cmd.script)
                if (Skill.check(resolvedScript) != null) {
                    return state to (if (es) "Ese atajo necesita pasos locales como abrir, tocar o buscar." else "That shortcut needs local phone steps like open, tap, or search.")
                }
                val next = saveShortcut(state, cmd.trigger, resolvedScript, pinned = true, now = now)
                next to (if (es) "Listo, guardé el atajo ${cmd.trigger}." else "Saved shortcut ${cmd.trigger}.")
            }
            is MemoryCommand.SaveContact -> {
                if (!MiniLearn.safe(cmd.alias) || !MiniLearn.safe(cmd.name)) {
                    return state to (if (es) "No puedo guardar eso por seguridad." else "I can't save that for safety.")
                }
                val next = saveContact(state, cmd.alias, cmd.name, cmd.app, now)
                val appNote = if (cmd.app.isNotBlank()) (if (es) " en ${cmd.app}" else " on ${cmd.app}") else ""
                next to (if (es) "Anotado: ${cmd.alias} es ${cmd.name}$appNote." else "Got it, ${cmd.alias} is ${cmd.name}$appNote.")
            }
            is MemoryCommand.Forget -> {
                val (next, removed) = forget(state, cmd.key)
                val msg = if (removed) {
                    if (es) "Olvidé ${cmd.key}." else "Forgot ${cmd.key}."
                } else {
                    if (es) "No tenía guardado ${cmd.key}." else "I didn't have ${cmd.key} saved."
                }
                next to msg
            }
            MemoryCommand.Recall -> state to describe(state, lang)
        }
    }

    fun saveShortcut(state: PhoneMemoryState, trigger: String, script: String, pinned: Boolean, now: Long): PhoneMemoryState {
        val t = trigger.trim().take(80)
        val s = script.trim().take(500)
        if (t.isEmpty() || s.isEmpty() || !MiniLearn.safe(t) || !MiniLearn.safe(s)) return state
        val tn = MiniMatch.norm(t)
        val existing = state.shortcuts.firstOrNull { MiniMatch.norm(it.trigger) == tn }
        val updated = ShortcutEntry(
            trigger = t,
            script = s,
            hits = (existing?.hits ?: 0) + 1,
            pinned = pinned || (existing?.pinned == true),
            lastUsed = now,
        )
        val merged = (state.shortcuts.filter { MiniMatch.norm(it.trigger) != tn } + updated)
            .sortedWith(compareByDescending<ShortcutEntry> { it.pinned }.thenByDescending { it.hits }.thenByDescending { it.lastUsed })
            .take(MAX_SHORTCUTS)
        return state.copy(shortcuts = merged)
    }

    fun saveContact(state: PhoneMemoryState, alias: String, name: String, app: String, now: Long): PhoneMemoryState {
        val a = alias.trim().take(40)
        val n = name.trim().take(60)
        val ap = app.trim().take(40)
        if (a.isEmpty() || n.isEmpty() || !MiniLearn.safe(a) || !MiniLearn.safe(n)) return state
        val an = MiniMatch.norm(a)
        val existing = state.contacts.firstOrNull { MiniMatch.norm(it.alias) == an }
        val updated = ContactEntry(
            alias = a,
            name = n,
            app = ap.ifBlank { existing?.app ?: "" },
            count = (existing?.count ?: 0) + 1,
            lastUsed = now,
        )
        val merged = (state.contacts.filter { MiniMatch.norm(it.alias) != an } + updated)
            .sortedWith(compareByDescending<ContactEntry> { it.count }.thenByDescending { it.lastUsed })
            .take(MAX_CONTACTS)
        return state.copy(contacts = merged)
    }

    fun recordApp(state: PhoneMemoryState, app: String, now: Long): PhoneMemoryState {
        val name = PhoneCommands.openName(app.trim()).take(40)
        if (name.isEmpty() || !MiniLearn.safe(name)) return state
        val nn = MiniMatch.norm(name)
        val existing = state.apps.firstOrNull { MiniMatch.norm(it.name) == nn }
        val updated = AppEntry(name = existing?.name ?: name, count = (existing?.count ?: 0) + 1, lastUsed = now)
        val merged = (state.apps.filter { MiniMatch.norm(it.name) != nn } + updated)
            .sortedWith(compareByDescending<AppEntry> { it.count }.thenByDescending { it.lastUsed })
            .take(MAX_APPS)
        return state.copy(apps = merged)
    }

    fun recordPhrase(state: PhoneMemoryState, phrase: String, now: Long): PhoneMemoryState {
        val p = phrase.trim().take(80)
        if (p.length < 3 || !MiniLearn.safe(p)) return state
        val pn = MiniMatch.norm(p)
        if (pn.isEmpty()) return state
        val existing = state.phrases.firstOrNull { MiniMatch.norm(it.text) == pn }
        val updated = PhraseEntry(text = p, count = (existing?.count ?: 0) + 1, lastUsed = now)
        val merged = (state.phrases.filter { MiniMatch.norm(it.text) != pn } + updated)
            .sortedWith(compareByDescending<PhraseEntry> { it.count }.thenByDescending { it.lastUsed })
            .take(MAX_PHRASES)
        return state.copy(phrases = merged)
    }

    fun forget(state: PhoneMemoryState, rawKey: String): Pair<PhoneMemoryState, Boolean> {
        val k = MiniMatch.norm(rawKey)
        if (k.isEmpty()) return state to false
        val newShortcuts = state.shortcuts.filter { MiniMatch.norm(it.trigger) != k }
        val newContacts = state.contacts.filter { MiniMatch.norm(it.alias) != k && MiniMatch.norm(it.name) != k }
        val newPhrases = state.phrases.filter { MiniMatch.norm(it.text) != k }
        val changed = newShortcuts.size != state.shortcuts.size ||
            newContacts.size != state.contacts.size ||
            newPhrases.size != state.phrases.size
        return state.copy(shortcuts = newShortcuts, contacts = newContacts, phrases = newPhrases) to changed
    }

    /**
     * Auto-learns apps, contacts, phrases, and repeated utterance->script shortcuts from a verified run.
     * Never stores anything flagged by [MiniLearn.safe].
     */
    fun recordVerifiedTask(state: PhoneMemoryState, utterance: String, script: String, now: Long): PhoneMemoryState {
        val steps = Planner.plan(script)
        if (steps.isEmpty() || steps.any { it is Step.NeedsModel }) return state
        var cur = state
        var activeMessagingApp = ""
        for (s in steps) {
            when (s) {
                is Step.Open -> {
                    cur = recordApp(cur, s.app, now)
                    activeMessagingApp = if (MiniMatch.norm(s.app) in MESSAGING_APPS) s.app else ""
                }
                is Step.Search -> {
                    if (s.app.isNotBlank()) cur = recordApp(cur, s.app, now)
                }
                is Step.Tap -> {
                    val lbl = s.label.trim()
                    val ln = MiniMatch.norm(lbl)
                    if (activeMessagingApp.isNotBlank() && lbl.isNotEmpty() && !lbl.startsWith("@") &&
                        ln !in NON_CONTACT_TAPS && lbl.split(' ').size <= 3 && MiniLearn.safe(lbl)
                    ) {
                        cur = saveContact(cur, lbl, lbl, activeMessagingApp, now)
                        activeMessagingApp = ""
                    }
                }
                is Step.Type -> {
                    cur = recordPhrase(cur, s.text, now)
                }
                else -> {}
            }
        }
        val u = utterance.trim()
        val sc = script.trim()
        if (u.isNotEmpty() && sc.isNotEmpty() && MiniMatch.norm(u) != MiniMatch.norm(sc) &&
            MiniLearn.safe(u) && MiniLearn.safe(sc) && Skill.check(sc) == null
        ) {
            cur = saveShortcut(cur, u, sc, pinned = false, now = now)
        }
        return cur
    }

    /** Fast-path 0ms shortcut lookup: matches pinned shortcuts or auto-promoted shortcuts (>= 2 verified hits). */
    fun matchShortcut(state: PhoneMemoryState, task: String, minScore: Double = SHORTCUT_MATCH_MIN): ShortcutEntry? {
        val active = state.shortcuts.filter { it.isActive() }
        if (active.isEmpty()) return null
        return active
            .map { s -> s to MiniMatch.score(task, s.trigger) }
            .filter { it.second >= minScore }
            .maxWithOrNull(compareBy<Pair<ShortcutEntry, Double>> { it.second }.thenBy { it.first.pinned }.thenBy { it.first.hits })
            ?.first
    }

    /**
     * Expands known contact aliases inside an offline script (e.g. `tap mom` -> `tap María`)
     * without touching unrelated steps.
     */
    fun expandScript(state: PhoneMemoryState, script: String): String {
        if (state.contacts.isEmpty()) return script
        val steps = Planner.plan(script)
        if (steps.isEmpty() || steps.any { it is Step.NeedsModel }) return script
        var changed = false
        val mapped = steps.map { s ->
            if (s is Step.Tap) {
                val tn = MiniMatch.norm(s.label)
                val hit = state.contacts.firstOrNull { MiniMatch.norm(it.alias) == tn && MiniMatch.norm(it.name) != tn }
                if (hit != null) { changed = true; Step.Tap(hit.name) } else s
            } else s
        }
        return if (changed) ModelActions.script(mapped) else script
    }

    /**
     * Compact 1-line memory hint injected into the warm per-turn delta (never the static system prompt)
     * so KV-cache prefix reuse stays intact while Qwen knows the user's contacts, top apps, and shortcuts.
     */
    fun promptHint(state: PhoneMemoryState, utterance: String, maxChars: Int = 220): String? {
        val parts = ArrayList<String>()
        val uWords = MiniMatch.words(utterance)

        val matchedContacts = state.contacts.filter { c ->
            val aw = MiniMatch.words(c.alias)
            aw.isNotEmpty() && aw.any { it in uWords }
        }
        val contacts = (matchedContacts + state.contacts.filter { it !in matchedContacts }).take(3)
        if (contacts.isNotEmpty()) {
            val cStr = contacts.joinToString(", ") { c ->
                val app = if (c.app.isNotBlank()) " (${c.app})" else ""
                if (MiniMatch.norm(c.alias) == MiniMatch.norm(c.name)) "${c.name}$app" else "${c.alias}=${c.name}$app"
            }
            parts.add("Contacts: $cStr")
        }

        val topApps = state.apps.take(3).map { it.name }
        if (topApps.isNotEmpty()) {
            parts.add("Top apps: ${topApps.joinToString(", ")}")
        }

        val activeShortcuts = state.shortcuts.filter { it.isActive() }.take(3).map { it.trigger }
        if (activeShortcuts.isNotEmpty()) {
            parts.add("Shortcuts: ${activeShortcuts.joinToString(", ")}")
        }

        if (parts.isEmpty()) return null
        val joined = parts.joinToString(" | ")
        return if (joined.length <= maxChars) joined else joined.take(maxChars - 1).trimEnd() + "…"
    }

    /** Short spoken summary of what is saved on-phone. */
    fun describe(state: PhoneMemoryState, lang: String): String {
        val es = lang == "es"
        val activeShortcuts = state.shortcuts.filter { it.isActive() }
        if (state.contacts.isEmpty() && activeShortcuts.isEmpty() && state.apps.isEmpty()) {
            return if (es) "Todavía no tengo recuerdos ni atajos guardados en el teléfono."
            else "I don't have any personal shortcuts or contacts saved on the phone yet."
        }
        val bits = ArrayList<String>()
        if (activeShortcuts.isNotEmpty()) {
            val names = activeShortcuts.take(4).joinToString(", ") { it.trigger }
            bits.add(if (es) "atajos: $names" else "shortcuts: $names")
        }
        if (state.contacts.isNotEmpty()) {
            val names = state.contacts.take(4).joinToString(", ") {
                if (MiniMatch.norm(it.alias) == MiniMatch.norm(it.name)) it.name else "${it.alias} (${it.name})"
            }
            bits.add(if (es) "contactos: $names" else "contacts: $names")
        }
        if (state.apps.isNotEmpty() && bits.size < 2) {
            bits.add((if (es) "apps frecuentes: " else "frequent apps: ") + state.apps.take(3).joinToString(", ") { it.name })
        }
        return (if (es) "Recuerdo " else "I remember ") + bits.joinToString("; ") + "."
    }
}
