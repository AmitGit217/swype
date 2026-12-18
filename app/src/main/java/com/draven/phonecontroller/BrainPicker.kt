package com.draven.phonecontroller

import android.app.ActivityManager
import android.content.Context

/**
 * Pure-JVM RAM & circuit-breaker guard for selecting between the default Qwen3-1.7B
 * and the optional Qwen3-4B (INT4) local brain on 8 GB phones like the Galaxy S23+.
 */
data class MemInfo(
    val totalBytes: Long,
    val availBytes: Long,
    val lowMemory: Boolean,
    val thresholdBytes: Long = 0L,
)

enum class Brain(val id: String, val label: String) {
    QWEN_1_7B("qwen", "Qwen3-1.7B"),
    QWEN_4B("qwen4b", "Qwen3-4B"),
}

data class BrainPick(val brain: Brain, val reason: String)

object BrainPicker {
    /** S23+ has 8 GB RAM; Android typically reports ~7.2-7.6 GB totalMem. */
    const val MIN_TOTAL_BYTES = 7_000_000_000L
    /** 4B peak footprint (~1.6-2.2 GB) + Sherpa voice models + OS headroom. */
    const val MIN_AVAIL_BYTES = 3_200_000_000L
    const val MAX_FAILURES = 2
    const val BLOCK_DURATION_MS = 24L * 60L * 60L * 1000L

    fun pick(
        optIn: Boolean,
        fourBReady: Boolean,
        mem: MemInfo,
        failures: Int,
        blockedUntil: Long,
        now: Long = System.currentTimeMillis(),
    ): BrainPick {
        if (!optIn) return BrainPick(Brain.QWEN_1_7B, "default")
        if (!fourBReady) return BrainPick(Brain.QWEN_1_7B, "4B not downloaded")
        if (blockedUntil > now) return BrainPick(Brain.QWEN_1_7B, "4B paused after load error")
        if (failures >= MAX_FAILURES) return BrainPick(Brain.QWEN_1_7B, "4B paused after repeated errors")
        if (mem.lowMemory) return BrainPick(Brain.QWEN_1_7B, "system low memory")
        if (mem.totalBytes < MIN_TOTAL_BYTES) return BrainPick(Brain.QWEN_1_7B, "needs 8 GB+ RAM")
        if (mem.availBytes < MIN_AVAIL_BYTES) return BrainPick(Brain.QWEN_1_7B, "needs more free memory")
        if (mem.thresholdBytes > 0L && mem.availBytes <= mem.thresholdBytes * 2) {
            return BrainPick(Brain.QWEN_1_7B, "near memory threshold")
        }
        return BrainPick(Brain.QWEN_4B, "ready")
    }

    fun readMemInfo(c: Context): MemInfo {
        return try {
            val am = c.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return MemInfo(0L, 0L, true, 0L)
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            MemInfo(mi.totalMem, mi.availMem, mi.lowMemory, mi.threshold)
        } catch (_: Throwable) {
            MemInfo(0L, 0L, true, 0L)
        }
    }
}
