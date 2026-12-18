package com.draven.phonecontroller

/**
 * Pure-JVM central state watchdog for the voice call (0.3.21).
 * Prevents Swype from ever remaining stuck in THINKING, SPEAKING, ACTING, or ducked audio.
 * Zero Android imports so it is deterministically unit-tested.
 */
class CallStateWatchdog(
    private val thinkingMaxMs: Long = THINKING_MAX_MS,
    private val speakingMaxMs: Long = SPEAKING_MAX_MS,
    private val speakingStallMs: Long = SPEAKING_STALL_MS,
    private val actingMaxMs: Long = ACTING_MAX_MS,
    private val duckMaxMs: Long = DUCK_MAX_MS,
) {
    enum class Phase { IDLE, LISTENING, HEARING, THINKING, SPEAKING, ACTING }

    data class Stall(val phase: Phase, val elapsedMs: Long, val reason: String)

    @Volatile var phase: Phase = Phase.IDLE
        private set
    @Volatile var enteredAtMs: Long = -1L
        private set
    @Volatile var lastProgressAtMs: Long = 0L
        private set
    @Volatile var duckedAtMs: Long = 0L
        private set
    @Volatile var recoveryCount: Int = 0
        private set

    @Synchronized
    fun enter(newPhase: Phase, nowMs: Long) {
        phase = newPhase
        enteredAtMs = nowMs
        lastProgressAtMs = nowMs
    }

    @Synchronized
    fun noteProgress(nowMs: Long) {
        lastProgressAtMs = nowMs
    }

    @Synchronized
    fun noteDuck(ducked: Boolean, nowMs: Long) {
        duckedAtMs = if (ducked) {
            if (duckedAtMs == 0L) nowMs else duckedAtMs
        } else {
            0L
        }
    }

    /** Returns true if audio has been ducked longer than [duckMaxMs] and must be restored. */
    @Synchronized
    fun checkDuckExpiry(nowMs: Long): Boolean {
        val started = duckedAtMs
        if (started == 0L) return false
        if (nowMs - started >= duckMaxMs) {
            duckedAtMs = 0L
            return true
        }
        return false
    }

    /** Checks whether the current phase has exceeded its hard budget without recovery. */
    @Synchronized
    fun checkStall(nowMs: Long): Stall? {
        if (enteredAtMs < 0L) return null
        val elapsed = (nowMs - enteredAtMs).coerceAtLeast(0L)
        val idleProgress = (nowMs - lastProgressAtMs).coerceAtLeast(0L)
        return when (phase) {
            Phase.THINKING -> if (elapsed >= thinkingMaxMs) {
                Stall(Phase.THINKING, elapsed, "thinking timeout (${elapsed / 1000}s)")
            } else null

            Phase.SPEAKING -> when {
                elapsed >= speakingMaxMs -> Stall(Phase.SPEAKING, elapsed, "speaking max timeout (${elapsed / 1000}s)")
                idleProgress >= speakingStallMs -> Stall(Phase.SPEAKING, idleProgress, "speaking audio stall (${idleProgress / 1000}s)")
                else -> null
            }

            Phase.ACTING -> if (elapsed >= actingMaxMs) {
                Stall(Phase.ACTING, elapsed, "action timeout (${elapsed / 1000}s)")
            } else null

            else -> null
        }
    }

    /** Marks a stall recovery or 1-tap orb reset back to [Phase.LISTENING] (or [target]). */
    @Synchronized
    fun markRecovered(nowMs: Long, target: Phase = Phase.LISTENING, countAsRecovery: Boolean = true) {
        if (countAsRecovery) recoveryCount++
        phase = target
        enteredAtMs = nowMs
        lastProgressAtMs = nowMs
        duckedAtMs = 0L
    }

    companion object {
        const val THINKING_MAX_MS = 16_000L
        const val SPEAKING_MAX_MS = 35_000L
        const val SPEAKING_STALL_MS = 12_000L
        const val ACTING_MAX_MS = 95_000L
        const val DUCK_MAX_MS = 1_500L

        fun phaseFromLabel(label: String): Phase = when (label) {
            "Listening" -> Phase.LISTENING
            "Hearing" -> Phase.HEARING
            "Speaking" -> Phase.SPEAKING
            "Thinking" -> Phase.THINKING
            "Working", "Changing course" -> Phase.ACTING
            else -> Phase.IDLE
        }
    }
}
