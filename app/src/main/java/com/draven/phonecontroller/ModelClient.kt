package com.draven.phonecontroller

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Calls the model the user chose, with the user's own key. Never used in Demo mode. */
object ModelClient {

    fun complete(cfg: ModelConfig, system: String, user: String): String {
        if (cfg.provider == Provider.DEMO) throw IllegalStateException("Demo mode has no model")
        if (cfg.provider.needsKey && cfg.apiKey.isBlank()) throw IllegalStateException("Add your " + cfg.provider.label + " key in Settings")
        return when (cfg.provider) {
            Provider.ANTHROPIC -> {
                val body = JSONObject()
                    .put("model", cfg.model).put("max_tokens", 400).put("system", system)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", user)))
                val r = post(cfg.baseUrl + "/messages", mapOf("x-api-key" to cfg.apiKey, "anthropic-version" to "2023-06-01"), body)
                JSONObject(r).getJSONArray("content").getJSONObject(0).getString("text")
            }
            Provider.GEMINI -> {
                val body = JSONObject()
                    .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
                    .put("contents", JSONArray().put(JSONObject().put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", user)))))
                    .put("generationConfig", JSONObject().put("temperature", 0))
                val r = post(cfg.baseUrl + "/models/" + cfg.model + ":generateContent", mapOf("x-goog-api-key" to cfg.apiKey), body)
                JSONObject(r).getJSONArray("candidates").getJSONObject(0).getJSONObject("content")
                    .getJSONArray("parts").getJSONObject(0).getString("text")
            }
            else -> { // OpenAI, OpenRouter, any OpenAI-compatible server
                val body = JSONObject().put("model", cfg.model).put("temperature", 0)
                    .put("messages", JSONArray()
                        .put(JSONObject().put("role", "system").put("content", system))
                        .put(JSONObject().put("role", "user").put("content", user)))
                val headers = HashMap<String, String>()
                if (cfg.apiKey.isNotBlank()) headers["Authorization"] = "Bearer " + cfg.apiKey
                if (cfg.provider == Provider.OPENROUTER) headers["X-Title"] = "Draven Phone"
                val r = post(cfg.baseUrl + "/chat/completions", headers, body)
                JSONObject(r).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
            }
        }
    }

    private fun post(url: String, headers: Map<String, String>, body: JSONObject): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 20000
            c.readTimeout = 90000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) throw IOException("HTTP " + code + ": " + text.take(300))
            return text
        } finally {
            c.disconnect()
        }
    }
}
