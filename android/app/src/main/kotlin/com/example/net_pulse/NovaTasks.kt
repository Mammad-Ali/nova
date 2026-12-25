package com.example.net_pulse

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * What a widget's button starts — a speed test, a scan of the network —
 * done by Nova's own Dart code in the background (NovaEngine), with the
 * small notification Android asks for meanwhile. The widget shows
 * "Testing…" and then the result; the app never comes up.
 *
 * Dart says when it's done ("finished", widget_links.dart). Work that
 * never reports back is given up after three minutes.
 */
class NovaTasks : Service() {
    companion object {
        const val TEST = "test"
        const val SCAN = "scan"
        private const val CHANNEL = "nova_tasks"
        private const val NOTIFICATION_ID = 1407
        private const val LIMIT_MS = 3 * 60 * 1000L

        // Dart's last writes — the new result in the test history — land
        // before the engine goes.
        private const val LINGER_MS = 3000L

        private var running: NovaTasks? = null

        /** Starts [kind] from a widget's button. */
        fun pendingIntent(context: Context, kind: String, code: Int): PendingIntent {
            val intent = Intent(context, NovaTasks::class.java).setAction(kind)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(context, code, intent, flags)
            } else {
                PendingIntent.getService(context, code, intent, flags)
            }
        }

        /** Dart finished [kind]; null for everything. */
        fun finished(kind: String?) {
            running?.finish(kind)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val kinds = mutableSetOf<String>()
    private val giveUp = Runnable { stopSelf() }
    private val stop = Runnable { if (kinds.isEmpty()) stopSelf() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val kind = if (intent?.action == SCAN) SCAN else TEST
        // First of all: Android stops an app that is slow to show it.
        try {
            showNotification(kind)
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        running = this
        handler.removeCallbacks(stop)
        if (kinds.add(kind)) NovaWidgets.setBusy(this, kind, true)
        NovaEngine.taskStarted()
        try {
            NovaEngine.runInBackground(this)
            NovaEngine.open(if (kind == SCAN) "nova://scan?bg=1" else "nova://test?quiet=1&bg=1")
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        handler.removeCallbacks(giveUp)
        handler.postDelayed(giveUp, LIMIT_MS)
        return START_NOT_STICKY
    }

    private fun finish(kind: String?) {
        if (kind == null) {
            for (each in kinds) NovaWidgets.setBusy(this, each, false)
            kinds.clear()
        } else {
            kinds.remove(kind)
            NovaWidgets.setBusy(this, kind, false)
        }
        if (kinds.isEmpty()) {
            handler.removeCallbacks(stop)
            handler.postDelayed(stop, LINGER_MS)
        } else {
            try {
                showNotification(kinds.first())
            } catch (e: Exception) {
                // The old text stays up a little longer.
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(giveUp)
        handler.removeCallbacks(stop)
        for (kind in kinds) NovaWidgets.setBusy(this, kind, false)
        kinds.clear()
        if (running === this) running = null
        NovaEngine.taskEnded()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun showNotification(kind: String) {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager != null &&
            manager.getNotificationChannel(CHANNEL) == null
        ) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.tasks_channel), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
        } else {
            Notification.Builder(this)
        }
        val text = if (kind == SCAN) {
            NovaWidgets.label(this, "scanning", "Scanning") + "…"
        } else {
            NovaWidgets.label(this, "testing", "Testing…")
        }
        val notification = builder
            .setSmallIcon(R.drawable.ic_stat_nova)
            .setContentTitle("Nova")
            .setContentText(text)
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setContentIntent(NovaWidgets.openApp(this, "nova://open", 9))
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }
}
