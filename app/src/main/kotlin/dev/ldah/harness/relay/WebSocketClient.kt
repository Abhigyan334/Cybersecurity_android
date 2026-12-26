package dev.ldah.harness.relay

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom

/**
 * Minimal RFC 6455 WebSocket client on top of the pinned TLS socket (D55 B). No third-party
 * dependency: the harness keeps its dependency verification set unchanged.
 *
 * Outgoing frames are masked. Incoming text and binary messages are reassembled across
 * continuation frames. Ping is answered with pong; close ends the read loop.
 */
class WebSocketClient(private val input: InputStream, private val output: OutputStream) {
    sealed interface Message {
        data class Text(val text: String) : Message
        data class Binary(val data: ByteArray) : Message
        data object Closed : Message
    }

    private val random = SecureRandom()

    fun handshake(host: String, port: Int, path: String, extraHeaders: Map<String, String> = emptyMap()) {
        val keyBytes = ByteArray(16)
        random.nextBytes(keyBytes)
        val key = RelayBase64.encode(keyBytes)
        val extra = extraHeaders.entries.joinToString("") { (name, value) -> "$name: $value\r\n" }
        val request = "GET $path HTTP/1.1\r\n" +
            "Host: $host:$port\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $key\r\n" +
            "Sec-WebSocket-Version: 13\r\n" +
            extra +
            "\r\n"
        output.write(request.toByteArray(Charsets.US_ASCII))
        output.flush()

        val headerText = readHttpHeader()
        val lines = headerText.split("\r\n")
        if (lines.isEmpty() || !lines[0].startsWith("HTTP/1.1 101")) {
            throw IOException("websocket upgrade rejected: ${lines.firstOrNull() ?: "empty response"}")
        }
        val headers = lines.drop(1).mapNotNull { line ->
            val colon = line.indexOf(':')
            if (colon <= 0) null else line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
        }.toMap()
        val accept = headers["sec-websocket-accept"] ?: throw IOException("websocket response has no Sec-WebSocket-Accept")
        if (accept != WsFrames.acceptKey(key)) throw IOException("websocket Sec-WebSocket-Accept mismatch")
    }

    @Synchronized
    fun sendText(text: String) {
        sendFrame(WsFrames.OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))
    }

    @Synchronized
    fun sendBinary(data: ByteArray) {
        sendFrame(WsFrames.OPCODE_BINARY, data)
    }

    @Synchronized
    fun sendClose() {
        runCatching { sendFrame(WsFrames.OPCODE_CLOSE, ByteArray(0)) }
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        val mask = ByteArray(4)
        random.nextBytes(mask)
        val frame = WsFrames.encode(opcode, payload, mask)
        output.write(frame)
        output.flush()
    }

    /** Blocks until a complete data message arrives, or returns [Message.Closed] on close/EOF. */
    fun readMessage(): Message {
        val fragments = ArrayList<ByteArray>()
        var fragmentOpcode = 0
        while (true) {
            val frame = readFrame() ?: return Message.Closed
            when (frame.opcode) {
                WsFrames.OPCODE_PING -> sendPong(frame.payload)
                WsFrames.OPCODE_PONG -> Unit
                WsFrames.OPCODE_CLOSE -> {
                    sendClose()
                    return Message.Closed
                }
                WsFrames.OPCODE_TEXT, WsFrames.OPCODE_BINARY -> {
                    if (frame.fin) return deliver(frame.opcode, frame.payload)
                    fragmentOpcode = frame.opcode
                    fragments.clear()
                    fragments.add(frame.payload)
                }
                WsFrames.OPCODE_CONTINUATION -> {
                    if (fragmentOpcode == 0) continue
                    fragments.add(frame.payload)
                    if (frame.fin) {
                        val all = concat(fragments)
                        val opcode = fragmentOpcode
                        fragmentOpcode = 0
                        fragments.clear()
                        return deliver(opcode, all)
                    }
                }
            }
        }
    }

    @Synchronized
    private fun sendPong(payload: ByteArray) {
        sendFrame(WsFrames.OPCODE_PONG, payload)
    }

    private fun deliver(opcode: Int, payload: ByteArray): Message = when (opcode) {
        WsFrames.OPCODE_TEXT -> Message.Text(String(payload, Charsets.UTF_8))
        else -> Message.Binary(payload)
    }

    private fun readFrame(): WsFrames.Frame? {
        val head = readExact(2) ?: return null
        val b0 = head[0].toInt() and 0xFF
        val b1 = head[1].toInt() and 0xFF
        val fin = (b0 and 0x80) != 0
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var length = (b1 and 0x7F).toLong()
        if (length == 126L) {
            val ext = readExact(2) ?: return null
            length = ((ext[0].toInt() and 0xFF).toLong() shl 8) or (ext[1].toInt() and 0xFF).toLong()
        } else if (length == 127L) {
            val ext = readExact(8) ?: return null
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or (ext[i].toInt() and 0xFF).toLong()
            length = v
        }
        if (length < 0 || length > MAX_PAYLOAD) throw IOException("websocket frame too large")
        val maskKey = if (masked) readExact(4) ?: return null else null
        val payload = readExact(length.toInt()) ?: return null
        if (maskKey != null) {
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
        }
        return WsFrames.Frame(fin, opcode, payload)
    }

    private fun readExact(count: Int): ByteArray? {
        if (count == 0) return ByteArray(0)
        val out = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = input.read(out, read, count - read)
            if (n < 0) return null
            read += n
        }
        return out
    }

    private fun readHttpHeader(): String {
        val out = java.io.ByteArrayOutputStream()
        var matched = 0
        while (out.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) throw IOException("connection closed during websocket handshake")
            out.write(b)
            matched = when {
                matched == 0 && b == '\r'.code -> 1
                matched == 1 && b == '\n'.code -> 2
                matched == 2 && b == '\r'.code -> 3
                matched == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) return out.toString("US-ASCII")
        }
        throw IOException("websocket handshake response too large")
    }

    private fun concat(parts: List<ByteArray>): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var offset = 0
        for (part in parts) {
            System.arraycopy(part, 0, out, offset, part.size)
            offset += part.size
        }
        return out
    }

    companion object {
        private const val MAX_PAYLOAD = 16L * 1024 * 1024
        private const val MAX_HEADER_BYTES = 16 * 1024

        fun buffered(stream: InputStream): InputStream = BufferedInputStream(stream)
    }
}
