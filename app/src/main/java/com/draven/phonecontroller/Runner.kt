package com.draven.phonecontroller

/**
 * Runs one task on a worker thread: local planner (free) or the chosen model. Every risky step asks first.
 *
 * 0.3.8, continuous instead of turn by turn:
 *  - the screen is watched from accessibility events the whole time ([ScreenWatch]); each action uses the
 *    newest screen, and a tap target that is still loading is waited for on the live screen (no fixed sleeps),
 *  - every action has an expected result and is checked against a screen read after it; it is "sent" first and
 *    "verified" only when that newer screen shows it ([LiveTask], [LiveLoop.verify]),
 *  - bounded retries, never for a tap that needed your OK or for Back / Home,
 *  - you can correct it while it runs ([redirect]): old steps are dropped at once, steps already done the same
 *    way are kept, and it goes on from the screen as it is now.
 */
class Runner(private val svc: ControllerService, private val task: String, private val source: String) : Thread("draven-runner") {
    @Volatile var stopped = false
        private set
    @Volatile var result = "✓ Done"
        private set
    val state = LiveTask(task)
    private val act = PhoneActions(svc)
    @Volatile private var redirected = false
    private var unverified = 0
    /** Steps verified so far for the current objective, in order. */
    private val chainDone = ArrayList<String>()
    private val startedAtMs = System.currentTimeMillis()

    fun requestStop() {
        stopped = true
        state.status = TaskStatus.CANCELLED
        result = "■ Stopped"
        svc.overlay.cancelPending()
        svc.watch.poke()
        interrupt()
    }

    /** The user said something new while this runs. Picked up between actions and inside every wait. */
    fun redirect(newTask: String) {
        state.redirect(newTask)
        redirected = true
        svc.overlay.cancelPending()
        svc.watch.poke()
    }

    private class Redirected : RuntimeException()

    override fun run() {
        svc.overlay.show()
        svc.overlay.act("▶", task.take(22))
        StepLog.add("▶ Task (" + source + "): " + task)
        var objective = task
        try {
            while (true) {
                try {
                    state.status = TaskStatus.PLANNING
                    runObjective(objective)
                    break
                } catch (r: Redirected) {
                    redirected = false
                    val next = state.takeRedirect() ?: break
                    StepLog.add("↪ You changed it: " + next)
                    svc.overlay.act("↪", next.take(22))
                    objective = next
                    result = "✓ Done"
                }
            }
            if (!stopped && result.startsWith("✓")) {
                state.status = TaskStatus.COMPLETED
                if (unverified > 0) result = "✓ Done · " + unverified + " step" + (if (unverified == 1) "" else "s") + " not confirmed on screen"
                else if (chainDone.isNotEmpty()) try { svc.mini.onLocalTaskVerified(objective, objective) } catch (_: Exception) { }
            }
        } catch (e: InterruptedException) {
            result = "■ Stopped"
        } catch (t: Throwable) {
            fail("Error: " + (t.message ?: t.javaClass.simpleName))
        } finally {
            svc.overlay.clearTarget()
            StepLog.add(result)
            svc.onRunnerDone(this)
        }
    }

    private fun runObjective(objective: String) {
        val steps = Planner.plan(objective)
        val cfg = Prefs.model(svc)
        state.status = TaskStatus.EXECUTING
        when {
            steps.isEmpty() -> fail("Empty task")
            steps.any { it is Step.NeedsModel } && cfg.provider != Provider.DEMO -> runModel(cfg, objective)
            else -> runLocal(steps)
        }
    }

    private fun fail(msg: String) {
        StepLog.add("✗ " + msg)
        result = "✗ " + msg
        state.status = TaskStatus.FAILED
        svc.overlay.act("⚠", msg.take(22))
    }

    private fun checkpoint() {
        if (stopped) throw InterruptedException()
        if (System.currentTimeMillis() - startedAtMs > MAX_TASK_MS) {
            stopped = true
            state.status = TaskStatus.FAILED
            throw IllegalStateException("task timed out")
        }
        if (redirected) throw Redirected()
    }

