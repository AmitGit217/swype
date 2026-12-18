package com.draven.phonecontroller

import android.content.Context
import java.security.SecureRandom

/** Which brain plans the steps. DEMO is free and local; the others use the user's own key. */
enum class Provider(val label: String, val defaultModel: String, val defaultBase: String, val needsKey: Boolean) {
    DEMO("Free demo (no key)", "", "", false),
    OPENAI("OpenAI", "gpt-4o-mini", "https://api.openai.com/v1", true),
    ANTHROPIC("Anthropic (Claude)", "claude-3-5-haiku-latest", "https://api.anthropic.com/v1", true),
    GEMINI("Google Gemini", "gemini-2.0-flash", "https://generativelanguage.googleapis.com/v1beta", true),
    OPENROUTER("OpenRouter (any model)", "openai/gpt-4o-mini", "https://openrouter.ai/api/v1", true),
    CUSTOM("OpenAI-compatible URL (Ollama, LM Studio...)", "llama3.1", "http://127.0.0.1:11434/v1", false);
}

data class ModelConfig(val provider: Provider, val model: String, val baseUrl: String, val apiKey: String)

object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun model(c: Context): ModelConfig {
        val prov = runCatching { Provider.valueOf(p(c).getString("provider", "DEMO")!!) }.getOrDefault(Provider.DEMO)
        val model = p(c).getString("model", "")!!.ifBlank { prov.defaultModel }
        val base = p(c).getString("baseUrl", "")!!.ifBlank { prov.defaultBase }
        return ModelConfig(prov, model.trim(), base.trim().trimEnd('/'), p(c).getString("apiKey", "")!!.trim())
    }

    fun saveModel(c: Context, provider: Provider, model: String, baseUrl: String, apiKey: String) {
        p(c).edit().putString("provider", provider.name).putString("model", model.trim())
            .putString("baseUrl", baseUrl.trim()).putString("apiKey", apiKey.trim()).apply()
    }

    fun rawModel(c: Context) = p(c).getString("model", "")!!
    fun rawBase(c: Context) = p(c).getString("baseUrl", "")!!
    fun rawKey(c: Context) = p(c).getString("apiKey", "")!!

    fun allowIntents(c: Context) = p(c).getBoolean("allowIntents", false)
    fun setAllowIntents(c: Context, v: Boolean) = p(c).edit().putBoolean("allowIntents", v).apply()

    fun localServer(c: Context) = p(c).getBoolean("localServer", false)
    fun setLocalServer(c: Context, v: Boolean) = p(c).edit().putBoolean("localServer", v).apply()

    /** Remote control across the internet through a free relay. Off until the user turns it on. */
    const val DEFAULT_RELAY = "https://ntfy.sh"
    /**
     * Remote control. A paired phone turns it on by itself once the accessibility service runs, unless the
     * user switched it off in Advanced (remoteOff).
     */
    fun remote(c: Context) = p(c).getBoolean("remote", false)
    fun remoteOff(c: Context) = p(c).getBoolean("remoteOff", false)
    fun setRemoteOff(c: Context, v: Boolean) = p(c).edit().putBoolean("remoteOff", v).apply()
    fun autoRemote(c: Context) {
        if (!remote(c) && !remoteOff(c)) { setRemote(c, true); StepLog.add("🌐 Remote control on · connecting to " + botLabel(c)) }
    }
    fun setRemote(c: Context, v: Boolean) = p(c).edit().putBoolean("remote", v).apply()
    fun relay(c: Context) = p(c).getString("relay", "")!!.trim().ifBlank { DEFAULT_RELAY }
    fun setRelay(c: Context, v: String) = p(c).edit().putString("relay", v.trim()).apply()

    /** True once a real command from the paired AI arrived with this pair code: the pairing step ticks itself. */
    fun remoteUsed(c: Context) = p(c).getBoolean("remoteUsed", false)
    fun setRemoteUsed(c: Context, v: Boolean) = p(c).edit().putBoolean("remoteUsed", v).apply()
    /** Paired = an agent has used this code, or the code came from a pairing exchange that named the bot. */
    fun paired(c: Context) = remoteUsed(c) || botName(c).isNotBlank()
    fun skipBattery(c: Context) = p(c).getBoolean("skipBattery", false)
    fun setSkipBattery(c: Context, v: Boolean) = p(c).edit().putBoolean("skipBattery", v).apply()

    /**
     * Wake name: the name of the bot this phone is paired with. The bot tells the phone its name when it
     * connects (and may change it with the set_wake_name tool); the user can override it in settings.
     */
    fun botName(c: Context) = p(c).getString("botName", "")!!.trim()
    fun setBotName(c: Context, v: String) {
        val n = WakeMatcher.cleanName(v)
        // A different bot: the previous bot's mini profile no longer applies.
        if (n.isNotBlank() && botName(c).isNotBlank() && n != botName(c)) setMiniProfile(c, "")
        p(c).edit().putString("botName", n).apply()
    }
    fun wakeNameOverride(c: Context) = p(c).getString("wakeName", "")!!.trim()
    fun setWakeNameOverride(c: Context, v: String) = p(c).edit().putString("wakeName", WakeMatcher.cleanName(v)).apply()
    /** The connected AI's display name ("Claude", "ChatGPT"…), or "Swype" until an AI has connected and said its name. */
    fun botLabel(c: Context) = botName(c).split(' ').joinToString(" ") { it.replaceFirstChar { ch -> ch.uppercase() } }.ifBlank { "Swype" }
    /**
     * Short profile the connected bot gave its mini copy: brief instructions (how it talks, what it does).
     * Stored on the phone; replaced when the connected bot sends a new one or a different bot connects.
     */
    fun miniProfile(c: Context) = p(c).getString("miniProfile", "")!!.trim()
    fun setMiniProfile(c: Context, v: String) = p(c).edit().putString("miniProfile", v.trim().take(600)).apply()
    /** The small on-phone version of whichever AI is connected: "Mini Claude", or "Swype" before any AI named itself. */
    fun miniLabel(c: Context) = if (botName(c).isBlank()) "Swype" else "Mini " + botLabel(c)
    fun wakeLabel(c: Context) = wakeName(c).split(' ').joinToString(" ") { it.replaceFirstChar { ch -> ch.uppercase() } }

    /** The name Swype listens for, or "" when no bot has told it a name yet and the user has not set one. */
    fun wakeName(c: Context) = wakeNameOverride(c).ifBlank { botName(c) }
    /** App to open when the name is heard (the AI's chat app). Default: the Grok Bot app. */
    fun chatApp(c: Context) = p(c).getString("chatApp", "")!!.trim().ifBlank { "ai.x.grok.bot" }
    fun setChatApp(c: Context, v: String) = p(c).edit().putString("chatApp", v.trim()).apply()

    /** Wake word: always listening on the phone. Off until the user turns it on. */
    fun wake(c: Context) = p(c).getBoolean("wake", false)
    fun setWake(c: Context, v: Boolean) = p(c).edit().putBoolean("wake", v).apply()
    fun skipWake(c: Context) = p(c).getBoolean("skipWake", false)
    fun setSkipWake(c: Context, v: Boolean) = p(c).edit().putBoolean("skipWake", v).apply()

    /** Set when the user taps a setup button, so the app can come back to the checklist by itself. */
    fun setupPending(c: Context) = p(c).getBoolean("setupPending", false)
    fun setSetupPending(c: Context, v: Boolean) = p(c).edit().putBoolean("setupPending", v).apply()

    /** First open: the accessibility step was launched by itself once (so setup is two taps). */
    fun autoSetupStarted(c: Context) = p(c).getBoolean("autoSetupStarted", false)
    fun setAutoSetupStarted(c: Context, v: Boolean) = p(c).edit().putBoolean("autoSetupStarted", v).apply()
    /** First open: the microphone dialog was shown by itself once, right after accessibility came on. */
    fun autoMicAsked(c: Context) = p(c).getBoolean("autoMicAsked", false)
    fun setAutoMicAsked(c: Context, v: Boolean) = p(c).edit().putBoolean("autoMicAsked", v).apply()
    /** Hash of the last swype://pair link taken from the clipboard, so a copied link pairs only once. */
    fun clipPairHash(c: Context) = p(c).getString("clipPairHash", "")!!
    fun setClipPairHash(c: Context, v: String) = p(c).edit().putString("clipPairHash", v).apply()
    /** Timestamp of the last clipboard clip Swype looked at, so it reads each new clip once (Android 12+ shows a toast per read). */
    fun clipSeenAt(c: Context) = p(c).getLong("clipSeenAt", 0L)
    fun setClipSeenAt(c: Context, v: Long) = p(c).edit().putLong("clipSeenAt", v).apply()

    /** Shared secret other agents must send. Generated on this phone, never leaves it unless the user copies it. */
    fun token(c: Context): String {
        val t = p(c).getString("token", null)
        return if (t.isNullOrBlank()) newToken(c) else t
    }

    /** Adopts a pair code the bot generated (from a tapped pair link). */
    fun setToken(c: Context, t: String) = p(c).edit().putString("token", t.trim().lowercase()).putBoolean("remoteUsed", false).apply()

    /** Mini agent: its job queue and the skills the full bot taught it (JSON). */
    fun miniJobs(c: Context) = p(c).getString("miniJobs", "[]")!!
    fun setMiniJobs(c: Context, v: String) = p(c).edit().putString("miniJobs", v).apply()
    fun miniSkills(c: Context) = p(c).getString("miniSkills", "[]")!!
    fun setMiniSkills(c: Context, v: String) = p(c).edit().putString("miniSkills", v).apply()
    /** Requests the mini handed to the bot and has not learned yet (learning loop). */
    fun miniLearn(c: Context) = p(c).getString("miniLearn", "[]")!!
    fun setMiniLearn(c: Context, v: String) = p(c).edit().putString("miniLearn", v).apply()
    /** 100% offline on-phone personal memory: frequent apps, contacts/aliases, phrases, and personal shortcuts (JSON). */
    fun phoneMemory(c: Context) = p(c).getString("phoneMemory", "{}")!!
    fun setPhoneMemory(c: Context, v: String) = p(c).edit().putString("phoneMemory", v).apply()

    /** On the wake name, also tap the chat app's "start voice chat" button. On by default; the bot or the user can turn it off. */
    fun wakeCall(c: Context) = p(c).getBoolean("wakeCall", true)
    fun setWakeCall(c: Context, v: Boolean) = p(c).edit().putBoolean("wakeCall", v).apply()

    /** A phone-made one-time pairing token waiting for an agent (only for a phone no agent has paired yet). */
    fun hostToken(c: Context) = p(c).getString("hostToken", "")!!
    fun hostSince(c: Context) = p(c).getLong("hostSince", 0L)
    fun setHostToken(c: Context, t: String) = p(c).edit().putString("hostToken", t).putLong("hostSince", if (t.isEmpty()) 0L else System.currentTimeMillis() / 1000 - 5).apply()

    /** Battery dialog is asked automatically once, right after the controller is turned on. */
    /** Optional HD neural voice (Kokoro fp32). On by default when downloaded; toggle off to use Piper. */
    fun hdVoiceEnabled(c: Context) = p(c).getBoolean("hdVoiceEnabled", true)
    fun setHdVoiceEnabled(c: Context, v: Boolean) = p(c).edit().putBoolean("hdVoiceEnabled", v).apply()

    /** Optional Smart Brain (Qwen3-4B INT4) opt-in + RAM/OOM circuit breaker. */
    fun bigBrainEnabled(c: Context) = p(c).getBoolean("bigBrainEnabled", false)
    fun setBigBrainEnabled(c: Context, v: Boolean) = p(c).edit().putBoolean("bigBrainEnabled", v).apply()
    fun bigBrainFailures(c: Context) = p(c).getInt("bigBrainFailures", 0)
    fun setBigBrainFailures(c: Context, n: Int) = p(c).edit().putInt("bigBrainFailures", n).apply()
    fun bigBrainBlockedUntil(c: Context) = p(c).getLong("bigBrainBlockedUntil", 0L)
    fun setBigBrainBlockedUntil(c: Context, ts: Long) = p(c).edit().putLong("bigBrainBlockedUntil", ts).apply()
    fun bigBrainLoading(c: Context) = p(c).getBoolean("bigBrainLoading", false)
    fun setBigBrainLoading(c: Context, v: Boolean) = p(c).edit().putBoolean("bigBrainLoading", v).apply()

    fun batteryAsked(c: Context) = p(c).getBoolean("batteryAsked", false)
    fun setBatteryAsked(c: Context, v: Boolean) = p(c).edit().putBoolean("batteryAsked", v).apply()

    fun newToken(c: Context): String {
        val b = ByteArray(16)
        SecureRandom().nextBytes(b)
        val t = b.joinToString("") { "%02x".format(it) }
        p(c).edit().putString("token", t).putBoolean("remoteUsed", false).apply()
        return t
    }
}
