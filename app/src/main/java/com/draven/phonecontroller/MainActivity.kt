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
    private lateinit var setupList: TextView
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
        findViewById<Button>(R.id.run).setOnClickListener { run() }
        findViewById<Button>(R.id.stop).setOnClickListener {
            ControllerService.instance?.stopTask() ?: toast("Nothing running")
        }
        findViewById<Button>(R.id.voice).setOnClickListener { voice() }
        findViewById<TextView>(R.id.clearLog).setOnClickListener { StepLog.clear() }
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
            ControllerService.instance?.refreshRemote()
            toast("✓ Saved: " + p.label)
            refreshStatus()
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
            toast("📋 Pair code copied")
        }
        findViewById<Button>(R.id.newToken).setOnClickListener {
            Prefs.newToken(this)
            ControllerService.instance?.refreshRemote()
            refreshAgentInfo(); refreshStatus()
            toast("🔄 New code · old one no longer works")
        }
        refreshAgentInfo()
        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    /** Text shared from any app (or agent) lands in the task box. It never runs by itself. */
    private fun handleShare(i: Intent?) {
        if (i?.action == Intent.ACTION_SEND) i.getStringExtra(Intent.EXTRA_TEXT)?.let { task.setText(it) }
    }

    override fun onResume() {
        super.onResume()
        StepLog.addListener(logListener)
        ControllerService.onRemoteState = remoteListener
        refreshLog()
        refreshStatus()
    }

    override fun onPause() {
        StepLog.removeListener(logListener)
        if (ControllerService.onRemoteState === remoteListener) ControllerService.onRemoteState = null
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
            "🆓 Free, offline. Understands exact commands: tap, type, scroll, back, home, open, wait, read screen."
        else "🔑 Uses your own key. Calls go straight from this phone to " + p.label + ". Exact commands still run free."
    }

    private fun serviceOn(): Boolean {
        if (ControllerService.instance != null) return true
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return enabled.contains(packageName + "/")
    }

    private fun refreshStatus() {
        val on = serviceOn()
        val busy = ControllerService.instance?.isBusy() == true
        status.text = when {
            !on -> "🔴  Off · turn on below"
            busy -> "🟡  Working…"
            else -> "🟢  Ready"
        }
        if (remoteSwitch.isChecked != Prefs.remote(this)) remoteSwitch.isChecked = Prefs.remote(this)
        refreshSetup()
        val cfg = Prefs.model(this)
        modelLine.text = "🧠  " + (if (cfg.provider == Provider.DEMO) "Free demo" else cfg.provider.label + " · " + cfg.model)
    }

    private fun refreshLog() {
        val lines = StepLog.text().lines().filter { it.isNotBlank() }
        log.text = if (lines.isEmpty()) "No steps yet. Type a task and tap ▶ Run." else lines.reversed().joinToString("\n")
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

    private enum class Step { ACCESSIBILITY, REMOTE, BATTERY, PAIR, DONE }

    private fun batteryOk(): Boolean =
        Prefs.skipBattery(this) || (getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

    private fun nextStep(): Step = when {
        !serviceOn() -> Step.ACCESSIBILITY
        !Prefs.remote(this) -> Step.REMOTE
        !batteryOk() -> Step.BATTERY
        !Prefs.remoteUsed(this) -> Step.PAIR
        else -> Step.DONE
    }

    private fun refreshSetup() {
        val step = nextStep()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        fun tick(done: Boolean, label: String) = (if (done) "✅  " else "⬜  ") + label
        setupList.text = listOf(
            tick(serviceOn(), "Controller on"),
            tick(Prefs.remote(this), "Remote control on"),
            tick(pm.isIgnoringBatteryOptimizations(packageName), "Stays awake for Draven" + if (Prefs.skipBattery(this) && !pm.isIgnoringBatteryOptimizations(packageName)) " (skipped)" else ""),
            tick(Prefs.remoteUsed(this), "Paired with Draven"),
        ).joinToString("\n")
        setupAlt.visibility = View.GONE
        setupAlt.setOnClickListener(null)
        val n = step.ordinal + 1
        setupTitle.text = if (step == Step.DONE) "🌐  REMOTE CONTROL" else "SETUP · STEP " + n + " OF 4"
        when (step) {
            Step.ACCESSIBILITY -> {
                setupStep.text = "Turn on Swype Controller"
                setupDetail.text = "Tap the button → Swype Controller → On → Allow.\nSwype comes back here by itself."
                setupGo.text = "⚙  Open accessibility"
                setupGo.setOnClickListener { openAccessibility() }
                if (Build.VERSION.SDK_INT >= 33) {
                    setupAlt.visibility = View.VISIBLE
                    setupAlt.text = "Switch greyed out? Tap here → ⋮ → Allow restricted settings, then try again"
                    setupAlt.setOnClickListener { openAppInfo() }
                }
            }
            Step.REMOTE -> {
                setupStep.text = "Let Draven control this phone"
                setupDetail.text = "Works over the internet through a free, end-to-end encrypted relay. Only your pair code can send tasks. Send, delete, pay and passwords still ask you."
                setupGo.text = "🌐  Turn on remote control"
                setupGo.setOnClickListener { setRemote(true) }
                setupAlt.visibility = View.VISIBLE
                setupAlt.text = "Not now"
                setupAlt.setOnClickListener { setupBox.visibility = View.GONE }
            }
            Step.BATTERY -> {
                setupStep.text = "Keep Swype awake"
                setupDetail.text = "So Draven can reach the phone when the screen is off. One tap: Allow."
                setupGo.text = "🔋  Allow"
                setupGo.setOnClickListener { askBattery() }
                setupAlt.visibility = View.VISIBLE
                setupAlt.text = "Skip"
                setupAlt.setOnClickListener { Prefs.setSkipBattery(this, true); refreshStatus() }
            }
            Step.PAIR -> {
                setupStep.text = "Send your pair code to Draven"
                setupDetail.text = "Code: " + Prefs.token(this) + "\nRelay: " + remoteLabel() +
                    "\nThis ticks itself when Draven connects."
                setupGo.text = "📤  Share pair code"
                setupGo.setOnClickListener { sharePairCode() }
                setupAlt.visibility = View.VISIBLE
                setupAlt.text = "📋  Copy code"
                setupAlt.setOnClickListener { copyCode() }
            }
            Step.DONE -> {
                setupStep.text = remoteLabel()
                setupDetail.text = "Draven can observe the screen and run tasks. Risky steps still ask you here."
                setupGo.text = "■  Turn off remote control"
                setupGo.setOnClickListener { setRemote(false) }
            }
        }
        if (step != Step.REMOTE && step != Step.DONE) setupBox.visibility = View.VISIBLE
        if (step == Step.DONE && !Prefs.remote(this)) setupBox.visibility = View.GONE
    }

    private fun remoteLabel(): String {
        val st = ControllerService.remoteState
        return when {
            !Prefs.remote(this) -> "⚪  Off"
            st == "connected" -> "🟢  Connected"
            st == "connecting" -> "🟡  Connecting…"
            st == "off" -> "⚪  Waiting for the controller"
            else -> "🔴  " + st
        }
    }

    private fun setRemote(on: Boolean) {
        Prefs.setRemote(this, on)
        ControllerService.instance?.refreshRemote()
        setupBox.visibility = View.VISIBLE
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
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Send to Draven"))
    }

    private fun copyCode() {
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("Swype pair code", Prefs.token(this)))
        toast("📋 Pair code copied")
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

    companion object { private const val VOICE = 7 }
}
