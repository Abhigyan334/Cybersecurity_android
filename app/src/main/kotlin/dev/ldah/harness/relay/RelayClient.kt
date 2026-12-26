package dev.ldah.harness.relay

import dev.ldah.harness.audit.AuditRows
import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import dev.ldah.harness.commands.CommandDispatcher
import dev.ldah.harness.transport.EnvelopeSink
import dev.ldah.harness.transport.Transport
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
                    commands.endActiveSessionsLocally("device_disconnected")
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
                    commands.sendRecovered(sinkOf(current), recovered)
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

    private val sinkOf = { current: Session ->
        object : EnvelopeSink {
            override fun sendJson(text: String) {
                if (!current.closed) runCatching { current.ws.sendText(text) }
            }

            override fun sendBinary(data: ByteArray) {
                if (!current.closed) runCatching { current.ws.sendBinary(data) }
            }
        }
    }

    /** D74: delegates to the shared transport-neutral command handler with transport=relay. */
    private fun handleCommand(current: Session, message: JsonValue.Obj) {
        commands.handleCommand(sinkOf(current), message)
    }

    /** D68: ends every open controller session on this channel (hold / ended / release). */
    fun endSessionsLocally(reason: String) {
        commands.endActiveSessionsLocally(reason)
    }

    /** D74: the shared command handler for this relay channel. */
    val commands: EnvelopeCommands = EnvelopeCommands(
        devicePort = config.devicePort,
        info = info,
        audit = audit,
        tunnel = tunnel,
        dispatcher = dispatcher,
        sessionGate = sessionGate,
        log = log,
        campaignHooks = campaignHooks,
        transportId = Transport.RELAY,
        publicKey = { publicKey },
    )

    companion object {
        const val PROTOCOL_VERSION = 1
        private const val INITIAL_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 30_000L
    }
}
