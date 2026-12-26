package dev.ldah.harness.commands

import dev.ldah.harness.audit.AuditLedger
import dev.ldah.harness.audit.AuditRows
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import dev.ldah.harness.scope.CommandFamily
import dev.ldah.harness.scope.ScopeGate
import dev.ldah.harness.transport.Transport
import java.security.MessageDigest
import java.util.UUID

/** Outcome of one executor (family handler); [implementation] names what ran. */
data class ExecutionOutcome(
    val ok: Boolean,
    val errorCode: String? = null,
    val implementation: String? = null,
    val summary: String? = null,
    /** D63: small structured fields recorded in `after_state` of the finished row. */
    val after: Map<String, JsonValue>? = null,
    /** D63: command payload returned to the controller over `command_result.data` (never stored in the ledger). */
    val response: Map<String, JsonValue>? = null,
)

/** One action handler, keyed by the envelope/action name (for example `input.tap`). */
fun interface CommandHandler {
    fun handle(args: Map<String, JsonValue>): ExecutionOutcome
}

/** D70 A / D71: context passed to handlers that record the command id / envelope identity. */
data class CommandContext(
    val commandId: String,
    val sessionId: String?,
    val optionsHash: String,
    val signingKeyId: String?,
    // D71: D8 destructive gate context (disarm_persistence needs the two approval_refs).
    val approvalRefs: List<String> = emptyList(),
    val destructiveAction: String? = null,
)

/** D70 A: an action handler that also needs the command context (for the self-update marker). */
fun interface ContextCommandHandler {
    fun handle(args: Map<String, JsonValue>, context: CommandContext): ExecutionOutcome
}

/** Result of one command through the dispatcher (D52 D, D59). */
data class DispatchResult(
    val auditId: String,
    val family: CommandFamily,
    val allowed: Boolean,
    val status: String,
    val errorCode: String?,
    val durationMs: Long = 0,
    val implementation: String? = null,
    val response: Map<String, JsonValue>? = null,
)

/**
 * D52 D + D59: the single entry point for commands. Every command passes [ScopeGate];
 * nothing can bypass the gate because this is the only entry point.
 *
 * Ledger rows (D59):
 * - denied: one `command_rejected` row (`result.status: denied`, `result.error_code` =
 *   `scope_denied` / `ledger_chain_broken`);
 * - allowed: one `command_received` row (`result.status: queued`), then one
 *   `command_finished` row with `duration_ms`, `result.status` = `success` or `failed`,
 *   `result.error_code` on failure, and `after_state.implementation` when a handler ran.
 *
 * A call with no registered handler is still audited: `command_finished` reports
 * `failed` / `not_implemented`. Arguments are never stored: rows carry the D28
 * `options_hash` of the argument object only.
 */
