package com.draven.phonecontroller

/** Runs one task on a worker thread: local planner (free) or the chosen model. Every risky step asks first. */
class Runner(private val svc: ControllerService, private val task: String, private val source: String) : Thread("draven-runner") {
    @Volatile var stopped = false
        private set
    @Volatile var result = "✓ Done"
        private set
    private val act = PhoneActions(svc)

    fun requestStop() {
        stopped = true
        result = "■ Stopped"
        svc.overlay.cancelPending()
        interrupt()
    }

    override fun run() {
        svc.overlay.show()
        svc.overlay.status("▶ " + task.take(70))
        StepLog.add("▶ Task (" + source + "): " + task)
        try {
            val steps = Planner.plan(task)
            val cfg = Prefs.model(svc)
            when {
                steps.isEmpty() -> fail("Empty task")
                steps.any { it is Step.NeedsModel } && cfg.provider != Provider.DEMO -> runModel(cfg)
                else -> runLocal(steps)
            }
        } catch (e: InterruptedException) {
            result = "■ Stopped"
        } catch (e: Exception) {
            fail("Error: " + (e.message ?: e.javaClass.simpleName))
        } finally {
            StepLog.add(result)
            svc.onRunnerDone(this)
        }
    }

    private fun fail(msg: String) {
        StepLog.add("✗ " + msg)
        result = "✗ " + msg
    }

    private fun pause(ms: Long) {
        if (stopped) throw InterruptedException()
        sleep(ms)
    }

    private fun confirm(question: String): Boolean {
        StepLog.add("⚠ Needs your OK: " + question)
        val ok = svc.confirmFromRemote(question)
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

    private fun runLocal(steps: List<Step>) {
        for ((i, s) in steps.withIndex()) {
            if (stopped) return
            svc.overlay.status((i + 1).toString() + "/" + steps.size + "  " + s.describe())
            StepLog.add("→ " + s.describe())
            val err = execLocal(s)
            if (err == CANCELLED) return
            if (err != null) { fail(err); return }
            pause(if (s is Step.Open) 1800 else 700)
        }
    }

    private fun execLocal(s: Step): String? = when (s) {
        is Step.Tap -> {
            val e = act.find(s.label)
            when {
                e == null -> "Can't see \"" + s.label + "\" on the screen"
                !gateTap(e) -> CANCELLED
                !act.click(e) -> "Tap failed"
                else -> null
            }
        }
        is Step.Type -> {
            val els = act.snapshot()
            var e: UiElement? = null
            if (s.into != null) {
                e = act.find(s.into, els, editableOnly = true)
                if (e == null) act.find(s.into, els)?.let { act.click(it); sleep(400); e = act.focusedInput() }
            }
            if (e == null && s.into == null) e = act.focusedInput() ?: els.firstOrNull { it.editable }
            val t = e
            when {
                t == null -> "No text field found" + (s.into?.let { " for \"" + it + "\"" } ?: "")
                !gateType(t) -> CANCELLED
                !act.typeInto(t, s.text) -> "Typing failed"
                else -> null
            }
        }
        is Step.Scroll -> if (act.scroll(s.down)) null else "Nothing to scroll"
        is Step.Back -> if (act.back()) null else "Back failed"
        is Step.Home -> if (act.home()) null else "Home failed"
        is Step.Open -> {
            if (act.findApp(s.app) != null) {
                val (err, front) = act.openAppVerified(s.app)
                if (err == null) { StepLog.add("  opened " + s.app + " (in front: " + front + ")"); null } else err
            } else {
                val e = act.find(s.app)
                when {
                    e == null -> "No app called \"" + s.app + "\""
                    !gateTap(e) -> CANCELLED
                    !act.click(e) -> "Couldn't open \"" + s.app + "\""
                    else -> null
                }
            }
        }
        is Step.Search -> act.webSearch(s.query, s.chrome)
        is Step.Wait -> { pause(s.seconds * 1000L); null }
        is Step.ReadScreen -> { StepLog.add("📄 Screen:\n" + act.readScreen()); null }
        is Step.NeedsModel -> "Demo mode can't do \"" + s.original + "\". Use tap / type / scroll / back / home / open / read screen, or pick a model in ⚙"
    }

    private fun runModel(cfg: ModelConfig) {
        StepLog.add("🤖 Using " + cfg.provider.label + " · " + cfg.model)
        val history = ArrayList<String>()
        var invalid = 0
        for (i in 1..AgentProtocol.MAX_STEPS) {
            if (stopped) return
            val els = act.snapshot()
            svc.overlay.status("🤖 Thinking… step " + i)
            val raw = ModelClient.complete(cfg, AgentProtocol.SYSTEM, AgentProtocol.userPrompt(task, act.describeForModel(els), history))
            if (stopped) return
            val a = AgentProtocol.parse(raw)
            StepLog.add("🤖 " + a.describe())
            svc.overlay.status("🤖 " + a.describe())
            val err: String? = when (a) {
                is AgentAction.Done -> {
                    if (a.answer.isNotBlank()) StepLog.add("💬 " + a.answer)
                    return
                }
                is AgentAction.Invalid -> {
                    invalid++
                    if (invalid >= 3) { fail("Model gave 3 bad replies"); return }
                    "invalid reply"
                }
                is AgentAction.Tap -> {
                    val e = a.index?.let { els.getOrNull(it) } ?: a.label?.let { act.find(it, els) }
                    when {
                        e == null -> "element not found"
                        !gateTap(e) -> CANCELLED
                        !act.click(e) -> "tap failed"
                        else -> null
                    }
                }
                is AgentAction.Type -> {
                    val e = a.index?.let { els.getOrNull(it) }?.takeIf { it.editable }
                        ?: act.focusedInput() ?: els.firstOrNull { it.editable }
                    when {
                        e == null -> "no text field"
                        !gateType(e) -> CANCELLED
                        !act.typeInto(e, a.text) -> "typing failed"
                        else -> null
                    }
                }
                is AgentAction.Scroll -> execLocal(Step.Scroll(a.down))
                is AgentAction.Back -> execLocal(Step.Back)
                is AgentAction.Home -> execLocal(Step.Home)
                is AgentAction.Open -> execLocal(Step.Open(a.app))
                is AgentAction.Wait -> execLocal(Step.Wait(a.seconds))
            }
            if (err == CANCELLED) return
            history.add(a.describe() + " → " + (err ?: "ok"))
            if (err != null) StepLog.add("  ✗ " + err)
            pause(900)
        }
        fail("Stopped after " + AgentProtocol.MAX_STEPS + " steps")
    }

    companion object { private const val CANCELLED = "__cancelled__" }
}
