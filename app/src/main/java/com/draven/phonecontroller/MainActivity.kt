package com.draven.phonecontroller

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * Voice-first main screen. First open walks through the two permissions Android needs (accessibility, then
 * the microphone), each one big button, advancing by itself when the user comes back. After that the screen is
 * one big talk button and one line of state; everything else sits behind the gear.
 */
class MainActivity : Activity() {
    private lateinit var page: ScrollView
    private lateinit var setupBox: View
    private lateinit var setupTitle: TextView
    private lateinit var setupIcon: ImageView
    private lateinit var setupStep: TextView
    private lateinit var setupDetail: TextView
    private lateinit var setupGo: Button
    private lateinit var setupAlt: TextView
    private lateinit var mainBox: View
    private lateinit var stateDot: ImageView
    private lateinit var stateLine: TextView
    private lateinit var modelSetupBox: View
    private lateinit var modelSetupLine: TextView
    private lateinit var modelProgress: android.widget.ProgressBar
    private lateinit var updatePill: UpdatePillView
    private val updateListener: () -> Unit = { updatePill.bind(AppUpdater.ui) }
    private lateinit var settingsBox: View
    private lateinit var taskBox: View
    private lateinit var wakeSwitch: Switch
    private lateinit var wakeLine: TextView
    private lateinit var wakeNameField: EditText
    private lateinit var remoteSwitch: Switch
    private lateinit var remoteLine: TextView
    private lateinit var hdVoiceSwitch: Switch
    private lateinit var hdVoiceLine: TextView
    private lateinit var bigBrainSwitch: Switch
    private lateinit var bigBrainLine: TextView
    private lateinit var task: EditText
    private lateinit var log: TextView
    private val logListener: () -> Unit = { refreshLog(); refreshStatus() }
    private val remoteListener: () -> Unit = { refreshStatus() }
    private val wakeListener: () -> Unit = { runOnUiThread { refreshStatus() } }
    private val modelListener: () -> Unit = { runOnUiThread { refreshModelSetup() } }

    private var resumed = false
    /** Setup was on screen during this visit, so finishing it shows a short "Ready". */
    private var setupSeen = false
    private var readyUntil = 0L
    /** The microphone was denied for good: the button goes to App info instead of the dialog. */
    private var micBlocked = false
    /** "Not now" on the microphone step: the main screen shows for this visit; typing still works. */
    private var micSkipped = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        page = findViewById(R.id.page)
        setupBox = findViewById(R.id.setupBox)
        setupTitle = findViewById(R.id.setupTitle)
        setupIcon = findViewById(R.id.setupIcon)
        setupStep = findViewById(R.id.setupStep)
        setupDetail = findViewById(R.id.setupDetail)
        setupGo = findViewById(R.id.setupGo)
        setupAlt = findViewById(R.id.setupAlt)
        mainBox = findViewById(R.id.mainBox)
        stateDot = findViewById(R.id.stateDot)
        stateLine = findViewById(R.id.stateLine)
        modelSetupBox = findViewById(R.id.modelSetupBox)
        modelSetupLine = findViewById(R.id.modelSetupLine)
        modelProgress = findViewById(R.id.modelProgress)
        updatePill = findViewById(R.id.updatePill)
        updatePill.setOnClickListener { Haptics.tap(it); AppUpdater.tap(this) }
        settingsBox = findViewById(R.id.settingsBox)
        taskBox = findViewById(R.id.taskBox)
        task = findViewById(R.id.task)
        log = findViewById(R.id.log)
        remoteSwitch = findViewById(R.id.remoteSwitch)
        remoteLine = findViewById(R.id.remoteLine)
        hdVoiceSwitch = findViewById(R.id.hdVoiceSwitch)
        hdVoiceLine = findViewById(R.id.hdVoiceLine)
        bigBrainSwitch = findViewById(R.id.bigBrainSwitch)
        bigBrainLine = findViewById(R.id.bigBrainLine)
        wakeSwitch = findViewById(R.id.wakeSwitch)
        wakeLine = findViewById(R.id.wakeLine)
        wakeNameField = findViewById(R.id.wakeNameField)

