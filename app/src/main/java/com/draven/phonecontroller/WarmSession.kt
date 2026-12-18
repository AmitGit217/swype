package com.draven.phonecontroller

/**
 * Pure-JVM lifecycle policy for keeping a warm persistent Qwen3-1.7B LiteRT-LM conversation alive
 * across voice turns so the ~300-token system prompt + persona is prefilled ONCE instead of every turn.
 * Tracks both turn count and estimated KV-cache token budget so long screen-context turns rotate
 * cleanly before hitting LiteRT-LM's 2048-token window.
 */
data class WarmSessionKey(
    val mini: String,
    val bot: String,
    val lang: String,
    val actions: Boolean,
)

class WarmSessionTracker(
    val maxTurns: Int = MAX_TURNS,
    val maxContextTokens: Int = MAX_CONTEXT_TOKENS,
) {
    var activeKey: WarmSessionKey? = null
        private set
    var turnCount: Int = 0
        private set
    var estimatedTokens: Int = 0
        private set

    fun shouldReuse(key: WarmSessionKey, incomingChars: Int = 0): Boolean {
        if (activeKey != key || turnCount >= maxTurns) return false
        val projected = estimatedTokens + estimateTokens(incomingChars) + REPLY_HEADROOM_TOKENS
        return projected <= maxContextTokens
    }

    fun onOpened(key: WarmSessionKey, systemPromptChars: Int = 0) {
        activeKey = key
        turnCount = 0
        estimatedTokens = estimateTokens(systemPromptChars)
    }

    fun onTurnCompleted(userChars: Int = 0, replyChars: Int = 0) {
        turnCount++
        estimatedTokens += estimateTokens(userChars) + estimateTokens(replyChars) + TURN_OVERHEAD_TOKENS
    }

    fun onReset() {
        activeKey = null
        turnCount = 0
        estimatedTokens = 0
    }

    companion object {
        /** Keeps KV-cache usage safely within LocalModel's 2048-token window before rotating cleanly. */
        const val MAX_TURNS = 8
        /** Conservative token cap leaving headroom inside LocalModel's 2048-token EngineConfig. */
        const val MAX_CONTEXT_TOKENS = 1750
        const val REPLY_HEADROOM_TOKENS = 160
        const val TURN_OVERHEAD_TOKENS = 12

        /** Fast pure-JVM token estimate (~3.5 chars/token for EN/ES + JSON). */
        fun estimateTokens(chars: Int): Int = if (chars <= 0) 0 else (chars * 10 + 34) / 35

        /**
         * Formats only the live per-turn delta (optional personal memory hint + optional app & compact
         * screen elements + user utterance) for a warm persistent session, avoiding re-prefilling the
         * static system prompt every turn.
         */
        fun formatTurnMessage(
            user: String,
            screen: String?,
            appLabel: String?,
            memoryHint: String? = null,
        ): String {
            val u = user.trim()
            val hasMem = !memoryHint.isNullOrBlank()
            val hasScreen = !screen.isNullOrBlank()
            if (!hasMem && !hasScreen) return u
            val sb = StringBuilder()
            if (hasMem) {
                sb.append("[Memory: ").append(memoryHint!!.trim().take(220)).append("]\n")
            }
            if (hasScreen) {
                sb.append("[Screen")
                if (!appLabel.isNullOrBlank()) sb.append(" · ").append(appLabel.trim())
                sb.append(": ").append(screen!!.take(750)).append("]\n")
            }
            sb.append(u)
            return sb.toString()
        }
    }
}
