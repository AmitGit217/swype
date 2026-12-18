package com.draven.phonecontroller

/**
 * Pure pieces of the continuous loop (0.3.8), unit-tested off the phone. No Android imports.
 *
 * The loop watches the screen from accessibility events the whole time a task runs, acts on the newest
 * screen, checks each action against a screen read after it, and lets the user correct it mid-task.
 * Ideas from the Skydive brief and Freefall, done with accessibility on the phone:
 *  - explicit task state: an action is "sent" when it was performed and "verified" only when a newer screen
 *    shows it happened; never marked done before that,
 *  - stale screens are ignored: a screen read before the last action can't verify it,
 *  - a correction raises the revision; old steps are dropped, steps already done the same way are not redone,
 *  - bounded retries, and no retry when repeating could cause harm.
 */
enum class TaskStatus { PLANNING, EXECUTING, WAITING, COMPLETED, FAILED, CANCELLED }

/** What the screen looked like at one moment. seq is the accessibility event count when it was read. */
data class ScreenSig(val seq: Long, val at: Long, val pkg: String, val lines: List<String>, val focusedText: String? = null) {
    /** Content fingerprint, ignoring the event counter. */
    fun same(o: ScreenSig) = pkg == o.pkg && lines == o.lines && focusedText == o.focusedText
}

/** What an action should leave on the screen. */
sealed class Expect {
    object ScreenChanges : Expect()
    data class AppInFront(val pkg: String) : Expect()
    data class FieldHas(val text: String) : Expect()
    object LeavesApp : Expect()
    object Nothing : Expect()
}

enum class Verdict { VERIFIED, NOT_YET, FAILED }

class ActionRecord(val rev: Int, val step: String, val at: Long) {
    @Volatile var sent = false
    @Volatile var verified = false
    @Volatile var note = ""
    fun state() = when { verified -> "verified"; sent -> "sent, not verified"; else -> "intended" }
}

/** One task the user gave, with every correction they made while it ran. */
class LiveTask(objective: String) {
    @Volatile var objective = objective
        private set
    @Volatile var revision = 0
        private set
    @Volatile var status = TaskStatus.PLANNING
    val instructions = ArrayList<String>().also { it.add(objective) }
    val actions = ArrayList<ActionRecord>()
    @Volatile private var pending: String? = null

    /** The user changed direction. Returns the new revision. */
    @Synchronized fun redirect(newObjective: String): Int {
        pending = newObjective
        instructions.add(newObjective)
        revision++
        return revision
    }

    /** Taken by the runner between actions. */
    @Synchronized fun takeRedirect(): String? {
        val p = pending ?: return null
        pending = null
        objective = p
        return p
    }

    @Synchronized fun record(step: String, at: Long): ActionRecord = ActionRecord(revision, step, at).also { actions.add(it) }

    /** Steps verified in the current objective, in order (used to skip them after a correction). */
    @Synchronized fun verifiedSteps(sinceRev: Int): List<String> = actions.filter { it.rev >= sinceRev && it.verified }.map { it.step }
}

object LiveLoop {
    private val STOP = setOf(
        "stop", "stop it", "cancel", "cancel it", "wait", "hold on", "pause", "enough", "no stop", "never mind", "nevermind",
        "para", "páralo", "paralo", "detente", "espera", "cancela", "cancelar", "basta", "déjalo", "dejalo", "olvídalo", "olvidalo", "no para",
    )
    private val LEADS = listOf(
        "no no", "no", "actually", "instead", "rather", "i mean", "sorry", "wait", "no wait", "not that", "change of plan", "better",
        "mejor", "en vez de eso", "en lugar de eso", "perdón", "perdon", "quiero decir", "espera", "no espera", "eso no", "cambio",
    )

    sealed class Heard {
        object Stop : Heard()
        data class Redirect(val task: String) : Heard()
    }

