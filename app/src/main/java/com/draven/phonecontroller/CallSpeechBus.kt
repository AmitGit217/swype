package com.draven.phonecontroller

/**
 * Process-wide return channel for live speech pushed from the paired full AI (Draven)
 * via remote tools `say` and `say_append`.
 *
 * Pure JVM (no Android UI deps) so ordering, deduplication, stale-id filtering,
 * barge-in cancellation, and no-call queuing are unit-tested directly.
 */
object CallSpeechBus {
    const val MAX_TEXT_CHARS = 1_200
    private const val MAX_TRACKED_IDS = 64

    data class Chunk(
        val escalationId: String,
        val seq: Int,
        val text: String,
        val done: Boolean,
        val lang: String = "",
    )

    @Volatile var sink: ((Chunk) -> Unit)? = null
    @Volatile var activeEscalation: String? = null

    private val lock = Any()
    private val cancelledIds = LinkedHashSet<String>()
    private val lastSeqById = LinkedHashMap<String, Int>()
    private var pendingNoCall: Chunk? = null

    fun beginEscalation(id: String) {
        if (id.isBlank()) return
        synchronized(lock) {
            activeEscalation = id
            cancelledIds.remove(id)
            lastSeqById.remove(id)
        }
    }

    fun cancel(id: String?) {
        if (id.isNullOrBlank()) return
        synchronized(lock) {
            cancelledIds.add(id)
            while (cancelledIds.size > MAX_TRACKED_IDS) {
                cancelledIds.remove(cancelledIds.first())
            }
            if (activeEscalation == id) activeEscalation = null
        }
    }

    /**
     * Routes a speech chunk to the live call sink.
     * Returns one of: "spoken", "queued_no_call", "stale", "cancelled", "duplicate", "out_of_order", "empty".
     */
    fun deliver(raw: Chunk): String {
        val cleanText = raw.text.trim().take(MAX_TEXT_CHARS)
        if (cleanText.isEmpty()) return "empty"
        val chunk = raw.copy(text = cleanText)

        val targetSink: ((Chunk) -> Unit)?
        synchronized(lock) {
            val id = chunk.escalationId
            if (id.isNotBlank()) {
                if (id in cancelledIds) return "cancelled"
                val active = activeEscalation
                if (active != null && active != id) return "stale"
                val prev = lastSeqById[id]
                if (prev != null) {
                    if (chunk.seq == prev) return "duplicate"
                    if (chunk.seq < prev) return "out_of_order"
                }
                lastSeqById[id] = chunk.seq
                while (lastSeqById.size > MAX_TRACKED_IDS) {
                    lastSeqById.remove(lastSeqById.keys.first())
                }
            }
            targetSink = sink
            if (targetSink == null) {
                pendingNoCall = chunk
                return "queued_no_call"
            }
        }
        targetSink?.invoke(chunk)
        return "spoken"
    }

    /** Returns and clears any speech queued while no call was open. */
    fun drainPending(): Chunk? = synchronized(lock) {
        val p = pendingNoCall
        pendingNoCall = null
        p
    }

    /** Test helper to clear all state between unit tests. */
    fun reset() = synchronized(lock) {
        sink = null
        activeEscalation = null
        cancelledIds.clear()
        lastSeqById.clear()
        pendingNoCall = null
    }
}
