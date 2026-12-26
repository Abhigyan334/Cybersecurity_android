package dev.ldah.harness.relay

import dev.ldah.harness.audit.AuditRows
import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import dev.ldah.harness.commands.CommandDispatcher
import dev.ldah.harness.scope.CommandFamily
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLSocket

/**
 * D70 A / D24: result of a self-update command recovered after the process restart. It is
 * sent to the relay as a normal `command_result` once the channel is registered again.
 */
data class RecoveredResult(
    val commandId: String,
    val sessionId: String,
    val status: String,
    val errorCode: String?,
    val durationMs: Long?,
    val implementation: String?,
    val data: Map<String, JsonValue>?,
)

/** D68: campaign lifecycle and release challenge hooks implemented by the campaign controller. */
interface CampaignHooks {
    fun hold(command: VerifiedCommand): String?
    fun resume(command: VerifiedCommand): String?
    fun ended(command: VerifiedCommand): String?
    fun releaseChallenge(command: VerifiedCommand): String?
    fun scheduleEndsAt(endsAtMs: Long)
}

/**
 * D55 B: harness -> relay channel.
 *
 * - wss with SPKI pinning; the harness registers with device_id, asset tag, class, campaign.
 * - Heartbeat every [RelayConfig.heartbeatMs]; a lost connection (EOF, write error, heartbeat
 *   timeout, server close) closes the channel and reconnects with exponential backoff.
 * - Every relay command is verified against the pinned relay Ed25519 public key. Unsigned or
 *   wrongly signed commands are rejected and write a `command_rejected` audit row.
 */