    private fun pause(ms: Long) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { checkpoint(); sleep(minOf(80L, end - System.currentTimeMillis()).coerceAtLeast(1L)) }
        checkpoint()
    }

    private fun settle(afterSeq: Long, maxMs: Long = LiveLoop.VERIFY_MS) {
        svc.watch.awaitSettle(afterSeq, maxMs) { stopped || redirected }
        checkpoint()
    }

    private fun confirm(question: String): Boolean {
        state.status = TaskStatus.WAITING
        StepLog.add("⚠ Needs your OK: " + question)
        val ok = svc.confirmFromRemote(question)
        state.status = TaskStatus.EXECUTING
        checkpoint()
        StepLog.add(if (ok) "✔ You confirmed" else "✖ Cancelled")
        if (!ok) result = "✖ Cancelled by you"
        return ok
    }

    /** Asks before tapping anything that could send, delete, pay or submit. */
    private fun gateTap(e: UiElement): Boolean {
        val reason = Safety.riskReason(e.safetyText()) ?: return true
        return confirm("Tap \"" + e.label().take(40) + "\"? " + reason)
    }

    private fun gateType(e: UiElement): Boolean {
        if (!Safety.isPasswordField(e.password, e.safetyText())) return true
        return confirm("Type into a password / PIN field?")
    }

    /** Looks for a label on the live screen; waits for it to appear (page still loading) instead of failing at once. */
    private fun findLive(label: String, editableOnly: Boolean = false): UiElement? {
        val end = System.currentTimeMillis() + LiveLoop.FIND_WAIT_MS
        while (true) {
            checkpoint()
            val seq = svc.watch.seq
            act.find(label, svc.watch.elements(), editableOnly)?.let { return it }
            if (System.currentTimeMillis() >= end) return null
            svc.watch.awaitSettle(seq, 250) { stopped || redirected }
        }
    }

    private fun runLocal(steps: List<Step>) {
        val plan = steps.map { it.describe() }
        val start = LiveLoop.resumeIndex(chainDone.toList(), plan)
        if (start == 0) chainDone.clear()
        else StepLog.add("  already done: " + plan.take(start).joinToString(", "))
        for (i in start until steps.size) {
            checkpoint()
            val s = steps[i]
            svc.overlay.act(LiveLoop.icon(s), LiveLoop.short(s))
            StepLog.add("→ " + s.describe())
            val err = if (s is Step.Search && s.app.isNotBlank()) searchInApp(s) else execLocal(s)
            if (err == CANCELLED) return
            if (err != null) { fail(err); return }
            chainDone.add(s.describe())
        }
    }

    /**
     * A search inside an app: its direct search link when it has one, else open the app, tap its Search
     * button and type the query, through the same checked steps (and the same safety gates) as any task.
     */
    private fun searchInApp(s: Step.Search): String? {
        if (AppSearch.direct(s.app, s.query) != null) {
            val e = execLocal(s)
            if (e == null || e == CANCELLED) return e
            StepLog.add("  " + e + "; using the app's Search box")
        }
        execLocal(Step.Open(s.app))?.let { return it }
        checkpoint()
        var box: UiElement? = null
        val end = System.currentTimeMillis() + LiveLoop.FIND_WAIT_MS
        while (box == null) {
            checkpoint()
            val seq = svc.watch.seq
            box = act.findSearchBox(svc.watch.elements())
            if (box != null || System.currentTimeMillis() >= end) break
            svc.watch.awaitSettle(seq, 250) { stopped || redirected }
        }
        if (box == null) return "Can't find a Search button in " + s.app
        if (!box.editable) {
            if (!gateTap(box)) return CANCELLED
            val seq0 = svc.watch.seq
            if (!act.click(box)) return "Couldn't tap Search in " + s.app
            settle(seq0, 1500)
        }
        execLocal(Step.Type(s.query, null))?.let { return it }
        val seq1 = svc.watch.seq
        if (act.enter()) settle(seq1, 2500)
        return null
    }

    private sealed class ReplanResult {
        object Recovered : ReplanResult()
        object Cancelled : ReplanResult()
        data class Failed(val msg: String) : ReplanResult()
        object Unavailable : ReplanResult()
    }

    /** One action: newest screen, send, wait for the screen to react, check it, retry or replan when safe. */
    private fun execLocal(s: Step, allowReplan: Boolean = true): String? {
        var attempt = 0
        while (true) {
            checkpoint()
            val out = sendOnce(s)
            when (out) {
                is Sent.Error -> {
                    if (allowReplan && LiveLoop.canReplan(s, risky = false)) {
                        when (val r = replanLocal(s, out.msg)) {
                            ReplanResult.Recovered -> return null
                            ReplanResult.Cancelled -> return CANCELLED
                            is ReplanResult.Failed -> return r.msg
                            ReplanResult.Unavailable -> {}
                        }
                    }
                    return out.msg
                }
                Sent.Cancelled -> return CANCELLED
                Sent.Verified -> return null
                is Sent.NotShown -> {
                    if (LiveLoop.retryable(s, out.risky) && attempt < LiveLoop.MAX_RETRIES) {
                        attempt++
                        StepLog.add("  ↻ no change on screen, trying once more")
                        continue
                    }
                    if (allowReplan && LiveLoop.canReplan(s, out.risky)) {
                        val why = if (s is Step.Type) "typed but field did not show text" else "tap sent but screen did not change"
                        when (val r = replanLocal(s, why)) {
                            ReplanResult.Recovered -> return null
                            ReplanResult.Cancelled -> return CANCELLED
                            is ReplanResult.Failed -> return r.msg
                            ReplanResult.Unavailable -> {}
                        }
                    }
                    if (s is Step.Type) return "Typed, but the field doesn't show the text"
                    if (s is Step.Open) return "\"" + s.app + "\" didn't come to the front"
                    unverified++
                    StepLog.add("  ? sent, but the screen didn't show it" + if (out.risky) " (not repeated: it may have worked)" else "")
                    return null
                }
            }
        }
    }

    /**
     * Bounded watch-and-act local recovery loop (up to 2 rounds): when a tap or type isn't found or
     * doesn't move the screen, read fresh labeled elements + unlabeled spatial icons and ask Qwen for
     * 1-2 recovery steps, never repeating tried steps and honoring safety gates + mid-task stop/redirect.
     * If recovery only scrolled/navigated to reveal a hidden target, immediately retries the original step
     * on the new screen without a second LLM call.
     */
    private fun replanLocal(failed: Step, reason: String): ReplanResult {
        if (!LocalModel.isReady()) return ReplanResult.Unavailable
        val tried = LinkedHashSet<String>().apply { add(failed.describe()) }
        var lastFailed = failed.describe()
        var lastReason = reason
        val dm = svc.resources.displayMetrics
        for (attempt in 1..2) {
            checkpoint()
            val focused = act.focusedInput()?.bounds?.let { RectBox(it.left, it.top, it.right, it.bottom) }
            val appLabel = act.foregroundAppLabel()
            val compact = LocalModel.compactElements(
                els = svc.watch.elements(),
                screenW = dm.widthPixels,
                screenH = dm.heightPixels,
                focusedField = focused,
                task = lastFailed,
            )
            if (compact.isBlank()) return if (attempt == 1) ReplanResult.Unavailable else ReplanResult.Failed(lastReason)
            val memHint = try { svc.mini.memoryHint(lastFailed + " " + appLabel) } catch (_: Exception) { null }
            val recovery = LocalModel.replan(lastFailed, lastReason, compact, appLabel, tried, memoryHint = memHint)
                ?: return if (attempt == 1) ReplanResult.Unavailable else ReplanResult.Failed(lastReason)
            val nextSteps = LiveLoop.filterRecoverySteps(failed, recovery.steps, tried, maxSteps = 2)
            if (nextSteps.isEmpty()) return if (attempt == 1) ReplanResult.Unavailable else ReplanResult.Failed(lastReason)
            val executed = ArrayList<Step>(nextSteps.size)
            var stepErr: String? = null
            for (next in nextSteps) {
                checkpoint()
                tried.add(next.describe())
                StepLog.add("  ↻ replanning → " + next.describe())
                svc.overlay.act(LiveLoop.icon(next), LiveLoop.short(next))
                val err = execLocal(next, allowReplan = false)
                if (err == CANCELLED) return ReplanResult.Cancelled
                if (err != null) {
                    stepErr = err
                    lastFailed = next.describe()
                    lastReason = err
                    break
                }
                executed.add(next)
            }
            if (stepErr == null) {
                if (LiveLoop.shouldRetryOriginalAfterRecovery(failed, executed)) {
                    checkpoint()
                    StepLog.add("  ↻ retrying → " + failed.describe())
                    val retryErr = execLocal(failed, allowReplan = false)
                    if (retryErr == CANCELLED) return ReplanResult.Cancelled
                    if (retryErr == null) return ReplanResult.Recovered
                    lastFailed = failed.describe()
                    lastReason = retryErr
                } else {
                    return ReplanResult.Recovered
                }
            }
        }
        return ReplanResult.Failed(lastReason)
    }

    private sealed class Sent {
        object Verified : Sent()
        object Cancelled : Sent()
        data class NotShown(val risky: Boolean) : Sent()
        data class Error(val msg: String) : Sent()
    }

    /** Sends one action and checks it against a screen read after it (never an older one). */
    private fun sendOnce(s: Step): Sent {
        var risky = false
        var target: UiElement? = null
        var expect: Expect = LiveLoop.expect(s)
        when (s) {
            is Step.Tap -> {
                target = findLive(s.label) ?: return Sent.Error("Can't see \"" + s.label + "\" on the screen")
                risky = Safety.riskReason(target.safetyText()) != null
                svc.overlay.target(target.bounds, svc.watch.seq)
                // A short glance at the target (the glow springs in), not a fixed robotic wait.
                pause(HumanTouch.ACTION_LEAD_MS)
                if (!gateTap(target)) return Sent.Cancelled
            }
            is Step.Type -> {
                var e: UiElement? = null
                if (s.into != null) {
                    e = findLive(s.into, editableOnly = true)
                    if (e == null) act.find(s.into, svc.watch.elements())?.let { act.click(it); settle(svc.watch.seq, 800); e = act.focusedInput() }
                }
                if (e == null && s.into == null) e = act.focusedInput() ?: svc.watch.elements().firstOrNull { it.editable }
                target = e ?: return Sent.Error("No text field found" + (s.into?.let { " for \"" + it + "\"" } ?: ""))
                svc.overlay.target(target.bounds, svc.watch.seq)
                if (!gateType(target)) return Sent.Cancelled
                // A password is checked by the field being there, not by reading it back.
                if (target.password) expect = Expect.ScreenChanges
            }
            is Step.Open -> {
                if (act.findApp(s.app) == null) {
                    target = findLive(s.app) ?: return Sent.Error("No app called \"" + s.app + "\"")
                    if (!gateTap(target)) return Sent.Cancelled
                } else expect = Expect.AppInFront(act.findApp(s.app)!!.pkg)
            }
            is Step.Wait -> { pause(s.seconds * 1000L); return Sent.Verified }
            is Step.ReadScreen -> { StepLog.add("📄 Screen:\n" + act.readScreen()); return Sent.Verified }
            is Step.NeedsModel -> return Sent.Error("Demo mode can't do \"" + s.original + "\". Use tap / type / scroll / back / home / open / read screen, or pick a model in ⚙")
            else -> { }
        }
        checkpoint()
        val before = svc.watch.sig()
        val seq0 = svc.watch.seq
        val actionAt = System.currentTimeMillis()
        val rec = state.record(s.describe(), actionAt)
        val sentOk: String? = when (s) {
            is Step.Tap -> if (act.click(target!!)) null else "Tap failed"
            is Step.Type -> if (act.typeInto(target!!, s.text)) null else "Typing failed"
            is Step.Scroll -> if (act.scroll(s.down)) null else "Nothing to scroll"
            is Step.Back -> if (act.back()) null else "Back failed"
            is Step.Home -> if (act.home()) null else "Home failed"
            is Step.Open -> if (target != null) { if (act.click(target)) null else "Couldn't open \"" + s.app + "\"" }
                else act.openAppVerified(s.app).first
            is Step.Search -> if (s.app.isNotBlank()) act.appSearchDirect(s.app, s.query) else act.webSearch(s.query, s.chrome)
            else -> null
        }
        svc.overlay.clearTarget()
        if (sentOk != null) return Sent.Error(sentOk)
        rec.sent = true
        settle(seq0, if (s is Step.Search || s is Step.Open) 3500 else LiveLoop.VERIFY_MS)
        val after = svc.watch.sig()
        val v = LiveLoop.verify(expect, before, after, actionAt)
        if (v == Verdict.VERIFIED) {
            rec.verified = true
            if (s is Step.Open) StepLog.add("  opened " + s.app + " (in front: " + after.pkg + ")")
            return Sent.Verified
        }
        rec.note = "screen did not show it"
        return Sent.NotShown(risky)
    }

    private fun runModel(cfg: ModelConfig, firstObjective: String) {
        StepLog.add("🤖 Using " + cfg.provider.label + " · " + cfg.model)
        val history = ArrayList<String>()
        var invalid = 0
        val objective = firstObjective
        for (i in 1..AgentProtocol.MAX_STEPS) {
            checkpoint()
            // Newest screen, read after the last action settled (never an older one).
            val els = svc.watch.elements()
            val (screenText, indexMap) = act.describeForModelPruned(els, task = objective)
            svc.overlay.act("🧠", "")
            val raw = ModelClient.complete(cfg, AgentProtocol.SYSTEM, AgentProtocol.userPrompt(objective, screenText, history))
            checkpoint()
            val plan = AgentProtocol.parsePlan(raw, screenLen = indexMap.size)
            if (!plan.ok || plan.steps.isEmpty()) {
                val why = plan.errors.joinToString("; ").ifBlank { "invalid reply" }
                StepLog.add("🤖 Invalid plan: " + why)
                invalid++
                if (invalid >= 3) { fail("Model gave 3 bad replies"); return }
                history.add("Invalid reply (" + why + ")"); continue
            }
            invalid = 0
            for (a in plan.steps) {
                checkpoint()
                StepLog.add("🤖 " + a.describe())
                if (a is AgentAction.Done) { if (a.answer.isNotBlank()) StepLog.add("💬 " + a.answer); return }
                val before = svc.watch.sig()
                val seq0 = svc.watch.seq
                val at = System.currentTimeMillis()
                val rec = state.record(a.describe(), at)
                val err: String? = when (a) {
                    is AgentAction.Tap -> {
                        val mapped = a.index?.let { SwypeCore.resolvePrunedIndex(indexMap, it) }
                        val e = mapped?.let { els.getOrNull(it) } ?: a.label?.let { act.find(it, els) }
                        when {
                            e == null -> "element not found"
                            !gateTap(e) -> CANCELLED
                            !act.click(e) -> "tap failed"
                            else -> null
                        }
                    }
                    is AgentAction.Type -> {
                        val mapped = a.index?.let { SwypeCore.resolvePrunedIndex(indexMap, it) }
                        val e = mapped?.let { els.getOrNull(it) }?.takeIf { it.editable }
                            ?: act.focusedInput() ?: els.firstOrNull { it.editable }
                        when {
                            e == null -> "no text field"
                            !gateType(e) -> CANCELLED
                            !act.typeInto(e, a.text) -> "typing failed"
                            else -> null
                        }
                    }
                    is AgentAction.Scroll -> if (act.scroll(a.down)) null else "nothing to scroll"
                    is AgentAction.Back -> if (act.back()) null else "back failed"
                    is AgentAction.Home -> if (act.home()) null else "home failed"
                    is AgentAction.Open -> act.openAppVerified(a.app).first
                    is AgentAction.Wait -> { pause(a.seconds * 1000L); null }
                    else -> null
                }
                if (err == CANCELLED) return
                var outcome = err ?: "sent"
                var verified = false
                if (err == null) {
                    rec.sent = true
                    settle(seq0)
                    val after = svc.watch.sig()
                    val changed = LiveLoop.verify(Expect.ScreenChanges, before, after, at) == Verdict.VERIFIED
                    verified = changed || a is AgentAction.Wait
                    rec.verified = verified
                    outcome = if (verified) "ok, screen changed" else "sent, but the screen did not change"
                }
                // The model sees what really happened and replans from the new screen.
                history.add(a.describe() + " → " + outcome)
                if (err != null) {
                    StepLog.add("  ✗ " + err)
                    break
                }
                if (!verified) break
            }
        }
        fail("Stopped after " + AgentProtocol.MAX_STEPS + " steps")
    }

    companion object {
        private const val CANCELLED = "__cancelled__"
        const val MAX_TASK_MS = 90_000L
    }
}
