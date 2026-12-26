package dev.ldah.harness.relay

import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import dev.ldah.harness.commands.CommandDispatcher
import dev.ldah.harness.scope.CommandFamily
import dev.ldah.harness.transport.EnvelopeSink
import dev.ldah.harness.transport.Transport

/**
 * D74 (Slice 17): transport-neutral command handling, extracted from [RelayClient].
 *
 * The relay channel and the P2P data channel both call [handleCommand] with a wire message
 * `{"type":"command","envelope":{...},"signature":"..."}` and a sink for JSON control text
 * (`command_result`). Envelope verification (pinned relay key for relay, enrolled seat key
 * for p2p), command families, seat/approval checks, block budget, indicator and the ledger
 * are the same code for both transports; the only difference is the `transport` value
 * (`relay` | `p2p`) recorded on envelopes and rows.
 */
class EnvelopeCommands(
    private val devicePort: Int,
    private val info: RelayClient.RegisterInfo,
    private val audit: RelayAudit,
    private val tunnel: RelayTunnel,
    private val dispatcher: CommandDispatcher,
    private val sessionGate: () -> String?,
    private val log: (String) -> Unit,
    private val campaignHooks: CampaignHooks?,
    private val transportId: String,
    private val publicKey: () -> Ed25519PublicKey,
) {
    /** D61: controller stream sessions opened on this transport (session id -> signed session.start command). */
    private val activeSessions = java.util.Collections.synchronizedMap(HashMap<String, VerifiedCommand>())

    /** D62: ends every controller session still open when the transport is gone. */
    fun endActiveSessionsLocally(reason: String) {
        val ids = synchronized(activeSessions) { activeSessions.keys.toList() }
        for (id in ids) {
            val start = activeSessions.remove(id) ?: continue
            runCatching { audit.sessionEndedLocal(start, reason) }
                .onSuccess { log("LDAH_SESSION_ENDED session=$id reason=$reason source=harness") }
                .onFailure { log("LDAH_SESSION_END_FAILED session=$id error=${it.javaClass.simpleName}") }
        }
    }

    fun handleCommand(sink: EnvelopeSink, message: JsonValue.Obj) {
        when (val check = CommandEnvelopeVerifier.verify(
            message, publicKey(), info.deviceId, expectedTransport = transportId,
        )) {
            is EnvelopeCheck.Rejected -> {
                audit.commandRejected(
                    check.commandId, check.command, check.errorCode, check.reason, check.signingKeyId,
                    transport = transportId,
                )
                log("LDAH_COMMAND_REJECTED error=${check.errorCode} command=${check.command ?: "unknown"} reason=${check.reason}")
                sendCommandResult(
                    sink,
                    envelopeText(message, "command_id"),
                    envelopeText(message, "session_id"),
                    "denied",
                    check.errorCode,
                )
            }
            is EnvelopeCheck.Valid -> {
                val command = check.command
                when {
                    command.command == "tunnel.open" || command.command == "tunnel.close" -> {
                        if (command.optionsHash != audit.optionsHash(devicePort)) {
                            reject(
                                sink, command.commandId, command.sessionId, command.command,
                                "options_hash_mismatch", "options_hash does not match the tunnel options object",
                                command.signingKeyId,
                            )
                            return
                        }
                        handleTunnelCommand(sink, command)
                    }
                    // D59: the input family is our own command, relay -> harness -> Accessibility / input.
                    command.command in InputCommandNames || command.command.startsWith("input.") ->
                        handleInputCommand(sink, command)
                    // D61: controller stream sessions and relay-observed scrcpy-server rows.
                    command.command == "session.start" -> handleSessionStart(sink, command)
                    command.command == "session.end" -> handleSessionEnd(sink, command)
                    command.command == "scrcpy.server.started" || command.command == "scrcpy.server.stopped" ->
                        handleScrcpyObservation(sink, command)
                    // D63: device state and app management through the UID-2000 shell.
                    command.command in DeviceCommandFamilies ->
                        handleDeviceCommand(sink, command, DeviceCommandFamilies.getValue(command.command))
                    // D71: persistence layer commands (privileges, keepalive, guard, disarm).
                    command.command in PersistenceCommandNames ->
                        handleDispatch(sink, command, CommandFamily.PERSISTENCE)
                    // D66: approval events from the relay (approval family).
                    command.command in ApprovalCommandNames -> handleApprovalCommand(sink, command)
                    // D68: campaign hold/resume/ended and the D13 release challenge (campaign family).
                    command.commandFamily == "campaign" -> handleCampaignCommand(sink, command)
                    else -> reject(
                        sink, command.commandId, command.sessionId, command.command,
                        "unknown_command", "command is not supported by this harness", command.signingKeyId,
                    )
                }
            }
        }
    }

    private fun handleTunnelCommand(sink: EnvelopeSink, command: VerifiedCommand) {
        when (command.command) {
            "tunnel.open" -> {
                // command_result ok goes out before the device pump starts, so the relay
                // has marked the tunnel active before any binary frame arrives.
                when (val result = tunnel.open(command) {
                    sendCommandResult(sink, command.commandId, command.sessionId, "ok", null)
                }) {
                    is RelayTunnel.OpenResult.Opened -> Unit
                    is RelayTunnel.OpenResult.Denied -> reject(
                        sink, command.commandId, command.sessionId, command.command,
                        result.errorCode, result.reason, command.signingKeyId,
                    )
                }
            }
            "tunnel.close" -> {
                tunnel.closeFromRelay(command)
                sendCommandResult(sink, command.commandId, command.sessionId, "ok", null)
            }
        }
    }

    /** D61: verified `session.start` -> scope gate -> `session_started` row (controller initiator). */
    private fun handleSessionStart(sink: EnvelopeSink, command: VerifiedCommand) {
        if (command.optionsHash != dispatcher.optionsHash(command.params.fields)) {
            reject(
                sink, command.commandId, command.sessionId, command.command,
                "options_hash_mismatch", "options_hash does not match the argument object",
                command.signingKeyId,
            )
            return
        }
        val denial = sessionGate()
        if (denial != null) {
            reject(
                sink, command.commandId, command.sessionId, command.command,
                denial, "controller session denied by scope gate: $denial", command.signingKeyId,
            )
            return
        }
        activeSessions[command.sessionId] = command
        audit.sessionStarted(command)
        log("LDAH_SESSION_STARTED session=${command.sessionId} command_id=${command.commandId}")
        sendCommandResult(sink, command.commandId, command.sessionId, "ok", null)
    }

    /** D61: verified `session.end` -> `session_ended` row; the session must be open. */
    private fun handleSessionEnd(sink: EnvelopeSink, command: VerifiedCommand) {
        if (command.optionsHash != dispatcher.optionsHash(command.params.fields)) {
            reject(
                sink, command.commandId, command.sessionId, command.command,
                "options_hash_mismatch", "options_hash does not match the argument object",
                command.signingKeyId,
            )
            return
        }
        if (activeSessions.remove(command.sessionId) == null) {
            reject(
                sink, command.commandId, command.sessionId, command.command,
                "session_not_active", "no controller session with this session_id is open",
                command.signingKeyId,
            )
            return
        }
        val reason = (command.params.fields["reason"] as? JsonValue.Str)?.value
            ?.takeIf { it in SESSION_END_REASONS } ?: "controller_closed"
        audit.sessionEnded(command, reason)
        log("LDAH_SESSION_ENDED session=${command.sessionId} reason=$reason")
        sendCommandResult(sink, command.commandId, command.sessionId, "ok", null)
    }

    /**
     * D60/D61: the relay (controller side) observed scrcpy-server through its own ADB view of
     * the device. The harness records the row; the envelope carries the D28 scrcpy options hash.
     */
    private fun handleScrcpyObservation(sink: EnvelopeSink, command: VerifiedCommand) {
        val params = command.params.fields
        val observation = LinkedHashMap<String, JsonValue>()
        (params["pid"] as? JsonValue.Num)?.let { observation["pid"] = it }
        (params["user"] as? JsonValue.Str)?.let { observation["user"] = it }
        (params["comm"] as? JsonValue.Str)?.let { observation["comm"] = it }
        (params["version"] as? JsonValue.Str)?.let { observation["scrcpy_server_version"] = it }
        observation["matched"] = JsonValue.Str(ScrcpyServerWatcher.MARKER)
        if (command.command == "scrcpy.server.started") {
            audit.scrcpyServerStarted(command, command.optionsHash, observation)
            log("LDAH_SCRCPY_SERVER_STARTED session=${command.sessionId} source=relay pid=${params["pid"] ?: ""} version=${params["version"] ?: ""}")
        } else {
            val reason = (params["reason"] as? JsonValue.Str)?.value ?: "process_gone"
            audit.scrcpyServerStopped(command, command.optionsHash, observation, reason)
            log("LDAH_SCRCPY_SERVER_STOPPED session=${command.sessionId} source=relay reason=$reason")
        }
        sendCommandResult(sink, command.commandId, command.sessionId, "ok", null)
    }

    /** D59: verified input command -> CommandDispatcher (scope gate) -> result. */
    private fun handleInputCommand(sink: EnvelopeSink, command: VerifiedCommand) {
        val family = CommandFamily.fromWire(command.commandFamily)
        if (family != CommandFamily.INPUT_AUTOMATION) {
            reject(
                sink, command.commandId, command.sessionId, command.command,
                "unsupported_family", "command_family must be input_automation for input commands",
                command.signingKeyId,
            )
            return
        }
        handleDispatch(sink, command, CommandFamily.INPUT_AUTOMATION)
    }

    /** D63: verified `state.get`, `app.list`, `app.action` or `perm.action` command. */
    private fun handleDeviceCommand(sink: EnvelopeSink, command: VerifiedCommand, expected: CommandFamily) {
        val family = CommandFamily.fromWire(command.commandFamily)
        if (family != expected) {
            reject(
                sink, command.commandId, command.sessionId, command.command,
                "unsupported_family", "command_family must be ${expected.wire} for ${command.command}",
                command.signingKeyId,
            )
            return
        }
        handleDispatch(sink, command, expected)
    }

    /** D59/D63: options_hash check, scope gate via CommandDispatcher, result with optional data. */
    private fun handleDispatch(sink: EnvelopeSink, command: VerifiedCommand, family: CommandFamily) {
        val args = command.params.fields
        if (command.optionsHash != dispatcher.optionsHash(args)) {
            reject(
                sink, command.commandId, command.sessionId, command.command,
                "options_hash_mismatch", "options_hash does not match the argument object",
                command.signingKeyId,
            )
            return
        }
        val result = dispatcher.dispatch(
            family = family,
            action = command.command,
            args = args,
            commandId = command.commandId,
            signingKeyId = command.signingKeyId,
            sessionId = command.sessionId,
            approvalRefs = command.approvalRefs,
            destructiveAction = DestructiveActions[command.command],
            transport = command.transport,
        )
        val status = if (result.status == "success") "ok" else result.status
        log(
            "LDAH_COMMAND_FINISHED command_id=${command.commandId} command=${command.command} status=$status " +
                "error_code=${result.errorCode ?: ""} duration_ms=${result.durationMs} " +
                "implementation=${result.implementation ?: ""}",
        )
        sendCommandResult(
            sink,
            command.commandId,
            command.sessionId,
            status,
            result.errorCode,
            durationMs = result.durationMs,
            implementation = result.implementation,
            data = result.response,
        )
    }

    /**
     * D66 B: `approval.requested`, `approval.granted`, `approval.denied` (family approval).
     * The options hash covers the params object; rows are written with actor operator/approver.
     */
    private fun handleApprovalCommand(sink: EnvelopeSink, command: VerifiedCommand) {
        if (command.commandFamily != "approval") {
            reject(
                sink, command.commandId, command.sessionId, command.command,
                "unsupported_family", "command_family must be approval for ${command.command}",
                command.signingKeyId,
            )
            return
        }
        if (command.optionsHash != dispatcher.optionsHash(command.params.fields)) {
            reject(
                sink, command.commandId, command.sessionId, command.command,
                "options_hash_mismatch", "options_hash does not match the argument object",
                command.signingKeyId,
            )
            return
        }
        when (command.command) {
            "approval.requested" -> {
                audit.approvalRequested(command)
                log(
                    "LDAH_APPROVAL_REQUESTED approval_id=${(command.params.fields["approval_id"] as? JsonValue.Str)?.value ?: ""} " +
                        "command_id=${command.commandId}",
                )
            }
            "approval.granted" -> {
                audit.approvalDecided(command, denied = false)
                log(
                    "LDAH_APPROVAL_GRANTED approval_id=${(command.params.fields["approval_id"] as? JsonValue.Str)?.value ?: ""} " +
                        "approver=${(command.params.fields["approver_id"] as? JsonValue.Str)?.value ?: ""}",
                )
            }
            "approval.denied" -> {
                audit.approvalDecided(command, denied = true)
                log(
                    "LDAH_APPROVAL_DENIED approval_id=${(command.params.fields["approval_id"] as? JsonValue.Str)?.value ?: ""} " +
                        "approver=${(command.params.fields["approver_id"] as? JsonValue.Str)?.value ?: ""}",
                )
            }
        }
        sendCommandResult(sink, command.commandId, command.sessionId, "ok", null)
    }

    /**
     * D68: campaign family commands. `campaign.hold` / `campaign.resume` / `campaign.ended`
     * and `release.challenge` (two approval_refs, hash + expiry only).
     */
    private fun handleCampaignCommand(sink: EnvelopeSink, command: VerifiedCommand) {
        if (command.optionsHash != dispatcher.optionsHash(command.params.fields)) {
            reject(
                sink, command.commandId, command.sessionId, command.command,
                "options_hash_mismatch", "options_hash does not match the argument object",
                command.signingKeyId,
            )
            return
        }
        val hooks = campaignHooks
        val error: String? = when (command.command) {
            "campaign.hold" -> if (hooks == null) "unknown_command" else hooks.hold(command)
            "campaign.resume" -> if (hooks == null) "unknown_command" else hooks.resume(command)
            "campaign.ended" -> if (hooks == null) "unknown_command" else hooks.ended(command)
            "release.challenge" -> when {
                hooks == null -> "unknown_command"
                command.approvalRefs.filter { it.isNotEmpty() }.distinct().size < 2 -> "approval_required"
                else -> hooks.releaseChallenge(command)
            }
            else -> "unknown_command"
        }
        if (error != null) {
            reject(
                sink, command.commandId, command.sessionId, command.command,
                error, "campaign command rejected: $error", command.signingKeyId,
            )
            return
        }
        sendCommandResult(sink, command.commandId, command.sessionId, "ok", null)
    }

    /** D68: ends every open controller session on this channel (hold / ended / release). */
    fun endSessionsLocally(reason: String) {
        endActiveSessionsLocally(reason)
    }

    private fun reject(
        sink: EnvelopeSink,
        commandId: String,
        sessionId: String,
        command: String,
        errorCode: String,
        reason: String,
        signingKeyId: String?,
    ) {
        audit.commandRejected(commandId, command, errorCode, reason, signingKeyId, transport = transportId)
        log("LDAH_COMMAND_REJECTED error=$errorCode command=$command reason=$reason")
        sendCommandResult(sink, commandId, sessionId, "denied", errorCode)
    }

    private fun envelopeText(message: JsonValue.Obj, key: String): String {
        val envelope = message.fields["envelope"] as? JsonValue.Obj ?: return ""
        return (envelope.fields[key] as? JsonValue.Str)?.value ?: ""
    }

    private fun sendCommandResult(
        sink: EnvelopeSink,
        commandId: String,
        sessionId: String,
        status: String,
        errorCode: String?,
        durationMs: Long? = null,
        implementation: String? = null,
        data: Map<String, JsonValue>? = null,
    ) {
        val result = LinkedHashMap<String, JsonValue>()
        result["type"] = JsonValue.Str("command_result")
        result["command_id"] = JsonValue.Str(commandId)
        result["session_id"] = JsonValue.Str(sessionId)
        result["status"] = JsonValue.Str(status)
        result["error_code"] = errorCode?.let { JsonValue.Str(it) } ?: JsonValue.Null
        result["duration_ms"] = durationMs?.let { JsonValue.Num(it.toDouble()) } ?: JsonValue.Null
        result["implementation"] = implementation?.let { JsonValue.Str(it) } ?: JsonValue.Null
        result["data"] = data?.let { JsonValue.Obj(it) } ?: JsonValue.Null
        sink.sendJson(Rfc8785.canonicalize(JsonValue.Obj(result)))
    }


    /** D70 A: sends a result recovered after a self-update process restart on this transport. */
    fun sendRecovered(sink: EnvelopeSink, recovered: RecoveredResult) {
        sendCommandResult(
            sink,
            recovered.commandId,
            recovered.sessionId,
            recovered.status,
            recovered.errorCode,
            recovered.durationMs,
            recovered.implementation,
            recovered.data,
        )
    }

    companion object {
        private val InputCommandNames = setOf("input.tap", "input.swipe", "input.key")
        private val DeviceCommandFamilies = mapOf(
            "state.get" to CommandFamily.STATE_INVENTORY,
            "app.list" to CommandFamily.APP_MANAGEMENT,
            "app.action" to CommandFamily.APP_MANAGEMENT,
            "perm.action" to CommandFamily.APP_MANAGEMENT,
            "app.uninstall" to CommandFamily.APP_MANAGEMENT,
            "app.install" to CommandFamily.APP_MANAGEMENT,
            "app.display_mode" to CommandFamily.APP_MANAGEMENT,
        )
        private val PersistenceCommandNames = setOf(
            "persistence.privileges",
            "persistence.keepalive",
            "persistence.guard",
            "persistence.disarm",
            "persistence.admin_off",
        )
        private val ApprovalCommandNames = setOf("approval.requested", "approval.granted", "approval.denied")
        private val DestructiveActions = mapOf(
            "app.uninstall" to RelayAudit.DESTRUCTIVE_UNINSTALL,
            "persistence.disarm" to RelayAudit.DESTRUCTIVE_DISARM,
        )
        private val SESSION_END_REASONS = setOf("controller_closed", "session_timeout", "device_disconnected")
    }
}
