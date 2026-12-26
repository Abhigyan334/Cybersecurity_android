package dev.ldah.harness.audit

import dev.ldah.harness.transport.Transport
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Builds the base audit row object shared by local harness events (D20e, D49, D52, D55).
 * The ledger assigns seq, prev_hash, this_hash, ingest_status and relay_chain.
 */
object AuditRows {
    fun build(
        commandId: String,
        deviceId: String?,
        campaignId: String,
        eventType: String,
        action: String,
        commandFamily: String,
        actorId: String,
        status: String,
        actorType: String = "harness",
        operatorId: String? = null,
        errorCode: String? = null,
        before: Map<String, JsonValue>? = null,
        after: Map<String, JsonValue>? = null,
        optionsHash: String? = null,
        reason: String? = null,
        signingKeyId: String? = null,
        sessionId: String? = null,
        initiator: String? = null,
        indicatorLocation: String? = null,
        // D66: D8 approval record ids and the exact destructive action name (null for all other rows).
        approvalRefs: List<String> = emptyList(),
        destructiveAction: String? = null,
        // D74: transport that produced this row (relay | p2p). Default: the existing relay path.
        transport: String = Transport.RELAY,
        extra: Map<String, JsonValue> = emptyMap(),
        timestamp: String = nowIso(),
    ): JsonValue.Obj {
        val result = LinkedHashMap<String, JsonValue>()
        result["status"] = JsonValue.Str(status)
        if (errorCode != null) result["error_code"] = JsonValue.Str(errorCode)

        val fields = LinkedHashMap<String, JsonValue>()
        fields["audit_id"] = JsonValue.Str(UUID.randomUUID().toString())
        fields["command_id"] = JsonValue.Str(commandId)
        fields["device_id"] = deviceId?.let { JsonValue.Str(it) } ?: JsonValue.Null
        fields["campaign_id"] = JsonValue.Str(campaignId)
        fields["transport"] = JsonValue.Str(transport)
        fields["operator_id"] = operatorId?.let { JsonValue.Str(it) } ?: JsonValue.Null
        fields["timestamp"] = JsonValue.Str(timestamp)
        fields["event_type"] = JsonValue.Str(eventType)
        fields["action"] = JsonValue.Str(action)
        fields["command_family"] = JsonValue.Str(commandFamily)
        fields["actor_type"] = JsonValue.Str(actorType)
        fields["actor_id"] = JsonValue.Str(actorId)
        fields["signing_key_id"] = signingKeyId?.let { JsonValue.Str(it) } ?: JsonValue.Null
        fields["approval_refs"] = JsonValue.Arr(approvalRefs.map { JsonValue.Str(it) })
        fields["before_state"] = before?.let { JsonValue.Obj(it) } ?: JsonValue.Null
        fields["after_state"] = after?.let { JsonValue.Obj(it) } ?: JsonValue.Null
        fields["result"] = JsonValue.Obj(result)
        fields["destructive_action"] = destructiveAction?.let { JsonValue.Str(it) } ?: JsonValue.Null
        if (optionsHash != null) fields["options_hash"] = JsonValue.Str(optionsHash)
        if (reason != null) fields["reason"] = JsonValue.Str(reason)
        if (sessionId != null) {
            fields["session_id"] = JsonValue.Str(sessionId)
            initiator?.let { fields["initiator"] = JsonValue.Str(it) }
            indicatorLocation?.let { fields["indicator_location"] = JsonValue.Str(it) }
        }
        fields.putAll(extra)
        return JsonValue.Obj(fields)
    }

    fun nowIso(): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date())
    }
}
