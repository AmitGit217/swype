package com.draven.phonecontroller

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Pure-Kotlin decision logic for Swype's Android Quick Settings tile so every state transition
 * and tap behavior can be verified in JVM unit tests.
 */
object SwypeTileLogic {
    /** Matches android.service.quicksettings.Tile.STATE_* constants. */
    const val STATE_UNAVAILABLE = 0
    const val STATE_INACTIVE = 1
    const val STATE_ACTIVE = 2

    enum class Mode { SETUP_NEEDED, READY, LISTENING, RUNNING }
    enum class Action { OPEN_SETUP, LAUNCH_CALL, STOP_TASK }

    data class Snapshot(
        val controllerOn: Boolean,
        val taskBusy: Boolean,
        val callOpen: Boolean,
        val wakeRunning: Boolean,
    )

    data class Spec(
        val mode: Mode,
        val tileState: Int,
        val label: String,
        val subtitle: String,
        val contentDescription: String,
        val onTap: Action,
    )

    fun evaluate(s: Snapshot): Spec = when {
        s.taskBusy -> Spec(
            mode = Mode.RUNNING,
            tileState = STATE_ACTIVE,
            label = "Swype",
            subtitle = "Running",
            contentDescription = "Swype is running a task. Tap to stop.",
            onTap = Action.STOP_TASK,
        )
        s.callOpen -> Spec(
            mode = Mode.LISTENING,
            tileState = STATE_ACTIVE,
            label = "Swype",
            subtitle = "Listening",
            contentDescription = "Swype voice call is active. Tap to open.",
            onTap = Action.LAUNCH_CALL,
        )
        !s.controllerOn -> Spec(
            mode = Mode.SETUP_NEEDED,
            tileState = STATE_INACTIVE,
            label = "Swype",
            subtitle = "Setup",
            contentDescription = "Swype needs accessibility setup. Tap to open.",
            onTap = Action.OPEN_SETUP,
        )
        s.wakeRunning -> Spec(
            mode = Mode.READY,
            tileState = STATE_ACTIVE,
            label = "Swype",
            subtitle = "Wake on",
            contentDescription = "Swype wake word is active. Tap to talk now.",
            onTap = Action.LAUNCH_CALL,
        )
        else -> Spec(
            mode = Mode.READY,
            tileState = STATE_INACTIVE,
            label = "Swype",
            subtitle = "Ready",
            contentDescription = "Tap to talk to Swype.",
            onTap = Action.LAUNCH_CALL,
        )
    }
}

/**
 * Android Quick Settings instant-launch tile: 1-tap access to Swype from any app on the phone.
 *
 * - Idle + ready: opens MiniCallActivity immediately (zero setup, collapses shade cleanly).
 * - Task running: 1-tap emergency stop without hunting for the pill.
 * - Accessibility not enabled yet: opens MainActivity setup checklist.
 */
class SwypeTileService : TileService() {

    override fun onTileAdded() {
        super.onTileAdded()
        syncTile()
    }

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        val spec = SwypeTileLogic.evaluate(currentSnapshot())
        when (spec.onTap) {
            SwypeTileLogic.Action.STOP_TASK -> {
                ControllerService.instance?.stopTask()
                syncTile()
            }
            SwypeTileLogic.Action.LAUNCH_CALL -> {
                val intent = Intent(this, MiniCallActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                launchAndCollapse(intent, REQ_CALL)
            }
            SwypeTileLogic.Action.OPEN_SETUP -> {
                val intent = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                launchAndCollapse(intent, REQ_SETUP)
            }
        }
    }

    private fun currentSnapshot(): SwypeTileLogic.Snapshot {
        val svc = ControllerService.instance
        return SwypeTileLogic.Snapshot(
            controllerOn = svc != null,
            taskBusy = svc?.isBusy() == true,
            callOpen = MiniCallActivity.open,
            wakeRunning = WakeWordService.running,
        )
    }

    private fun syncTile() {
        val tile: Tile = qsTile ?: return
        val spec = SwypeTileLogic.evaluate(currentSnapshot())
        tile.state = spec.tileState
        tile.label = spec.label
        tile.contentDescription = spec.contentDescription
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = spec.subtitle
        }
        try {
            tile.updateTile()
        } catch (_: Exception) { }
    }

    @Suppress("DEPRECATION")
    private fun launchAndCollapse(intent: Intent, requestCode: Int) {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                val pi = PendingIntent.getActivity(
                    this,
                    requestCode,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                startActivityAndCollapse(pi)
            } else {
                startActivityAndCollapse(intent)
            }
        } catch (_: Exception) {
            try { startActivity(intent) } catch (_: Exception) { }
        }
    }

    companion object {
        private const val REQ_CALL = 701
        private const val REQ_SETUP = 702

        /** Asks Android to refresh the Quick Settings tile state if the user has pinned it. */
        fun requestSync(context: Context) {
            try {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, SwypeTileService::class.java),
                )
            } catch (_: Exception) { }
        }
    }
}
