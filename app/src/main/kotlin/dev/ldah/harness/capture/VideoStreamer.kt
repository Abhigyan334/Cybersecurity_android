package dev.ldah.harness.capture

import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import dev.ldah.harness.relay.RelayAudit
import dev.ldah.harness.relay.RelayBase64
import dev.ldah.harness.transport.Framing
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** D91: the sink a [VideoStreamer] writes to (the framed P2P data channel while bound). */
interface VideoStreamSink {
    fun sendJson(text: String)
    fun sendStreamChunk(substreamId: Int, payload: ByteArray)
    fun bufferedAmount(): Long
}

/**
 * D91/D93/D94 (Slice 19): turns a [VideoSource] into `video.config` JSON control messages
 * and `0x02` stream chunks on substream 1.
 *
 * - Budgets (D94): fps ceiling (frames arriving faster than the ceiling are dropped, never
 *   queued), bitrate and max_size come from the launch options in the capture source,
 *   backpressure (data channel buffered amount above [backpressureBytes] drops
 *   non-keyframes first), and a stall timeout (no frame for [stallMs] restarts the source
 *   once; a second stall stops the stream and audits `stalled`).
 * - Lifecycle (D93): started by the session after the binding is verified, stopped on
 *   session end, window close or channel loss. Audit rows `video_stream_started` and
 *   `video_stream_stopped` carry capture_source, codec, width, height, frames_sent,
 *   bytes_sent, duration_ms and stop_reason, all with transport=p2p.
 */
