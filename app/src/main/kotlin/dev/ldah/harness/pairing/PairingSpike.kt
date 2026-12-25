package dev.ldah.harness.pairing

import android.content.Context
import android.util.Log
import dev.ldah.harness.audit.AuditLedger
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.LocalAuditLog
import kotlinx.coroutines.runBlocking
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Writes the D46 pairing audit rows. Every attempt writes rows, failures included.
 * No pairing code ever appears in a row or in logcat.
 */
class PairingAudit(
    private val ledger: AuditLedger,
    private val asset: String,
    private val hostName: String,
) {
    fun record(
        eventType: String,
        action: String,
        commandId: String,
        status: String,
        errorCode: String? = null,
        after: Map<String, JsonValue>? = null,
        reason: String? = null,
    ): JsonValue.Obj {
        val result = LinkedHashMap<String, JsonValue>()
        result["status"] = JsonValue.Str(status)
        if (errorCode != null) result["error_code"] = JsonValue.Str(errorCode)

        val fields = LinkedHashMap<String, JsonValue>()
        fields["audit_id"] = JsonValue.Str(UUID.randomUUID().toString())
        fields["command_id"] = JsonValue.Str(commandId)
        fields["device_id"] = JsonValue.Str(asset)
        fields["campaign_id"] = JsonValue.Str(SPIKE_CAMPAIGN_ID)
        fields["operator_id"] = JsonValue.Null
        fields["timestamp"] = JsonValue.Str(nowIso())
        fields["event_type"] = JsonValue.Str(eventType)
        fields["action"] = JsonValue.Str(action)
        fields["command_family"] = JsonValue.Str("enrollment")
        fields["actor_type"] = JsonValue.Str("harness")
        fields["actor_id"] = JsonValue.Str(hostName)
        fields["signing_key_id"] = JsonValue.Null
        fields["approval_refs"] = JsonValue.Arr(emptyList())
        fields["before_state"] = JsonValue.Null
        fields["after_state"] = after?.let { JsonValue.Obj(it) } ?: JsonValue.Null
        fields["result"] = JsonValue.Obj(result)
        fields["destructive_action"] = JsonValue.Null
        if (reason != null) fields["reason"] = JsonValue.Str(reason)
        return ledger.append(JsonValue.Obj(fields))
    }

    private fun nowIso(): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date())
    }

    companion object {
        /** No enrollment exists yet in the spike, so the rows use a sentinel campaign id. */
        const val SPIKE_CAMPAIGN_ID = "pairing-spike"
    }
}

/**
 * D46 step 1 pairing spike logic, no user-facing UI. Called by the debug-only
 * PairingSpikeActivity.
 */
object PairingSpike {
    const val TAG = "LdahPairingSpike"
    const val MARKER_OK = "LDAH_PAIR_OK uid=2000"
    const val MARKER_FAIL = "LDAH_PAIR_FAIL"
    private const val LOOPBACK = "127.0.0.1"

    /** Returns true when pairing and the `id` shell check both succeeded. */
    fun run(context: Context, pairingPort: Int, pairingCode: String): Boolean {
        val app = context.applicationContext
        val asset = AssetIdentity.assetTag(app)
        val hostName = AssetIdentity.hostName(asset)
        val ledger = LocalAuditLog.open(app)
        val audit = PairingAudit(ledger, asset, hostName)
        val pairer = SelfPairer(app)
        val commandId = UUID.randomUUID().toString()

        audit.record("pairing_attempted", "pairing.pair", commandId, "queued")
        // The pairing dialog shows the device's WLAN IP; pair to it. Loopback is the fallback.
        val pairingHost = pairer.localWlanIpv4() ?: LOOPBACK
        val paired = try {
            runBlocking { pairer.pair(pairingHost, pairingPort, pairingCode, asset) }
            audit.record("pairing_succeeded", "pairing.pair", commandId, "success")
            true
        } catch (t: Throwable) {
            val code = t.javaClass.simpleName
            val detail = t.message?.takeIf { it.isNotBlank() }?.let { "$code: $it" } ?: code
            audit.record("pairing_failed", "pairing.pair", commandId, "failed", errorCode = code)
            Log.i(TAG, "$MARKER_FAIL step=pair error=$detail")
            false
        }
        if (!paired) return false

        Log.i(TAG, "LDAH_PAIR_PAIRED name=$hostName")

        val connectPort = pairer.connectPort()
        if (connectPort == null) {
            audit.record("shell_verified", "pairing.shell_verify", commandId, "failed", errorCode = "no_connect_port")
            Log.i(TAG, "$MARKER_FAIL step=connect_port error=no_connect_port")
            return false
        }

        val check = try {
            pairer.connect(connectPort)
        } catch (t: Throwable) {
            val code = t.javaClass.simpleName
            audit.record("shell_verified", "pairing.shell_verify", commandId, "failed", errorCode = code)
            Log.i(TAG, "$MARKER_FAIL step=connect error=$code")
            return false
        }

        if (!check.verified) {
            audit.record("shell_verified", "pairing.shell_verify", commandId, "failed", errorCode = "unexpected_uid")
            Log.i(TAG, "$MARKER_FAIL step=shell_verify error=unexpected_uid")
            return false
        }

        audit.record(
            "shell_verified",
            "pairing.shell_verify",
            commandId,
            "success",
            after = mapOf("uid" to JsonValue.Num(2000.0)),
        )
        Log.i(TAG, MARKER_OK)
        return true
    }
}
