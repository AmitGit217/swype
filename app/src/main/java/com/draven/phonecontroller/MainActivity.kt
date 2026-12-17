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
import android.os.PowerManager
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
import android.view.Gravity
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
        findViewById<View>(R.id.run).setOnClickListener { run() }
        findViewById<View>(R.id.stop).setOnClickListener {
            ControllerService.instance?.stopTask() ?: toast("Nothing running")
        }
        findViewById<View>(R.id.voice).setOnClickListener { voice() }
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
        val pair = PairLink.find(text)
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
        WakeWordService.onState = wakeListener
        if (Prefs.wake(this) && !WakeWordService.running && micGranted()) WakeWordService.start(this)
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
            "listening" -> "Listening on this phone · say “" + Prefs.wakeLabel(this) + "”" + if (WakeWordService.mode == "approximate") " (approximate)" else ""
            "loading" -> "Starting…"
            "error" -> "Couldn't start · tap the switch to retry"
            else -> when {
                Prefs.wakeName(this).isBlank() -> "Pair with your bot first, or set a name in settings"
                Prefs.wake(this) && !micGranted() -> "Needs the microphone"
                else -> "Off · say “" + Prefs.wakeLabel(this) + "” to open the chat"
            }
        }
        findViewById<TextView>(R.id.botHeader).text = bot().uppercase()
        findViewById<TextView>(R.id.wakeTitle).text = if (Prefs.wakeName(this).isBlank()) "Wake name" else "Hey " + Prefs.wakeLabel(this)
        refreshSetup()
        val cfg = Prefs.model(this)
        modelLine.text = if (cfg.provider == Provider.DEMO) "Free demo" else cfg.provider.label.substringBefore(" (") + " · " + cfg.model
    }

    private fun remoteDirect(): Boolean = ControllerService.directUp
    private fun bot(): String = Prefs.botLabel(this).replaceFirstChar { it.uppercase() }

    private fun refreshLog() {
        val lines = StepLog.text().lines().filter { it.isNotBlank() }
        log.text = if (lines.isEmpty()) "Nothing yet. Ask Swype to do something." else lines.reversed().take(14).joinToString("\n")
    }

    private fun refreshAgentInfo() {
        val t = Prefs.token(this)
        agentInfo.text = "TOKEN " + t +
            "\n\nIntent (adb / Tasker / any app):\nam broadcast -a " + TaskReceiver.ACTION_RUN +
            " -n " + packageName + "/.TaskReceiver --es task \"open Chrome\" --es token " + t +
            "\n\nHTTP (Termux, local agent, adb forward):\ncurl -H \"Authorization: Bearer " + t + "\" -d '{\"task\":\"read screen\"}' http://127.0.0.1:" +
            LocalServer.PORT + "/task\n\nOr share any text to Swype: it fills the box, you tap Run."
    }

    // ---------- Setup checklist: one clear next step at a time ----------

    private enum class Step { ACCESSIBILITY, PAIR, BATTERY, DONE }

    private fun batteryOk(): Boolean =
        Prefs.skipBattery(this) || (getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

    /** Only what Android forces the user to tap, plus the pair link. Everything else happens by itself. */
    private fun nextStep(): Step = when {
        !serviceOn() -> Step.ACCESSIBILITY
        !Prefs.remote(this) || !paired() -> Step.PAIR
        !batteryOk() -> Step.BATTERY
        else -> Step.DONE
    }

    /** Paired = the bot has connected with this code, or the code came from the bot's own link. */
    private fun paired() = Prefs.remoteUsed(this) || Prefs.botName(this).isNotBlank()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun stepRow(state: Int, label: String): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(36) }
        row.addView(ImageView(this).apply {
            setImageResource(when (state) { 2 -> R.drawable.step_done; 1 -> R.drawable.step_now; else -> R.drawable.step_todo })
        }, LinearLayout.LayoutParams(dp(22), dp(22)))
        row.addView(TextView(this).apply {
            text = label
            textSize = 15f
            typeface = resources.getFont(if (state == 1) R.font.inter_600 else R.font.inter_400)
            setTextColor(getColor(if (state == 0) R.color.muted else R.color.ink))
            setPadding(dp(12), 0, 0, 0)
        })
        return row
    }

    private fun refreshSetup() {
        val step = nextStep()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val items = listOf(
            Step.ACCESSIBILITY to "Allow Swype to see and tap",
            Step.PAIR to "Connect to " + Prefs.botLabel(this),
            Step.BATTERY to "Stay reachable" + if (Prefs.skipBattery(this) && !pm.isIgnoringBatteryOptimizations(packageName)) " (skipped)" else "",
        )
        val done = mapOf(Step.ACCESSIBILITY to serviceOn(), Step.PAIR to (Prefs.remote(this) && paired()), Step.BATTERY to batteryOk())
        setupList.removeAllViews()
        for ((st, label) in items) setupList.addView(stepRow(if (st == step) 1 else if (done[st] == true) 2 else 0, label))
        setupAlt.visibility = View.GONE
        setupAlt.setOnClickListener(null)
        setupTitle.text = "GET SET UP · " + (items.indexOfFirst { it.first == step } + 1).coerceAtLeast(1) + " OF 3"
        when (step) {
            Step.ACCESSIBILITY -> {
                setupStep.text = "Turn on Swype Controller"
                setupDetail.text = "Android asks you once: Swype Controller, On, Allow. Swype comes back here by itself."
                setupGo.text = "Open accessibility"
                setupGo.setOnClickListener { openAccessibility() }
                if (Build.VERSION.SDK_INT >= 33) {
                    setupAlt.visibility = View.VISIBLE
                    setupAlt.text = "Switch greyed out? Tap here, then ⋮, Allow restricted settings"
                    setupAlt.setOnClickListener { openAppInfo() }
                }
            }
            Step.PAIR -> {
                setupStep.text = "Tap the link " + Prefs.botLabel(this) + " sends you"
                setupDetail.text = "Ask your bot to connect Swype. It sends you a link; one tap pairs this phone. End-to-end encrypted, and send, delete, pay and passwords still ask you."
                setupGo.text = "Share a code instead"
                setupGo.setOnClickListener { Prefs.setRemote(this, true); ControllerService.instance?.refreshRemote(); sharePairCode() }
            }
            Step.BATTERY -> {
                setupStep.text = "Stay reachable"
                setupDetail.text = "So " + Prefs.botLabel(this) + " can reach the phone when the screen is off."
                setupGo.text = "Allow"
                setupGo.setOnClickListener { askBattery() }
                setupAlt.visibility = View.VISIBLE
                setupAlt.text = "Skip"
                setupAlt.setOnClickListener { Prefs.setSkipBattery(this, true); refreshStatus() }
                // Ask once by itself (Android shows its own one-tap dialog).
                if (!Prefs.batteryAsked(this)) { Prefs.setBatteryAsked(this, true); askBattery() }
            }
            Step.DONE -> {}
        }
        setupBox.visibility = if (step == Step.DONE) View.GONE else View.VISIBLE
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
            !Prefs.remote(this) -> "Off"
            st == "connected" -> "Connected · encrypted"
            st == "connecting" -> "Connecting…"
            st == "off" -> "Waiting for the controller"
            else -> st.replaceFirstChar { it.uppercase() }
        }
    }

    private fun setRemote(on: Boolean) {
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

    @android.annotation.SuppressLint("BatteryLife")
    private fun askBattery() {
        try { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + packageName))) }
        catch (e: Exception) {
            try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) { toast("Open Settings → Battery") }
        }
    }

    private fun sharePairCode() {
        val text = "Swype pair code: " + Prefs.token(this) +
            (if (Prefs.relay(this) != Prefs.DEFAULT_RELAY) "\nRelay: " + Prefs.relay(this) else "")
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Send to " + bot()))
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
        if (svc.runTask(text, "you")) moveTaskToBack(true) // let it act on the app you came from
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
