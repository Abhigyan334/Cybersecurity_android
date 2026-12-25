package dev.ldah.harness.pairing

import dev.ldah.harness.audit.AuditLedger
import dev.ldah.harness.audit.JsonValue
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Writes the pairing and onboarding audit rows. Every attempt writes rows, failures
 * included. No pairing code ever appears in a row or in logcat.
 *
 * Until enrollment supplies a campaign, rows use the sentinel campaign id
 * `pairing-spike` (D46, D49).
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
        /** No enrollment exists yet, so the rows use a sentinel campaign id. */
        const val SPIKE_CAMPAIGN_ID = "pairing-spike"
    }
}
