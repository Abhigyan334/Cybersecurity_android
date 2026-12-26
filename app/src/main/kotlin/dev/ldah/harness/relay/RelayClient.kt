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
    private val log: (String) -> Unit,
) {
    data class RegisterInfo(
        val deviceId: String,
        val assetTag: String,
        val deviceClass: String,
        val campaignId: String,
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
                    opened.close()
                    tunnel.closeAll("relay_disconnected")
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
        val register = JsonValue.Obj(
            linkedMapOf(
                "type" to JsonValue.Str("register"),
                "protocol" to JsonValue.Num(PROTOCOL_VERSION.toDouble()),
                "device_id" to JsonValue.Str(info.deviceId),
                "asset_tag" to JsonValue.Str(info.assetTag),
                "device_class" to JsonValue.Str(info.deviceClass),
                "campaign_id" to JsonValue.Str(info.campaignId),
            ),
        )
        return Rfc8785.canonicalize(register)
    }

    private fun onText(current: Session, message: JsonValue.Obj, registered: Boolean): Boolean {
        val type = (message.fields["type"] as? JsonValue.Str)?.value ?: return registered
        return when (type) {
            "registered" -> {
                log(
                    "LDAH_RELAY_REGISTERED device_id=${info.deviceId} asset_tag=${info.assetTag} " +
                        "device_class=${info.deviceClass} campaign=${info.campaignId}",
                )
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
        )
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
    ) {
        val result = LinkedHashMap<String, JsonValue>()
        result["type"] = JsonValue.Str("command_result")
        result["command_id"] = JsonValue.Str(commandId)
        result["session_id"] = JsonValue.Str(sessionId)
        result["status"] = JsonValue.Str(status)
        result["error_code"] = errorCode?.let { JsonValue.Str(it) } ?: JsonValue.Null
        result["duration_ms"] = durationMs?.let { JsonValue.Num(it.toDouble()) } ?: JsonValue.Null
        result["implementation"] = implementation?.let { JsonValue.Str(it) } ?: JsonValue.Null
        runCatching { current.ws.sendText(Rfc8785.canonicalize(JsonValue.Obj(result))) }
    }

    companion object {
        private val InputCommandNames = setOf("input.tap", "input.swipe", "input.key")
        const val PROTOCOL_VERSION = 1
        private const val INITIAL_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 30_000L
    }
}