class VideoStreamer(
    private val sourceFactory: () -> VideoSource,
    private val sink: VideoStreamSink,
    private val audit: RelayAudit,
    private val maxFps: Int = DEFAULT_MAX_FPS,
    private val maxBitrateBps: Int = DEFAULT_MAX_BITRATE_BPS,
    private val maxSize: Int = DEFAULT_MAX_SIZE,
    private val backpressureBytes: Long = DEFAULT_BACKPRESSURE_BYTES,
    private val stallMs: Long = DEFAULT_STALL_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val log: (String) -> Unit = {},
) {
    private val stopRequested = AtomicBoolean(false)
    private val stallFired = AtomicBoolean(false)
    private val restartRequested = AtomicBoolean(false)
    private val lastProgressAt = AtomicLong(0)
    private val stoppedRowWritten = AtomicBoolean(false)

    @Volatile
    private var stopReason: String? = null

    @Volatile
    private var source: VideoSource? = null

    @Volatile
    private var thread: Thread? = null

    @Volatile
    private var watchdog: Thread? = null

    @Volatile
    private var startedRowWritten = false

    @Volatile
    private var captureSource = "scrcpy"

    @Volatile
    private var codecString = ""

    @Volatile
    private var width = 0

    @Volatile
    private var height = 0

    @Volatile
    private var osIndicator = false

    @Volatile
    private var csd: ByteArray = ByteArray(0)

    private var framesSent = 0
    private var bytesSent = 0L
    private var dropped = 0
    private var droppedBackpressure = 0
    private var restartCount = 0
    private var startWall = 0L
    private var lastSentWall = 0L
    private var firstFrameLogged = false

    fun start() {
        if (thread?.isAlive == true) return
        stopRequested.set(false)
        stoppedRowWritten.set(false)
        stallFired.set(false)
        stopReason = null
        startWall = clock()
        lastProgressAt.set(startWall)
        val t = Thread({ runStream() }, "ldah-video-stream")
        t.isDaemon = true
        thread = t
        t.start()
        val w = Thread({ watchStall() }, "ldah-video-watchdog")
        w.isDaemon = true
        watchdog = w
        w.start()
    }

    /** D98: the decoder lost sync; restart the source once (no keyframe request path). */
    fun requestRestart() {
        if (thread?.isAlive != true || stopRequested.get()) return
        if (restartRequested.compareAndSet(false, true)) {
            log("LDAH_VIDEO_RESTART_DECODER_RESET")
            runCatching { source?.close() }
        }
    }

    /** Stops the stream, kills the capture source and writes the stop row before returning. */
    fun stop(reason: String) {
        if (stopReason == null) stopReason = reason
        stopRequested.set(true)
        runCatching { source?.close() }
        runCatching { thread?.join(4000L) }
        // If the reader thread could not finish, still write the stop row once.
        writeStoppedIfNeeded()
    }

    private fun runStream() {
        var endReason = "source_ended"
        try {
            while (!stopRequested.get()) {
                lastProgressAt.set(clock())
                val src = try {
                    sourceFactory()
                } catch (t: Throwable) {
                    endReason = "source_failed"
                    log("LDAH_VIDEO_SOURCE_FAILED error=${t.javaClass.simpleName} detail=${t.message ?: ""}")
                    break
                }
                source = src
                lastProgressAt.set(clock())
                while (!stopRequested.get()) {
                    val ev = try {
                        src.next()
                    } catch (t: Throwable) {
                        log("LDAH_VIDEO_SOURCE_ERROR error=${t.javaClass.simpleName}")
                        null
                    }
                    if (ev == null) {
                        if (stopRequested.get()) {
                            endReason = stopReason ?: "stopped"
                            break
                        }
                        if (restartRequested.getAndSet(false)) {
                            restartCount += 1
                            log("LDAH_VIDEO_RESTART timeout_ms=$stallMs restarts=$restartCount")
                            runCatching { src.close() }
                            break
                        }
                        if (stallFired.getAndSet(false)) {
                            if (restartCount == 0) {
                                restartCount += 1
                                log("LDAH_VIDEO_STALL_RESTART timeout_ms=$stallMs")
                                runCatching { src.close() }
                                break
                            }
                            endReason = "stalled"
                            log("LDAH_VIDEO_STALL_STOP restart_count=$restartCount")
                            stopRequested.set(true)
                            break
                        }
                        endReason = if (restartCount > 0) "source_ended" else "source_ended"
                        stopRequested.set(true)
                        break
                    }
                    lastProgressAt.set(clock())
                    when (ev) {
                        is VideoEvent.Config -> onConfig(ev.config)
                        is VideoEvent.Frame -> onFrame(ev.packet)
                    }
                }
                runCatching { src.close() }
                source = null
            }
        } finally {
            val reason = stopReason ?: endReason
            stopReason = reason
            writeStoppedIfNeeded()
            log(
                "LDAH_VIDEO_STREAMER_EXIT reason=$reason frames=$framesSent bytes=$bytesSent " +
                    "dropped=$dropped restarts=$restartCount",
            )
        }
    }

    private fun watchStall() {
        while (thread?.isAlive == true) {
            runCatching { Thread.sleep(500L) }
            if (stopRequested.get()) continue
            val idle = clock() - lastProgressAt.get()
            if (idle > stallMs && stallFired.compareAndSet(false, true)) {
                log("LDAH_VIDEO_STALL idle_ms=$idle timeout_ms=$stallMs")
                runCatching { source?.close() }
            }
        }
    }

    private fun onConfig(config: VideoConfig) {
        captureSource = config.captureSource
        codecString = config.codecString
        width = config.width
        height = config.height
        osIndicator = config.osIndicator
        csd = config.csdAvcc
        if (!startedRowWritten) {
            startedRowWritten = true
            runCatching {
                audit.videoStreamStarted(
                    captureSource = config.captureSource,
                    codec = config.codec,
                    width = config.width,
                    height = config.height,
                    osIndicator = config.osIndicator,
                )
            }.onFailure { log("LDAH_VIDEO_START_AUDIT_FAILED error=${it.javaClass.simpleName}") }
            log(
                "LDAH_VIDEO_STREAM_STARTED capture_source=${config.captureSource} codec=${config.codec} " +
                    "width=${config.width} height=${config.height} codec_string=${config.codecString} " +
                    "csd_bytes=${config.csdAvcc.size} os_indicator=${config.osIndicator}",
            )
        }
        val message = linkedMapOf<String, JsonValue>(
            "type" to JsonValue.Str("video.config"),
            "substream" to JsonValue.Num(ScrcpyVideoSource.SUBSTREAM_VIDEO.toDouble()),
            "capture_source" to JsonValue.Str(config.captureSource),
            "codec" to JsonValue.Str(config.codec),
            "width" to JsonValue.Num(config.width.toDouble()),
            "height" to JsonValue.Num(config.height.toDouble()),
            "device_width" to JsonValue.Num(config.deviceWidth.toDouble()),
            "device_height" to JsonValue.Num(config.deviceHeight.toDouble()),
            "codec_string" to JsonValue.Str(config.codecString),
            "csd" to JsonValue.Str(RelayBase64.encode(config.csdAvcc)),
            "os_indicator" to JsonValue.Bool(config.osIndicator),
            "max_fps" to JsonValue.Num(maxFps.toDouble()),
            "max_bitrate_bps" to JsonValue.Num(maxBitrateBps.toDouble()),
            "max_size" to JsonValue.Num(maxSize.toDouble()),
        )
        sink.sendJson(Rfc8785.canonicalize(JsonValue.Obj(message)))
        log(
            "LDAH_VIDEO_CONFIG_SENT width=${config.width} height=${config.height} " +
                "codec_string=${config.codecString}",
        )
    }

    private fun onFrame(packet: VideoPacket) {
        if (codecString.isEmpty() || width <= 0) return
        val now = clock()
        val minIntervalMs = if (maxFps > 0) 1000L / maxFps else 0L
        if (!packet.keyframe && firstFrameLogged && minIntervalMs > 0 && now - lastSentWall < minIntervalMs) {
            dropped += 1
            return
        }
        if (!packet.keyframe && sink.bufferedAmount() > backpressureBytes) {
            dropped += 1
            droppedBackpressure += 1
            if (droppedBackpressure == 1 || droppedBackpressure % 30 == 0) {
                log("LDAH_VIDEO_BACKPRESSURE dropped=$droppedBackpressure buffered=${sink.bufferedAmount()}")
            }
            return
        }
        sendFrame(packet)
        lastSentWall = now
        framesSent += 1
        bytesSent += packet.payload.size.toLong()
        if (!firstFrameLogged) {
            firstFrameLogged = true
            log(
                "LDAH_VIDEO_FIRST_FRAME pts_us=${packet.ptsUs} keyframe=${packet.keyframe} " +
                    "bytes=${packet.payload.size}",
            )
        }
    }

    private fun sendFrame(packet: VideoPacket) {
        val payload = packet.payload
        val frameLen = payload.size
        val header = 17
        val maxChunk = Framing.MAX_CHUNK_PAYLOAD - header
        var offset = 0
        do {
            val take = minOf(maxChunk, frameLen - offset)
            val chunk = ByteArray(header + take)
            chunk[0] = (if (packet.keyframe) 1 else 0).toByte()
            val pts = packet.ptsUs and ((1L shl 61) - 1)
            for (i in 0 until 8) chunk[1 + i] = ((pts ushr (56 - i * 8)) and 0xFF).toByte()
            chunk[9] = ((frameLen ushr 24) and 0xFF).toByte()
            chunk[10] = ((frameLen ushr 16) and 0xFF).toByte()
            chunk[11] = ((frameLen ushr 8) and 0xFF).toByte()
            chunk[12] = (frameLen and 0xFF).toByte()
            chunk[13] = ((offset ushr 24) and 0xFF).toByte()
            chunk[14] = ((offset ushr 16) and 0xFF).toByte()
            chunk[15] = ((offset ushr 8) and 0xFF).toByte()
            chunk[16] = (offset and 0xFF).toByte()
            System.arraycopy(payload, offset, chunk, header, take)
            sink.sendStreamChunk(ScrcpyVideoSource.SUBSTREAM_VIDEO, chunk)
            offset += take
        } while (offset < frameLen)
    }

    private fun writeStoppedIfNeeded() {
        if (!startedRowWritten) return
        if (!stoppedRowWritten.compareAndSet(false, true)) return
        val reason = stopReason ?: "stopped"
        val duration = (clock() - startWall).coerceAtLeast(0)
        runCatching {
            audit.videoStreamStopped(
                captureSource = captureSource,
                codec = "h264",
                width = width,
                height = height,
                framesSent = framesSent,
                bytesSent = bytesSent,
                durationMs = duration,
                stopReason = reason,
                droppedFrames = dropped,
                osIndicator = osIndicator,
            )
        }.onFailure { log("LDAH_VIDEO_STOP_AUDIT_FAILED error=${it.javaClass.simpleName}") }
        log(
            "LDAH_VIDEO_STREAM_STOPPED stop_reason=$reason frames_sent=$framesSent " +
                "bytes_sent=$bytesSent duration_ms=$duration dropped=$dropped",
        )
    }

    companion object {
        const val DEFAULT_MAX_FPS = 15
        const val DEFAULT_MAX_BITRATE_BPS = 1_500_000
        const val DEFAULT_MAX_SIZE = 720
        const val DEFAULT_BACKPRESSURE_BYTES = 512L * 1024L
        const val DEFAULT_STALL_MS = 8_000L
    }
}
