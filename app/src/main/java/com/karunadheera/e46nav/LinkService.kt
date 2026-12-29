package com.karunadheera.e46nav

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
import android.util.Log

/**
 * Foreground service that owns the BLE link, so it keeps running with the screen off and
 * the app in the background. Its notification shows the link state. It always runs: started
 * when the app opens, at boot, after an app update and by Google Maps' notifications, and
 * restarted by Android if it is killed (START_STICKY).
 */
class LinkService : Service() {
    private var link: BleLink? = null
    private val repoListener: () -> Unit = { updateNotification() }
    private var shownStatus = ""

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val notification = buildNotification(NavRepository.linkStatus)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        running = true
        NavRepository.addListener(repoListener)
        link = BleLink(this).also { it.start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_RESCAN -> link?.rescan()
            ACTION_RECONNECT -> link?.reconnectNow()
            ACTION_PAIR -> link?.pair()
            ACTION_FW_UPDATE -> {
                val path = intent.getStringExtra(EXTRA_FILE)
                Log.i("E46Nav", "Firmware: link service got the update ($path, link ${if (link != null) "up" else "missing"})")
                if (path != null) link?.updateFirmware(java.io.File(path))
            }
            ACTION_FW_CANCEL -> link?.cancelFirmwareUpdate()
            ACTION_DIAG_SCAN -> link?.diagScan()
            ACTION_DIAG_READ -> link?.diagRead(intent.getIntExtra(EXTRA_ADDRESS, -1))
            ACTION_DIAG_CLEAR -> link?.diagClear(intent.getIntExtra(EXTRA_ADDRESS, -1))
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        NavRepository.removeListener(repoListener)
        link?.stop()
        link = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun updateNotification() {
        val status = NavRepository.linkStatus
        if (status == shownStatus) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(status))
    }

    private fun buildNotification(status: String): Notification {
        shownStatus = status
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_link)
            .setContentTitle("E46 dashboard")
            .setContentText(status)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW)
        channel.setShowBadge(false)
        nm.createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL_ID = "link"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_RESCAN = "com.karunadheera.e46nav.RESCAN"
        private const val ACTION_RECONNECT = "com.karunadheera.e46nav.RECONNECT"
        private const val ACTION_PAIR = "com.karunadheera.e46nav.PAIR"
        private const val ACTION_FW_UPDATE = "com.karunadheera.e46nav.FW_UPDATE"
        private const val ACTION_FW_CANCEL = "com.karunadheera.e46nav.FW_CANCEL"
        private const val EXTRA_FILE = "file"
        private const val ACTION_DIAG_SCAN = "com.karunadheera.e46nav.DIAG_SCAN"
        private const val ACTION_DIAG_READ = "com.karunadheera.e46nav.DIAG_READ"
        private const val ACTION_DIAG_CLEAR = "com.karunadheera.e46nav.DIAG_CLEAR"
        private const val EXTRA_ADDRESS = "address"

        @Volatile var running = false
            private set

        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, LinkService::class.java))
            } catch (e: Exception) {
                // Android 12+ refuses to start a foreground service from the background in
                // some cases; the user can start it from the app instead.
                Log.w("E46Nav", "Could not start the link service", e)
            }
        }

        /** Pair with the dashboard (the link must be running). */
        fun pair(context: Context) {
            if (running) context.startService(Intent(context, LinkService::class.java).setAction(ACTION_PAIR))
        }

        /** Send the firmware release in [file] (the app's cache) to the dashboard. */
        fun updateFirmware(context: Context, file: java.io.File) {
            if (running) {
                context.startService(Intent(context, LinkService::class.java)
                    .setAction(ACTION_FW_UPDATE).putExtra(EXTRA_FILE, file.absolutePath))
            }
        }

        fun cancelFirmwareUpdate(context: Context) {
            if (running) context.startService(Intent(context, LinkService::class.java).setAction(ACTION_FW_CANCEL))
        }

        /** Fault memory (DiagActivity): scan the K-Line, read or clear a unit's faults. */
        fun diagScan(context: Context) = diag(context, ACTION_DIAG_SCAN, -1)
        fun diagRead(context: Context, address: Int) = diag(context, ACTION_DIAG_READ, address)
        fun diagClear(context: Context, address: Int) = diag(context, ACTION_DIAG_CLEAR, address)

        private fun diag(context: Context, action: String, address: Int) {
            if (!running) {
                DiagRepository.setStatus("The link to the dashboard isn't running - open the app's main screen", false)
                return
            }
            context.startService(Intent(context, LinkService::class.java).setAction(action).putExtra(EXTRA_ADDRESS, address))
        }

        /** Drop the connection and connect again (the link must be running). */
        fun reconnect(context: Context) {
            if (running) context.startService(Intent(context, LinkService::class.java).setAction(ACTION_RECONNECT))
        }

        /** Forget the dashboard and scan for it again (the link must be running). */
        fun rescan(context: Context) {
            if (running) context.startService(Intent(context, LinkService::class.java).setAction(ACTION_RESCAN))
        }
    }
}
