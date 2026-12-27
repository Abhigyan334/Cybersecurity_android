package dev.ldah.harness.seats

import dev.ldah.harness.audit.AuditRows
import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import dev.ldah.harness.relay.RelayAudit
import dev.ldah.harness.relay.RelayBase64
import java.io.File
import java.util.UUID

/** D87: one pending seat enrollment/removal approval (persisted in `files/seats/pending.json`). */
data class PendingSeatApproval(
    val approvalId: String,
    val action: String,
    val seatId: String,
    val publicKeyBase64: String?,
    val keyBase32: String?,
    val keyChecksum: String?,
    val keyFingerprint: String?,
    val approvers: List<String>,
    val requestedAt: String,
)

/**
 * D87 (Slice 18): seat enrollment without a relay, using the existing two-approval mechanism
 * (the same rows and rules as D66: `approval_requested` by an operator, then two
 * `approval_granted` rows from two distinct approver ids; the requester cannot approve; a
 * denial writes `approval_denied` and cancels the request). After the second distinct grant
 * the seat is added (or revoked) and the change is audited (`p2p_seat_enrolled` /
 * `p2p_seat_revoked`, with the approval id and the two approver ids in `after_state`).
 */
class SeatEnrollment(
    private val store: SeatStore,
    private val pendingFile: File,
    private val audit: RelayAudit,
    private val operatorId: String = OPERATOR_ID,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    sealed interface RequestResult {
        data class Pending(val pending: PendingSeatApproval) : RequestResult
        data class Rejected(val code: String, val message: String) : RequestResult
    }

    sealed interface DecideResult {
        data class AwaitingSecond(val approverId: String) : DecideResult
        data class Enrolled(val seatId: String, val approvers: List<String>) : DecideResult
        data class Revoked(val seatId: String, val approvers: List<String>) : DecideResult
        data class Denied(val approverId: String) : DecideResult
        data class Rejected(val code: String, val message: String) : DecideResult
    }

    fun loadPending(): PendingSeatApproval? {
        if (!pendingFile.isFile) return null
        val text = runCatching { pendingFile.readText() }.getOrNull() ?: return null
        val obj = runCatching { JsonParser.parse(text) as? JsonValue.Obj }.getOrNull() ?: return null
        val f = obj.fields
        fun str(key: String): String? = (f[key] as? JsonValue.Str)?.value
        val approvalId = str("approval_id") ?: return null
        val seatId = str("seat_id") ?: return null
        val action = str("action") ?: return null
        val approvers = (f["approvers"] as? JsonValue.Arr)?.items
            ?.mapNotNull { (it as? JsonValue.Str)?.value } ?: emptyList()
        return PendingSeatApproval(
            approvalId = approvalId,
            action = action,
            seatId = seatId,
            publicKeyBase64 = str("public_key"),
            keyBase32 = str("key_base32"),
            keyChecksum = str("key_checksum"),
            keyFingerprint = str("key_fingerprint"),
            approvers = approvers,
            requestedAt = str("requested_at") ?: "",
        )
    }

    private fun savePending(p: PendingSeatApproval?) {
        runCatching {
            if (p == null) {
                pendingFile.delete()
                return
            }
            pendingFile.parentFile?.mkdirs()
            val fields = linkedMapOf<String, JsonValue>(
                "approval_id" to JsonValue.Str(p.approvalId),
                "action" to JsonValue.Str(p.action),
                "seat_id" to JsonValue.Str(p.seatId),
                "approvers" to JsonValue.Arr(p.approvers.map { JsonValue.Str(it) }),
                "requested_at" to JsonValue.Str(p.requestedAt),
            )
            p.publicKeyBase64?.let { fields["public_key"] = JsonValue.Str(it) }
            p.keyBase32?.let { fields["key_base32"] = JsonValue.Str(it) }
            p.keyChecksum?.let { fields["key_checksum"] = JsonValue.Str(it) }
            p.keyFingerprint?.let { fields["key_fingerprint"] = JsonValue.Str(it) }
            pendingFile.writeText(Rfc8785.canonicalize(JsonValue.Obj(fields)))
        }
    }

    /** D87: operator pastes the browser public key (base32 + 4-char checksum) on the harness. */
    @Synchronized
    fun requestAdd(displayInput: String): RequestResult {
        if (loadPending() != null) return RequestResult.Rejected("approval_pending", "an approval request is already pending")
        val parsed = when (val p = SeatKey.parse(displayInput)) {
            is SeatKey.Parse.Invalid -> {
                val code = if (p.reason == "checksum_mismatch") "checksum_mismatch" else "invalid_key"
                return RequestResult.Rejected(code, "seat key rejected: ${p.reason}")
            }
            is SeatKey.Parse.Valid -> p
        }
        val seatId = SeatKey.seatId(parsed.publicKey)
        val existing = store.load().firstOrNull { it.seatId == seatId }
        if (existing != null && existing.active) {
            return RequestResult.Rejected("seat_exists", "seat $seatId is already enrolled")
        }
        val pubB64 = RelayBase64.encode(parsed.publicKey)
        val fingerprint = SeatKey.fingerprint(parsed.publicKey)
        val approvalId = UUID.randomUUID().toString()
        val pending = PendingSeatApproval(
            approvalId = approvalId,
            action = ACTION_ENROLL,
            seatId = seatId,
            publicKeyBase64 = pubB64,
            keyBase32 = parsed.keyBase32,
            keyChecksum = parsed.checksum,
            keyFingerprint = fingerprint,
            approvers = emptyList(),
            requestedAt = AuditRows.nowIso(),
        )
        savePending(pending)
        audit.localApprovalRequested(
            approvalId = approvalId,
            action = ACTION_ENROLL,
            seatId = seatId,
            keyChecksum = parsed.checksum,
            keyFingerprint = fingerprint,
            requestedBy = operatorId,
        )
        return RequestResult.Pending(pending)
    }

    /** D87: removing a seat is symmetric (same approval flow), audited as p2p_seat_revoked. */
    @Synchronized
    fun requestRemove(seatIdInput: String): RequestResult {
        if (loadPending() != null) return RequestResult.Rejected("approval_pending", "an approval request is already pending")
        val seatId = seatIdInput.trim()
        if (seatId.isEmpty()) return RequestResult.Rejected("invalid_seat", "enter a seat id")
        val seat = store.load().firstOrNull { it.seatId == seatId && it.active }
            ?: return RequestResult.Rejected("seat_not_found", "no active seat with id $seatId")
        val approvalId = UUID.randomUUID().toString()
        val pending = PendingSeatApproval(
            approvalId = approvalId,
            action = ACTION_REVOKE,
            seatId = seat.seatId,
            publicKeyBase64 = null,
            keyBase32 = seat.keyBase32.takeIf { it.isNotEmpty() },
            keyChecksum = seat.checksum.takeIf { it.isNotEmpty() },
            keyFingerprint = null,
            approvers = emptyList(),
            requestedAt = AuditRows.nowIso(),
        )
        savePending(pending)
        audit.localApprovalRequested(
            approvalId = approvalId,
            action = ACTION_REVOKE,
            seatId = seat.seatId,
            keyChecksum = pending.keyChecksum,
            keyFingerprint = null,
            requestedBy = operatorId,
        )
        return RequestResult.Pending(pending)
    }

    /** D87: one approver decision. Two distinct approver ids are required (same rule as D66). */
    @Synchronized
    fun decide(approverIdInput: String, grant: Boolean): DecideResult {
        val approverId = approverIdInput.trim()
        if (approverId.isEmpty()) return DecideResult.Rejected("invalid_approver", "enter an approver id")
        val pending = loadPending() ?: return DecideResult.Rejected("no_pending", "no approval request is pending")
        if (approverId == operatorId) return DecideResult.Rejected("self_approval", "the requester cannot approve")
        if (approverId in pending.approvers) {
            return DecideResult.Rejected("approval_duplicate", "approver $approverId has already decided")
        }
        audit.localApprovalDecided(pending.approvalId, approverId, granted = grant, action = pending.action)
        if (!grant) {
            savePending(null)
            return DecideResult.Denied(approverId)
        }
        val approvers = pending.approvers + approverId
        if (approvers.size < REQUIRED_APPROVALS) {
            savePending(pending.copy(approvers = approvers))
            return DecideResult.AwaitingSecond(approverId)
        }
        val seats = store.load().toMutableList()
        return when (pending.action) {
            ACTION_ENROLL -> {
                val pub = RelayBase64.decode(pending.publicKeyBase64.orEmpty())
                    ?: return DecideResult.Rejected("invalid_key", "pending public key is unreadable")
                val keyBase32 = SeatKey.keyBase32(pub)
                val record = SeatRecord(
                    seatId = pending.seatId,
                    publicKeyBase64 = RelayBase64.encode(pub),
                    keyBase32 = keyBase32,
                    checksum = SeatKey.checksum(keyBase32),
                    status = "active",
                    enrolledAt = AuditRows.nowIso(),
                    approvalRefs = listOf(pending.approvalId) + approvers,
                )
                seats.removeAll { it.seatId == pending.seatId }
                seats.add(record)
                store.save(seats)
                savePending(null)
                audit.p2pSeatEnrolled(
                    seatId = pending.seatId,
                    keyChecksum = record.checksum,
                    keyFingerprint = SeatKey.fingerprint(pub),
                    approvalId = pending.approvalId,
                    approvers = approvers,
                )
                DecideResult.Enrolled(pending.seatId, approvers)
            }
            ACTION_REVOKE -> {
                val idx = seats.indexOfFirst { it.seatId == pending.seatId }
                if (idx < 0) {
                    savePending(null)
                    return DecideResult.Rejected("seat_not_found", "seat ${pending.seatId} is gone")
                }
                seats[idx] = seats[idx].copy(status = "revoked", approvalRefs = listOf(pending.approvalId) + approvers)
                store.save(seats)
                savePending(null)
                audit.p2pSeatRevoked(
                    seatId = pending.seatId,
                    keyChecksum = pending.keyChecksum,
                    approvalId = pending.approvalId,
                    approvers = approvers,
                )
                DecideResult.Revoked(pending.seatId, approvers)
            }
            else -> {
                savePending(null)
                DecideResult.Rejected("invalid_action", "unknown pending action")
            }
        }
    }

    companion object {
        const val OPERATOR_ID = "device-operator"
        const val ACTION_ENROLL = "seat.enroll"
        const val ACTION_REVOKE = "seat.revoke"
        const val REQUIRED_APPROVALS = 2
    }
}
