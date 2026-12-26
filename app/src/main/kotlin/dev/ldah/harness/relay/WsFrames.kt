package dev.ldah.harness.relay

import java.security.MessageDigest

/**
 * Minimal RFC 6455 frame codec for the harness WebSocket client. Pure Kotlin so it can be
 * unit-tested on the JVM. Client frames are masked, as RFC 6455 requires.
 */
object WsFrames {
    const val OPCODE_CONTINUATION = 0x0
    const val OPCODE_TEXT = 0x1
    const val OPCODE_BINARY = 0x2
    const val OPCODE_CLOSE = 0x8
    const val OPCODE_PING = 0x9
    const val OPCODE_PONG = 0xA

    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    /** Sec-WebSocket-Accept = Base64(SHA-1(clientKey + GUID)). */
    fun acceptKey(clientKey: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest((clientKey + GUID).toByteArray(Charsets.US_ASCII))
        return RelayBase64.encode(digest)
    }

    /**
     * Encodes one frame. [mask] is null for unmasked (tests only); otherwise 4 bytes.
     * [fin] is false for a non-final fragment (tests only); client sends and relay output are FIN.
     */
    fun encode(opcode: Int, payload: ByteArray, mask: ByteArray? = null, fin: Boolean = true): ByteArray {
        val masked = mask != null
        val length = payload.size
        val first = (if (fin) 0x80 else 0x00) or opcode
        val header = when {
            length < 126 -> byteArrayOf(first.toByte(), ((if (masked) 0x80 else 0) or length).toByte())
            length < 65536 -> byteArrayOf(
                first.toByte(),
                ((if (masked) 0x80 else 0) or 126).toByte(),
                (length ushr 8 and 0xFF).toByte(),
                (length and 0xFF).toByte(),
            )
            else -> {
                val out = ByteArray(10)
                out[0] = first.toByte()
                out[1] = ((if (masked) 0x80 else 0) or 127).toByte()
                for (i in 0 until 8) {
                    out[2 + i] = (length.toLong() ushr (56 - 8 * i) and 0xFF).toByte()
                }
                out
            }
        }
        if (!masked) return header + payload
        val key = mask!!
        require(key.size == 4) { "mask must be 4 bytes" }
        val body = ByteArray(length) { i -> (payload[i].toInt() xor key[i and 3].toInt()).toByte() }
        return header + key + body
    }

    data class Frame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    sealed interface Decoded {
        data class Complete(val frame: Frame, val consumed: Int) : Decoded
        data object Incomplete : Decoded
        data object Invalid : Decoded
    }

    /** Decodes one frame from the head of [buffer]. */
    fun decode(buffer: ByteArray, length: Int = buffer.size): Decoded {
        if (length < 2) return Decoded.Incomplete
        val b0 = buffer[0].toInt() and 0xFF
        val b1 = buffer[1].toInt() and 0xFF
        val fin = (b0 and 0x80) != 0
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var payloadLength = (b1 and 0x7F).toLong()
        var offset = 2
        if (payloadLength == 126L) {
            if (length < 4) return Decoded.Incomplete
            payloadLength = ((buffer[2].toInt() and 0xFF).toLong() shl 8) or (buffer[3].toInt() and 0xFF).toLong()
            offset = 4
        } else if (payloadLength == 127L) {
            if (length < 10) return Decoded.Incomplete
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or (buffer[2 + i].toInt() and 0xFF).toLong()
            if (v < 0 || v > MAX_PAYLOAD) return Decoded.Invalid
            payloadLength = v
            offset = 10
        }
        if (payloadLength > MAX_PAYLOAD) return Decoded.Invalid
        var maskKey: ByteArray? = null
        if (masked) {
            if (length < offset + 4) return Decoded.Incomplete
            maskKey = buffer.copyOfRange(offset, offset + 4)
            offset += 4
        }
        val total = offset + payloadLength.toInt()
        if (length < total) return Decoded.Incomplete
        val payload = buffer.copyOfRange(offset, total)
        if (maskKey != null) {
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
        }
        return Decoded.Complete(Frame(fin, opcode, payload), total)
    }

    private const val MAX_PAYLOAD = 16L * 1024 * 1024
}
