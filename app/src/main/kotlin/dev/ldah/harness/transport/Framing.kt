package dev.ldah.harness.transport

/**
 * D78: framing for the `ldah/ctrl` data channel (protocol `ldah/p2p/1`).
 *
 * One data-channel message is one frame:
 *
 *     byte 0       kind: 0x01 = JSON control, 0x02 = chunk, 0x03 = ack/credit
 *     bytes 1..4   big-endian chunk length (payload bytes that follow)
 *     bytes 5..6   message id (unsigned 16-bit, one id per logical message)
 *     bytes 7..    payload
 *
 * Max payload per frame is 16 KiB. A logical message larger than 16 KiB is sent as
 * consecutive kind 0x02 frames with the same message id, each of at most 16 KiB payload,
 * and ends with a zero-length kind 0x02 frame (terminator) with the same message id. The
 * reassembled size cap is 1 MiB and an open reassembly times out after
 * [REASSEMBLY_TIMEOUT_MS].
 *
 * D91 (Slice 19, contract v0.16): kind 0x02 frames whose 16-bit tag is 1..255 are stream
 * chunks: the tag is a substream id (1 = video) and the payload is one chunk of our own
 * stream format (see `capture/VideoStreamer.kt`: flags, pts_us, frame length, offset,
 * bytes). They are not reassembled here and do not advance the control message ids.
 * Control message ids start at [CONTROL_ID_MIN] (0x0100) and wrap inside 0x0100..0xFFFF.
 *
 * The reassembler rejects: over-cap (`over_cap`), out-of-order id (`out_of_order_id`),
 * duplicate id (`duplicate_id`), timeout (`reassembly_timeout`) and oversized or malformed
 * frames (`oversized_chunk`, `malformed_frame`).
 */
object Framing {
    const val KIND_JSON: Int = 0x01
    const val KIND_CHUNK: Int = 0x02
    const val KIND_ACK: Int = 0x03
    const val HEADER_BYTES: Int = 7
    const val MAX_CHUNK_PAYLOAD: Int = 16 * 1024
    const val MAX_MESSAGE_BYTES: Int = 1024 * 1024
    const val REASSEMBLY_TIMEOUT_MS: Long = 5_000L
    const val MAX_MESSAGE_ID: Int = 0xFFFF
    const val CONTROL_ID_MIN: Int = 0x0100
    const val STREAM_ID_MAX: Int = 0x00FF

    sealed interface Inbound {
        /** A complete logical message: kind [KIND_JSON] (control text) or reassembled [KIND_CHUNK]. */
        data class Complete(val kind: Int, val messageId: Int, val payload: ByteArray) : Inbound

        /** kind 0x03 ack/credit frame. */
        data class Ack(val messageId: Int, val payload: ByteArray) : Inbound

        /** D91: kind 0x02 stream chunk (tag = substream id, 1 = video). */
        data class StreamChunk(val substreamId: Int, val payload: ByteArray) : Inbound

        data class Rejected(val reason: String) : Inbound

        /** A chunk was accepted but the logical message is not complete yet. */
        data object Incomplete : Inbound
    }

    fun frame(kind: Int, messageId: Int, payload: ByteArray): ByteArray {
        val length = payload.size
        require(length <= MAX_CHUNK_PAYLOAD) { "chunk payload exceeds $MAX_CHUNK_PAYLOAD bytes" }
        if (kind == KIND_JSON || kind == KIND_ACK) {
            require(length <= MAX_CHUNK_PAYLOAD) { "control payload exceeds $MAX_CHUNK_PAYLOAD bytes" }
        }
        val out = ByteArray(HEADER_BYTES + length)
        out[0] = kind.toByte()
        out[1] = ((length ushr 24) and 0xFF).toByte()
        out[2] = ((length ushr 16) and 0xFF).toByte()
        out[3] = ((length ushr 8) and 0xFF).toByte()
        out[4] = (length and 0xFF).toByte()
        out[5] = ((messageId ushr 8) and 0xFF).toByte()
        out[6] = (messageId and 0xFF).toByte()
        System.arraycopy(payload, 0, out, HEADER_BYTES, length)
        return out
    }

