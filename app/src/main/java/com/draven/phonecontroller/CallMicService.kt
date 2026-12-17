package com.draven.phonecontroller

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Keeps the call's microphone allowed while another app is in front (0.3.8), so the conversation goes on
 * while Swype works in WhatsApp, Chrome and so on, the way Skydive keeps listening as it acts. It records
 * nothing itself: Android's speech recognizer in the call does the listening, on the phone when it can.
 * Started when a call opens (Swype in front, which Android requires) and stopped when the call ends.
 * The microphone dot and this quiet notification stay visible the whole time.
 */
class CallMicService : Service() {
    companion object {
        private const val CHANNEL = "call_live"
        private const val NOTE_ID = 43
        fun start(c: Context) {
            try {
                val i = Intent(c, CallMicService::class.java)
                if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i)
            } catch (e: Exception) { StepLog.add("✗ Call mic: " + (e.message ?: "")) }
        }
        fun stop(c: Context) { try { c.stopService(Intent(c, CallMicService::class.java)) } catch (_: Exception) { } }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CHANNEL, "Live call", NotificationManager.IMPORTANCE_LOW).apply {
            setSound(null, null); enableVibration(false); setShowBadge(false)
            description = "Shown while a call with the mini is open and listening."
        })
        val open = PendingIntent.getActivity(this, 1, Intent(this, MiniCallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        val n = b.setSmallIcon(R.drawable.ic_mic).setOngoing(true).setShowWhen(false).setOnlyAlertOnce(true)
            .setContentTitle("🎙 " + Prefs.miniLabel(this)).setCategory(Notification.CATEGORY_CALL).setContentIntent(open).build()
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(NOTE_ID, n)
        } catch (e: Exception) { StepLog.add("✗ Call mic: " + (e.message ?: "")); stopSelf() }
        return START_NOT_STICKY
    }
}
