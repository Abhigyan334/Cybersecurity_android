package dev.ldah.harness.p2p

import dev.ldah.harness.relay.WebSocketClient
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** D76: one signalling WebSocket carrying small JSON frames (knock / offer / answer / candidate / bye). */
interface Signalling {
    fun send(text: String)
    fun close(reason: String)
    fun next(timeoutMs: Long): SignallingEvent
}

sealed interface SignallingEvent {
    data class Text(val text: String) : SignallingEvent
    data object Closed : SignallingEvent
    data object Timeout : SignallingEvent
}

/**
 * D76: provider-neutral signalling client. One WebSocket to the runtime-configured URL; the
 * hashed room id is the WebSocket path (`<base>/room/<room-id>`, D79) and the optional token
 * goes in the Authorization header. Nothing but the five JSON frame kinds is sent, and the
 * class logs connection events only (never frame bodies, SDP or tokens).
 */
class SignallingClient private constructor(
    private val socket: Socket,
    private val ws: WebSocketClient,
    private val label: String,
    private val log: (String) -> Unit,
) : Signalling {
    private val queue = LinkedBlockingQueue<SignallingEvent>()

    @Volatile
    private var closed = false

    private val reader = Thread({
        try {
            while (!closed) {
                when (val message = ws.readMessage()) {
                    is WebSocketClient.Message.Text -> queue.offer(SignallingEvent.Text(message.text))
                    is WebSocketClient.Message.Binary -> Unit
                    WebSocketClient.Message.Closed -> {
                        queue.offer(SignallingEvent.Closed)
                        return@Thread
                    }
                }
            }
        } catch (t: Throwable) {
            if (!closed) {
                log("LDAH_P2P_SIGNAL_READ_ERROR error=${t.javaClass.simpleName}")
                queue.offer(SignallingEvent.Closed)
            }
        }
    }, "ldah-p2p-signal-read").apply { isDaemon = true }

    init {
        reader.start()
    }

    override fun send(text: String) {
        if (closed) return
        runCatching { ws.sendText(text) }
    }

    override fun close(reason: String) {
        if (closed) return
        closed = true
        runCatching { ws.sendClose() }
        runCatching { socket.close() }
        queue.offer(SignallingEvent.Closed)
    }

    override fun next(timeoutMs: Long): SignallingEvent {
        if (closed && queue.isEmpty()) return SignallingEvent.Closed
        val event = queue.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: return SignallingEvent.Timeout
        return event
    }

    val roomLabel: String get() = label

    companion object {
        /**
         * Connects to `<signallingUrl>/room/<roomId>`. `ws://` is plain, `wss://` uses the
         * platform TLS trust store (no pinning in this slice). Returns null on failure.
         */
        fun connect(
            signallingUrl: String,
            roomId: String,
            token: String?,
            log: (String) -> Unit = {},
        ): SignallingClient? {
            return try {
                val secure = signallingUrl.startsWith("wss://")
                val rest = signallingUrl.removePrefix("wss://").removePrefix("ws://")
                val slash = rest.indexOf('/')
                val authority = if (slash >= 0) rest.substring(0, slash) else rest
                val basePath = if (slash >= 0) rest.substring(slash) else ""
                val colon = authority.lastIndexOf(':')
                val host = if (colon >= 0) authority.substring(0, colon) else authority
                val port = if (colon >= 0) authority.substring(colon + 1).toIntOrNull()
                    ?: error("signalling URL port is not a number") else if (secure) 443 else 80
                val path = basePath.trimEnd('/') + "/room/" + roomId
                val socket: Socket = if (secure) {
                    val s = SSLSocketFactory.getDefault().createSocket() as SSLSocket
                    s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                    s.soTimeout = 0
                    s.sslParameters = s.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                    s.startHandshake()
                    s
                } else {
                    Socket().apply { connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS) }
                }
                val ws = WebSocketClient(WebSocketClient.buffered(socket.inputStream), socket.outputStream)
                val headers = if (token.isNullOrEmpty()) emptyMap() else mapOf("Authorization" to "Bearer $token")
                ws.handshake(host, port, path, headers)
                log("LDAH_P2P_SIGNAL_CONNECTED secure=$secure room_len=${roomId.length}")
                SignallingClient(socket, ws, roomId.take(8), log)
            } catch (t: Throwable) {
                log("LDAH_P2P_SIGNAL_CONNECT_FAILED error=${t.javaClass.simpleName} detail=${t.message ?: ""}")
                null
            }
        }

        private const val CONNECT_TIMEOUT_MS = 5_000
    }
}
