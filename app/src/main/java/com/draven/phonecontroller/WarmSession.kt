package com.draven.phonecontroller

/**
 * Pure-JVM lifecycle policy for keeping a warm persistent Qwen3-1.7B LiteRT-LM conversation alive
 * across voice turns so the ~300-token system prompt + persona is prefilled ONCE instead of every turn.
 */
data class WarmSessionKey(
    val mini: String,
    val bot: String,
    val lang: String,
    val actions: Boolean,
)

class WarmSessionTracker(val maxTurns: Int = MAX_TURNS) {
    var activeKey: WarmSessionKey? = null
        private set
    var turnCount: Int = 0
        private set

    fun shouldReuse(key: WarmSessionKey): Boolean =
        activeKey == key && turnCount < maxTurns

    fun onOpened(key: WarmSessionKey) {
        activeKey = key
        turnCount = 0
    }

    fun onTurnCompleted() {
        turnCount++
    }

    fun onReset() {
        activeKey = null
        turnCount = 0
    }

    companion object {
        /** Keeps KV-cache usage safely within LocalModel's 2048-token window before rotating cleanly. */
        const val MAX_TURNS = 8

        /**
         * Formats only the live per-turn delta (optional app + compact screen elements + user utterance)
         * for a warm persistent session, avoiding re-prefilling the system prompt every turn.
         */
        fun formatTurnMessage(user: String, screen: String?, appLabel: String?): String {
            val u = user.trim()
            if (screen.isNullOrBlank()) return u
            val sb = StringBuilder()
            sb.append("[Screen")
            if (!appLabel.isNullOrBlank()) sb.append(" · ").append(appLabel.trim())
            sb.append(": ").append(screen.take(750)).append("]\n")
            sb.append(u)
            return sb.toString()
        }
    }
}
