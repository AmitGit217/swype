package com.draven.phonecontroller

import org.json.JSONArray
import org.json.JSONObject

/*
 * The mini agent: a small version of the paired bot ("Mini Draven") that lives in Swype. Pure JVM, so it is
 * unit-testable. The Android side (MiniAgent) stores these and runs them through the normal Runner, so every
 * send / delete / pay / password step still asks Confirm or Cancel.
 *
 * Brains are tried in order. Today: RuleBrain (taught skills + the free planner, fully offline). A small
 * on-device model can be added later as another MiniBrain without changing the job queue or the protocol.
 */

/** Something the full bot taught the mini agent: phrases that trigger it, and the plain steps it runs. */
data class Skill(val name: String, val phrases: List<String>, val steps: String) {
    fun toJson(): JSONObject = JSONObject().put("name", name).put("phrases", JSONArray(phrases)).put("steps", steps)

    companion object {
        fun fromJson(j: JSONObject): Skill? {
            val name = j.optString("name", "").trim().take(60)
            val steps = j.optString("steps", "").trim().take(2000)
            val ph = j.optJSONArray("phrases")
            val phrases = (0 until (ph?.length() ?: 0)).map { ph!!.optString(it, "").trim() }.filter { it.isNotEmpty() }.take(12)
            if (name.isEmpty() || steps.isEmpty()) return null
            return Skill(name, (phrases + name).distinctBy { MiniMatch.norm(it) }, steps)
        }

        /** A skill may only hold steps the free planner understands, so it runs offline with no AI. */
        fun check(steps: String): String? {
            val plan = Planner.plan(steps)
            if (plan.isEmpty()) return "no steps"
            val bad = plan.firstOrNull { it is Step.NeedsModel } as Step.NeedsModel?
            return bad?.let { "the mini agent can't run \"" + it.original + "\" offline. Use tap / type / scroll / back / home / open / wait / read screen" }
        }
    }
}

/** One piece of work handed to the mini agent (by the bot, by the phone's owner, or by the wake word). */
data class Job(
    val id: String, val task: String, val source: String, val status: String, val result: String,
    val created: Long, val runAt: Long, val repeatMin: Int,
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("task", task).put("source", source).put("status", status)
        .put("result", result).put("created", created).put("run_at", runAt).put("repeat_minutes", repeatMin)

    companion object {
        const val QUEUED = "queued"; const val RUNNING = "running"; const val DONE = "done"; const val FAILED = "failed"
        /** The mini agent can't do it offline; it is kept for the full bot. */
        const val FOR_BOT = "for_bot"; const val CANCELLED = "cancelled"

        fun fromJson(j: JSONObject) = Job(
            j.optString("id"), j.optString("task"), j.optString("source", "bot"), j.optString("status", QUEUED),
            j.optString("result", ""), j.optLong("created"), j.optLong("run_at"), j.optInt("repeat_minutes", 0),
        )
    }
}

/** What a brain decided: run these plain steps, or hand the task back to the full bot. */
sealed class MiniPlan {
    data class Run(val script: String, val via: String) : MiniPlan()
    data class ForBot(val reason: String) : MiniPlan()
}

interface MiniBrain {
    val label: String
    /** Returns null when this brain has no answer, so the next one is tried. */
    fun plan(task: String, skills: List<Skill>): MiniPlan?
}

/** Free and offline: a taught skill, else the explicit-command planner. */
object RuleBrain : MiniBrain {
    override val label = "rules"
    override fun plan(task: String, skills: List<Skill>): MiniPlan? {
        MiniMatch.best(task, skills)?.let { return MiniPlan.Run(it.steps, "skill:" + it.name) }
        val steps = Planner.plan(task)
        if (steps.isNotEmpty() && steps.none { it is Step.NeedsModel }) return MiniPlan.Run(task, "planner")
        return null
    }
}

object MiniBrains {
    /** Brains in order. An on-device model brain goes after RuleBrain when one can be bundled for free. */
    val chain: MutableList<MiniBrain> = mutableListOf(RuleBrain)

    fun plan(task: String, skills: List<Skill>, brains: List<MiniBrain> = chain): MiniPlan {
        for (b in brains) b.plan(task, skills)?.let { return it }
        return MiniPlan.ForBot("needs the full bot (not a taught skill or an exact command)")
    }
}

/** Matches what was asked to a taught skill. Forgiving about case, accents, punctuation and filler words. */
object MiniMatch {
    private val filler = setOf("please", "por", "favor", "hey", "ok", "okay", "the", "a", "an", "to", "my", "mi", "el", "la", "al", "a", "de", "can", "you", "could", "puedes")

    fun norm(s: String): String = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()

    fun words(s: String) = norm(s).split(' ').filter { it.isNotEmpty() && it !in filler }.toSet()

