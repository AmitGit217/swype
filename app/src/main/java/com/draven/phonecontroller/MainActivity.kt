package com.draven.phonecontroller

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.ImageView
import android.Manifest
import android.content.pm.PackageManager
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var modelLine: TextView
    private lateinit var setupBox: LinearLayout
    private lateinit var setupTitle: TextView
    private lateinit var setupStep: TextView
    private lateinit var setupDetail: TextView
    private lateinit var setupGo: Button
    private lateinit var setupAlt: TextView
    private lateinit var setupList: LinearLayout
    private lateinit var statusDot: ImageView
    private lateinit var remoteLine: TextView
    private lateinit var liveLine: TextView
    private lateinit var liveDot: ImageView
    private lateinit var wakeSwitch: Switch
    private lateinit var wakeLine: TextView
    private lateinit var remoteSwitch: Switch
    private lateinit var relayUrl: EditText
    private lateinit var task: EditText
    private lateinit var log: TextView
    private lateinit var provider: Spinner
    private lateinit var model: EditText
    private lateinit var baseUrl: EditText
    private lateinit var apiKey: EditText
    private lateinit var providerHint: TextView
    private lateinit var allowIntents: Switch
    private lateinit var localServer: Switch
    private lateinit var agentInfo: TextView
    private val logListener: () -> Unit = { refreshLog(); refreshStatus() }
    private val remoteListener: () -> Unit = { refreshStatus() }
    private val wakeListener: () -> Unit = { runOnUiThread { refreshStatus() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        modelLine = findViewById(R.id.modelLine)
        setupBox = findViewById(R.id.setupBox)
        task = findViewById(R.id.task)
        log = findViewById(R.id.log)
        provider = findViewById(R.id.provider)
        model = findViewById(R.id.model)
        baseUrl = findViewById(R.id.baseUrl)
        apiKey = findViewById(R.id.apiKey)
        providerHint = findViewById(R.id.providerHint)
        allowIntents = findViewById(R.id.allowIntents)
        localServer = findViewById(R.id.localServer)
        agentInfo = findViewById(R.id.agentInfo)

        setupTitle = findViewById(R.id.setupTitle)
        setupStep = findViewById(R.id.setupStep)
        setupDetail = findViewById(R.id.setupDetail)
        setupGo = findViewById(R.id.setupGo)
        setupAlt = findViewById(R.id.setupAlt)
        setupList = findViewById(R.id.setupList)
        remoteSwitch = findViewById(R.id.remoteSwitch)
        relayUrl = findViewById(R.id.relayUrl)
        statusDot = findViewById(R.id.statusDot)
        remoteLine = findViewById(R.id.remoteLine)
        liveLine = findViewById(R.id.liveLine)
        liveDot = findViewById(R.id.liveDot)
        wakeSwitch = findViewById(R.id.wakeSwitch)
        wakeLine = findViewById(R.id.wakeLine)
        wakeSwitch.isChecked = Prefs.wake(this)
        wakeSwitch.setOnCheckedChangeListener { _, on -> setWake(on) }
        findViewById<Switch>(R.id.wakeCallSwitch).apply {
            isChecked = Prefs.wakeCall(this@MainActivity)
            setOnCheckedChangeListener { _, on -> Prefs.setWakeCall(this@MainActivity, on) }
        }
        findViewById<View>(R.id.sendAgent).setOnClickListener { sendToAgent() }
        // The wake row is the off switch now that the notification has no words or buttons.
        (findViewById<View>(R.id.wakeTitle).parent.parent as View).setOnClickListener {
            if (Prefs.wake(this)) { setWake(false); toast("Stopped listening") }
            else { findViewById<View>(R.id.settingsBox).visibility = View.VISIBLE; findViewById<View>(R.id.page).post { (findViewById<View>(R.id.page) as android.widget.ScrollView).smoothScrollTo(0, findViewById<View>(R.id.settingsBox).top) } }
        }
        findViewById<View>(R.id.run).setOnClickListener { run() }
        findViewById<View>(R.id.stop).setOnClickListener {
            ControllerService.instance?.stopTask() ?: toast("Nothing running")
        }
        findViewById<View>(R.id.voice).setOnClickListener { voice() }
        findViewById<View>(R.id.callMini).setOnClickListener { startActivity(Intent(this, MiniCallActivity::class.java)) }
        findViewById<View>(R.id.clearLog).setOnClickListener { StepLog.clear() }
        toggle(R.id.examplesToggle, R.id.examples)
        toggle(R.id.settingsToggle, R.id.settingsBox)

        provider.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, Provider.values().map { it.label })
        val cfg = Prefs.model(this)
        provider.setSelection(cfg.provider.ordinal)
        model.setText(Prefs.rawModel(this))
        baseUrl.setText(Prefs.rawBase(this))
        apiKey.setText(Prefs.rawKey(this))
        provider.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) = applyProviderUi(Provider.values()[pos])
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        applyProviderUi(cfg.provider)
        findViewById<Button>(R.id.save).setOnClickListener {
            val p = Provider.values()[provider.selectedItemPosition]
            Prefs.saveModel(this, p, model.text.toString(), baseUrl.text.toString(), apiKey.text.toString())
            Prefs.setRelay(this, relayUrl.text.toString())
            val wn = findViewById<EditText>(R.id.wakeNameField).text.toString()
            if (WakeMatcher.cleanName(wn) != Prefs.wakeNameOverride(this)) { Prefs.setWakeNameOverride(this, wn); WakeWordService.restartIfRunning(this) }
            ControllerService.instance?.refreshRemote()
            toast("Saved · " + p.label)
            refreshStatus()
        }

        findViewById<EditText>(R.id.wakeNameField).apply {
            setText(Prefs.wakeNameOverride(this@MainActivity))
            hint = if (Prefs.botName(this@MainActivity).isBlank()) "Your bot's name" else "Default: " + Prefs.botLabel(this@MainActivity)
        }
        relayUrl.setText(Prefs.relay(this).takeIf { it != Prefs.DEFAULT_RELAY } ?: "")
        remoteSwitch.isChecked = Prefs.remote(this)
        remoteSwitch.setOnCheckedChangeListener { _, on -> setRemote(on) }
        allowIntents.isChecked = Prefs.allowIntents(this)
        localServer.isChecked = Prefs.localServer(this)
        allowIntents.setOnCheckedChangeListener { _, on -> Prefs.setAllowIntents(this, on); refreshAgentInfo() }
        localServer.setOnCheckedChangeListener { _, on ->
            Prefs.setLocalServer(this, on)
            ControllerService.instance?.refreshServer()
            refreshAgentInfo()
        }
        findViewById<Button>(R.id.copyToken).setOnClickListener {
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("Swype token", Prefs.token(this)))
            toast("Pair code copied")
        }
        findViewById<Button>(R.id.newToken).setOnClickListener {
            Prefs.newToken(this)
            ControllerService.instance?.refreshRemote()
            refreshAgentInfo(); refreshStatus()
            toast("New code · the old one no longer works")
        }
        refreshAgentInfo()
        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    /**
     * A pair link from the bot (tapped, or shared into Swype) pairs at once. Other shared text lands in the
     * task box and never runs by itself.
     */
    private fun handleShare(i: Intent?) {
        val text = when (i?.action) {
            Intent.ACTION_VIEW -> i.dataString
            Intent.ACTION_SEND -> i.getStringExtra(Intent.EXTRA_TEXT)
            else -> null
        } ?: return
        val pair = if (text.contains("from=phone")) null else PairLink.find(text) // our own link coming back
        if (pair != null) { pairWith(pair); return }
        if (i?.action == Intent.ACTION_SEND) task.setText(text)
    }

    private fun pairWith(p: PairLink.Pair) {
        if (p.relay.isNotEmpty()) Prefs.setRelay(this, p.relay)
        if (p.code.isNotEmpty()) { adopt(p.code, p.bot); return }
        toast("Connecting to " + (p.bot.ifBlank { "your bot" }).replaceFirstChar { it.uppercase() } + "…")
        val relay = Prefs.relay(this)
        Thread {
            val r = try { PairBootstrap.run(relay, p.token) } catch (e: Exception) { null }
            runOnUiThread {
                if (r == null) toast("Couldn't connect. Ask your bot for a new link.")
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
        StepLog.add("🤝 Paired with " + Prefs.botLabel(this) + " from its link")
        toast("Paired with " + bot())
        refreshAgentInfo()
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        StepLog.addListener(logListener)
        ControllerService.onRemoteState = remoteListener
        ControllerService.instance?.mini?.onChange = remoteListener
        WakeWordService.onState = wakeListener
        if (Prefs.wake(this) && !WakeWordService.running && !WakeWordService.pausedForCall && micGranted()) WakeWordService.start(this)
        if (serviceOn()) { Prefs.autoRemote(this); ControllerService.instance?.refreshRemote() }
        refreshLog()
        refreshStatus()
    }

    override fun onPause() {
        StepLog.removeListener(logListener)
        if (ControllerService.onRemoteState === remoteListener) ControllerService.onRemoteState = null
        if (WakeWordService.onState === wakeListener) WakeWordService.onState = null
        super.onPause()
    }

    private fun toggle(header: Int, box: Int) {
        findViewById<View>(header).setOnClickListener {
            val b = findViewById<View>(box)
            b.visibility = if (b.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
    }

    private fun applyProviderUi(p: Provider) {
        val demo = p == Provider.DEMO
        model.visibility = if (demo) View.GONE else View.VISIBLE
        baseUrl.visibility = if (demo) View.GONE else View.VISIBLE
        apiKey.visibility = if (demo) View.GONE else View.VISIBLE
        model.hint = "Model  (default " + p.defaultModel + ")"
        baseUrl.hint = "Base URL  (default " + p.defaultBase + ")"
        apiKey.hint = if (p.needsKey) "Your " + p.label + " API key" else "API key (optional)"
        providerHint.text = if (demo)
            "Free and offline. Understands exact commands: tap, type, scroll, back, home, open, wait, read screen."
        else "Uses your own key. Calls go straight from this phone to " + p.label + ". Exact commands still run free."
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
        val (dot, label) = when {
            !on -> R.drawable.dot_red to "Off"
            busy -> R.drawable.dot_amber to "Working"
            WakeWordService.state == "listening" -> R.drawable.dot_accent to "Listening"
            watching -> R.drawable.dot_accent to "Live"
            Prefs.remote(this) && ControllerService.remoteState == "connected" -> R.drawable.dot_green to "Connected"
            else -> R.drawable.dot_green to "Ready"
        }
        statusDot.setImageResource(dot)
        findViewById<View>(R.id.stop).visibility = if (busy) View.VISIBLE else View.GONE
        status.text = label
        if (remoteSwitch.isChecked != Prefs.remote(this)) remoteSwitch.isChecked = Prefs.remote(this)
        remoteLine.text = remoteLabel()
        liveLine.text = when {
            !Prefs.remote(this) -> "Needs remote control"
            watching && remoteDirect() -> bot() + " is watching · live link"
            watching -> bot() + " is watching · relay"
            else -> "Not watching"
        }
        liveDot.setImageResource(if (watching) R.drawable.dot_accent else R.drawable.dot_grey)
        if (wakeSwitch.isChecked != Prefs.wake(this)) wakeSwitch.isChecked = Prefs.wake(this)
        wakeLine.text = when (WakeWordService.state) {
            "listening" -> "Listening · tap to stop · say “" + Prefs.wakeLabel(this) + "”" + if (WakeWordService.mode == "approximate") " (approximate)" else ""
            "loading" -> "Starting…"
            "error" -> "Couldn't start · tap the switch to retry"
            else -> when {
                Prefs.wakeName(this).isBlank() -> "Pair with your bot first, or set a name in settings"
                Prefs.wake(this) && !micGranted() -> "Needs the microphone"
                else -> "Off · Advanced to turn on"
            }
        }
        findViewById<TextView>(R.id.botHeader).text = bot().uppercase()
        findViewById<TextView>(R.id.wakeTitle).text = if (Prefs.wakeName(this).isBlank()) "Wake name" else "Hey " + Prefs.wakeLabel(this)
        refreshSetup()
        val cfg = Prefs.model(this)
        val mini = Prefs.miniLabel(this)
        findViewById<TextView>(R.id.miniName).text = mini
        findViewById<TextView>(R.id.miniTitle).text = mini
        findViewById<Button>(R.id.callMini).text = "Call " + mini
        task.hint = "Ask " + mini
        modelLine.text = if (cfg.provider == Provider.DEMO) "Works offline" else cfg.provider.label.substringBefore(" (")
        val jobs = MiniQueue.parse(Prefs.miniJobs(this))
        val skills = MiniQueue.parseSkills(Prefs.miniSkills(this)).size
        val queued = jobs.count { it.status == Job.QUEUED || it.status == Job.RUNNING }
        val kept = jobs.count { it.status == Job.FOR_BOT }
        findViewById<TextView>(R.id.miniLine).text = listOfNotNull(
            "Works offline",
            if (skills > 0) "$skills skill" + (if (skills == 1) "" else "s") else null,
            if (queued > 0) "$queued job" + (if (queued == 1) "" else "s") else null,
            if (kept > 0) "$kept for " + bot() else null,
        ).joinToString(" · ")
        val connected = Prefs.remote(this) && ControllerService.remoteState == "connected"
        val (hDot, hLine) = when {
            !on -> R.drawable.dot_red to "Allow Swype to start"
            busy -> R.drawable.dot_amber to "Working…"
            watching -> R.drawable.dot_accent to bot() + " is watching live"
            connected -> R.drawable.dot_green to "Connected to " + bot()
            !Prefs.paired(this) -> R.drawable.dot_grey to "Ready · not paired yet"
            else -> R.drawable.dot_amber to "Connecting to " + bot() + "…"
        }
        findViewById<ImageView>(R.id.heroDot).setImageResource(hDot)
        findViewById<TextView>(R.id.heroLine).text = hLine
        findViewById<View>(R.id.sendAgent).visibility = if (on && !Prefs.paired(this)) View.VISIBLE else View.GONE
    }

    private fun remoteDirect(): Boolean = ControllerService.directUp
    private fun bot(): String = Prefs.botLabel(this).replaceFirstChar { it.uppercase() }

    private fun refreshLog() {
        val lines = StepLog.text().lines().filter { it.isNotBlank() }
        log.text = if (lines.isEmpty()) "Nothing yet." else lines.reversed().take(6).joinToString("\n")
    }

    private fun refreshAgentInfo() {
        val t = Prefs.token(this)
        agentInfo.text = "TOKEN " + t +
            "\n\nIntent (adb / Tasker / any app):\nam broadcast -a " + TaskReceiver.ACTION_RUN +
            " -n " + packageName + "/.TaskReceiver --es task \"open Chrome\" --es token " + t +
            "\n\nHTTP (Termux, local agent, adb forward):\ncurl -H \"Authorization: Bearer " + t + "\" -d '{\"task\":\"read screen\"}' http://127.0.0.1:" +
            LocalServer.PORT + "/task\n\nOr share any text to Swype: it fills the box, you tap Run."
    }

    // ---------- Setup: the one step Android forces (accessibility). Everything else happens by itself. ----------

    private fun refreshSetup() {
        setupList.visibility = View.GONE
        setupAlt.visibility = View.GONE
        setupAlt.setOnClickListener(null)
        if (serviceOn()) { setupBox.visibility = View.GONE; return }
        setupBox.visibility = View.VISIBLE
        setupTitle.text = "ONE STEP"
        setupStep.text = "Allow Swype to see and tap"
        setupDetail.text = "Android asks you once: Swype Controller, On, Allow. After that Swype connects to " +
            Prefs.botLabel(this) + " by itself. Nothing else to set up."
        setupGo.text = "Open accessibility"
        setupGo.setOnClickListener { openAccessibility() }
        if (Build.VERSION.SDK_INT >= 33) {
            setupAlt.visibility = View.VISIBLE
            setupAlt.text = "Switch greyed out? Tap here, then ⋮, Allow restricted settings"
            setupAlt.setOnClickListener { openAppInfo() }
        }
    }

    // ---------- Wake word ----------

    private fun micGranted() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun setWake(on: Boolean) {
        if (on && Prefs.wakeName(this).isBlank()) {
            toast("Set a wake name first: Advanced → Wake name")
            wakeSwitch.isChecked = false
            findViewById<View>(R.id.settingsBox).visibility = View.VISIBLE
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
        if (requestCode != MIC) return
        if (micGranted()) setWake(true) else {
            Prefs.setWake(this, false)
            toast("Swype needs the microphone to hear the wake name")
            refreshStatus()
        }
    }

    private fun remoteLabel(): String {
        val st = ControllerService.remoteState
        return when {
            !Prefs.remote(this) -> if (Prefs.remoteOff(this)) "Off" else "Turns on when allowed"
            !Prefs.paired(this) -> "Waiting for your agent"
            st == "connected" -> "Connected · encrypted"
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
        refreshAgentInfo()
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

    private fun copyCode() {
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("Swype pair code", Prefs.token(this)))
        toast("Pair code copied")
    }

    private fun run() {
        val text = task.text.toString().trim()
        if (text.isEmpty()) { toast("Type a task first"); return }
        val svc = ControllerService.instance
        if (svc == null) { toast("Turn on Swype in Accessibility first"); findViewById<View>(R.id.page).scrollTo(0, 0); return }
        // Mini Draven first: a taught skill or an exact command runs here, offline. Anything else uses the
        // phone's own model if one is set, or is kept for the full bot (pushed to it when it is connected).
        when (svc.mini.ask(text, "you")) {
            "running" -> moveTaskToBack(true) // let it act on the app you came from
            "busy" -> toast("Busy with another task")
            "for_bot" -> { toast("Sent to " + bot()); task.setText("") }
        }
    }

    private fun voice() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Say a task")
        try { startActivityForResult(i, VOICE) } catch (e: Exception) { toast("No speech recognizer on this phone — type instead") }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == VOICE && resultCode == RESULT_OK) {
            data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { task.setText(it); task.setSelection(it.length) }
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    companion object { private const val VOICE = 7; private const val MIC = 8 }
}
