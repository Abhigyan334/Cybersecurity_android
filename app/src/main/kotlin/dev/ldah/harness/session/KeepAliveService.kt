package dev.ldah.harness.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import dev.ldah.harness.persistence.PersistenceRuntime
import dev.ldah.harness.relay.RelayRunner

/**
 * D71 B: the relay channel runs from this specialUse foreground service (with a notification),
 * not from an Activity. That keeps the process and socket alive in the background.
 *
 * [KeepAliveController] (created by [RelayRunner] in this process) activates the keep-alive
 * (deviceidle whitelist, standby bucket, `keepalive_activated` row), runs the watchdog and the
 * accessibility self-heal loop. Disarm and the other stop conditions stop this service.
 */
class KeepAliveService : Service() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        Log.i(TAG, "LDAH_KEEPALIVE_FGS_STARTED")
        RelayRunner.startChannel(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        if (instance === this) instance = null
        Log.i(TAG, "LDAH_KEEPALIVE_FGS_STOPPED")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "LDAH keep-alive", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "Keeps the Lab Device Automation Harness relay channel running"
                        setShowBadge(false)
                    },
                )
            }
        }
    }

    private fun buildNotification(): Notification {
        val builder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
        return builder
            .setContentTitle("LDAH harness")
            .setContentText("Relay channel is running")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val TAG = "LdahKeepAlive"
        private const val CHANNEL_ID = "ldah_keepalive"
        private const val NOTIFICATION_ID = 4101

        @Volatile
        var instance: KeepAliveService? = null
            private set

        /** Starts the keep-alive foreground service. False when persistence is disarmed. */
        fun start(context: Context): Boolean {
            val app = context.applicationContext ?: context
            if (PersistenceRuntime.isDisarmed(app)) return false
            val intent = Intent(app, KeepAliveService::class.java)
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    app.startForegroundService(intent)
                } else {
                    app.startService(intent)
                }
                true
            }.getOrElse { false }
        }

        fun stop(context: Context) {
            runCatching {
                val app = context.applicationContext ?: context
                app.stopService(Intent(app, KeepAliveService::class.java))
            }
        }
    }
}