    private fun words(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N}' ]"), " ").trim().split(Regex("\\s+")).filter { it.isNotBlank() }

    /** Is this (possibly partial) utterance a stop? Short, so it can be acted on at once. */
    fun isStop(text: String): Boolean {
        val w = words(text)
        if (w.isEmpty() || w.size > 3) return false
        val t = w.joinToString(" ")
        return t in STOP || (w.size <= 2 && w.any { it in setOf("stop", "para", "cancel", "cancela", "basta", "detente") })
    }

    /** Drops "no, ...", "actually ...", "mejor ..." so the rest is the new task. */
    fun correctionText(text: String): String {
        var w = words(text)
        var changed = true
        while (changed && w.isNotEmpty()) {
            changed = false
            for (lead in LEADS.sortedByDescending { it.length }) {
                val lw = lead.split(" ")
                if (w.size > lw.size && w.subList(0, lw.size) == lw) { w = w.drop(lw.size); changed = true; break }
            }
        }
        // Keep the original casing and quotes of what is left.
        val n = words(text).size - w.size
        if (n == 0) return text.trim()
        val parts = text.trim().split(Regex("\\s+"))
        return parts.drop(n).joinToString(" ").trim(',', '.', ' ')
    }

    /** What the user said while a task runs: stop, or a new direction (the old steps are dropped). */
    fun hear(text: String): Heard? {
        if (text.isBlank()) return null
        if (isStop(text)) return Heard.Stop
        val t = correctionText(text)
        return if (t.isBlank()) null else Heard.Redirect(t)
    }

    /**
     * After a correction, how many of the new plan's first steps were already done (verified) in the same
     * order. Those are not repeated: "open WhatsApp" heard early, then "open WhatsApp, tap Ana" at the end.
     */
    fun resumeIndex(done: List<String>, newPlan: List<String>): Int {
        var i = 0
        while (i < done.size && i < newPlan.size && done[i] == newPlan[i]) i++
        return if (i == done.size) i else 0
    }

    /** True when speech heard so far is just the start of the final words (same task, more detail). */
    fun extends(partial: String, final: String): Boolean {
        val p = words(partial); val f = words(final)
        return p.isNotEmpty() && f.size >= p.size && f.subList(0, p.size) == p
    }

    fun expect(step: Step, appPkg: String? = null): Expect = when (step) {
        is Step.Open -> if (appPkg != null) Expect.AppInFront(appPkg) else Expect.ScreenChanges
        is Step.Tap -> Expect.ScreenChanges
        is Step.Type -> Expect.FieldHas(step.text)
        is Step.Scroll, is Step.Back -> Expect.ScreenChanges
        is Step.Home, is Step.Search -> Expect.LeavesApp
        is Step.Wait, is Step.ReadScreen, is Step.NeedsModel -> Expect.Nothing
    }

    /**
     * Checks one action against the screen read after it. A screen read before the action (stale) never
     * verifies it: that is the Freefall rule of rejecting frames older than the last input.
     */
    fun verify(e: Expect, before: ScreenSig, after: ScreenSig, actionAt: Long): Verdict {
        if (e is Expect.Nothing) return Verdict.VERIFIED
        if (after.at < actionAt || after.seq < before.seq) return Verdict.NOT_YET
        return when (e) {
            is Expect.AppInFront -> if (after.pkg == e.pkg) Verdict.VERIFIED else Verdict.NOT_YET
            is Expect.FieldHas -> if (after.focusedText != null && after.focusedText.trim() == e.text.trim()) Verdict.VERIFIED
                else if (after.lines.any { it.trim() == e.text.trim() }) Verdict.VERIFIED else Verdict.NOT_YET
            is Expect.LeavesApp -> if (after.pkg != before.pkg || !after.same(before)) Verdict.VERIFIED else Verdict.NOT_YET
            is Expect.ScreenChanges -> if (!after.same(before)) Verdict.VERIFIED else Verdict.NOT_YET
            is Expect.Nothing -> Verdict.VERIFIED
        }
    }

