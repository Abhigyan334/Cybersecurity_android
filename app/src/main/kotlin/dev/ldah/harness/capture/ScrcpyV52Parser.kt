package dev.ldah.harness.capture

/**
 * D92 (Slice 19): parser for the raw video stream written by the pinned scrcpy server.
 *
 * PINNED VERSION: scrcpy-server v5.2 (SHA-256 in tools/scrcpy/SHA256SUMS), server sources:
 *   server/src/main/java/com/genymobile/scrcpy/device/DesktopConnection.java
 *   server/src/main/java/com/genymobile/scrcpy/device/Streamer.java
 *   server/src/main/java/com/genymobile/scrcpy/video/SurfaceEncoder.java
 *   server/src/main/java/com/genymobile/scrcpy/Server.java
 * and the matching reader on the client side:
 *   app/src/demuxer.c (sc_demuxer_recv_header / sc_demuxer_is_session / sc_demuxer_parse_session)
 *
 * Stream layout, in this exact order (tunnel_forward=true, video only, control=false,
 * audio=false, send_dummy_byte=false, send_device_meta=true, send_stream_meta=true,
 * send_frame_meta=true):
 *   1. 64 bytes   device name (UTF-8, NUL padded)            DesktopConnection.sendDeviceMeta
 *   2. 4 bytes    codec id, big-endian: 0x68323634 = "h264"  Streamer.writeVideoHeader
 *   3. then repeated 12-byte headers:
 *      - header[0] & 0x80 != 0: session meta (12 bytes total): flag byte (bit 0 = client
 *        resized), bytes 4..7 width, bytes 8..11 height (both big-endian)  Streamer.writeSessionMeta
 *      - header[0] & 0x80 == 0: media packet: bytes 0..7 pts_flags (big-endian; bit 63 =
 *        session, bit 62 = config packet, bit 61 = key frame, low 61 bits = pts in us),
 *        bytes 8..11 packet size (big-endian), then <packet size> payload bytes.
 *        H.264 payloads from MediaCodec are Annex-B; config packets carry SPS/PPS.
 *
 * This class only parses; Annex-B to AVCC conversion is in [VideoBitstream].
 */
class ScrcpyV52Parser(
    private val maxPacketBytes: Int = 16 * 1024 * 1024,
) {
    sealed interface Event {
        data class DeviceName(val name: String) : Event
        data class CodecId(val id: Int) : Event
        data class Session(val width: Int, val height: Int, val clientResized: Boolean) : Event
        data class Packet(val ptsUs: Long, val config: Boolean, val keyframe: Boolean, val payload: ByteArray) : Event
    }

    class ScrcpyStreamException(message: String) : Exception(message)

    private enum class Stage { DEVICE_NAME, CODEC_ID, PACKETS }

    private var stage = Stage.DEVICE_NAME
    private var buffer = ByteArray(0)
    private var length = 0

    private fun append(data: ByteArray, offset: Int, count: Int) {
        if (length + count > buffer.size) {
            var next = maxOf(buffer.size * 2, length + count, 256)
            if (next > MAX_BUFFERED) next = length + count
            val grown = ByteArray(next)
            System.arraycopy(buffer, 0, grown, 0, length)
            buffer = grown
        }
        System.arraycopy(data, offset, buffer, length, count)
        length += count
    }

    private fun consume(count: Int) {
        System.arraycopy(buffer, count, buffer, 0, length - count)
        length -= count
    }

    /**
     * Feeds bytes read from the socket and returns every complete event now available.
     * A large packet can stay buffered across several calls.
     */
    fun feed(data: ByteArray, offset: Int = 0, count: Int = data.size): List<Event> {
        val out = ArrayList<Event>()
        append(data, offset, count)
        while (true) {
            when (stage) {
                Stage.DEVICE_NAME -> {
                    if (length < DEVICE_NAME_BYTES) break
                    val raw = buffer.copyOfRange(0, DEVICE_NAME_BYTES)
                    consume(DEVICE_NAME_BYTES)
                    val zero = raw.indexOf(0)
                    val end = if (zero >= 0) zero else raw.size
                    out.add(Event.DeviceName(String(raw, 0, end, Charsets.UTF_8)))
                    stage = Stage.CODEC_ID
                }
                Stage.CODEC_ID -> {
                    if (length < 4) break
                    val id = be32(buffer, 0)
                    consume(4)
                    out.add(Event.CodecId(id))
                    stage = Stage.PACKETS
                }
                Stage.PACKETS -> {
                    if (length < 12) break
                    if ((buffer[0].toInt() and 0x80) != 0) {
                        val width = be32(buffer, 4)
                        val height = be32(buffer, 8)
                        val clientResized = (buffer[3].toInt() and 1) != 0
                        consume(12)
                        if (width <= 0 || height <= 0 || width > MAX_DIMENSION || height > MAX_DIMENSION) {
                            throw ScrcpyStreamException("bad session size ${width}x$height")
                        }
                        out.add(Event.Session(width, height, clientResized))
                        continue
                    }
                    val ptsFlags = be64(buffer, 0)
                    val size = be32(buffer, 8)
                    if (size < 0 || size > maxPacketBytes) {
                        throw ScrcpyStreamException("bad packet size $size")
                    }
                    if (length < 12 + size) break
                    val payload = buffer.copyOfRange(12, 12 + size)
                    consume(12 + size)
                    val config = ((ptsFlags ushr 62) and 1L) != 0L
                    val keyframe = ((ptsFlags ushr 61) and 1L) != 0L
                    val pts = ptsFlags and PTS_MASK
                    out.add(Event.Packet(pts, config, keyframe, payload))
                }
            }
        }
        return out
    }

    companion object {
        const val DEVICE_NAME_BYTES = 64
        const val CODEC_ID_H264 = 0x68323634 // "h264"
        const val PACKET_HEADER_BYTES = 12
        const val MAX_DIMENSION = 16_384
        private const val PTS_MASK = (1L shl 61) - 1
        private const val MAX_BUFFERED = 40 * 1024 * 1024

        private fun be32(b: ByteArray, off: Int): Int =
            ((b[off].toInt() and 0xFF) shl 24) or
                ((b[off + 1].toInt() and 0xFF) shl 16) or
                ((b[off + 2].toInt() and 0xFF) shl 8) or
                (b[off + 3].toInt() and 0xFF)

        private fun be64(b: ByteArray, off: Int): Long {
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
            return v
        }
    }
}
