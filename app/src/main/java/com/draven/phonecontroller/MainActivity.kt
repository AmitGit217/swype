package com.draven.phonecontroller

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var modelLine: TextView
    private lateinit var setupBox: LinearLayout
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

        findViewById<Button>(R.id.openSettings).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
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
            toast("✓ Saved: " + p.label)
            refreshStatus()
        }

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
                .setPrimaryClip(ClipData.newPlainText("Draven token", Prefs.token(this)))
            toast("📋 Token copied")
        }
        findViewById<Button>(R.id.newToken).setOnClickListener { Prefs.newToken(this); refreshAgentInfo(); toast("🔄 New token") }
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
        refreshLog()
        refreshStatus()
    }

    override fun onPause() {
        StepLog.removeListener(logListener)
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
        setupBox.visibility = if (on) View.GONE else View.VISIBLE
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
            LocalServer.PORT + "/task\n\nOr share any text to Draven Phone: it fills the box, you tap Run."
    }

    private fun run() {
        val text = task.text.toString().trim()
        if (text.isEmpty()) { toast("Type a task first"); return }
        val svc = ControllerService.instance
        if (svc == null) { toast("Turn on Draven Phone in Accessibility first"); setupBox.visibility = View.VISIBLE; return }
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
