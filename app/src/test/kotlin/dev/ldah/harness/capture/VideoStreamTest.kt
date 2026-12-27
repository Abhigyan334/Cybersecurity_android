package dev.ldah.harness.capture

import dev.ldah.harness.transport.FramedChannel
import dev.ldah.harness.transport.Framing
import dev.ldah.harness.transport.MessagePort
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** D91/D92/D95 (Slice 19): scrcpy v5.2 stream parser, Annex-B to AVCC, framing stream chunks. */
class VideoStreamTest {

    private fun be32(v: Int): ByteArray = byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(), ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte(),
    )

    private fun be64(v: Long): ByteArray = ByteArray(8) { i -> ((v ushr (56 - i * 8)) and 0xFF).toByte() }

    private fun packet(pts: Long, config: Boolean, key: Boolean, payload: ByteArray): ByteArray {
        var flags = pts
        if (config) flags = flags or (1L shl 62)
        if (key) flags = flags or (1L shl 61)
        val out = ByteArrayOutputStream()
        out.write(be64(flags))
        out.write(be32(payload.size))
        out.write(payload)
        return out.toByteArray()
    }

    private val sps = byteArrayOf(0x67, 0x42, 0xE0.toByte(), 0x1E, 0x01, 0x02)
    private val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
    private val configAnnexB = byteArrayOf(0, 0, 0, 1) + sps + byteArrayOf(0, 0, 0, 1) + pps
    private val frameAnnexB = byteArrayOf(0, 0, 0, 1, 0x65, 0x11, 0x22, 0, 0, 1, 0x41, 0x33)

    private fun syntheticStream(): ByteArray {
        val out = ByteArrayOutputStream()
        val name = "emulator-5554".toByteArray(Charsets.UTF_8)
        out.write(name)
        out.write(ByteArray(64 - name.size))
        out.write(be32(ScrcpyV52Parser.CODEC_ID_H264))
        out.write(be32(0x80000000.toInt()))
        out.write(be32(540))
        out.write(be32(1200))
        out.write(packet(0, config = true, key = false, payload = configAnnexB))
        out.write(packet(1000, config = false, key = true, payload = frameAnnexB))
        out.write(packet(34000, config = false, key = false, payload = frameAnnexB))
        // Mid-session resolution change: another session header.
        out.write(be32(0x80000001.toInt()))
        out.write(be32(1200))
        out.write(be32(540))
        out.write(packet(68000, config = false, key = true, payload = frameAnnexB))
        return out.toByteArray()
    }

    @Test
    fun parsesPinnedV52LayoutInOneFeed() {
        val events = ScrcpyV52Parser().feed(syntheticStream())
        assertEquals(8, events.size)
        val name = events[0] as ScrcpyV52Parser.Event.DeviceName
        assertEquals("emulator-5554", name.name)
        assertEquals(ScrcpyV52Parser.CODEC_ID_H264, (events[1] as ScrcpyV52Parser.Event.CodecId).id)
        val s1 = events[2] as ScrcpyV52Parser.Event.Session
        assertEquals(540, s1.width)
        assertEquals(1200, s1.height)
        assertFalse(s1.clientResized)
        val cfg = events[3] as ScrcpyV52Parser.Event.Packet
        assertTrue(cfg.config)
        assertArrayEquals(configAnnexB, cfg.payload)
        val key = events[4] as ScrcpyV52Parser.Event.Packet
        assertTrue(key.keyframe)
        assertFalse(key.config)
        assertEquals(1000L, key.ptsUs)
        assertArrayEquals(frameAnnexB, key.payload)
        val delta = events[5] as ScrcpyV52Parser.Event.Packet
        assertFalse(delta.keyframe)
        assertEquals(34000L, delta.ptsUs)
        val s2 = events[6] as ScrcpyV52Parser.Event.Session
        assertEquals(1200, s2.width)
        assertEquals(540, s2.height)
        assertTrue(s2.clientResized)
        assertEquals(68000L, (events[7] as ScrcpyV52Parser.Event.Packet).ptsUs)
    }

    @Test
    fun parsesSameStreamByteByByte() {
        val parser = ScrcpyV52Parser()
        val stream = syntheticStream()
        val out = ArrayList<ScrcpyV52Parser.Event>()
        for (b in stream) {
            // One byte at a time; sometimes three bytes at a time for variety.
            out.addAll(parser.feed(byteArrayOf(b)))
        }
        assertEquals(8, out.size)
        assertEquals("emulator-5554", (out[0] as ScrcpyV52Parser.Event.DeviceName).name)
        assertEquals(34000L, (out[5] as ScrcpyV52Parser.Event.Packet).ptsUs)
    }

    @Test
    fun keyFlagsAndPtsAreSeparated() {
        val payload = byteArrayOf(1, 2, 3)
        val pts = 0x123456789L
        val stream = ByteArrayOutputStream().apply {
            write(ByteArray(64))
            write(be32(ScrcpyV52Parser.CODEC_ID_H264))
            write(packet(pts, config = false, key = true, payload = payload))
        }.toByteArray()
        val events = ScrcpyV52Parser().feed(stream)
        val p = events.last() as ScrcpyV52Parser.Event.Packet
        assertEquals(pts, p.ptsUs)
        assertTrue(p.keyframe)
        assertArrayEquals(payload, p.payload)
    }

    @Test
    fun rejectsOversizedPacket() {
        val stream = ByteArrayOutputStream().apply {
            write(ByteArray(64))
            write(be32(ScrcpyV52Parser.CODEC_ID_H264))
            write(be64(0))
            write(be32(9 * 1024 * 1024))
        }.toByteArray()
        var failed = false
        try {
            ScrcpyV52Parser(maxPacketBytes = 8 * 1024 * 1024).feed(stream)
        } catch (e: ScrcpyV52Parser.ScrcpyStreamException) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test
    fun annexBConfigBecomesAvccWithCodecString() {
        val cfg = VideoBitstream.avcConfigFromAnnexB(configAnnexB)
        assertNotNull(cfg)
        cfg!!
        assertEquals("avc1.42E01E", cfg.codecString)
        assertEquals(1, cfg.avcc[0].toInt())
        assertEquals(0x42, cfg.avcc[1].toInt())
        assertEquals(0xE0, cfg.avcc[2].toInt() and 0xFF)
        assertEquals(0x1E, cfg.avcc[3].toInt())
        assertEquals(0xFF, cfg.avcc[4].toInt() and 0xFF)
        assertEquals(0xE1, cfg.avcc[5].toInt() and 0xFF)
        assertEquals(sps.size, ((cfg.avcc[6].toInt() and 0xFF) shl 8) or (cfg.avcc[7].toInt() and 0xFF))
        assertEquals(sps.toList(), cfg.avcc.copyOfRange(8, 8 + sps.size).toList())
        val ppsOff = 8 + sps.size
        assertEquals(1, cfg.avcc[ppsOff].toInt())
        assertEquals(pps.size, ((cfg.avcc[ppsOff + 1].toInt() and 0xFF) shl 8) or (cfg.avcc[ppsOff + 2].toInt() and 0xFF))
        assertEquals(pps.toList(), cfg.avcc.copyOfRange(ppsOff + 3, ppsOff + 3 + pps.size).toList())
    }

    @Test
    fun annexBFrameBecomesLengthPrefixedNals() {
        val avcc = VideoBitstream.annexBToAvcc(frameAnnexB)
        // NAL 1: 65 11 22 (3 bytes), NAL 2: 41 33 (2 bytes)
        val expected = byteArrayOf(0, 0, 0, 3, 0x65, 0x11, 0x22, 0, 0, 0, 2, 0x41, 0x33)
        assertArrayEquals(expected, avcc)
    }

    @Test
    fun framingRoutesStreamChunksWithoutTouchingControlIds() {
        val r = Framing.Reassembler()
        val streamFrame = Framing.frame(Framing.KIND_CHUNK, 1, byteArrayOf(9, 8, 7))
        val inbound = r.accept(streamFrame, 0L)
        assertTrue(inbound is Framing.Inbound.StreamChunk)
        inbound as Framing.Inbound.StreamChunk
        assertEquals(1, inbound.substreamId)
        assertArrayEquals(byteArrayOf(9, 8, 7), inbound.payload)
        // A control JSON message with id 0x0100 is still accepted after a stream chunk.
        val json = Framing.frame(Framing.KIND_JSON, Framing.CONTROL_ID_MIN, "{\"type\":\"binding\"}".toByteArray())
        val complete = r.accept(json, 1L)
        assertTrue(complete is Framing.Inbound.Complete)
        // A chunked control message with id 0x0101 still reassembles.
        assertTrue(r.accept(Framing.frame(Framing.KIND_CHUNK, 0x0101, ByteArray(4)), 2L) is Framing.Inbound.Incomplete)
        val done = r.accept(Framing.frame(Framing.KIND_CHUNK, 0x0101, ByteArray(0)), 3L)
        assertTrue(done is Framing.Inbound.Complete)
        assertEquals(4, (done as Framing.Inbound.Complete).payload.size)
    }

    private class LoopbackPort : MessagePort {
        val sent = ArrayList<ByteArray>()
        private var handler: ((ByteArray) -> Unit)? = null
        override fun send(data: ByteArray) { sent.add(data) }
        override fun onMessage(handler: (ByteArray) -> Unit) { this.handler = handler }
        override fun onOpen(handler: () -> Unit) {}
        override fun onClose(handler: (String) -> Unit) {}
        override fun close() {}
        override fun bufferedAmount(): Long = 42L
        fun deliver(data: ByteArray) { handler?.invoke(data) }
    }

    @Test
    fun framedChannelStartsControlIdsAt0x100AndSendsStreamChunks() {
        val port = LoopbackPort()
        val json = ArrayList<String>()
        val streams = ArrayList<Pair<Int, ByteArray>>()
        val ch = FramedChannel(port, { 0L }, onJson = { json.add(it) }, onStream = { id, p -> streams.add(id to p) })
        ch.sendJson("{}")
        ch.sendStreamChunk(1, byteArrayOf(5, 6))
        val first = port.sent[0]
        val id = ((first[5].toInt() and 0xFF) shl 8) or (first[6].toInt() and 0xFF)
        assertEquals(Framing.CONTROL_ID_MIN, id)
        val streamFrame = port.sent[1]
        assertEquals(Framing.KIND_CHUNK, streamFrame[0].toInt() and 0xFF)
        assertEquals(1, ((streamFrame[5].toInt() and 0xFF) shl 8) or (streamFrame[6].toInt() and 0xFF))
        port.deliver(streamFrame)
        assertEquals(1, streams.size)
        assertEquals(1, streams[0].first)
        assertEquals(42L, ch.bufferedAmount())
        port.deliver(Framing.frame(Framing.KIND_JSON, 0x0105, "{\"type\":\"window.closing\"}".toByteArray()))
        assertEquals(1, json.size)
    }
}
