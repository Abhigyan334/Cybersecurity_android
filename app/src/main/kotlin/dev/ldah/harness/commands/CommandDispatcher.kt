package dev.ldah.harness.commands

import dev.ldah.harness.audit.AuditLedger
import dev.ldah.harness.audit.AuditRows
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import dev.ldah.harness.scope.CommandFamily
import dev.ldah.harness.scope.ScopeGate
import java.security.MessageDigest
import java.util.UUID

/** Result of one command through the dispatcher stub (D52 D). */
data class DispatchResult(
    val auditId: String,
    val family: CommandFamily,
    val allowed: Boolean,
    val status: String,
    val errorCode: String?,
)

/**
 * D52 D: the single entry point for commands. No real commands exist yet. The dispatcher
 * consults [ScopeGate], writes one ledger row (denied calls included), and returns the
 * result or the denial. Nothing can bypass the gate because this is the only entry point.
 *
 * Arguments are never stored: the row carries the D28 `options_hash` of the argument
 * object only.
 */
class CommandDispatcher(
    private val ledger: AuditLedger,
    private val gate: ScopeGate,
    private val deviceId: String?,
    private val campaignId: String,
    private val actorId: String,
) {
    fun dispatch(
        family: CommandFamily,
        action: String,
        args: Map<String, JsonValue> = emptyMap(),
        commandId: String = UUID.randomUUID().toString(),
    ): DispatchResult {
        val optionsHash = optionsHash(args)
        val denial = gate.denialReason(family)
        if (denial != null) {
            val row = ledger.append(
                AuditRows.build(
                    commandId = commandId,
                    deviceId = deviceId,
                    campaignId = campaignId,
                    eventType = "command",
                    action = action,
                    commandFamily = family.wire,
                    actorId = actorId,
                    status = "denied",
                    errorCode = denial,
                    optionsHash = optionsHash,
                ),
            )
            return DispatchResult(auditIdOf(row), family, allowed = false, status = "denied", errorCode = denial)
        }

        // Slice 7 stub: no handler exists yet. The allowed call is audited; nothing runs.
        val row = ledger.append(
            AuditRows.build(
                commandId = commandId,
                deviceId = deviceId,
                campaignId = campaignId,
                eventType = "command",
                action = action,
                commandFamily = family.wire,
                actorId = actorId,
                status = "failed",
                errorCode = NOT_IMPLEMENTED,
                optionsHash = optionsHash,
            ),
        )
        return DispatchResult(auditIdOf(row), family, allowed = true, status = "failed", errorCode = NOT_IMPLEMENTED)
    }

    /** D28 rule: lowercase hex SHA-256 of the RFC 8785 canonical JSON of the argument object. */
    fun optionsHash(args: Map<String, JsonValue>): String {
        val canonical = Rfc8785.canonicalize(JsonValue.Obj(args)).toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(canonical).joinToString("") { "%02x".format(it) }
    }

    private fun auditIdOf(row: JsonValue.Obj): String =
        (row.fields["audit_id"] as? JsonValue.Str)?.value.orEmpty()

    companion object {
        const val NOT_IMPLEMENTED = "not_implemented"
    }
}