    /** Score 0..1 for how well the task matches one phrase. */
    fun score(task: String, phrase: String): Double {
        val t = norm(task); val p = norm(phrase)
        if (t.isEmpty() || p.isEmpty()) return 0.0
        if (t == p) return 1.0
        val tw = words(task); val pw = words(phrase)
        if (tw.isEmpty() || pw.isEmpty()) return 0.0
        if (tw == pw) return 0.97
        val inter = tw.intersect(pw).size.toDouble()
        // Every phrase word present and little extra: a strong match ("call mom please now" vs "call mom").
        return inter / maxOf(tw.size, pw.size)
    }

    fun best(task: String, skills: List<Skill>, min: Double = 0.75): Skill? =
        skills.map { s -> s to (s.phrases.maxOfOrNull { score(task, it) } ?: 0.0) }
            .filter { it.second >= min }.maxByOrNull { it.second }?.first
}

/** The job queue: pure list operations, persisted as JSON by the Android side. */
object MiniQueue {
    const val MAX = 60

    fun add(jobs: List<Job>, j: Job): List<Job> {
        val keep = (jobs.filter { it.id != j.id } + j)
        // Drop the oldest finished jobs first when full.
        val finished = keep.filter { it.status in setOf(Job.DONE, Job.FAILED, Job.CANCELLED) }.sortedBy { it.created }
        val extra = keep.size - MAX
        return if (extra <= 0) keep else keep - finished.take(extra).toSet()
    }

    /** The next queued job that is due, oldest first. */
    fun next(jobs: List<Job>, now: Long): Job? = jobs.filter { it.status == Job.QUEUED && it.runAt <= now }.minByOrNull { it.runAt }

    fun update(jobs: List<Job>, id: String, f: (Job) -> Job): List<Job> = jobs.map { if (it.id == id) f(it) else it }

    /** After a run: a repeating job goes back in the queue for its next time. */
    fun finish(jobs: List<Job>, id: String, ok: Boolean, result: String, now: Long): List<Job> = update(jobs, id) {
        if (it.repeatMin > 0 && it.status != Job.CANCELLED) it.copy(status = Job.QUEUED, result = result, runAt = now + it.repeatMin * 60_000L)
        else it.copy(status = if (ok) Job.DONE else Job.FAILED, result = result)
    }

    fun toJson(jobs: List<Job>) = JSONArray(jobs.map { it.toJson() }).toString()
    fun parse(s: String): List<Job> = try {
        val a = JSONArray(s); (0 until a.length()).map { Job.fromJson(a.getJSONObject(it)) }
    } catch (_: Exception) { emptyList() }

    fun skillsJson(skills: List<Skill>) = JSONArray(skills.map { it.toJson() }).toString()
    fun parseSkills(s: String): List<Skill> = try {
        val a = JSONArray(s); (0 until a.length()).mapNotNull { Skill.fromJson(a.getJSONObject(it)) }
    } catch (_: Exception) { emptyList() }

    /**
     * Reads a handoff request from the bot: {"task", optional "id", "in_seconds" or "at" (epoch ms),
     * "repeat_minutes" (>= 15)}. Returns the job or an error string.
     */
    fun fromHandoff(args: JSONObject, now: Long, newId: () -> String): Any {
        val task = args.optString("task", "").trim()
        if (task.isEmpty()) return "missing task"
        if (task.length > 2000) return "task too long"
        val at = when {
            args.has("at") -> args.optLong("at", now)
            args.has("in_seconds") -> now + args.optLong("in_seconds", 0).coerceIn(0, 30L * 24 * 3600) * 1000
            else -> now
        }
        val rep = args.optInt("repeat_minutes", 0)
        if (rep != 0 && rep < 15) return "repeat_minutes must be 15 or more"
        val id = args.optString("id", "").trim().takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,40}")) } ?: newId()
        return Job(id, task, args.optString("source", "bot").take(20), Job.QUEUED, "", now, at, rep.coerceAtMost(7 * 24 * 60))
    }
}

/** Finds the bot app's "start voice chat" button on screen (Grok Bot: "Iniciar un chat de voz"). */
object CallButton {
    private val want = listOf("iniciar un chat de voz", "start voice chat", "start a voice chat", "voice chat", "chat de voz",
        "voice mode", "modo de voz", "start voice", "iniciar voz", "llamada de voz", "voice call")
    private val never = listOf("stop", "end", "detener", "finalizar", "terminar", "colgar", "hang up", "settings", "ajustes")

    /** Each entry: the element's text/description. Returns the index of the best button, or -1. */
    fun pick(labels: List<String>, clickable: List<Boolean>): Int {
        var best = -1; var bestRank = Int.MAX_VALUE
        for ((i, raw) in labels.withIndex()) {
            val l = MiniMatch.norm(raw)
            if (l.isEmpty() || l.length > 60 || never.any { l.contains(it) }) continue
            val rank = want.indexOfFirst { l == it || l.contains(it) }
            if (rank < 0) continue
            val r = rank * 2 + if (clickable.getOrElse(i) { false }) 0 else 1
            if (r < bestRank) { bestRank = r; best = i }
        }
        return best
    }
}
