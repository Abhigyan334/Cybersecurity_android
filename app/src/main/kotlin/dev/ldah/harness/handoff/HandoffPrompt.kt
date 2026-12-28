package dev.ldah.harness.handoff

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import dev.ldah.harness.HarnessGuardrails
import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import dev.ldah.harness.enrollment.EnrollmentLoad
import dev.ldah.harness.provisioning.ProvisioningLoad
import dev.ldah.harness.provisioning.ProvisioningStore
import dev.ldah.harness.relay.RelayAudit
import dev.ldah.harness.settings.SettingsActivity
import java.io.File

/** D123 (Slice 24): persisted state of the one-time hand-off invitation. */
data class HandoffPromptRecord(
    val shownCount: Int = 0,
    val lastShownMs: Long = 0L,
    val dismissed: Boolean = false,
)

/** D123: pure decision policy: once per 7 days, at most 3 times total. */
object HandoffPromptPolicy {
    const val WINDOW_DAYS = 7
    const val WINDOW_MS = WINDOW_DAYS * 24L * 60L * 60L * 1000L
    const val MAX_SHOWS = 3

    fun canShow(nowMs: Long, record: HandoffPromptRecord): Boolean =
        record.shownCount < MAX_SHOWS &&
            (record.shownCount == 0 || nowMs - record.lastShownMs >= WINDOW_MS)

    fun afterShow(nowMs: Long, record: HandoffPromptRecord): HandoffPromptRecord =
        record.copy(shownCount = record.shownCount + 1, lastShownMs = nowMs, dismissed = false)

    fun afterDismiss(record: HandoffPromptRecord): HandoffPromptRecord =
        record.copy(dismissed = true)
}

/** D123: small file store `files/handoff/prompt.json`. */
class HandoffPromptStore(private val file: File) {
    fun load(): HandoffPromptRecord {
        if (!file.isFile) return HandoffPromptRecord()
        val text = runCatching { file.readText() }.getOrNull() ?: return HandoffPromptRecord()
        val obj = runCatching { JsonParser.parse(text) as? JsonValue.Obj }.getOrNull()
            ?: return HandoffPromptRecord()
        val fields = obj.fields
        return HandoffPromptRecord(
            shownCount = (fields["shown_count"] as? JsonValue.Num)?.value?.toInt() ?: 0,
            lastShownMs = (fields["last_shown_ms"] as? JsonValue.Num)?.value?.toLong() ?: 0L,
            dismissed = (fields["dismissed"] as? JsonValue.Bool)?.value ?: false,
        )
    }

    fun save(record: HandoffPromptRecord) {
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(
                Rfc8785.canonicalize(
                    JsonValue.Obj(
                        linkedMapOf(
                            "shown_count" to JsonValue.Num(record.shownCount.toDouble()),
                            "last_shown_ms" to JsonValue.Num(record.lastShownMs.toDouble()),
                            "dismissed" to JsonValue.Bool(record.dismissed),
                        ),
                    ),
                ),
            )
        }
    }

    companion object {
        fun file(context: Context): File = File(HandoffExporter.dir(context), "prompt.json")
    }
}

/**
 * D123 (Slice 24): one-time, rate-limited hand-off invitation on an enrolled device.
 *
 * After the first successful session, a single dismissible notification offers the hand-off
 * (tap opens the hand-off card, swipe dismisses it). Shown at most once every 7 days and
 * never more than 3 times total; a dismissal does not make it reappear before the next
 * window. Audited as `handoff_prompted`.
 */
object HandoffPrompt {
    const val TAG = "LdahHandoff"
    const val CHANNEL_ID = "ldah_handoff"
    const val NOTIFICATION_ID = 4301
    const val ACTION_DISMISSED = "dev.ldah.harness.HANDOFF_DISMISSED"

    fun store(context: Context): HandoffPromptStore = HandoffPromptStore(HandoffPromptStore.file(context))

    fun maybePrompt(context: Context, trigger: String): Boolean {
        val app = context.applicationContext ?: context
        return runCatching {
            val guard = HarnessGuardrails.init(app)
            // Only a provisioned installer (it carries the provisioning asset a receiver
            // needs) on an enrolled device offers the hand-off.
            if (ProvisioningStore.load(app) !is ProvisioningLoad.Valid) return false
            if (guard.enrollment !is EnrollmentLoad.Enrolled) return false
            val now = System.currentTimeMillis()
            val store = store(app)
            val record = store.load()
            if (!HandoffPromptPolicy.canShow(now, record)) return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                Log.i(TAG, "LDAH_HANDOFF_PROMPT_SKIPPED reason=no_notification_permission")
                return false
            }
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
            ensureChannel(nm, app)
            val open = PendingIntent.getActivity(
                app,
                0,
                Intent(app, SettingsActivity::class.java)
                    .putExtra("section", "handoff")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val dismiss = PendingIntent.getBroadcast(
                app,
                1,
                Intent(app, HandoffDismissReceiver::class.java).setAction(ACTION_DISMISSED),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(app, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(app)
            }
            val notification = builder
                .setContentTitle("Hand off LDAH to another device")
                .setContentText("Share this unit's installer with another device from the harness settings.")
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .setContentIntent(open)
                .setDeleteIntent(dismiss)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIFICATION_ID, notification)
            val updated = HandoffPromptPolicy.afterShow(now, record)
            store.save(updated)
            audit(app, guard).handoffPrompted(
                count = updated.shownCount,
                windowDays = HandoffPromptPolicy.WINDOW_DAYS,
                maxShows = HandoffPromptPolicy.MAX_SHOWS,
                trigger = trigger,
            )
            Log.i(
                TAG,
                "LDAH_HANDOFF_PROMPTED count=${updated.shownCount} max=${HandoffPromptPolicy.MAX_SHOWS} " +
                    "window_days=${HandoffPromptPolicy.WINDOW_DAYS} trigger=$trigger",
            )
            true
        }.getOrDefault(false)
    }

    private fun audit(app: Context, guard: dev.ldah.harness.GuardrailState): RelayAudit {
        val record = (guard.enrollment as? EnrollmentLoad.Enrolled)?.record
        return RelayAudit(guard.ledger, record?.deviceId ?: guard.asset, guard.campaignId, guard.hostName)
    }

    private fun ensureChannel(nm: NotificationManager, app: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "LDAH hand-off", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Offers to hand the LDAH installer to another device"
                setShowBadge(false)
            },
        )
    }
}

/** D123: receives the notification's dismiss intent (swipe away) and records the dismissal. */
class HandoffDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != HandoffPrompt.ACTION_DISMISSED) return
        runCatching {
            val app = context.applicationContext ?: context
            val store = HandoffPrompt.store(app)
            store.save(HandoffPromptPolicy.afterDismiss(store.load()))
            Log.i(HandoffPrompt.TAG, "LDAH_HANDOFF_DISMISSED")
        }
    }
}
