package dev.ldah.harness.capture

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.view.Surface
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * D91/D96 (Slice 19): fallback capture source behind the same [VideoSource] interface.
 * It encodes a VirtualDisplay fed by an already granted [MediaProjection] with MediaCodec
 * (video/avc, surface input) and emits our own format; rows written for this source carry
 * `os_indicator=true` (the OS shows the MediaProjection indicator on the phone).
 *
 * The scrcpy route delivered frames in the emulator, so this fallback is not the active
 * path in CI and no consent flow is wired to it (see KNOWN_LIMITS.md); the class is kept
 * behind [VideoSource] so a swap needs no change in `web/`.
 */
class MediaProjectionVideoSource(
    private val app: Context,
    private val projection: MediaProjection,
    private val width: Int,
    private val height: Int,
    private val densityDpi: Int,
    private val bitRate: Int,
    private val maxFps: Int,
    private val log: (String) -> Unit = {},
) : VideoSource {
    class VideoSourceException(message: String) : Exception(message)

    private val closed = AtomicBoolean(false)
    private val queue = LinkedBlockingQueue<VideoEvent>()
    private var display: VirtualDisplay? = null
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var thread: Thread? = null
    private var csd: VideoBitstream.AvcConfig? = null
    private var configSent = false
    private var outWidth = width
    private var outHeight = height

    fun start() {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, maxFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        val encoder = try {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        } catch (t: Throwable) {
            throw VideoSourceException("encoder_unavailable ${t.javaClass.simpleName}")
        }
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val input = encoder.createInputSurface()
            encoder.start()
            codec = encoder
            surface = input
            display = projection.createVirtualDisplay(
                "ldah-mirror",
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                input,
                null,
                null,
            )
        } catch (t: Throwable) {
            runCatching { encoder.release() }
            throw VideoSourceException("projection_start_failed ${t.javaClass.simpleName}")
        }
        val t = Thread({ pump() }, "ldah-projection-video")
        t.isDaemon = true
        thread = t
        t.start()
        log("LDAH_VIDEO_PROJECTION_STARTED width=$width height=$height os_indicator=true")
    }

    private fun pump() {
        val encoder = codec ?: return
        val info = MediaCodec.BufferInfo()
        try {
            while (!closed.get()) {
                val index = encoder.dequeueOutputBuffer(info, 10_000L)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = encoder.outputFormat
                    if (f.containsKey(MediaFormat.KEY_WIDTH)) outWidth = f.getInteger(MediaFormat.KEY_WIDTH)
                    if (f.containsKey(MediaFormat.KEY_HEIGHT)) outHeight = f.getInteger(MediaFormat.KEY_HEIGHT)
                    continue
                }
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) continue
                if (index < 0) continue
                val buffer = encoder.getOutputBuffer(index) ?: run {
                    encoder.releaseOutputBuffer(index, false)
                    continue
                }
                val bytes = ByteArray(info.size)
                buffer.position(info.offset)
                buffer.get(bytes, 0, info.size)
                encoder.releaseOutputBuffer(index, false)
                val config = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                if (config) {
                    val parsed = VideoBitstream.avcConfigFromAnnexB(bytes) ?: continue
                    csd = parsed
                    emitConfig()
                } else if (csd != null) {
                    if (!configSent) emitConfig()
                    queue.offer(
                        VideoEvent.Frame(
                            VideoPacket(info.presentationTimeUs, key, VideoBitstream.annexBToAvcc(bytes)),
                        ),
                    )
                }
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
            }
        } catch (t: Throwable) {
            if (!closed.get()) log("LDAH_VIDEO_PROJECTION_ERROR error=${t.javaClass.simpleName}")
        }
    }

    private fun emitConfig() {
        val c = csd ?: return
        configSent = true
        queue.offer(
            VideoEvent.Config(
                VideoConfig(
                    captureSource = CAPTURE_SOURCE,
                    codec = "h264",
                    width = outWidth,
                    height = outHeight,
                    deviceWidth = width,
                    deviceHeight = height,
                    csdAvcc = c.avcc,
                    codecString = c.codecString,
                    osIndicator = true,
                ),
            ),
        )
    }

    override fun next(): VideoEvent? {
        while (true) {
            val ev = queue.poll(200L, TimeUnit.MILLISECONDS)
            if (ev != null) return ev
            if (closed.get()) return null
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { display?.release() }
        display = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { surface?.release() }
        surface = null
        thread?.interrupt()
        thread = null
        log("LDAH_VIDEO_PROJECTION_STOPPED")
    }

    companion object {
        const val CAPTURE_SOURCE = "media_projection"
    }
}
