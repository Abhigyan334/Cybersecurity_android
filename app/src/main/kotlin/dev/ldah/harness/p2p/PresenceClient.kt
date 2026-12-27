package dev.ldah.harness.p2p

import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * D105 (Slice 22): the doorbell. While a provisioned unit is enrolled and idle it keeps ONE
 * outbound WebSocket to the signalling service in its presence room and nothing else.
 *
 * - Sends the `presence` frame on connect and every 30 s (and at once when the state changes).
 * - Reconnects with exponential backoff (1, 2, 4 .. 60 s) and at once on a network change.
 * - Reads incoming frames on the same socket: `knock` frames are handed to [onFrame]; the
 *   socket never listens on a port (same rule as the rest of the transport).
 */
class PresenceClient(
    private val signallingUrl: String,
    val presenceRoom: String,
    private val deviceId: String,
    private val stateProvider: () -> String,
    private val onFrame: (JsonValue.Obj) -> Unit,
    private val log: (String) -> Unit,
    private val connectFactory: (String, String, String?, (String) -> Unit) -> Signalling? =
        { url, room, token, l -> SignallingClient.connect(url, room, token, l) },
) {
    private val running = AtomicBoolean(false)
    private val networkDirty = AtomicBoolean(false)

    @Volatile
    private var socket: Signalling? = null

    @Volatile
    private var connectedFlag = false

    @Volatile
    var connectCount: Int = 0
        private set

    private var thread: Thread? = null

    val connected: Boolean get() = connectedFlag

    fun start() {
        if (thread?.isAlive == true) return
        running.set(true)
        val t = Thread({ loop() }, "ldah-presence")
        t.isDaemon = true
        thread = t
        t.start()
    }

    fun stop() {
        running.set(false)
        val s = socket
        socket = null
        connectedFlag = false
        runCatching { s?.close("provisioning_off") }
    }

    /** D105: the presence frame is also sent at once when the state changes (idle / busy). */
    fun sendNow() {
        val s = socket
        if (s != null && connectedFlag) sendPresence(s)
    }

    fun sendText(text: String) {
        val s = socket
        if (s != null && connectedFlag) runCatching { s.send(text) }
    }

    /** D105: a network change closes the current socket so the loop reconnects at once. */
    fun networkChanged() {
        networkDirty.set(true)
        if (connectedFlag) runCatching { socket?.close("network_change") }
    }

    private fun sendPresence(s: Signalling): Boolean {
        val state = stateProvider()
        val frame = PresenceFrame.build(presenceRoom, deviceId, state)
        val ok = runCatching { s.send(frame) }.isSuccess
        if (ok) log("LDAH_PRESENCE_SENT state=$state")
        return ok
    }

    private fun loop() {
        var attempt = 1
        while (running.get()) {
            if (networkDirty.compareAndSet(true, false)) attempt = 1
            val s = connectFactory(signallingUrl, presenceRoom, null, log)
            if (s == null) {
                log("LDAH_PRESENCE_CONNECT_FAILED attempt=$attempt")
                val wait = PresenceProtocol.backoffMs(attempt)
                attempt += 1
                if (!sleepWhileRunning(wait)) break
                continue
            }
            socket = s
            connectedFlag = true
            connectCount += 1
            log("LDAH_PRESENCE_CONNECTED attempt=$attempt device_id=$deviceId room_len=${presenceRoom.length}")
            attempt = 1
            var healthy = sendPresence(s)
            var lastSent = System.currentTimeMillis()
            while (running.get() && healthy) {
                when (val event = s.next(POLL_MS)) {
                    is SignallingEvent.Text -> {
                        val obj = runCatching { JsonParser.parse(event.text) as? JsonValue.Obj }.getOrNull()
                        if (obj != null) runCatching { onFrame(obj) }
                    }
                    SignallingEvent.Timeout -> {
                        if (System.currentTimeMillis() - lastSent >= PresenceProtocol.INTERVAL_MS) {
                            healthy = sendPresence(s)
                            lastSent = System.currentTimeMillis()
                        }
                        if (networkDirty.get()) healthy = false
                    }
                    SignallingEvent.Closed -> healthy = false
                }
            }
            connectedFlag = false
            if (socket === s) socket = null
            runCatching { s.close("reconnect") }
            if (!running.get()) break
            if (networkDirty.compareAndSet(true, false)) attempt = 1
            val wait = PresenceProtocol.backoffMs(attempt)
            attempt += 1
            log("LDAH_PRESENCE_DISCONNECTED backoff_ms=$wait")
            if (!sleepWhileRunning(wait)) break
        }
        connectedFlag = false
        socket = null
        log("LDAH_PRESENCE_STOPPED")
    }

    private fun sleepWhileRunning(ms: Long): Boolean {
        val end = System.currentTimeMillis() + ms
        while (running.get() && System.currentTimeMillis() < end && !networkDirty.get()) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) break
            runCatching { Thread.sleep(minOf(100L, left)) }
        }
        return running.get()
    }

    private companion object {
        const val POLL_MS = 200L
    }
}
