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
    fun remote(c: Context) = p(c).getBoolean("remote", false)
    fun setRemote(c: Context, v: Boolean) = p(c).edit().putBoolean("remote", v).apply()
    fun relay(c: Context) = p(c).getString("relay", "")!!.trim().ifBlank { DEFAULT_RELAY }
    fun setRelay(c: Context, v: String) = p(c).edit().putString("relay", v.trim()).apply()

    /** True once a real command from Draven arrived with this pair code: the pairing step ticks itself. */
    fun remoteUsed(c: Context) = p(c).getBoolean("remoteUsed", false)
    fun setRemoteUsed(c: Context, v: Boolean) = p(c).edit().putBoolean("remoteUsed", v).apply()
    fun skipBattery(c: Context) = p(c).getBoolean("skipBattery", false)
    fun setSkipBattery(c: Context, v: Boolean) = p(c).edit().putBoolean("skipBattery", v).apply()

    /** Set when the user taps a setup button, so the app can come back to the checklist by itself. */
    fun setupPending(c: Context) = p(c).getBoolean("setupPending", false)
    fun setSetupPending(c: Context, v: Boolean) = p(c).edit().putBoolean("setupPending", v).apply()

    /** Shared secret other agents must send. Generated on this phone, never leaves it unless the user copies it. */
    fun token(c: Context): String {
        val t = p(c).getString("token", null)
        return if (t.isNullOrBlank()) newToken(c) else t
    }

    fun newToken(c: Context): String {
        val b = ByteArray(16)
        SecureRandom().nextBytes(b)
        val t = b.joinToString("") { "%02x".format(it) }
        p(c).edit().putString("token", t).putBoolean("remoteUsed", false).apply()
        return t
    }
}