        findViewById<View>(R.id.callMini).setOnClickListener {
            if (!ModelDownloader.allReady(this)) {
                if (ModelDownloader.state == ModelDownloader.State.ERROR) {
                    toast("Model setup paused · Retrying…")
                    ModelDownloader.retry(this)
                } else {
                    ModelDownloader.ensureAll(this)
                    toast("Finishing one-time model setup… " + ModelDownloader.percent + "%")
                }
                return@setOnClickListener
            }
            startActivity(Intent(this, MiniCallActivity::class.java))
        }
        modelSetupBox.setOnClickListener {
            if (ModelDownloader.state == ModelDownloader.State.ERROR) {
                ModelDownloader.retry(this)
            }
        }
        findViewById<View>(R.id.stop).setOnClickListener {
            ControllerService.instance?.stopTask() ?: toast("Nothing running")
        }
        // The state line is the off switch for wake listening (the notification has no words or buttons),
        // and the way in to connecting an AI while none is paired.
        findViewById<View>(R.id.stateRow).setOnClickListener {
            when {
                Prefs.wake(this) && WakeWordService.state == "listening" -> { setWake(false); toast("Stopped listening") }
                serviceOn() && !Prefs.paired(this) -> showConnect()
            }
        }
        findViewById<View>(R.id.connectAi).setOnClickListener { showConnect() }
        findViewById<View>(R.id.settingsToggle).setOnClickListener { showSettings(settingsBox.visibility != View.VISIBLE) }
        findViewById<View>(R.id.typeToggle).setOnClickListener { showTyping(taskBox.visibility != View.VISIBLE) }
        findViewById<View>(R.id.run).setOnClickListener { run() }
        task.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_SEND) { run(); true } else false }

        wakeSwitch.isChecked = Prefs.wake(this)
        wakeSwitch.setOnCheckedChangeListener { _, on -> setWake(on) }
        findViewById<Switch>(R.id.wakeCallSwitch).apply {
            isChecked = Prefs.wakeCall(this@MainActivity)
            setOnCheckedChangeListener { _, on -> Prefs.setWakeCall(this@MainActivity, on) }
        }
        remoteSwitch.isChecked = Prefs.remote(this)
        remoteSwitch.setOnCheckedChangeListener { _, on -> setRemote(on) }
        hdVoiceSwitch.isChecked = Prefs.hdVoiceEnabled(this)
        hdVoiceSwitch.setOnCheckedChangeListener { _, on ->
            Prefs.setHdVoiceEnabled(this, on)
            if (on && !VoiceModels.hasKokoroFiles(filesDir)) {
                ModelDownloader.ensureKokoro(this)
            }
            refreshModelPicker()
        }
        bigBrainSwitch.isChecked = Prefs.bigBrainEnabled(this)
        bigBrainSwitch.setOnCheckedChangeListener { _, on ->
            Prefs.setBigBrainEnabled(this, on)
            if (on) {
                if (LocalModel.is4bAvailable(this)) {
                    LocalModel.switchBrain(this)
                } else {
                    ModelDownloader.ensureQwen4b(this)
                }
            } else {
                ModelDownloader.cancelQwen4b()
                if (LocalModel.activeBrain == Brain.QWEN_4B) LocalModel.switchBrain(this)
            }
            refreshModelPicker()
        }
        wakeNameField.setText(Prefs.wakeNameOverride(this))
        findViewById<Button>(R.id.save).setOnClickListener {
            val wn = wakeNameField.text.toString()
            if (WakeMatcher.cleanName(wn) != Prefs.wakeNameOverride(this)) { Prefs.setWakeNameOverride(this, wn); WakeWordService.restartIfRunning(this) }
            ControllerService.instance?.refreshRemote()
            toast("Saved")
            refreshStatus()
        }
        findViewById<Button>(R.id.newToken).setOnClickListener {
            Prefs.newToken(this)
            ControllerService.instance?.refreshRemote()
            refreshStatus()
            toast("New code · the old one no longer works")
        }
        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    /**
     * A pair link from the AI (tapped, scanned, or shared into Swype) pairs at once. Other shared text lands in
     * the task box and never runs by itself.
     */
    private fun handleShare(i: Intent?) {
        val text = when (i?.action) {
            Intent.ACTION_VIEW -> i.dataString
            Intent.ACTION_SEND -> i.getStringExtra(Intent.EXTRA_TEXT)
            else -> null
        } ?: return
        val pair = if (text.contains("from=phone")) null else PairLink.find(text) // our own link coming back
        if (pair != null) { confirmPair(pair); return }
        if (i?.action == Intent.ACTION_SEND) { task.setText(text); showTyping(true) }
    }

    private fun pairHash(p: PairLink.Pair) = RelayCrypto.hexSha("clip:" + p.token + ":" + p.code)

    private fun pairWith(p: PairLink.Pair) {
        Prefs.setClipPairHash(this, pairHash(p)) // the same link copied later doesn't pair again
        if (p.relay.isNotEmpty()) Prefs.setRelay(this, p.relay)
        if (p.code.isNotEmpty()) { adopt(p.code, p.bot); return }
        toast("Connecting to " + nameOr(p.bot) + "…")
        val relay = Prefs.relay(this)
        Thread {
            val r = try { PairBootstrap.run(relay, p.token) } catch (e: Exception) { null }
            runOnUiThread {
                if (r == null) toast("Couldn't connect. Ask your AI for a new link.")
                else adopt(r.first, r.second.ifBlank { p.bot })
            }
        }.start()
    }

    private fun adopt(code: String, botName: String) {
        Prefs.setToken(this, code)
        if (botName.isNotEmpty()) Prefs.setBotName(this, botName)
        Prefs.setRemoteOff(this, false)
        Prefs.setRemote(this, true)
        ControllerService.instance?.refreshRemote()
        StepLog.add("🤝 Paired with " + ai() + " from its link")
        toast("Paired with " + aiCap())
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        StepLog.addListener(logListener)
        AppUpdater.addListener(updateListener)
        updatePill.bind(AppUpdater.ui)
        AppUpdater.onResume(this)
        AppUpdater.check(this)
        ControllerService.onRemoteState = remoteListener
        ControllerService.instance?.mini?.onChange = remoteListener
        WakeWordService.onState = wakeListener
        if (Prefs.wake(this) && !WakeWordService.running && !WakeWordService.pausedForCall && micGranted()) WakeWordService.start(this)
        if (serviceOn()) { Prefs.autoRemote(this); ControllerService.instance?.refreshRemote() }
        refreshLog()
        refreshStatus()
        autoAdvanceSetup()
    }

    override fun onPause() {
        resumed = false
        StepLog.removeListener(logListener)
        AppUpdater.removeListener(updateListener)
        if (ControllerService.onRemoteState === remoteListener) ControllerService.onRemoteState = null
        if (WakeWordService.onState === wakeListener) WakeWordService.onState = null
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Android 10+ only lets the focused app read the clipboard.
        if (hasFocus) checkClipboard()
    }

    // ---------- Super-easy connect ----------

    private fun clipText(): String? = try {
        val clip = (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
        if (clip == null || clip.itemCount == 0) null else clip.getItemAt(0).coerceToText(this)?.toString()
    } catch (e: Exception) { null }

    /** A swype://pair link the user copied pairs by itself, once. Each new clip is read once. */
    private fun checkClipboard() {
        val desc = try { (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClipDescription } catch (e: Exception) { null } ?: return
        if (!desc.hasMimeType("text/*")) return
        val ts = desc.timestamp
        if (ts != 0L && ts == Prefs.clipSeenAt(this)) return
        Prefs.setClipSeenAt(this, ts)
        val text = clipText() ?: return
        if (text.contains("from=phone")) return
        val pair = PairLink.find(text) ?: return
        if (pairHash(pair) == Prefs.clipPairHash(this)) return
        Prefs.setClipPairHash(this, pairHash(pair)) // ask once per copied link
        confirmPair(pair)
    }

    /**
     * Links can come from anywhere (a web page can open a swype:// link or put one on the clipboard), and pairing
     * gives that AI control of the phone, so it always takes one tap on "Connect". Nothing to type.
     */
    private fun confirmPair(p: PairLink.Pair) {
        val name = p.bot.ifBlank { "this AI" }.split(' ').joinToString(" ") { it.replaceFirstChar { c -> c.uppercase() } }
        try {
            android.app.AlertDialog.Builder(this)
                .setTitle("Connect $name?")
                .setMessage("$name will be able to see this phone's screen and use it. Only connect an AI you trust.")
                .setPositiveButton("Connect") { _, _ -> pairWith(p) }
                .setNegativeButton("Cancel", null)
                .show()
        } catch (_: Exception) { }
    }

    private fun pasteLink() {
        val text = clipText()
        val pair = if (text == null || text.contains("from=phone")) null else PairLink.find(text)
        if (pair == null) { toast("No swype:// link copied yet"); return }
        pairWith(pair)
    }

    private fun showConnect() {
        AlertDialog.Builder(this)
            .setTitle("Connect an AI")
            .setMessage("Scan the QR from your AI with the camera, or tap or copy its swype:// link.")
            .setPositiveButton("Paste link") { _, _ -> pasteLink() }
            .setNeutralButton("Send to your agent") { _, _ -> sendToAgent() }
            .setNegativeButton("Close", null)
            .show()
    }

    // ---------- Screen ----------

    private fun showSettings(show: Boolean) {
        settingsBox.visibility = if (show) View.VISIBLE else View.GONE
        if (show) page.post { page.smoothScrollTo(0, settingsBox.top) }
    }

    private fun showTyping(show: Boolean) {
        taskBox.visibility = if (show) View.VISIBLE else View.GONE
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        if (show) { task.requestFocus(); task.post { imm.showSoftInput(task, 0) } }
        else imm.hideSoftInputFromWindow(task.windowToken, 0)
    }

    private fun serviceOn(): Boolean {
        if (ControllerService.instance != null) return true
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return enabled.contains(packageName + "/")
    }

    private fun refreshStatus() {
        val on = serviceOn()
        val svc = ControllerService.instance
        val busy = svc?.isBusy() == true
        val watching = svc?.let { it.live.watching() } == true
        val listening = WakeWordService.state == "listening"
        val connected = Prefs.remote(this) && ControllerService.remoteState == "connected"
        val paired = Prefs.paired(this)
        findViewById<View>(R.id.stop).visibility = if (busy) View.VISIBLE else View.GONE
        findViewById<View>(R.id.connectAi).visibility = if (on && !paired) View.VISIBLE else View.GONE

        // One calm status line under the talk orb (the top bar carries no status chip).
        val (sDot, sLine) = when {
            !on -> R.drawable.dot_red to "Off"
            busy -> R.drawable.dot_amber to "Working…"
            listening -> R.drawable.dot_accent to "Listening"
            watching -> R.drawable.dot_accent to "Live · " + ai()
            connected -> R.drawable.dot_green to "Ready · " + ai()
            !paired -> R.drawable.dot_grey to "Ready · No AI"
            !Prefs.remote(this) -> R.drawable.dot_grey to "Ready · Offline"
            else -> R.drawable.dot_amber to "Connecting…"
        }
        stateDot.setImageResource(sDot)
        stateLine.text = sLine
        val mini = Prefs.miniLabel(this)
        findViewById<View>(R.id.callMini).contentDescription = "Talk to " + mini
        task.hint = "Ask " + mini

        if (remoteSwitch.isChecked != Prefs.remote(this)) remoteSwitch.isChecked = Prefs.remote(this)
        remoteLine.text = remoteLabel()
        if (wakeSwitch.isChecked != Prefs.wake(this)) wakeSwitch.isChecked = Prefs.wake(this)
        wakeLine.text = when (WakeWordService.state) {
            "listening" -> "Say “" + Prefs.wakeLabel(this) + "”" + if (WakeWordService.mode == "approximate") " (approximate)" else ""
            "loading" -> "Starting…"
            "error" -> "Couldn't start · tap the switch to retry"
            else -> when {
                Prefs.wakeName(this).isBlank() -> "Connect an AI first, or set a name below"
                Prefs.wake(this) && !micGranted() -> "Needs the microphone"
                else -> "Off"
            }
        }
        wakeNameField.hint = if (Prefs.botName(this).isBlank()) "Your AI's name" else "Default: " + Prefs.botLabel(this)
        refreshSetup()
        refreshModelSetup()
    }

    private fun refreshModelPicker() {
        val hdOn = Prefs.hdVoiceEnabled(this)
        if (hdVoiceSwitch.isChecked != hdOn) hdVoiceSwitch.isChecked = hdOn
        hdVoiceLine.text = when {
            !hdOn -> "Using Piper (fast offline)"
            VoiceModels.hasKokoroFiles(filesDir) -> "Kokoro HD active · 24 kHz"
            ModelDownloader.kokoroState == ModelDownloader.State.DOWNLOADING -> "Downloading Kokoro… " + ModelDownloader.kokoroPercent + "%"
            ModelDownloader.kokoroState == ModelDownloader.State.ERROR -> "Paused: " + ModelDownloader.kokoroError.ifBlank { "retry" }
            else -> "Neural voice · 313 MB"
        }

        val bigOn = Prefs.bigBrainEnabled(this)
        if (bigBrainSwitch.isChecked != bigOn) bigBrainSwitch.isChecked = bigOn
        bigBrainLine.text = when {
            !bigOn -> "Using Qwen3-1.7B (fast)"
            ModelDownloader.qwen4bState == ModelDownloader.State.DOWNLOADING -> "Downloading Qwen3-4B… " + ModelDownloader.qwen4bPercent + "%"
            ModelDownloader.qwen4bState == ModelDownloader.State.ERROR -> "Paused: " + ModelDownloader.qwen4bError.ifBlank { "retry" }
            LocalModel.is4bAvailable(this) && LocalModel.activeBrain == Brain.QWEN_4B -> "Qwen3-4B active"
            LocalModel.is4bAvailable(this) && LocalModel.fallbackReason.isNotBlank() -> "Qwen3-1.7B (" + LocalModel.fallbackReason + ")"
            LocalModel.is4bAvailable(this) -> "Downloaded · loads on next call"
            else -> "Optional · 2.27 GB · 8 GB+ RAM"
        }
    }

    private fun refreshModelSetup() {
        refreshModelPicker()
        if (ModelDownloader.allReady(this)) {
            if (ModelDownloader.kokoroState == ModelDownloader.State.DOWNLOADING) {
                modelSetupBox.visibility = View.VISIBLE
                modelSetupLine.text = ModelDownloader.statusLine()
                modelProgress.visibility = View.VISIBLE
                val pct = ModelDownloader.kokoroPercent.coerceIn(0, 100)
                modelProgress.isIndeterminate = pct == 0
                modelProgress.progress = pct
            } else if (ModelDownloader.qwen4bState == ModelDownloader.State.DOWNLOADING) {
                modelSetupBox.visibility = View.VISIBLE
                modelSetupLine.text = ModelDownloader.statusLine()
                modelProgress.visibility = View.VISIBLE
                val pct = ModelDownloader.qwen4bPercent.coerceIn(0, 100)
                modelProgress.isIndeterminate = pct == 0
                modelProgress.progress = pct
            } else {
                modelSetupBox.visibility = View.GONE
            }
            return
        }
        val st = ModelDownloader.state
        if (st == ModelDownloader.State.IDLE) {
            ModelDownloader.ensureAll(this)
        }
        modelSetupBox.visibility = View.VISIBLE
        modelSetupLine.text = ModelDownloader.statusLine().ifBlank { "Setting up models (once)…" }
        val isErr = st == ModelDownloader.State.ERROR
        modelProgress.visibility = if (isErr) View.GONE else View.VISIBLE
        if (!isErr) {
            val pct = ModelDownloader.percent.coerceIn(0, 100)
            modelProgress.isIndeterminate = pct == 0
            modelProgress.progress = pct
        }
    }

    /** The connected AI's name for the middle of a sentence ("your AI" before one named itself). */
    private fun ai(): String = if (Prefs.botName(this).isBlank()) "your AI" else Prefs.botLabel(this)
    private fun aiCap(): String = ai().replaceFirstChar { it.uppercase() }
    private fun nameOr(n: String) = n.ifBlank { "your AI" }.replaceFirstChar { it.uppercase() }

    private fun refreshLog() {
        val lines = StepLog.text().lines().filter { it.isNotBlank() }
        log.text = if (lines.isEmpty()) "Nothing yet." else lines.reversed().take(3).joinToString("\n")
    }

    // ---------- First-run setup: accessibility, then the microphone ----------

    private enum class Step { ACCESS, MIC, DONE }

    private fun step() = when {
        !serviceOn() -> Step.ACCESS
        !micGranted() && !micSkipped -> Step.MIC
        else -> Step.DONE
    }

    /** On the very first open, go straight to each step by itself, so setup is literally two taps. */
    private fun autoAdvanceSetup() {
        when (step()) {
            Step.ACCESS -> if (!Prefs.autoSetupStarted(this)) {
                Prefs.setAutoSetupStarted(this, true)
                page.postDelayed({ if (resumed && step() == Step.ACCESS) openAccessibility() }, 700)
            }
            Step.MIC -> if (!Prefs.autoMicAsked(this)) {
                Prefs.setAutoMicAsked(this, true)
                page.postDelayed({ if (resumed && step() == Step.MIC) askSetupMic() }, 400)
            }
            Step.DONE -> {}
        }
    }

    private fun refreshSetup() {
        val s = step()
        setupAlt.visibility = View.GONE
        setupAlt.setOnClickListener(null)
        if (s != Step.DONE) {
            setupSeen = true
            readyUntil = 0L
            setupBox.visibility = View.VISIBLE
            mainBox.visibility = View.GONE
            if (s == Step.ACCESS) {
                setupTitle.text = "STEP 1 OF 2"
                setupIcon.setImageResource(R.drawable.ic_eye)
                setupStep.text = "Let Swype see and tap"
                setupDetail.text = "Turn on Swype Controller, then Allow."
                setupGo.text = "Allow see and tap"
                setupGo.setOnClickListener { openAccessibility() }
                if (Build.VERSION.SDK_INT >= 33) {
                    setupAlt.visibility = View.VISIBLE
                    setupAlt.text = "Switch greyed out? Tap here, then ⋮ › Allow restricted settings"
                    setupAlt.setOnClickListener { openAppInfo() }
                }
            } else {
                setupTitle.text = "STEP 2 OF 2"
                setupIcon.setImageResource(R.drawable.ic_mic)
                setupStep.text = "Let Swype hear you"
                if (micBlocked) {
                    setupDetail.text = "Tap Permissions, Microphone, Allow."
                    setupGo.text = "Open app settings"
                    setupGo.setOnClickListener { openAppInfo() }
                } else {
                    setupDetail.text = "So you can just talk to it."
                    setupGo.text = "Allow microphone"
                    setupGo.setOnClickListener { askSetupMic() }
                }
                setupAlt.visibility = View.VISIBLE
                setupAlt.text = "Not now"
                setupAlt.setOnClickListener { micSkipped = true; setupSeen = false; refreshStatus() }
            }
            return
        }
        mainBox.visibility = View.VISIBLE
        if (setupSeen) {
            setupSeen = false
            readyUntil = SystemClock.uptimeMillis() + 1800
            page.postDelayed({ refreshStatus() }, 1900)
        }
        if (SystemClock.uptimeMillis() < readyUntil) {
            setupBox.visibility = View.VISIBLE
            setupTitle.text = "ALL SET"
            setupIcon.setImageResource(R.drawable.ic_check)
            setupStep.text = "Ready"
            setupDetail.text = "Tap the button and talk."
            setupGo.text = "Start"
            setupGo.setOnClickListener { readyUntil = 0L; refreshStatus() }
        } else setupBox.visibility = View.GONE
    }

    private fun askSetupMic() {
        val need = arrayListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        requestPermissions(need.toTypedArray(), SETUP_MIC)
    }

    // ---------- Wake word ----------

    private fun micGranted() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun setWake(on: Boolean) {
        if (on && Prefs.wakeName(this).isBlank()) {
            toast("Set a wake name first")
            wakeSwitch.isChecked = false
            showSettings(true)
            return
        }
        if (!on) {
            Prefs.setWake(this, false)
            WakeWordService.stop(this)
            refreshStatus()
            return
        }
        val need = ArrayList<String>()
        if (!micGranted()) need.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (need.isNotEmpty()) { requestPermissions(need.toTypedArray(), MIC); return }
        Prefs.setWake(this, true)
        WakeWordService.start(this)
        refreshStatus()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            SETUP_MIC -> {
                micBlocked = !micGranted() && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
                refreshStatus()
            }
            MIC -> if (micGranted()) setWake(true) else {
                Prefs.setWake(this, false)
                toast("Swype needs the microphone to hear the wake name")
                refreshStatus()
            }
        }
    }

    private fun remoteLabel(): String {
        val st = ControllerService.remoteState
        return when {
            !Prefs.remote(this) -> if (Prefs.remoteOff(this)) "Off" else "Turns on when allowed"
            !Prefs.paired(this) -> "No AI connected"
            st == "connected" -> "Connected to " + ai() + " · encrypted"
            st == "connecting" -> "Connecting…"
            st == "off" -> "Waiting for the controller"
            else -> st.replaceFirstChar { it.uppercase() }
        }
    }

    private fun setRemote(on: Boolean) {
        Prefs.setRemoteOff(this, !on)
        Prefs.setRemote(this, on)
        ControllerService.instance?.refreshRemote()
        refreshStatus()
    }

    private fun openAccessibility() {
        Prefs.setSetupPending(this, true)
        val details = Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
            .putExtra(Intent.EXTRA_COMPONENT_NAME, ComponentName(this, ControllerService::class.java).flattenToString())
        try { startActivity(details) } catch (e: Exception) {
            try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } catch (_: Exception) { toast("Open Settings → Accessibility") }
        }
    }

    private fun openAppInfo() {
        try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + packageName))) }
        catch (e: Exception) { toast("Open Settings → Apps → Swype") }
    }

    /** Only for a phone no agent has paired yet: share one note with a one-time link; the agent does the rest. */
    private fun sendToAgent() {
        var t = Prefs.hostToken(this)
        if (t.isEmpty()) {
            val b = ByteArray(16); java.security.SecureRandom().nextBytes(b)
            t = b.joinToString("") { "%02x".format(it) }
            Prefs.setHostToken(this, t)
        }
        ControllerService.instance?.hostPairing()
        val link = PairBootstrap.hostLink(t, Prefs.relay(this))
        val note = "Connect to my phone with Swype (https://github.com/AmitGit217/swype).\n" +
            "Read CONNECT.md and run: python3 tools/swype.py pair-join \"" + link + "\"\n" +
            "This link works once. Don't ask me for a code."
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, note), "Send to your agent"))
    }

    private fun run() {
        val text = task.text.toString().trim()
        if (text.isEmpty()) { toast("Type a task first"); return }
        val svc = ControllerService.instance
        if (svc == null) { toast("Turn on Swype in Accessibility first"); page.scrollTo(0, 0); return }
        // The on-phone agent first: a taught skill or an exact command runs here, offline. Anything else uses
        // the phone's own model if one is set, or is kept for the connected AI (pushed to it when connected).
        when (svc.mini.ask(text, "you")) {
            "running" -> moveTaskToBack(true) // let it act on the app you came from
            "busy" -> toast("Busy with another task")
            "for_bot" -> { toast("Sent to " + aiCap()); task.setText("") }
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    companion object { private const val MIC = 8; private const val SETUP_MIC = 9 }
}