    /** Frames for one logical message of any size. */
    fun encode(kind: Int, messageId: Int, payload: ByteArray): List<ByteArray> {
        require(messageId in 0..MAX_MESSAGE_ID) { "message id out of range" }
        if (kind == KIND_ACK) return listOf(frame(KIND_ACK, messageId, payload))
        require(payload.size <= MAX_MESSAGE_BYTES) { "message exceeds $MAX_MESSAGE_BYTES bytes" }
        if (payload.size <= MAX_CHUNK_PAYLOAD) return listOf(frame(kind, messageId, payload))
        val frames = ArrayList<ByteArray>()
        var offset = 0
        while (offset < payload.size) {
            val take = minOf(MAX_CHUNK_PAYLOAD, payload.size - offset)
            frames.add(frame(KIND_CHUNK, messageId, payload.copyOfRange(offset, offset + take)))
            offset += take
        }
        frames.add(frame(KIND_CHUNK, messageId, ByteArray(0)))
        return frames
    }

    /** Stateful reassembler for one direction of a data channel. */
    class Reassembler(
        private val maxMessageBytes: Int = MAX_MESSAGE_BYTES,
        private val timeoutMs: Long = REASSEMBLY_TIMEOUT_MS,
    ) {
        private var openId: Int = -1
        private var openStartedAt: Long = 0
        private var openSize: Int = 0
        private val buffer = java.io.ByteArrayOutputStream()

        /** Highest message id completed (or seen as a complete JSON control message). */
        var lastId: Int = -1
            private set

        /** True while a chunked message is open. */
        val inProgress: Boolean get() = openId >= 0

        fun accept(frame: ByteArray, nowMs: Long): Inbound {
            if (frame.size < HEADER_BYTES) return Inbound.Rejected("malformed_frame")
            val kind = frame[0].toInt() and 0xFF
            val length = ((frame[1].toInt() and 0xFF) shl 24) or
                ((frame[2].toInt() and 0xFF) shl 16) or
                ((frame[3].toInt() and 0xFF) shl 8) or
                (frame[4].toInt() and 0xFF)
            val messageId = ((frame[5].toInt() and 0xFF) shl 8) or (frame[6].toInt() and 0xFF)
            if (length < 0 || length > MAX_CHUNK_PAYLOAD) return Inbound.Rejected("oversized_chunk")
            if (frame.size != HEADER_BYTES + length) return Inbound.Rejected("malformed_frame")
            val payload = frame.copyOfRange(HEADER_BYTES, frame.size)
            // D91: stream chunks (substream id 1..255) are independent of control reassembly.
            if (kind == KIND_CHUNK && messageId in 1..STREAM_ID_MAX) {
                return Inbound.StreamChunk(messageId, payload)
            }
            // Any open reassembly that has run past its deadline times out first.
            expire(nowMs)?.let { return it }
            return when (kind) {
                KIND_ACK -> Inbound.Ack(messageId, payload)
                KIND_JSON -> {
                    if (openId >= 0) return Inbound.Rejected("out_of_order_id")
                    if (lastId >= 0 && older(messageId, lastId)) return Inbound.Rejected("out_of_order_id")
                    if (lastId >= 0 && messageId == lastId) return Inbound.Rejected("duplicate_id")
                    lastId = messageId
                    Inbound.Complete(KIND_JSON, messageId, payload)
                }
                KIND_CHUNK -> chunk(messageId, payload, nowMs)
                else -> Inbound.Rejected("malformed_frame")
            }
        }

        /** Returns a timeout rejection when an open reassembly is older than [timeoutMs]. */
        fun expire(nowMs: Long): Inbound.Rejected? {
            if (openId < 0) return null
            if (nowMs - openStartedAt < timeoutMs) return null
            reset()
            return Inbound.Rejected("reassembly_timeout")
        }

        private fun chunk(messageId: Int, payload: ByteArray, nowMs: Long): Inbound {
            if (openId < 0) {
                if (lastId >= 0 && messageId == lastId) return Inbound.Rejected("duplicate_id")
                if (lastId >= 0 && older(messageId, lastId)) return Inbound.Rejected("out_of_order_id")
                if (payload.isEmpty()) return Inbound.Rejected("out_of_order_id")
                if (payload.size > maxMessageBytes) return Inbound.Rejected("over_cap")
                openId = messageId
                openStartedAt = nowMs
                openSize = payload.size
                buffer.reset()
                buffer.write(payload)
                return Inbound.Incomplete
            }
            if (messageId != openId) {
                if (lastId >= 0 && messageId == lastId) return Inbound.Rejected("duplicate_id")
                if (older(messageId, openId)) return Inbound.Rejected("out_of_order_id")
                return Inbound.Rejected("out_of_order_id")
            }
            if (nowMs - openStartedAt > timeoutMs) {
                reset()
                return Inbound.Rejected("reassembly_timeout")
            }
            if (payload.isEmpty()) {
                val done = buffer.toByteArray()
                val id = openId
                reset()
                lastId = id
                return Inbound.Complete(KIND_CHUNK, id, done)
            }
            if (openSize + payload.size > maxMessageBytes) {
                reset()
                return Inbound.Rejected("over_cap")
            }
            buffer.write(payload)
            openSize += payload.size
            return Inbound.Incomplete
        }

        private fun reset() {
            openId = -1
            openSize = 0
            buffer.reset()
        }

        /** True when [id] comes before [reference] in 16-bit message-id order. */
        private fun older(id: Int, reference: Int): Boolean {
            val delta = (reference - id) and MAX_MESSAGE_ID
            return delta in 1..32767
        }
    }
}

