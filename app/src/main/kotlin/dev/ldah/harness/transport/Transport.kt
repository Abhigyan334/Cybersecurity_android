package dev.ldah.harness.transport

/**
 * D74: the transport seam. Two implementations exist: RelayTransport (the existing relay
 * channel, behaviour unchanged) and P2pTransport (the WebRTC data channel, Slice 17).
 * Command handling, seat/approval checks, block budget, indicator and ledger consume the
 * same interfaces and never ask which transport ran; they only record the `transport` value
 * (`relay` | `p2p`) that the transport puts on envelopes and audit rows.
 */
interface Transport {
    /** Audit/envelope `transport` value: [TRANSPORT_RELAY] or [TRANSPORT_P2P]. */
    val id: String

    /** Starts the transport (non-blocking). */
    fun start()

    /** Stops the transport and releases its sockets. */
    fun stop()

    companion object {
        const val RELAY = "relay"
        const val P2P = "p2p"
        val VALUES = setOf(RELAY, P2P)
    }
}

/**
 * D78: one data-channel message endpoint (a WebRTC data channel in production, an in-process
 * loopback in tests). Bytes are opaque; [dev.ldah.harness.transport.Framing] adds the framing.
 */
interface MessagePort {
    fun send(data: ByteArray)
    fun onMessage(handler: (ByteArray) -> Unit)
    fun onOpen(handler: () -> Unit)
    fun onClose(handler: (reason: String) -> Unit)
    fun close()

    /** D94: bytes buffered inside the transport (data channel buffered amount), 0 when unknown. */
    fun bufferedAmount(): Long = 0L
}

/**
 * D91 (Slice 19): sink for our own video stream format over the P2P data channel: JSON
 * control text (`video.config`, `window.closing`) and `0x02` stream chunks tagged with a
 * substream id (1 = video). [bufferedAmount] drives D94 backpressure.
 */
interface StreamSink {
    fun sendJson(text: String)
    fun sendStreamChunk(substreamId: Int, payload: ByteArray)
    fun bufferedAmount(): Long
}

/** D74: sink for JSON control text and (later slices) binary stream bytes over a transport. */
interface EnvelopeSink {
    fun sendJson(text: String)
    fun sendBinary(data: ByteArray)
}
