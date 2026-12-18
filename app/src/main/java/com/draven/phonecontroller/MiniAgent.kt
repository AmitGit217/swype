package com.draven.phonecontroller

import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject

/**
 * Mini Draven: the small on-phone version of the paired bot. It takes work the full bot hands it (now, later,
 * or repeating), runs skills the bot taught it, and keeps doing phone tasks when the bot is offline. Anything
 * it can't do alone is kept for the full bot and pushed to it as a "for_bot" event when it is connected.
 * Everything runs through the normal Runner, so Confirm / Cancel before send, delete, pay or password stays.
 */
class MiniAgent(private val svc: ControllerService) {
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    @Volatile private var currentJob: String? = null
    @Volatile var onChange: (() -> Unit)? = null
    /** Optional callback from MiniCallActivity returning (lang, recentTurns) for Draven escalations. */
    @Volatile var callContext: (() -> Pair<String, List<String>>)? = null
    private val tick = object : Runnable {
        override fun run() { try { step() } catch (_: Exception) { }; main.postDelayed(this, 5000) }
    }

    /** Follows the connected bot: the name comes from bot_name on every request (and set_wake_name / pairing). */
    fun name() = Prefs.miniLabel(svc)

    fun start() { main.removeCallbacks(tick); main.postDelayed(tick, 2000) }
    fun shutdown() { main.removeCallbacks(tick) }

    private fun jobs(): List<Job> = MiniQueue.parse(Prefs.miniJobs(svc))
    private fun save(j: List<Job>) { Prefs.setMiniJobs(svc, MiniQueue.toJson(j)); main.post { onChange?.invoke() } }
    fun skills(): List<Skill> = MiniQueue.parseSkills(Prefs.miniSkills(svc))
    private fun pendingLearn() = MiniLearn.parse(Prefs.miniLearn(svc))
    private fun rememberForLearning(task: String) { Prefs.setMiniLearn(svc, MiniLearn.toJson(MiniLearn.remember(pendingLearn(), task))) }
    private fun saveSkill(s: Skill) {
        val list = skills().filter { it.name.lowercase() != s.name.lowercase() } + s
        Prefs.setMiniSkills(svc, MiniQueue.skillsJson(list.takeLast(100)))
    }

    fun memory(): PhoneMemoryState = PhoneMemoryState.fromJson(Prefs.phoneMemory(svc))
    private fun saveMemory(m: PhoneMemoryState) { Prefs.setPhoneMemory(svc, m.toJson()) }

    fun memoryHint(utterance: String): String? = PhoneMemory.promptHint(memory(), utterance)

    /** Handles an explicit offline memory command ("remember mom is Maria on WhatsApp", "save shortcut ..."). */
    fun handleMemoryCommand(cmd: MemoryCommand, lang: String): String {
        return synchronized(lock) {
            val (next, reply) = PhoneMemory.applyCommand(memory(), cmd, lang, System.currentTimeMillis())
            saveMemory(next)
            StepLog.add("🧠 " + name() + " memory: " + reply)
            reply
        }
    }

    /** Auto-learns frequent apps, contacts, phrases, and repeated shortcuts after a verified local run. */
    fun onLocalTaskVerified(utterance: String, script: String) {
        synchronized(lock) {
            val cur = memory()
            val next = PhoneMemory.recordVerifiedTask(cur, utterance, script, System.currentTimeMillis())
            if (next != cur) saveMemory(next)
        }
    }

    /** Offline plan resolution: personal shortcuts -> taught skills & planner, with contact alias expansion. */
    fun planOffline(task: String): MiniPlan {
        val mem = memory()
        PhoneMemory.matchShortcut(mem, task)?.let { sc ->
            val expanded = PhoneMemory.expandScript(mem, sc.script)
            return MiniPlan.Run(expanded, "shortcut:" + sc.trigger)
        }
        val expandedTask = PhoneMemory.expandScript(mem, task)
        val plan = MiniBrains.plan(expandedTask, skills())
        return if (plan is MiniPlan.Run) {
            plan.copy(script = PhoneMemory.expandScript(mem, plan.script))
        } else plan
    }

    fun canRunOffline(task: String): Boolean = planOffline(task) is MiniPlan.Run

