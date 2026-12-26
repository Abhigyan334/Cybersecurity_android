package dev.ldah.harness.relay

import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import dev.ldah.harness.scope.ScopeGate
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * D55 C: the ADB tunnel. On a verified `tunnel.open` the harness dials 127.0.0.1:[devicePort]
 * on the device and pipes bytes both ways as WebSocket binary frames until either side closes.
 *
 * A tunnel is a session (D21). The ledger gets `adb_tunnel_opened` and `adb_tunnel_closed`
 * with the session_id and the D28 options_hash. The relay-side tunnel log gets the same events.
 */
class RelayTunnel(
    private val audit: RelayAudit,
    private val gate: ScopeGate,
    private val devicePort: Int,
    private val sendBinary: (ByteArray) -> Unit,
    private val sendText: (String) -> Unit,
    private val log: (String) -> Unit,
    private val scrcpyWatcher: ScrcpyServerWatcher? = null,
) {
    sealed interface OpenResult {
        data class Opened(val sessionId: String) : OpenResult
        data class Denied(val errorCode: String, val reason: String) : OpenResult
    }

    private class Active(val command: VerifiedCommand, val socket: Socket) {
        val closed = AtomicBoolean(false)
        val bytesToDevice = AtomicLong(0)
        val bytesToRelay = AtomicLong(0)
    }

    private val lock = Any()

    @Volatile
    private var active: Active? = null

    fun isOpen(): Boolean = active != null

    /**
     * Opens the tunnel. [beforePump] runs after the `adb_tunnel_opened` row is written and
     * before the device->relay pump starts, so the caller can send `command_result ok` first
     * and the relay is active before any binary frame arrives.
     */
    fun open(command: VerifiedCommand, beforePump: () -> Unit = {}): OpenResult {
        val denial = gate.relayTunnelDenial()
        if (denial != null) {
            return OpenResult.Denied(denial, "relay tunnel denied by scope gate: $denial")
        }
        val expectedPort = (command.params.fields["device_port"] as? JsonValue.Num)?.value?.toInt()
        if (expectedPort != null && expectedPort != devicePort) {
            return OpenResult.Denied("device_port_mismatch", "params.device_port does not match the configured device port")
        }
        if (command.optionsHash != audit.optionsHash(devicePort)) {
            return OpenResult.Denied("options_hash_mismatch", "options_hash does not match the tunnel options object")
        }
        synchronized(lock) {
            if (active != null) return OpenResult.Denied("tunnel_already_open", "a tunnel is already open")
        }
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress("127.0.0.1", devicePort), CONNECT_TIMEOUT_MS)
            socket.tcpNoDelay = true
        } catch (t: Throwable) {
            runCatching { socket.close() }
            return OpenResult.Denied("device_dial_failed", "cannot dial 127.0.0.1:$devicePort: ${t.javaClass.simpleName}")
        }
        val entry = Active(command, socket)
        synchronized(lock) { active = entry }
        log("LDAH_TUNNEL_OPENED session=${command.sessionId} device_port=$devicePort")
        audit.tunnelOpened(command, devicePort)
        runCatching { beforePump() }
        // D58: poll the device's process list while this tunnel is open.
        runCatching { scrcpyWatcher?.onTunnelOpened(command) }
        Thread({ pumpDeviceToRelay(entry) }, "ldah-tunnel-device").apply { isDaemon = true }.start()
        return OpenResult.Opened(command.sessionId)
    }

    /** Bytes from the relay channel to the device loopback socket. */
    fun onRelayBinary(data: ByteArray) {
        val entry = active ?: return
        if (entry.closed.get()) return
        try {
            val out = entry.socket.getOutputStream()
            out.write(data)
            out.flush()
            entry.bytesToDevice.addAndGet(data.size.toLong())
        } catch (t: Throwable) {
            closeActive(entry, "device_write_failed")
        }
    }

    /** Verified signed `tunnel.close` from the relay (for example after `adb disconnect`). */
    fun closeFromRelay(command: VerifiedCommand) {
        val entry = active
        if (entry == null || entry.command.sessionId != command.sessionId) {
            log("LDAH_TUNNEL_CLOSE_IGNORED session=${command.sessionId}")
            return
        }
        closeActive(entry, "relay_close")
    }

    /** Closes any open tunnel (channel lost, relay stopped). */
    fun closeAll(reason: String) {
        val entry = active ?: return
        closeActive(entry, reason)
    }

    private fun pumpDeviceToRelay(entry: Active) {
        val buffer = ByteArray(8192)
        try {
            val input = entry.socket.getInputStream()
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (n > 0) {
                    entry.bytesToRelay.addAndGet(n.toLong())
                    sendBinary(buffer.copyOf(n))
                }
            }
            closeActive(entry, if (entry.closed.get()) "closed" else "device_closed")
        } catch (t: Throwable) {
            closeActive(entry, if (entry.closed.get()) "closed" else "device_read_failed")
        }
    }

    private fun closeActive(entry: Active, reason: String) {
        if (!entry.closed.compareAndSet(false, true)) return
        synchronized(lock) { if (active === entry) active = null }
        runCatching { entry.socket.close() }
        val toDevice = entry.bytesToDevice.get()
        val toRelay = entry.bytesToRelay.get()
        log("LDAH_TUNNEL_CLOSED session=${entry.command.sessionId} reason=$reason bytes_to_device=$toDevice bytes_to_relay=$toRelay")
        runCatching { scrcpyWatcher?.onTunnelClosed(entry.command, reason) }
        runCatching { audit.tunnelClosed(entry.command, reason, toDevice, toRelay) }
            .onFailure { log("LDAH_TUNNEL_CLOSE_AUDIT_FAILED error=${it.javaClass.simpleName}") }
        val message = LinkedHashMap<String, JsonValue>()
        message["type"] = JsonValue.Str("tunnel_closed")
        message["session_id"] = JsonValue.Str(entry.command.sessionId)
        message["reason"] = JsonValue.Str(reason)
        runCatching { sendText(Rfc8785.canonicalize(JsonValue.Obj(message))) }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 5_000
    }
}