class RelayClient(
    private val config: RelayConfig,
    private val publicKey: Ed25519PublicKey,
    private val info: RegisterInfo,
    private val audit: RelayAudit,
    private val tunnel: RelayTunnel,
    private val dispatcher: CommandDispatcher,
    private val sessionGate: () -> String? = { null },
    private val log: (String) -> Unit,
    // D68: campaign hold/resume/ended and the D13 release challenge.
    private val campaignHooks: CampaignHooks? = null,
    // D70 A: results recovered from a pending self-update marker, sent after registration.
    private val recoveredResults: List<RecoveredResult> = emptyList(),
) {
    data class RegisterInfo(
        val deviceId: String,
        val assetTag: String,
        val deviceClass: String,
        val campaignId: String,
        val displayWidth: Int = 0,
        val displayHeight: Int = 0,
    )

    private inner class Session(val socket: SSLSocket, val ws: WebSocketClient) {
        @Volatile
        var closed = false
        val heartbeatsSent = java.util.concurrent.atomic.AtomicInteger(0)
        val heartbeatAcks = java.util.concurrent.atomic.AtomicInteger(0)

        fun close() {
            closed = true
            runCatching { ws.sendClose() }
            runCatching { socket.close() }
        }
    }

    @Volatile
    private var session: Session? = null

    /** D71 B: true while the channel is registered (the keep-alive watchdog polls this). */
    @Volatile
    var registered: Boolean = false
        private set

    /** D61: controller stream sessions opened on this channel (session id -> signed session.start command). */
    private val activeSessions = java.util.Collections.synchronizedMap(HashMap<String, VerifiedCommand>())

    fun sendBinary(data: ByteArray) {
        val s = session ?: return
        if (!s.closed) runCatching { s.ws.sendBinary(data) }
    }

    fun sendText(text: String) {
        val s = session ?: return
        if (!s.closed) runCatching { s.ws.sendText(text) }
    }

    /** Runs until the thread is interrupted: connect, register, serve, reconnect with backoff. */
    fun runForever() {
        var backoffMs = INITIAL_BACKOFF_MS
        while (!Thread.currentThread().isInterrupted) {
            var registered = false
            try {
                log("LDAH_RELAY_CONNECTING endpoint=${config.endpoint}")
                val opened = openSession()
                session = opened
                try {
                    registered = serve(opened)
                } finally {
                    session = null
                    this.registered = false
                    opened.close()
                    tunnel.closeAll("relay_disconnected")
                    // D62: a lost channel must not leave a controller session open in the ledger.
                    endActiveSessionsLocally("device_disconnected")
                }
            } catch (t: Throwable) {
                log("LDAH_RELAY_DISCONNECTED reason=${t.javaClass.simpleName} detail=${t.message ?: ""}")
            }
            if (registered) backoffMs = INITIAL_BACKOFF_MS
            log("LDAH_RELAY_RECONNECT delay_ms=$backoffMs")
            try {
                Thread.sleep(backoffMs)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    private fun openSession(): Session {
        val socket = PinnedTls.connect(config)
        val ws = WebSocketClient(WebSocketClient.buffered(socket.inputStream), socket.outputStream)
        try {
            ws.handshake(config.host(), config.port(), config.path())
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
        log("LDAH_RELAY_CONNECTED endpoint=${config.endpoint} pin_ok=true")
        return Session(socket, ws)
    }

    private fun serve(current: Session): Boolean {
        var registered = false
        current.socket.soTimeout = (config.heartbeatMs * 3).toInt().coerceAtLeast(3_000)
        val heartbeat = Thread({
            while (!current.closed) {
                try {
                    Thread.sleep(config.heartbeatMs)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                if (current.closed) return@Thread
                val beat = JsonValue.Obj(
                    mapOf(
                        "type" to JsonValue.Str("heartbeat"),
                        "ts" to JsonValue.Str(AuditRows.nowIso()),
                    ),
                )
                val sent = runCatching { current.ws.sendText(Rfc8785.canonicalize(beat)) }
                if (sent.isSuccess) {
                    current.heartbeatsSent.incrementAndGet()
                } else {
                    log("LDAH_HEARTBEAT_SEND_FAILED error=${sent.exceptionOrNull()?.javaClass?.simpleName}")
                }
            }
        }, "ldah-relay-heartbeat").apply { isDaemon = true }
        heartbeat.start()
        try {
            current.ws.sendText(registerMessage())
            log(
                "LDAH_RELAY_REGISTER_SENT device_id=${info.deviceId} asset_tag=${info.assetTag} " +
                    "device_class=${info.deviceClass} campaign=${info.campaignId}",
            )
            while (true) {
                val message = try {
                    current.ws.readMessage()
                } catch (t: SocketTimeoutException) {
                    log("LDAH_RELAY_DISCONNECTED reason=heartbeat_timeout ${heartbeatCounters(current)}")
                    return registered
                } catch (t: IOException) {
                    log(
                        "LDAH_RELAY_DISCONNECTED reason=${t.javaClass.simpleName} detail=${t.message ?: ""} " +
                            heartbeatCounters(current),
                    )
                    return registered
                }
                when (message) {
                    WebSocketClient.Message.Closed -> {
                        log("LDAH_RELAY_DISCONNECTED reason=server_closed ${heartbeatCounters(current)}")
                        return registered
                    }
                    is WebSocketClient.Message.Binary -> tunnel.onRelayBinary(message.data)
                    is WebSocketClient.Message.Text -> {
                        val obj = runCatching { JsonParser.parse(message.text) as? JsonValue.Obj }.getOrNull()
                        if (obj == null) {
                            log("LDAH_RELAY_BAD_MESSAGE")
                        } else {
                            registered = onText(current, obj, registered)
                        }
                    }
                }
            }
        } finally {
            current.closed = true
            heartbeat.interrupt()
        }
    }

    private fun heartbeatCounters(current: Session): String =
        "heartbeats_sent=${current.heartbeatsSent.get()} heartbeat_acks=${current.heartbeatAcks.get()}"

    private fun registerMessage(): String {
        val fields = linkedMapOf<String, JsonValue>(
            "type" to JsonValue.Str("register"),
            "protocol" to JsonValue.Num(PROTOCOL_VERSION.toDouble()),
            "device_id" to JsonValue.Str(info.deviceId),
            "asset_tag" to JsonValue.Str(info.assetTag),
            "device_class" to JsonValue.Str(info.deviceClass),
            "campaign_id" to JsonValue.Str(info.campaignId),
        )
        // D61: display size (w, h) lets the controller map a touch on the video to device pixels.
        if (info.displayWidth > 0 && info.displayHeight > 0) {
            fields["display"] = JsonValue.Obj(
                linkedMapOf(
                    "w" to JsonValue.Num(info.displayWidth.toDouble()),
                    "h" to JsonValue.Num(info.displayHeight.toDouble()),
                ),
            )
        }
        return Rfc8785.canonicalize(JsonValue.Obj(fields))
    }

    private fun onText(current: Session, message: JsonValue.Obj, registered: Boolean): Boolean {
        val type = (message.fields["type"] as? JsonValue.Str)?.value ?: return registered
        return when (type) {
            "registered" -> {
                this.registered = true
                log(
                    "LDAH_RELAY_REGISTERED device_id=${info.deviceId} asset_tag=${info.assetTag} " +
                        "device_class=${info.deviceClass} campaign=${info.campaignId}",
                )
                // D68 A: campaign.ends_at in relay time; block families at the deadline.
                val endsAt = (message.fields["campaign_ends_at"] as? JsonValue.Str)?.value
                val endsAtMs = endsAt?.let { IsoTime.parseMillis(it) }
                if (endsAtMs != null && endsAtMs > 0) {
                    log("LDAH_CAMPAIGN_DEADLINE_RECEIVED ends_at=$endsAt")
                    campaignHooks?.scheduleEndsAt(endsAtMs)
                }
                // D70 A: report an install result recovered after a self-update process restart.
                for (recovered in recoveredResults) {
                    log(
                        "LDAH_COMMAND_RESULT_REPLAY command_id=${recovered.commandId} " +
                            "status=${recovered.status} recovered=true",
                    )
                    sendCommandResult(
                        current,
                        recovered.commandId,
                        recovered.sessionId,
                        recovered.status,
                        recovered.errorCode,
                        recovered.durationMs,
                        recovered.implementation,
                        recovered.data,
                    )
                }
                true
            }
            "heartbeat_ack" -> {
                current.heartbeatAcks.incrementAndGet()
                registered
            }
            "register_rejected" -> {
                val code = (message.fields["error_code"] as? JsonValue.Str)?.value ?: "unknown"
                log("LDAH_RELAY_REGISTER_REJECTED error_code=$code")
                current.close()
                registered
            }
            "command" -> {
                handleCommand(current, message)
                registered
            }
            else -> registered
        }
    }

    private fun handleCommand(current: Session, message: JsonValue.Obj) {
        when (val check = CommandEnvelopeVerifier.verify(message, publicKey, info.deviceId)) {
            is EnvelopeCheck.Rejected -> {
                audit.commandRejected(check.commandId, check.command, check.errorCode, check.reason, check.signingKeyId)
                log("LDAH_COMMAND_REJECTED error=${check.errorCode} command=${check.command ?: "unknown"} reason=${check.reason}")
                sendCommandResult(
                    current,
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
                        if (command.optionsHash != audit.optionsHash(config.devicePort)) {
                            reject(
                                current, command.commandId, command.sessionId, command.command,
                                "options_hash_mismatch", "options_hash does not match the tunnel options object",
                                command.signingKeyId,
                            )
                            return
                        }
                        handleTunnelCommand(current, command)
                    }
                    // D59: the input family is our own command, relay -> harness -> Accessibility / input.
                    command.command in InputCommandNames || command.command.startsWith("input.") ->
                        handleInputCommand(current, command)
                    // D61: controller stream sessions and relay-observed scrcpy-server rows.
                    command.command == "session.start" -> handleSessionStart(current, command)
                    command.command == "session.end" -> handleSessionEnd(current, command)
                    command.command == "scrcpy.server.started" || command.command == "scrcpy.server.stopped" ->
                        handleScrcpyObservation(current, command)
                    // D63: device state and app management through the UID-2000 shell.
                    command.command in DeviceCommandFamilies ->
                        handleDeviceCommand(current, command, DeviceCommandFamilies.getValue(command.command))
                    // D71: persistence layer commands (privileges, keepalive, guard, disarm).
                    command.command in PersistenceCommandNames ->
                        handleDispatch(current, command, CommandFamily.PERSISTENCE)
                    // D66: approval events from the relay (approval family).
                    command.command in ApprovalCommandNames -> handleApprovalCommand(current, command)
                    // D68: campaign hold/resume/ended and the D13 release challenge (campaign family).
                    command.commandFamily == "campaign" -> handleCampaignCommand(current, command)
                    else -> reject(
                        current, command.commandId, command.sessionId, command.command,
                        "unknown_command", "command is not supported by this harness", command.signingKeyId,
                    )
                }
            }
        }
    }

    private fun handleTunnelCommand(current: Session, command: VerifiedCommand) {
        when (command.command) {
            "tunnel.open" -> {
                // command_result ok goes out before the device pump starts, so the relay
                // has marked the tunnel active before any binary frame arrives.
                when (val result = tunnel.open(command) {
                    sendCommandResult(current, command.commandId, command.sessionId, "ok", null)
                }) {
                    is RelayTunnel.OpenResult.Opened -> Unit
                    is RelayTunnel.OpenResult.Denied -> reject(
                        current, command.commandId, command.sessionId, command.command,
                        result.errorCode, result.reason, command.signingKeyId,
                    )
                }
            }
            "tunnel.close" -> {
                tunnel.closeFromRelay(command)
                sendCommandResult(current, command.commandId, command.sessionId, "ok", null)
            }
        }
    }

    /** D61: verified `session.start` -> scope gate -> `session_started` row (controller initiator). */
    private fun handleSessionStart(current: Session, command: VerifiedCommand) {
        if (command.optionsHash != dispatcher.optionsHash(command.params.fields)) {
            reject(
                current, command.commandId, command.sessionId, command.command,
                "options_hash_mismatch", "options_hash does not match the argument object",
                command.signingKeyId,
            )
            return
        }
        val denial = sessionGate()
        if (denial != null) {
            reject(
                current, command.commandId, command.sessionId, command.command,
                denial, "controller session denied by scope gate: $denial", command.signingKeyId,
            )
            return
        }
        activeSessions[command.sessionId] = command
        audit.sessionStarted(command)
        log("LDAH_SESSION_STARTED session=${command.sessionId} command_id=${command.commandId}")
        sendCommandResult(current, command.commandId, command.sessionId, "ok", null)
    }

    /** D61: verified `session.end` -> `session_ended` row; the session must be open. */
    private fun handleSessionEnd(current: Session, command: VerifiedCommand) {
        if (command.optionsHash != dispatcher.optionsHash(command.params.fields)) {
            reject(
                current, command.commandId, command.sessionId, command.command,
                "options_hash_mismatch", "options_hash does not match the argument object",
                command.signingKeyId,
            )
            return
        }
        if (activeSessions.remove(command.sessionId) == null) {
            reject(
                current, command.commandId, command.sessionId, command.command,
                "session_not_active", "no controller session with this session_id is open",
                command.signingKeyId,
            )
            return
        }
        val reason = (command.params.fields["reason"] as? JsonValue.Str)?.value
            ?.takeIf { it in SESSION_END_REASONS } ?: "controller_closed"
        audit.sessionEnded(command, reason)
        log("LDAH_SESSION_ENDED session=${command.sessionId} reason=$reason")
        sendCommandResult(current, command.commandId, command.sessionId, "ok", null)
    }

    /**
     * D60/D61: the relay (controller side) observed scrcpy-server through its own ADB view of
     * the device. The harness records the row; the envelope carries the D28 scrcpy options hash.
     */
    private fun handleScrcpyObservation(current: Session, command: VerifiedCommand) {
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
        sendCommandResult(current, command.commandId, command.sessionId, "ok", null)
    }

    /**
     * D62: ends every controller session still open on this channel when the relay channel or
     * tunnel is gone (relay stopped, heartbeat timeout, device offline). The harness writes
     * `session_ended` with reason `device_disconnected` itself; the relay key that signed
     * `session.start` stays in `signing_key_id`.
     */
    private fun endActiveSessionsLocally(reason: String) {
        val ids = synchronized(activeSessions) { activeSessions.keys.toList() }
        for (id in ids) {
            val start = activeSessions.remove(id) ?: continue
            runCatching { audit.sessionEndedLocal(start, reason) }
                .onSuccess { log("LDAH_SESSION_ENDED session=$id reason=$reason source=harness") }
                .onFailure { log("LDAH_SESSION_END_FAILED session=$id error=${it.javaClass.simpleName}") }
        }
    }

    /** D59: verified input command -> CommandDispatcher (scope gate) -> result. */
    private fun handleInputCommand(current: Session, command: VerifiedCommand) {
        val family = CommandFamily.fromWire(command.commandFamily)
        if (family != CommandFamily.INPUT_AUTOMATION) {
            reject(
                current, command.commandId, command.sessionId, command.command,
                "unsupported_family", "command_family must be input_automation for input commands",
                command.signingKeyId,
            )
            return
        }
        handleDispatch(current, command, CommandFamily.INPUT_AUTOMATION)
    }

    /** D63: verified `state.get`, `app.list`, `app.action` or `perm.action` command. */
    private fun handleDeviceCommand(current: Session, command: VerifiedCommand, expected: CommandFamily) {
        val family = CommandFamily.fromWire(command.commandFamily)
        if (family != expected) {
            reject(
                current, command.commandId, command.sessionId, command.command,
                "unsupported_family", "command_family must be ${expected.wire} for ${command.command}",
                command.signingKeyId,
            )
            return
        }
        handleDispatch(current, command, expected)
    }

    /** D59/D63: options_hash check, scope gate via CommandDispatcher, result with optional data. */
    private fun handleDispatch(current: Session, command: VerifiedCommand, family: CommandFamily) {
        val args = command.params.fields
        if (command.optionsHash != dispatcher.optionsHash(args)) {
            reject(
                current, command.commandId, command.sessionId, command.command,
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
        )
        val status = if (result.status == "success") "ok" else result.status
        log(
            "LDAH_COMMAND_FINISHED command_id=${command.commandId} command=${command.command} status=$status " +
                "error_code=${result.errorCode ?: ""} duration_ms=${result.durationMs} " +
                "implementation=${result.implementation ?: ""}",
        )
        sendCommandResult(
            current,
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
    private fun handleApprovalCommand(current: Session, command: VerifiedCommand) {
        if (command.commandFamily != "approval") {
            reject(
                current, command.commandId, command.sessionId, command.command,
                "unsupported_family", "command_family must be approval for ${command.command}",
                command.signingKeyId,
            )
            return
        }
        if (command.optionsHash != dispatcher.optionsHash(command.params.fields)) {
            reject(
                current, command.commandId, command.sessionId, command.command,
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
        sendCommandResult(current, command.commandId, command.sessionId, "ok", null)
    }

    /**
     * D68: campaign family commands. `campaign.hold` / `campaign.resume` / `campaign.ended`
     * and `release.challenge` (two approval_refs, hash + expiry only).
     */
    private fun handleCampaignCommand(current: Session, command: VerifiedCommand) {
        if (command.optionsHash != dispatcher.optionsHash(command.params.fields)) {
            reject(
                current, command.commandId, command.sessionId, command.command,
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
                current, command.commandId, command.sessionId, command.command,
                error, "campaign command rejected: $error", command.signingKeyId,
            )
            return
        }
        sendCommandResult(current, command.commandId, command.sessionId, "ok", null)
    }

    /** D68: ends every open controller session on this channel (hold / ended / release). */
    fun endSessionsLocally(reason: String) {
        endActiveSessionsLocally(reason)
    }

    private fun reject(
        current: Session,
        commandId: String,
        sessionId: String,
        command: String,
        errorCode: String,
        reason: String,
        signingKeyId: String?,
    ) {
        audit.commandRejected(commandId, command, errorCode, reason, signingKeyId)
        log("LDAH_COMMAND_REJECTED error=$errorCode command=$command reason=$reason")
        sendCommandResult(current, commandId, sessionId, "denied", errorCode)
    }

    private fun envelopeText(message: JsonValue.Obj, key: String): String {
        val envelope = message.fields["envelope"] as? JsonValue.Obj ?: return ""
        return (envelope.fields[key] as? JsonValue.Str)?.value ?: ""
    }

    private fun sendCommandResult(
        current: Session,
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
        runCatching { current.ws.sendText(Rfc8785.canonicalize(JsonValue.Obj(result))) }
    }

    companion object {
        private val InputCommandNames = setOf("input.tap", "input.swipe", "input.key")
        private val DeviceCommandFamilies = mapOf(
            "state.get" to CommandFamily.STATE_INVENTORY,
            "app.list" to CommandFamily.APP_MANAGEMENT,
            "app.action" to CommandFamily.APP_MANAGEMENT,
            "perm.action" to CommandFamily.APP_MANAGEMENT,
            // D66: destructive family member; the dispatcher rejects it without two approval_refs.
            "app.uninstall" to CommandFamily.APP_MANAGEMENT,
            // D70: APK install/update (operator role, no approval; not D8 destructive).
            "app.install" to CommandFamily.APP_MANAGEMENT,
            // D71 E: launcher activity-alias toggle (visible | hidden).
            "app.display_mode" to CommandFamily.APP_MANAGEMENT,
        )
        private val PersistenceCommandNames = setOf(
            "persistence.privileges",
            "persistence.keepalive",
            "persistence.guard",
            "persistence.disarm",
        )
        private val ApprovalCommandNames = setOf("approval.requested", "approval.granted", "approval.denied")

        /** D66 / D8 / D71 destructive actions (approval.schema.json action name). */
        private val DestructiveActions = mapOf(
            "app.uninstall" to RelayAudit.DESTRUCTIVE_UNINSTALL,
            "persistence.disarm" to RelayAudit.DESTRUCTIVE_DISARM,
        )
        private val SESSION_END_REASONS = setOf("controller_closed", "session_timeout", "device_disconnected")
        const val PROTOCOL_VERSION = 1
        private const val INITIAL_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 30_000L
    }
}