    /** The connected bot finished a remote run_task. Learn it for the latest handed-off request when it worked offline-runnably. */
    fun onBotTaskDone(steps: String, result: String) {
        synchronized(lock) {
            val (skill, rest) = MiniLearn.onBotRan(pendingLearn(), steps, result.startsWith("✓"))
            if (skill != null) {
                saveSkill(skill)
                Prefs.setMiniLearn(svc, MiniLearn.toJson(rest))
                StepLog.add("🧠 " + name() + " learned \"" + skill.name + "\" from " + Prefs.botLabel(svc))
            }
        }
    }

    private fun newId() = "j" + java.lang.Long.toString(System.currentTimeMillis(), 36) + (100..999).random()

    // ---------- tools the full bot calls ----------

    fun handoff(args: JSONObject): JSONObject {
        val r = MiniQueue.fromHandoff(args, System.currentTimeMillis(), ::newId)
        if (r is String) throw IllegalArgumentException(r)
        val job = r as Job
        val plan = MiniBrains.plan(job.task, skills())
        if (plan is MiniPlan.ForBot) throw IllegalArgumentException(name() + " can't do this offline: " + plan.reason +
            ". Teach it a skill (teach) or run it yourself (run_task / act).")
        synchronized(lock) { save(MiniQueue.add(jobs(), job)) }
        StepLog.add("📥 " + name() + " took a job from " + Prefs.botLabel(svc) + ": " + job.task.take(60))
        main.post { step() }
        return job.toJson().put("plan", (plan as MiniPlan.Run).via).put("mini", name())
    }

    fun teach(args: JSONObject): JSONObject {
        val s = Skill.fromJson(args) ?: throw IllegalArgumentException("name and steps are required")
        Skill.check(s.steps)?.let { throw IllegalArgumentException(it) }
        var learned = s
        synchronized(lock) {
            if (skills().size >= 100 && skills().none { it.name.lowercase() != s.name.lowercase() }) throw IllegalArgumentException("too many skills (100)")
            val (withPhrase, rest) = MiniLearn.onTaught(pendingLearn(), s)
            learned = withPhrase
            saveSkill(learned)
            Prefs.setMiniLearn(svc, MiniLearn.toJson(rest))
        }
        StepLog.add("🧠 " + name() + " learned \"" + s.name + "\"" + (if (learned.phrases.size > s.phrases.size) " (also for your words)" else ""))
        main.post { onChange?.invoke() }
        return learned.toJson().put("skills", skills().size)
    }

    fun forget(args: JSONObject): JSONObject {
        val n = args.optString("name", "").trim().lowercase()
        synchronized(lock) { Prefs.setMiniSkills(svc, MiniQueue.skillsJson(skills().filter { it.name.lowercase() != n })) }
        main.post { onChange?.invoke() }
        return JSONObject().put("forgot", n).put("skills", skills().size)
    }

    fun cancel(args: JSONObject): JSONObject {
        val id = args.optString("id", "")
        var found = false
        synchronized(lock) {
            save(MiniQueue.update(jobs(), id) { found = true; if (it.status == Job.RUNNING) it else it.copy(status = Job.CANCELLED, repeatMin = 0) })
        }
        if (id == currentJob) svc.stopTask()
        return JSONObject().put("cancelled", found)
    }

    /** Status for the bot: name, brains, skills and recent jobs (including those kept for the bot). */
    fun status(): JSONObject {
        val js = jobs()
        return JSONObject().put("name", name()).put("brains", JSONArray(MiniBrains.chain.map { it.label }))
            .put("offline", true).put("profile", Prefs.miniProfile(svc)).put("skills", JSONArray(skills().map { it.toJson() }))
            .put("jobs", JSONArray(js.takeLast(25).map { it.toJson() }))
            .put("for_bot", JSONArray(js.filter { it.status == Job.FOR_BOT }.map { it.toJson() }))
            .put("running", currentJob ?: JSONObject.NULL).put("memory", memory().summaryJson())
    }

