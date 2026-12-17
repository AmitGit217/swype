package com.draven.phonecontroller

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Lets another app or agent send a task:
 * am broadcast -a com.draven.phonecontroller.RUN_TASK -n com.draven.phonecontroller/.TaskReceiver --es task "..." --es token TOKEN
 * Off by default; needs the token from Settings. The same Confirm / Cancel gate applies.
 */
class TaskReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_RUN = "com.draven.phonecontroller.RUN_TASK"
        const val ACTION_STOP = "com.draven.phonecontroller.STOP"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (!Prefs.allowIntents(context)) { StepLog.add("🚫 Blocked a task from another app (turn on in ⚙)"); return }
        if (intent.getStringExtra("token") != Prefs.token(context)) { StepLog.add("🚫 Blocked a task with a wrong token"); return }
        val svc = ControllerService.instance
        if (svc == null) { StepLog.add("✗ Task from another app, but the controller is off"); return }
        when (intent.action) {
            ACTION_STOP -> svc.stopTask()
            ACTION_RUN -> svc.runTask(intent.getStringExtra("task") ?: "", "agent · intent")
        }
    }
}
