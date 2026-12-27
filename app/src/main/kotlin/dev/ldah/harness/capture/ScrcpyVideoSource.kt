package dev.ldah.harness.capture

import android.content.Context
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.stream.AdbStream
import dev.ldah.harness.commands.KadbShell
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * D92 (Slice 19): primary capture source. Vendored scrcpy server v5.2 (tools/scrcpy/) is
 * pushed to /data/local/tmp over the existing single ADB entry and launched as the shell
 * user with `app_process`, `tunnel_forward=true`, `control=false`, `audio=false`, a fixed
 * scid and explicit `video_codec=h264`, `max_size`, `video_bit_rate` (and `max_fps`).
 * The video socket is `localabstract:scrcpy_<scid>` opened through the same ADB entry:
 * no adb server, no `adb forward`, no network listener on the device.
 *
 * The stream is parsed by [ScrcpyV52Parser] (pinned version) and converted from Annex-B to
 * AVCC ([VideoBitstream]) before it is handed to [VideoStreamer]. The server process is
 * killed by [close] (stop, session end, window close, stream failure).
 */
class ScrcpyVideoSource(
    private val app: Context,
    private val shell: KadbShell,
    private val port: Int,
    private val deviceWidth: Int,
    private val deviceHeight: Int,
    private val maxSize: Int,
    private val bitRate: Int,
    private val maxFps: Int,
    private val log: (String) -> Unit = {},
) : VideoSource {
    class VideoSourceException(message: String) : Exception(message)

    private val parser = ScrcpyV52Parser()
    private val closed = AtomicBoolean(false)
    private val queue = ArrayDeque<VideoEvent>()

    @Volatile
    private var conn: Kadb? = null

    @Volatile
    private var stream: AdbStream? = null

    @Volatile
    private var launchConn: Kadb? = null

    private var launchThread: Thread? = null
    private var width = 0
    private var height = 0
    private var csd: VideoBitstream.AvcConfig? = null
    private var sentWidth = 0
    private var sentHeight = 0
    private var sentCodec = ""
    private var codecSeen = false

    /** Pushes the pinned server jar, launches it and connects the video socket. */
    fun start() {
        val jar = extractAsset()
        if (!shell.push(jar, REMOTE_PATH)) {
            throw VideoSourceException("server_push_failed")
        }
        val line = launchLine(maxSize, bitRate, maxFps)
        val t = Thread({
            try {
                Kadb.create("127.0.0.1", port).use { k ->
                    launchConn = k
                    val response = k.shell(line)
                    log("LDAH_VIDEO_SERVER_EXIT exit=${response.exitCode}")
                }
            } catch (t: Throwable) {
                log("LDAH_VIDEO_SERVER_THREAD_END error=${t.javaClass.simpleName}")
            }
        }, "ldah-scrcpy-server")
        t.isDaemon = true
        launchThread = t
        t.start()
        connectSocket()
    }

    private fun extractAsset(): File {
        val dest = File(app.cacheDir, ASSET_NAME)
        if (!dest.isFile || dest.length() == 0L) {
            app.assets.open(ASSET_NAME).use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
        }
        return dest
    }

    private fun connectSocket() {
        var last: Throwable? = null
        val deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline && !closed.get()) {
            var k: Kadb? = null
            try {
                k = Kadb.create("127.0.0.1", port)
                val s = k.open(SOCKET_SERVICE)
                conn = k
                stream = s
                log("LDAH_VIDEO_SOCKET_CONNECTED service=$SOCKET_SERVICE")
                return
            } catch (t: Throwable) {
                last = t
                runCatching { k?.close() }
                runCatching { Thread.sleep(200L) }
            }
        }
        throw VideoSourceException("socket_connect_failed ${last?.javaClass?.simpleName ?: "timeout"}")
    }

    override fun next(): VideoEvent? {
        while (true) {
            if (queue.isNotEmpty()) return queue.removeFirst()
            if (closed.get()) return null
            val s = stream ?: return null
            val buffer = okio.Buffer()
            val n = try {
                s.source.read(buffer, 32768L)
            } catch (t: Throwable) {
                if (!closed.get()) log("LDAH_VIDEO_READ_ERROR error=${t.javaClass.simpleName}")
                return null
            }
            if (n < 0) {
                if (!closed.get()) log("LDAH_VIDEO_STREAM_EOF")
                return null
            }
            val chunk = buffer.readByteArray()
            val events = try {
                parser.feed(chunk)
            } catch (t: Throwable) {
                log("LDAH_VIDEO_PARSE_ERROR detail=${t.message ?: t.javaClass.simpleName}")
                return null
            }
            for (ev in events) handle(ev)
        }
    }

    private fun handle(ev: ScrcpyV52Parser.Event) {
        when (ev) {
            is ScrcpyV52Parser.Event.DeviceName ->
                log("LDAH_VIDEO_SERVER_DEVICE name_len=${ev.name.length}")
            is ScrcpyV52Parser.Event.CodecId -> {
                codecSeen = true
                if (ev.id != ScrcpyV52Parser.CODEC_ID_H264) {
                    log("LDAH_VIDEO_CODEC_UNSUPPORTED id=0x%08x".format(ev.id))
                } else {
                    log("LDAH_VIDEO_CODEC codec=h264")
                }
            }
            is ScrcpyV52Parser.Event.Session -> {
                width = ev.width
                height = ev.height
                log("LDAH_VIDEO_SESSION width=$width height=$height client_resized=${ev.clientResized}")
                maybeEmitConfig()
            }
            is ScrcpyV52Parser.Event.Packet -> {
                if (ev.config) {
                    val parsed = VideoBitstream.avcConfigFromAnnexB(ev.payload)
                    if (parsed != null) {
                        csd = parsed
                        log("LDAH_VIDEO_CSD bytes=${parsed.avcc.size} codec_string=${parsed.codecString}")
                        maybeEmitConfig()
                    } else {
                        log("LDAH_VIDEO_CONFIG_UNPARSED bytes=${ev.payload.size}")
                    }
                } else if (csd != null && width > 0 && height > 0 && codecSeen) {
                    val avcc = VideoBitstream.annexBToAvcc(ev.payload)
                    queue.add(VideoEvent.Frame(VideoPacket(ev.ptsUs, ev.keyframe, avcc)))
                }
            }
        }
    }

    private fun maybeEmitConfig() {
        val c = csd ?: return
        if (width <= 0 || height <= 0) return
        if (width == sentWidth && height == sentHeight && sentCodec == c.codecString) return
        sentWidth = width
        sentHeight = height
        sentCodec = c.codecString
        queue.add(
            VideoEvent.Config(
                VideoConfig(
                    captureSource = CAPTURE_SOURCE,
                    codec = "h264",
                    width = width,
                    height = height,
                    deviceWidth = deviceWidth,
                    deviceHeight = deviceHeight,
                    csdAvcc = c.avcc,
                    codecString = c.codecString,
                    osIndicator = false,
                ),
            ),
        )
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { stream?.close() }
        runCatching { conn?.close() }
        runCatching { launchConn?.close() }
        stream = null
        conn = null
        launchConn = null
        // Kill the pinned server process. The pattern is built from a variable so this shell
        // command line does not match itself.
        val result = shell.exec("P=com.genymobile.scrcpy; pkill -f \"\$P.Server\"; true")
        log("LDAH_VIDEO_SERVER_KILL exit=${result?.exitCode ?: -1}")
        runCatching { launchThread?.join(1500L) }
        launchThread = null
    }

    companion object {
        /** The pinned scrcpy server version (the only place the version string lives). */
        const val SERVER_VERSION = "5.2"
        const val SERVER_SHA256 = "24c077cb675b72adfa759e9d46a561585201a999fba172e196de85c71aae7e56"
        const val ASSET_NAME = "scrcpy-server-v5.2.jar"
        const val REMOTE_PATH = "/data/local/tmp/ldah-scrcpy-server.jar"
        const val SCID = 0x4C444148
        const val CAPTURE_SOURCE = "scrcpy"
        const val SUBSTREAM_VIDEO = 1
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val SOCKET_SERVICE = "localabstract:scrcpy_4c444148"

        fun launchLine(maxSize: Int, bitRate: Int, maxFps: Int): String =
            "CLASSPATH=$REMOTE_PATH app_process / com.genymobile.scrcpy.Server $SERVER_VERSION " +
                "scid=4c444148 tunnel_forward=true control=false audio=false video=true " +
                "video_codec=h264 max_size=$maxSize video_bit_rate=$bitRate max_fps=$maxFps " +
                "send_dummy_byte=false send_device_meta=true send_stream_meta=true send_frame_meta=true " +
                "cleanup=false power_off_on_close=false log_level=info"
    }
}