    /** The bot took the tasks kept for it: mark them so they are not pushed again. */
    fun claim(args: JSONObject): JSONObject {
        val ids = args.optJSONArray("ids")?.let { a -> (0 until a.length()).map { a.optString(it) } }
        var n = 0
        synchronized(lock) {
            save(jobs().map { if (it.status == Job.FOR_BOT && (ids == null || it.id in ids)) { n++; it.copy(status = Job.DONE, result = "taken by " + Prefs.botLabel(svc)) } else it })
        }
        return JSONObject().put("claimed", n)
    }

    // ---------- the phone's owner asks (composer, share) ----------

    /**
     * Returns what happened: "running", "busy", "for_bot" (kept for the full bot). Runs right away when the
     * mini agent can do it alone; otherwise uses the phone's own model if one is set, or keeps it for the bot.
     */
    fun ask(task: String, source: String): String {
        val plan = planOffline(task)
        if (plan is MiniPlan.Run) {
            if (plan.via.startsWith("skill:")) StepLog.add("🧠 " + name() + " · skill \"" + plan.via.removePrefix("skill:") + "\"")
            else if (plan.via.startsWith("shortcut:")) StepLog.add("⚡ " + name() + " · shortcut \"" + plan.via.removePrefix("shortcut:") + "\"")
            return if (svc.runTask(plan.script, source)) "running" else "busy"
        }
        if (Prefs.model(svc).provider != Provider.DEMO) return if (svc.runTask(task, source)) "running" else "busy"
        rememberForLearning(task)
        val job = Job(newId(), task, source, Job.FOR_BOT, "", System.currentTimeMillis(), 0, 0)
        synchronized(lock) { save(MiniQueue.add(jobs(), job)) }
        val online = ControllerService.remoteState == "connected"
        StepLog.add("📤 " + name() + " kept this for " + Prefs.botLabel(svc) + (if (online) "" else " (offline; sent when it connects)") + ": " + task.take(60))
        svc.pushForBot(job)
        return "for_bot"
    }

    /**
     * Voice conversation with the mini: like ask(), but never uses a cloud/user model. Taught skills and exact
     * commands run here on the phone; anything else is kept and pushed for the connected bot.
     */
    /**
     * The user spoke again while a task runs: the running task changes direction (old steps dropped).
     * "redirected" when the phone can do the new request, else the old task stops and this returns what
     * [askOnPhone] did with it.
     */
    fun redirectOnPhone(task: String, source: String): String {
        val plan = planOffline(task)
        if (plan is MiniPlan.Run && svc.redirectTask(plan.script, source)) {
            StepLog.add("↪ " + name() + " changed course: " + task.take(60))
            return "redirected"
        }
        if (svc.isBusy()) { svc.stopTask(); val end = System.currentTimeMillis() + 3000; while (svc.isBusy() && System.currentTimeMillis() < end) Thread.sleep(40) }
        return askOnPhone(task, source)
    }

    fun askOnPhone(task: String, source: String): String = askOnPhoneWithId(task, source).first

    /** Same as [askOnPhone], also returning the escalation job id when kept for the full bot. */
    fun askOnPhoneWithId(task: String, source: String): Pair<String, String?> {
        val plan = planOffline(task)
        if (plan is MiniPlan.Run) {
            if (plan.via.startsWith("skill:")) StepLog.add("🧠 " + name() + " · skill \"" + plan.via.removePrefix("skill:") + "\"")
            else if (plan.via.startsWith("shortcut:")) StepLog.add("⚡ " + name() + " · shortcut \"" + plan.via.removePrefix("shortcut:") + "\"")
            return (if (svc.runTask(plan.script, source)) "running" else "busy") to null
        }
        rememberForLearning(task)
        val job = Job(newId(), task, source, Job.FOR_BOT, "", System.currentTimeMillis(), 0, 0)
        synchronized(lock) { save(MiniQueue.add(jobs(), job)) }
        val online = ControllerService.remoteState == "connected"
        StepLog.add("📤 " + name() + " kept this for " + Prefs.botLabel(svc) + (if (online) "" else " (offline; sent when it connects)") + ": " + task.take(60))
        svc.pushForBot(job)
        return "for_bot" to job.id
    }