    /**
     * May this action be sent again when its result didn't show? Never for a tap that needed the user's OK
     * (it may have sent or paid already), and never for Back or Home (a second one goes somewhere else).
     */
    fun retryable(step: Step, risky: Boolean): Boolean = when (step) {
        is Step.Tap -> !risky
        is Step.Type -> true          // setting the same text twice is harmless
        is Step.Open -> true          // opening an app that is already open does nothing
        is Step.Scroll -> false       // no change usually means the end of the list
        else -> false
    }

    /**
     * Barge-in while the phone is speaking (headphones only, so it doesn't hear itself): cut the voice when the
     * recognizer hears at least two words that are not just the reply being spoken. Brief noises give no words.
     */
    fun isBargeIn(heard: String, speaking: String): Boolean {
        val h = words(heard)
        if (h.size < 2) return isStop(heard) && h.isNotEmpty()
        val said = words(speaking).toSet()
        val fresh = h.count { it !in said }
        return fresh * 2 > h.size
    }

    /** Safe steps that can trigger local Qwen watch-and-act self-correction on failure. */
    fun canReplan(step: Step, risky: Boolean): Boolean = when (step) {
        is Step.Tap -> !risky
        is Step.Type -> !risky
        else -> false
    }

    /**
     * Filters candidate recovery steps from Qwen so watch-and-act never repeats an already-failed step
     * and stays strictly bounded.
     */
    fun filterRecoverySteps(
        failed: Step,
        candidates: List<Step>,
        tried: Set<String>,
        maxSteps: Int = 2,
    ): List<Step> {
        val out = ArrayList<Step>(maxSteps)
        val seen = HashSet<String>(tried)
        for (c in candidates) {
            val allowed = c is Step.Tap || c is Step.Scroll || c is Step.Back || (failed is Step.Type && c is Step.Type)
            if (!allowed) continue
            val desc = c.describe()
            if (seen.add(desc)) {
                out.add(c)
                if (out.size >= maxSteps) break
            }
        }
        return out
    }

    /**
     * True when recovery only scrolled/navigated to reveal a hidden target (no replacement tap/type ran yet),
     * so Runner can immediately retry the original step on the fresh screen without a second LLM call.
     */
    fun shouldRetryOriginalAfterRecovery(failed: Step, executed: List<Step>): Boolean {
        if (executed.isEmpty()) return false
        return when (failed) {
            is Step.Tap -> executed.all { it is Step.Scroll || it is Step.Back }
            is Step.Type -> executed.all { it is Step.Scroll || it is Step.Back || it is Step.Tap }
            else -> false
        }
    }

    const val MAX_RETRIES = 1
    /** How long a target may take to appear on the live screen before a tap gives up. */
    const val FIND_WAIT_MS = 4000L
    /** No accessibility events for this long = the screen settled. */
    const val QUIET_MS = 180L
    /** The longest wait for the result of one action. */
    const val VERIFY_MS = 2500L

    /** Short icon + word for the floating pill. Less text, more icons. */
    fun icon(step: Step): String = when (step) {
        is Step.Tap -> "👆"
        is Step.Type -> "⌨"
        is Step.Scroll -> if (step.down) "⬇" else "⬆"
        is Step.Back -> "↩"
        is Step.Home -> "⌂"
        is Step.Open -> "🚀"
        is Step.Search -> "🔍"
        is Step.Wait -> "⏳"
        is Step.ReadScreen -> "👁"
        is Step.NeedsModel -> "🧠"
    }

    fun short(step: Step): String = when (step) {
        is Step.Tap -> step.label.take(18)
        is Step.Type -> step.text.take(18)
        is Step.Open -> step.app.take(18)
        is Step.Search -> step.query.take(18)
        is Step.Wait -> step.seconds.toString() + "s"
        else -> ""
    }
}