/**
 * D78: framed JSON control over a [MessagePort]. Logical messages get consecutive message
 * ids (starting at 1). Inbound complete messages (kind 0x01 or reassembled kind 0x02) are
 * UTF-8 JSON control text delivered to [onJson].
 */
class FramedChannel(
    private val port: MessagePort,
    private val clock: () -> Long,
    private val onJson: (String) -> Unit,
    private val onReject: (String) -> Unit = {},
    private val onStream: (Int, ByteArray) -> Unit = { _, _ -> },
) : EnvelopeSink, StreamSink {
    private var nextId = Framing.CONTROL_ID_MIN
    private val reassembler = Framing.Reassembler()

    init {
        port.onMessage { data -> onFrame(data) }
    }

    @Synchronized
    private fun allocateId(): Int {
        val id = nextId
        nextId = if (nextId >= Framing.MAX_MESSAGE_ID) Framing.CONTROL_ID_MIN else nextId + 1
        return id
    }

    private fun onFrame(data: ByteArray) {
        when (val inbound = reassembler.accept(data, clock())) {
            is Framing.Inbound.Complete -> {
                val text = String(inbound.payload, Charsets.UTF_8)
                if (inbound.kind == Framing.KIND_JSON || inbound.kind == Framing.KIND_CHUNK) onJson(text)
            }
            is Framing.Inbound.StreamChunk -> onStream(inbound.substreamId, inbound.payload)
            is Framing.Inbound.Ack -> Unit
            is Framing.Inbound.Incomplete -> Unit
            is Framing.Inbound.Rejected -> onReject(inbound.reason)
        }
    }

    /** D91: sends one `0x02` stream chunk tagged with [substreamId] (1 = video). */
    override fun sendStreamChunk(substreamId: Int, payload: ByteArray) {
        require(substreamId in 1..Framing.STREAM_ID_MAX) { "substream id out of range" }
        require(payload.size <= Framing.MAX_CHUNK_PAYLOAD) { "stream chunk exceeds ${Framing.MAX_CHUNK_PAYLOAD} bytes" }
        port.send(Framing.frame(Framing.KIND_CHUNK, substreamId, payload))
    }

    override fun bufferedAmount(): Long = port.bufferedAmount()

    /** Sends JSON control text; splits into chunk frames above 16 KiB. */
    override fun sendJson(text: String) {
        val payload = text.toByteArray(Charsets.UTF_8)
        val id = allocateId()
        for (frame in Framing.encode(Framing.KIND_JSON, id, payload)) port.send(frame)
    }

    /** D74 placeholder for the next slice: binary stream bytes over the same framing. */
    override fun sendBinary(data: ByteArray) {
        val id = allocateId()
        for (frame in Framing.encode(Framing.KIND_CHUNK, id, data)) port.send(frame)
    }
}
