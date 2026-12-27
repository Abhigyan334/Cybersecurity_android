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

/**
 * D2/D16/D34/D83/D86 (Slice 18): the typed foreground service (specialUse, with a
 * notification) for a P2P armed window / session. The normal P2P path arms from here, not
 * from a debug Activity: the service keeps the process and the signalling socket alive while
 * the armed window is open, and the notification is part of the session indicator.
 */
class HarnessSessionService : Service() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        Log.i(TAG, "LDAH_SESSION_FGS_STARTED")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        if (instance === this) instance = null
        Log.i(TAG, "LDAH_SESSION_FGS_STOPPED")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "LDAH session", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "P2P armed window and control session indicator"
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
            .setContentTitle("LDAH P2P window")
            .setContentText("P2P armed window is open (indicator on screen)")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val TAG = "LdahSession"
        private const val CHANNEL_ID = "ldah_session"
        private const val NOTIFICATION_ID = 4102

        @Volatile
        var instance: HarnessSessionService? = null
            private set

        fun start(context: Context): Boolean {
            val app = context.applicationContext ?: context
            val intent = Intent(app, HarnessSessionService::class.java)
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
                app.stopService(Intent(app, HarnessSessionService::class.java))
            }
        }
    }
}