class CommandDispatcher(
    private val ledger: AuditLedger,
    private val gate: ScopeGate,
    private val deviceId: String?,
    private val campaignId: String,
    private val actorId: String,
    private val executors: Map<String, CommandHandler> = emptyMap(),
    // D70 A: context-aware handlers (app.install needs the command id for the recovery marker).
    private val contextExecutors: Map<String, ContextCommandHandler> = emptyMap(),
) {
    /** Copy of this dispatcher with action handlers (used by the relay command path). */
    fun withExecutors(
        handlers: Map<String, CommandHandler>,
        contextHandlers: Map<String, ContextCommandHandler> = emptyMap(),
    ): CommandDispatcher =
        CommandDispatcher(ledger, gate, deviceId, campaignId, actorId, executors + handlers, contextExecutors + contextHandlers)

    fun dispatch(
        family: CommandFamily,
        action: String,
        args: Map<String, JsonValue> = emptyMap(),
        commandId: String = UUID.randomUUID().toString(),
        signingKeyId: String? = null,
        sessionId: String? = null,
        // D66: D8 destructive gate. A destructive action needs two distinct approval_refs on the envelope.
        approvalRefs: List<String> = emptyList(),
        destructiveAction: String? = null,
        // D74: transport recorded on every row this dispatch writes (relay | p2p).
        transport: String = Transport.RELAY,
    ): DispatchResult {
        val optionsHash = optionsHash(args)
        val initiator = if (sessionId != null) INITIATOR_CONTROLLER else null
        val indicator = if (sessionId != null) INDICATOR_CONTROLLER else null
        val refs = approvalRefs.filter { it.isNotEmpty() }.distinct()
        if (destructiveAction != null && refs.size < REQUIRED_APPROVAL_REFS) {
            // Rejected before any handler runs; audited without destructive_action (schema: that field
            // requires two approval_refs) and with the approval_refs the envelope actually carried.
            val row = ledger.append(
                AuditRows.build(
                    commandId = commandId,
                    deviceId = deviceId,
                    campaignId = campaignId,
                    eventType = "command_rejected",
                    action = action,
                    commandFamily = family.wire,
                    actorId = actorId,
                    status = "denied",
                    errorCode = APPROVAL_REQUIRED,
                    reason = "destructive action $action requires two distinct approval_refs",
                    optionsHash = optionsHash,
                    signingKeyId = signingKeyId,
                    sessionId = sessionId,
                    initiator = initiator,
                    indicatorLocation = indicator,
                    approvalRefs = refs,
                    transport = transport,
                    after = linkedMapOf("command" to JsonValue.Str(action)),
                ),
            )
            return DispatchResult(auditIdOf(row), family, allowed = false, status = "denied", errorCode = APPROVAL_REQUIRED)
        }
        val denial = gate.denialReason(family)
        if (denial != null) {
            val row = ledger.append(
                AuditRows.build(
                    commandId = commandId,
                    deviceId = deviceId,
                    campaignId = campaignId,
                    eventType = "command_rejected",
                    action = action,
                    commandFamily = family.wire,
                    actorId = actorId,
                    status = "denied",
                    errorCode = denial,
                    reason = "scope gate denied $action: $denial",
                    optionsHash = optionsHash,
                    signingKeyId = signingKeyId,
                    sessionId = sessionId,
                    initiator = initiator,
                    indicatorLocation = indicator,
                    approvalRefs = refs,
                    transport = transport,
                    after = linkedMapOf("command" to JsonValue.Str(action)),
                ),
            )
            return DispatchResult(auditIdOf(row), family, allowed = false, status = "denied", errorCode = denial)
        }

        ledger.append(
            AuditRows.build(
                commandId = commandId,
                deviceId = deviceId,
                campaignId = campaignId,
                eventType = "command_received",
                action = action,
                commandFamily = family.wire,
                actorId = actorId,
                status = "queued",
                optionsHash = optionsHash,
                signingKeyId = signingKeyId,
                sessionId = sessionId,
                initiator = initiator,
                indicatorLocation = indicator,
                approvalRefs = refs,
                destructiveAction = destructiveAction,
                transport = transport,
                after = linkedMapOf("command" to JsonValue.Str(action)),
            ),
        )

        val startedNs = System.nanoTime()
        val handler = executors[action]
        val contextHandler = contextExecutors[action]
        val outcome = when {
            contextHandler != null -> try {
                contextHandler.handle(
                    args,
                    CommandContext(commandId, sessionId, optionsHash, signingKeyId, refs, destructiveAction),
                )
            } catch (t: Throwable) {
                ExecutionOutcome(false, EXECUTION_FAILED, null, t.javaClass.simpleName)
            }
            handler == null -> ExecutionOutcome(false, NOT_IMPLEMENTED, null, "no handler for $action")
            else -> try {
                handler.handle(args)
            } catch (t: Throwable) {
                ExecutionOutcome(false, EXECUTION_FAILED, null, t.javaClass.simpleName)
            }
        }
        val durationMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
        val status = if (outcome.ok) "success" else "failed"
        val errorCode = if (outcome.ok) null else (outcome.errorCode ?: EXECUTION_FAILED)
        val after = LinkedHashMap<String, JsonValue>()
        outcome.implementation?.let { after["implementation"] = JsonValue.Str(it) }
        outcome.summary?.let { after["summary"] = JsonValue.Str(it) }
        outcome.after?.forEach { (k, v) -> after[k] = v }
        val finished = ledger.append(
            AuditRows.build(
                commandId = commandId,
                deviceId = deviceId,
                campaignId = campaignId,
                eventType = "command_finished",
                action = action,
                commandFamily = family.wire,
                actorId = actorId,
                status = status,
                errorCode = errorCode,
                optionsHash = optionsHash,
                signingKeyId = signingKeyId,
                sessionId = sessionId,
                initiator = initiator,
                indicatorLocation = indicator,
                approvalRefs = refs,
                destructiveAction = destructiveAction,
                transport = transport,
                after = if (after.isEmpty()) null else after,
                extra = mapOf("duration_ms" to JsonValue.Num(durationMs.toDouble())),
            ),
        )
        return DispatchResult(
            auditId = auditIdOf(finished),
            family = family,
            allowed = true,
            status = status,
            errorCode = errorCode,
            durationMs = durationMs,
            implementation = outcome.implementation,
            response = outcome.response,
        )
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
        const val EXECUTION_FAILED = "execution_failed"
        const val APPROVAL_REQUIRED = "approval_required"
        const val REQUIRED_APPROVAL_REFS = 2
        const val INITIATOR_CONTROLLER = "controller"
        const val INDICATOR_CONTROLLER = "controller"
    }
}
