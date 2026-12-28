package dev.ldah.harness.p2p

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.util.Log
import dev.ldah.harness.onboarding.OnboardingSupervisor

/**
 * D105 (Slice 22): foreground service that keeps the presence socket alive for a provisioned
 * unit in unattended mode. START_STICKY: after the app process is killed (not force-stopped)
 * the system restarts the service, which starts the presence client again with no operator
 * action. Started by [dev.ldah.harness.HarnessApplication] (process start), by the boot
 * receiver and by the unattended path itself.
 */
class PresenceService : Service() {
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        Log.i(TAG, "LDAH_PRESENCE_SERVICE_STARTED")
        PresenceRuntime.start(applicationContext)
        registerNetworkCallback()
        // D110 (Slice 23): the onboarding supervisor lives in this process (unattended only).
        OnboardingSupervisor.start(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        PresenceRuntime.start(applicationContext)
        OnboardingSupervisor.trigger(applicationContext, "presence_service_start")
        return START_STICKY
    }

    override fun onDestroy() {
        unregisterNetworkCallback()
        if (instance === this) instance = null
        Log.i(TAG, "LDAH_PRESENCE_SERVICE_STOPPED")
        PresenceRuntime.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun registerNetworkCallback() {
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    presenceClient()?.networkChanged()
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        }
    }

    private fun presenceClient(): PresenceClient? = PresenceRuntime.clientForService()

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "LDAH presence", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "Keeps the Lab Device Automation Harness reachable for unattended sessions"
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
            .setContentText("Unattended presence is running")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val TAG = "LdahP2p"
        private const val CHANNEL_ID = "ldah_presence"
        private const val NOTIFICATION_ID = 4201

        @Volatile
        var instance: PresenceService? = null
            private set

        fun start(context: Context) {
            runCatching {
                val intent = Intent(context, PresenceService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, PresenceService::class.java)) }
        }
    }
}