    /** Builds a rich, compact escalation payload with live app, screen, call turns, and PhoneMemory facts. */
    fun escalationPayload(job: Job): JSONObject {
        val pa = PhoneActions(svc)
        val app = try { pa.foregroundApp() } catch (_: Throwable) { "" }
        val appLabel = try { pa.foregroundAppLabel() } catch (_: Throwable) { "" }
        val screenLines = try {
            val els = pa.snapshot()
            pa.describeForModel(els).lines().filter { it.isNotBlank() }
        } catch (_: Throwable) { emptyList() }
        val (lang, turns) = try { callContext?.invoke() ?: ("en" to emptyList()) } catch (_: Throwable) { "en" to emptyList() }
        return EscalationContext.build(
            id = job.id,
            task = job.task,
            source = job.source,
            lang = lang,
            miniName = name(),
            app = app,
            appLabel = appLabel,
            screenLines = screenLines,
            turns = turns,
            memory = memory(),
            created = job.created,
        )
    }

    /** Returns pending escalations with rich context and optionally claims them. */
    fun escalations(args: JSONObject): JSONObject {
        val pending = pendingForBot()
        val items = JSONArray(pending.map { escalationPayload(it) })
        var claimed = 0
        if (args.optBoolean("claim", false) && pending.isNotEmpty()) {
            val ids = JSONArray(pending.map { it.id })
            claimed = claim(JSONObject().put("ids", ids)).optInt("claimed", 0)
        }
        return JSONObject()
            .put("count", pending.size)
            .put("escalations", items)
            .put("for_bot", items)
            .put("claimed", claimed)
            .put("answer_with", "swype_say")
    }

    /**
     * The connected bot sets the mini's short profile: {"instructions": "..."}; optional "name" renames the bot.
     * {"clear": true} removes it. Kept on the phone, at most 600 characters. No model is involved.
     */
    fun profile(args: JSONObject): JSONObject {
        val n = WakeMatcher.cleanName(args.optString("name", ""))
        if (n.isNotBlank() && n != Prefs.botName(svc)) { Prefs.setBotName(svc, n); Prefs.setMiniProfile(svc, "") }
        if (args.optBoolean("clear", false)) Prefs.setMiniProfile(svc, "")
        else if (args.has("instructions")) Prefs.setMiniProfile(svc, args.optString("instructions", ""))
        StepLog.add("🪪 " + name() + " profile " + (if (Prefs.miniProfile(svc).isBlank()) "cleared" else "updated") + " by " + Prefs.botLabel(svc))
        onChange?.let { main.post(it) }
        return JSONObject().put("mini", name()).put("bot_name", Prefs.botName(svc)).put("instructions", Prefs.miniProfile(svc))
    }

    // ---------- the loop ----------

    private fun step() {
        if (svc.isBusy() || currentJob != null) return
        val now = System.currentTimeMillis()
        val job = synchronized(lock) {
            val j = MiniQueue.next(jobs(), now) ?: return
            save(MiniQueue.update(jobs(), j.id) { it.copy(status = Job.RUNNING) })
            j
        }
        when (val plan = MiniBrains.plan(job.task, skills())) {
            is MiniPlan.Run -> {
                currentJob = job.id
                StepLog.add("🤖 " + name() + " · job " + job.id + (if (plan.via.startsWith("skill:")) " (skill " + plan.via.removePrefix("skill:") + ")" else ""))
                if (!svc.runTask(plan.script, name() + " · job")) {
                    currentJob = null
                    synchronized(lock) { save(MiniQueue.update(jobs(), job.id) { it.copy(status = Job.QUEUED) }) }
                }
            }
            is MiniPlan.ForBot -> synchronized(lock) {
                save(MiniQueue.update(jobs(), job.id) { it.copy(status = Job.FOR_BOT, result = plan.reason) })
                svc.pushForBot(job)
            }
        }
    }

    /** Called by the service when any task ends. */
    fun onTaskDone(result: String) {
        val id = currentJob ?: return
        currentJob = null
        val ok = result.startsWith("✓")
        synchronized(lock) { save(MiniQueue.finish(jobs(), id, ok, result, System.currentTimeMillis())) }
        svc.pushJobEvent(jobs().firstOrNull { it.id == id })
        main.postDelayed({ step() }, 1500)
    }

    /** Tasks kept for the bot, to push again when it (re)connects. */
    fun pendingForBot(): List<Job> = jobs().filter { it.status == Job.FOR_BOT }
}
