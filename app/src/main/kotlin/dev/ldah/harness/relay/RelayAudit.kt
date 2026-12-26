package dev.ldah.harness.relay

import dev.ldah.harness.audit.AuditLedger
import dev.ldah.harness.audit.AuditRows
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import java.security.MessageDigest
import java.util.UUID

/**
 * D55 B/C: audit rows for the relay channel and the ADB tunnel.
 *
 * - `command_rejected`: an unsigned, wrongly signed, malformed, expired, unknown or
 *   scope-denied relay command. Arguments are never stored.
 * - `adb_tunnel_opened` / `adb_tunnel_closed`: a tunnel is a session (D21). Rows carry
 *   `session_id`, `options_hash` (D28), `initiator` and `indicator_location` (controller),
 *   and `signing_key_id` of the relay key that signed the command.
 */
class RelayAudit(
    private val ledger: AuditLedger,
    private val deviceId: String?,
    private val campaignId: String,
    private val actorId: String,
) {
    /** D28 `options_hash` of the tunnel options object `{args:["connect","127.0.0.1:<port>"],scrcpy_server_version:"none"}`. */
    fun optionsHash(devicePort: Int): String {
        val options = JsonValue.Obj(
            mapOf(
                "args" to JsonValue.Arr(
                    listOf(JsonValue.Str("connect"), JsonValue.Str("127.0.0.1:$devicePort")),
                ),
                "scrcpy_server_version" to JsonValue.Str(SCRCPY_SERVER_VERSION),
            ),
        )
        val canonical = Rfc8785.toUtf8(options)
        return MessageDigest.getInstance("SHA-256").digest(canonical).joinToString("") { "%02x".format(it) }
    }

    fun commandRejected(
        commandId: String?,
        command: String?,
        errorCode: String,
        reason: String,
        signingKeyId: String? = null,
    ): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = commandId?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString(),
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "command_rejected",
            action = "relay.command_verify",
            commandFamily = "validation",
            actorId = actorId,
            status = "denied",
            errorCode = errorCode,
            reason = reason,
            signingKeyId = signingKeyId,
            after = linkedMapOf(
                "command" to JsonValue.Str(command ?: "unknown"),
                "reason" to JsonValue.Str(reason),
            ),
        ),
    )

    /** D28 scrcpy-server options hash: `{args:[...], scrcpy_server_version}` from the observed argv. */
    fun scrcpyOptionsHash(args: List<String>, version: String): String {
        val options = JsonValue.Obj(
            mapOf(
                "args" to JsonValue.Arr(args.map { JsonValue.Str(it) }),
                "scrcpy_server_version" to JsonValue.Str(version),
            ),
        )
        val canonical = Rfc8785.toUtf8(options)
        return MessageDigest.getInstance("SHA-256").digest(canonical).joinToString("") { "%02x".format(it) }
    }

    /** D58: `scrcpy_server_started` row. One per tunnel session, with the D28 scrcpy options hash. */
    fun scrcpyServerStarted(
        command: VerifiedCommand,
        optionsHash: String,
        observation: Map<String, JsonValue>,
    ): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = command.commandId,
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "scrcpy_server_started",
            action = "scrcpy.server.start",
            commandFamily = "screen",
            actorId = actorId,
            status = "success",
            optionsHash = optionsHash,
            signingKeyId = command.signingKeyId,
            sessionId = command.sessionId,
            initiator = INITIATOR_CONTROLLER,
            indicatorLocation = INDICATOR_CONTROLLER,
            after = observation,
        ),
    )

    /** D58: `scrcpy_server_stopped` row. One per tunnel session, reason `process_gone` or the tunnel close reason. */
    fun scrcpyServerStopped(
        command: VerifiedCommand,
        optionsHash: String,
        observation: Map<String, JsonValue>,
        reason: String,
    ): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = command.commandId,
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "scrcpy_server_stopped",
            action = "scrcpy.server.stop",
            commandFamily = "screen",
            actorId = actorId,
            status = "success",
            reason = reason,
            optionsHash = optionsHash,
            signingKeyId = command.signingKeyId,
            sessionId = command.sessionId,
            initiator = INITIATOR_CONTROLLER,
            indicatorLocation = INDICATOR_CONTROLLER,
            after = observation,
        ),
    )

    /** D61: controller stream session opened. Remote-initiated: indicator stays in the controller. */
    fun sessionStarted(command: VerifiedCommand): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = command.commandId,
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "session_started",
            action = "session.start",
            commandFamily = "session",
            actorId = actorId,
            status = "success",
            optionsHash = command.optionsHash,
            signingKeyId = command.signingKeyId,
            sessionId = command.sessionId,
            initiator = INITIATOR_CONTROLLER,
            indicatorLocation = INDICATOR_CONTROLLER,
            after = linkedMapOf(
                "stream" to JsonValue.Str("ws_scrcpy"),
                "remote_initiated" to JsonValue.Bool(true),
            ),
        ),
    )

    /** D61: controller stream session closed. */
    fun sessionEnded(command: VerifiedCommand, reason: String): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = command.commandId,
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "session_ended",
            action = "session.end",
            commandFamily = "session",
            actorId = actorId,
            status = "success",
            optionsHash = command.optionsHash,
            reason = reason,
            signingKeyId = command.signingKeyId,
            sessionId = command.sessionId,
            initiator = INITIATOR_CONTROLLER,
            indicatorLocation = INDICATOR_CONTROLLER,
            after = linkedMapOf("reason" to JsonValue.Str(reason)),
        ),
    )

    /**
     * D62: `session_ended` written by the harness when the relay channel or tunnel is gone
     * (reason `device_disconnected`), so the session does not stay open in the ledger.
     * `signing_key_id` is the relay key that signed the `session.start` command.
     */
    fun sessionEndedLocal(startCommand: VerifiedCommand, reason: String): JsonValue.Obj {
        val params = JsonValue.Obj(mapOf("reason" to JsonValue.Str(reason)))
        val hash = MessageDigest.getInstance("SHA-256").digest(Rfc8785.toUtf8(params)).joinToString("") { "%02x".format(it) }
        return ledger.append(
            AuditRows.build(
                commandId = UUID.randomUUID().toString(),
                deviceId = deviceId,
                campaignId = campaignId,
                eventType = "session_ended",
                action = "session.end",
                commandFamily = "session",
                actorId = actorId,
                status = "success",
                reason = reason,
                optionsHash = hash,
                signingKeyId = startCommand.signingKeyId,
                sessionId = startCommand.sessionId,
                initiator = INITIATOR_CONTROLLER,
                indicatorLocation = INDICATOR_CONTROLLER,
                after = linkedMapOf(
                    "reason" to JsonValue.Str(reason),
                    "closed_by" to JsonValue.Str("harness"),
                ),
            ),
        )
    }

    fun tunnelOpened(command: VerifiedCommand, devicePort: Int): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = command.commandId,
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "adb_tunnel_opened",
            action = "adb.tunnel.open",
            commandFamily = "session",
            actorId = actorId,
            status = "success",
            optionsHash = command.optionsHash,
            signingKeyId = command.signingKeyId,
            sessionId = command.sessionId,
            initiator = INITIATOR_CONTROLLER,
            indicatorLocation = INDICATOR_CONTROLLER,
            after = linkedMapOf(
                "device_port" to JsonValue.Num(devicePort.toDouble()),
                "direction" to JsonValue.Str("device_to_relay"),
            ),
        ),
    )

    fun tunnelClosed(
        command: VerifiedCommand,
        reason: String,
        bytesToDevice: Long,
        bytesToRelay: Long,
        status: String = "success",
        errorCode: String? = null,
    ): JsonValue.Obj = ledger.append(
        AuditRows.build(
            commandId = command.commandId,
            deviceId = deviceId,
            campaignId = campaignId,
            eventType = "adb_tunnel_closed",
            action = "adb.tunnel.close",
            commandFamily = "session",
            actorId = actorId,
            status = status,
            errorCode = errorCode,
            optionsHash = command.optionsHash,
            reason = reason,
            signingKeyId = command.signingKeyId,
            sessionId = command.sessionId,
            initiator = INITIATOR_CONTROLLER,
            indicatorLocation = INDICATOR_CONTROLLER,
            after = linkedMapOf(
                "reason" to JsonValue.Str(reason),
                "bytes_to_device" to JsonValue.Num(bytesToDevice.toDouble()),
                "bytes_to_relay" to JsonValue.Num(bytesToRelay.toDouble()),
            ),
        ),
    )

    companion object {
        /** D28 tunnel options object version sentinel: Slice 8 has no scrcpy-server yet (D55 C). */
        const val SCRCPY_SERVER_VERSION = "none"
        const val INITIATOR_CONTROLLER = "controller"
        const val INDICATOR_CONTROLLER = "controller"
    }
}
