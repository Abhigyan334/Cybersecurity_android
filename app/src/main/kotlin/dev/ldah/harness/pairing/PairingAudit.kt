package dev.ldah.harness.pairing

import dev.ldah.harness.audit.AuditLedger
import dev.ldah.harness.audit.AuditRows
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.transport.Transport

/**
 * Writes the pairing and onboarding audit rows. Every attempt writes rows, failures
 * included. No pairing code ever appears in a row or in logcat.
 *
 * Campaign id: the enrollment record campaign when an enrollment record is valid
 * (D52 A); the `pairing-spike` sentinel while unenrolled.
 */
class PairingAudit(
    private val ledger: AuditLedger,
    private val asset: String,
    private val hostName: String,
    private val campaignId: String = SPIKE_CAMPAIGN_ID,
    // D113 (Slice 23): the unattended walk writes its rows with transport = p2p; attended keeps relay.
    private val transport: String = Transport.RELAY,
) {
    fun record(
        eventType: String,
        action: String,
        commandId: String,
        status: String,
        errorCode: String? = null,
        after: Map<String, JsonValue>? = null,
        reason: String? = null,
        extraFields: Map<String, JsonValue> = emptyMap(),
    ): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = commandId,
            deviceId = asset,
            campaignId = campaignId,
            eventType = eventType,
            action = action,
            commandFamily = "enrollment",
            actorId = hostName,
            status = status,
            errorCode = errorCode,
            after = after,
            reason = reason,
            transport = transport,
            extra = extraFields,
        ),
    )

    companion object {
        /** Unenrolled fallback campaign id (D46, D49, D52). */
        const val SPIKE_CAMPAIGN_ID = "pairing-spike"
    }
}
