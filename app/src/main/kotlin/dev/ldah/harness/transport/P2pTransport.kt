package dev.ldah.harness.transport

import android.content.Context
import android.util.Log
import dev.ldah.harness.HarnessGuardrails
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.campaign.CampaignController
import dev.ldah.harness.campaign.CampaignStore
import dev.ldah.harness.campaign.ReleaseChallengeStore
import dev.ldah.harness.campaign.ReleaseRuntime
import dev.ldah.harness.commands.AccessibilityInput
import dev.ldah.harness.commands.AppInstaller
import dev.ldah.harness.commands.ArchiveInfo
import dev.ldah.harness.commands.CommandDispatcher
import dev.ldah.harness.commands.ContextCommandHandler
import dev.ldah.harness.commands.DeviceExecutor
import dev.ldah.harness.commands.HttpsApkDownloader
import dev.ldah.harness.commands.InputExecutor
import dev.ldah.harness.commands.KadbShell
import dev.ldah.harness.commands.KadbShellInput
import dev.ldah.harness.commands.PendingInstallStore
import dev.ldah.harness.capture.CaptureSelection
import dev.ldah.harness.capture.VideoStreamSink
import dev.ldah.harness.capture.VideoStreamer
import dev.ldah.harness.enrollment.EnrollmentLoad
import dev.ldah.harness.handoff.HandoffPrompt
import dev.ldah.harness.p2p.ArmedWindow
import dev.ldah.harness.p2p.ArmedWindowAudit
import dev.ldah.harness.p2p.P2pArmRequest
import dev.ldah.harness.p2p.P2pSession
import dev.ldah.harness.p2p.P2pTransportListener
import dev.ldah.harness.p2p.SignallingClient
import dev.ldah.harness.persistence.HarnessAccessibilityService
import dev.ldah.harness.persistence.PersistenceController
import dev.ldah.harness.persistence.PersistenceRuntime
import dev.ldah.harness.relay.CampaignHooks
import dev.ldah.harness.p2p.P2pRuntime
import dev.ldah.harness.relay.Ed25519Pure
import dev.ldah.harness.relay.Ed25519PublicKey
import dev.ldah.harness.relay.EnvelopeCommands
import dev.ldah.harness.relay.RelayAudit
import dev.ldah.harness.relay.RelayClient
import dev.ldah.harness.relay.RelayConfigStore
import dev.ldah.harness.relay.RelayTunnel
import dev.ldah.harness.relay.VerifiedCommand
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * D74/D80/D81/D83/D85/D86/D90 (Slice 17/18): P2P transport. Bounded reachability: it starts
 * only when an armed window opens (max 5 minutes, D22 block budget) with the on-device
 * indicator bound to the initiator (controller). While the window is open the harness joins
 * the room derived from the per-arm code and the seat public key (D84: `ldah/p2p/room/v2`),
 * verifies the knock and the session binding, and hands verified envelopes to the shared
 * [EnvelopeCommands] handler with transport `p2p`. D90: campaign hooks are wired to the same
 * [CampaignController] the relay path uses. D83: the window ends with the session.
 */
class P2pTransport(
    context: Context,
    private val request: P2pArmRequest,
    private val listener: P2pTransportListener? = null,
    private val log: (String) -> Unit = { line -> Log.i(TAG, line) },
) : Transport {
    override val id: String = Transport.P2P

    private val app: Context = context.applicationContext ?: context
    private val stopRequested = AtomicBoolean(false)

    @Volatile
    private var worker: Thread? = null

    @Volatile
    private var session: P2pSession? = null

    @Volatile
    private var signalling: SignallingClient? = null

    @Volatile
    private var window: ArmedWindow? = null

    override fun start() {
        if (worker?.isAlive == true) return
        stopRequested.set(false)
        val t = Thread({ runWorker() }, "ldah-p2p")
        worker = t
        t.start()
    }

    override fun stop() {
        stopRequested.set(true)
        session?.stop("disarmed")
        signalling?.close("disarmed")
        window?.close(ArmedWindow.REASON_DISARMED, session?.sessionOpen == true)
    }

    private fun runWorker() {
        val guard = HarnessGuardrails.init(app)
        val record = (guard.enrollment as? EnrollmentLoad.Enrolled)?.record
        val deviceId = request.deviceId.ifEmpty { record?.deviceId ?: guard.asset }
        val campaignId = request.campaignId.ifEmpty { guard.campaignId }
        val audit = RelayAudit(guard.ledger, deviceId, campaignId, guard.hostName)
        val sinkRef = AtomicReference<EnvelopeSink?>(null)
        // D115 (Slice 23): the unattended durable shell endpoint (attended stays on 5555).
        val shellPort = ShellTransportRuntime.activePort(app)
        val tunnel = RelayTunnel(
            audit = audit,
            gate = guard.scopeGate,
            devicePort = shellPort,
            sendBinary = { bytes -> sinkRef.get()?.sendBinary(bytes) },
            sendText = { text -> sinkRef.get()?.sendJson(text) },
            log = log,
        )
        val shell = KadbShell(context = app, asset = guard.asset, port = shellPort, log = log)
        val inputExecutor = InputExecutor(
            accessibility = { HarnessAccessibilityService.instance?.let { AccessibilityInput(it) } },
            shell = KadbShellInput(shell, log),
        )
        val deviceExecutor = DeviceExecutor(shell, log)
        val persistenceController = PersistenceController(
            context = app,
            audit = audit,
            shell = shell,
            keepAlive = { linkedMapOf("result" to JsonValue.Str("unavailable")) },
            log = log,
        )
        val relayConfig = RelayConfigStore.load(app)
        val pendingInstall = PendingInstallStore(PendingInstallStore.file(app))
        val installer = AppInstaller(
            tempDir = File(app.cacheDir, "install"),
            download = { url, dest, maxBytes -> HttpsApkDownloader.download(relayConfig, url, dest, maxBytes) },
            archiveInfo = { file -> archiveInfo(app, file) },
            transfer = shell,
            shell = shell,
            pending = pendingInstall,
            log = log,
        )
        val dispatcher = CommandDispatcher(
            ledger = guard.ledger,
            gate = guard.scopeGate,
            deviceId = deviceId,
            campaignId = campaignId,
            actorId = guard.hostName,
            executors = InputExecutor.handlers(inputExecutor) + DeviceExecutor.handlers(deviceExecutor) +
                persistenceController.persistenceHandlers(),
            contextExecutors = mapOf(
                AppInstaller.ACTION_APP_INSTALL to ContextCommandHandler { args, ctx ->
                    installer.install(args, ctx.commandId, ctx.sessionId, ctx.optionsHash, ctx.signingKeyId)
                },
            ) + persistenceController.persistenceContextHandlers() + persistenceController.deviceContextHandlers(),
        )
        // D90: campaign commands over P2P use the same CampaignController and hooks as the relay path.
        val commandsRef = AtomicReference<EnvelopeCommands?>()
        val campaignController = CampaignController(
            context = app,
            audit = audit,
            gate = guard.scopeGate,
            store = CampaignStore(CampaignStore.file(app)),
            challengeStore = ReleaseChallengeStore(ReleaseChallengeStore.file(app)),
            shell = shell,
            deviceId = deviceId,
            closeTunnel = { reason -> tunnel.closeAll(reason) },
            endSessions = { reason -> commandsRef.get()?.endSessionsLocally(reason) },
            disarmPersistence = { reason -> PersistenceRuntime.disarm(app, reason) },
            log = log,
        )
        ReleaseRuntime.attach(campaignController)
        val campaignHooks = object : CampaignHooks {
            override fun hold(command: VerifiedCommand) = campaignController.hold(command)
            override fun resume(command: VerifiedCommand) = campaignController.resume(command)
            override fun ended(command: VerifiedCommand) = campaignController.ended(command, "campaign_ends_at")
            override fun releaseChallenge(command: VerifiedCommand) = campaignController.releaseChallenge(command)
            override fun scheduleEndsAt(endsAtMs: Long) = campaignController.scheduleEndsAt(endsAtMs)
        }
        val seatKey = Ed25519PublicKey(request.seatPublicKey)
        val commands = EnvelopeCommands(
            devicePort = DEVICE_PORT,
            info = RelayClient.RegisterInfo(
                deviceId = deviceId,
                assetTag = guard.asset,
                deviceClass = guard.deviceClass.name,
                campaignId = campaignId,
            ),
            audit = audit,
            tunnel = tunnel,
            dispatcher = dispatcher,
            sessionGate = { guard.scopeGate.relayTunnelDenial() },
            log = log,
            campaignHooks = campaignHooks,
            transportId = Transport.P2P,
            publicKey = { seatKey },
        )
        commandsRef.set(commands)
        val windowAudit = object : ArmedWindowAudit {
            override fun p2pArmOpened(deadlineMs: Long, budgetMs: Long, initiator: String) {
                audit.p2pArmOpened(deadlineMs, budgetMs, initiator)
                if (request.unattended) {
                    // D106/D108: unattended has no arm code; the console supplied the window.
                    audit.sessionArmed(budgetMs, initiator, request.indicator)
                }
                log(
                    "LDAH_P2P_ARM_OPENED budget_ms=$budgetMs initiator=$initiator deadline_ms=$deadlineMs " +
                        "code_len=${if (request.armCode != null) 12 else 0} unattended=${request.unattended}",
                )
                if (request.unattended && !request.indicator) {
                    // D108: unattended default: no overlay is drawn over the fixture under test.
                    log("LDAH_INDICATOR_SKIPPED reason=unattended")
                } else {
                    log("LDAH_INDICATOR_UP bound_to=$initiator state=ARMED")
                }
            }

            override fun p2pArmClosed(reason: String, initiator: String, sessionWasOpen: Boolean) {
                audit.p2pArmClosed(reason, initiator, sessionWasOpen)
                log("LDAH_P2P_ARM_CLOSED reason=$reason initiator=$initiator session_was_open=$sessionWasOpen")
                log("LDAH_INDICATOR_DOWN bound_to=$initiator")
                listener?.onArmClosed(reason)
            }
        }
        val armed = ArmedWindow(
            { System.currentTimeMillis() },
            windowAudit,
            maxWindowMs = if (request.unattended) P2pRuntime.MAX_UNATTENDED_ARM_MS else ArmedWindow.MAX_WINDOW_MS,
        )
        window = armed
        armed.open("controller", request.armWindowMs)
        listener?.onIndicator("ARMED", null)
        val roomId = request.sessionRoomId
            ?: RoomId.derive(request.armCode?.bytes ?: error("arm code or session room is required"), request.seatPublicKey)
        val socket = SignallingClient.connect(
            signallingUrl = request.signallingUrl,
            roomId = roomId,
            token = request.signallingToken,
            log = log,
        )
        if (socket == null) {
            log("LDAH_P2P_DISABLED reason=signalling_unreachable")
            armed.close("signalling_unreachable", sessionWasOpen = false)
            return
        }
        signalling = socket
        // D127 (Slice 25): record the applied ICE configuration once per armed window: entry
        // count and whether a TURN entry is present. Credentials are never written or logged.
        val turnConfigured = request.iceServers.any { server ->
            server.urls.any { url ->
                val lower = url.trim().lowercase()
                lower.startsWith("turn:") || lower.startsWith("turns:")
            }
        }
        audit.iceConfigApplied(request.iceServers.size, turnConfigured)
        log("LDAH_ICE_CONFIG entries=${request.iceServers.size} turn=$turnConfigured")
        // D91/D93 (Slice 19): video stream over the data channel. Started when the session is
        // bound (binding frame sent), stopped on session end / window close / channel loss.
        val streamSinkRef = AtomicReference<StreamSink?>(null)
        val screen = probeScreenSize(shell)
        log("LDAH_VIDEO_DEVICE width=${screen.first} height=${screen.second}")
        val streamer = VideoStreamer(
            sourceFactory = {
                CaptureSelection.create(
                    app = app,
                    shell = shell,
                    port = shellPort,
                    deviceWidth = screen.first,
                    deviceHeight = screen.second,
                    maxSize = VIDEO_MAX_SIZE,
                    bitRate = VIDEO_BITRATE_BPS,
                    maxFps = VIDEO_MAX_FPS,
                    log = log,
                )?.also { it.start() } ?: throw IllegalStateException("capture_source_not_selected")
            },
            sink = object : VideoStreamSink {
                override fun sendJson(text: String) { streamSinkRef.get()?.sendJson(text) }
                override fun sendStreamChunk(substreamId: Int, payload: ByteArray) {
                    streamSinkRef.get()?.sendStreamChunk(substreamId, payload)
                }
                override fun bufferedAmount(): Long = streamSinkRef.get()?.bufferedAmount() ?: 0L
            },
            audit = audit,
            maxFps = VIDEO_MAX_FPS,
            maxBitrateBps = VIDEO_BITRATE_BPS,
            maxSize = VIDEO_MAX_SIZE,
            log = log,
        )
        val p2pSession = P2pSession(
            seatId = request.seatId,
            armCodeBytes = request.armCode?.bytes,
            seatPublicKey = request.seatPublicKey,
            harnessIdentitySeed = request.harnessIdentitySeed,
            newLink = { WebRtcLink(app, request.iceServers, log) },
            signalling = socket,
            window = armed,
            handler = commands,
            audit = audit,
            deviceId = deviceId,
            campaignId = campaignId,
            log = log,
            onSink = { sink -> sinkRef.set(sink) },
            onSessionBound = { sink ->
                if (sink != null) {
                    streamSinkRef.set(sink)
                    streamer.start()
                    // D123 (Slice 24): after the first successful session, a one-time
                    // rate-limited notification offers the hand-off (7-day window, max 3).
                    Thread(
                        { runCatching { HandoffPrompt.maybePrompt(app, "session_bound") } },
                        "ldah-handoff-prompt",
                    ).start()
                } else {
                    streamSinkRef.set(null)
                }
            },
            onSessionEnded = { reason ->
                streamSinkRef.set(null)
                streamer.stop(videoStopReason(reason))
            },
            onVideoRestart = { streamer.requestRestart() },
            onIndicatorState = { state, fp ->
                listener?.onIndicator(state, fp)
                if (state == "ACTIVE") log("LDAH_INDICATOR_STATE state=ACTIVE seat_fp=${fp ?: ""}")
            },
            sessionRoomId = request.sessionRoomId,
            unattended = request.unattended,
            presenceDeviceId = request.presenceDeviceId.ifEmpty {
                dev.ldah.harness.p2p.PresenceProtocol.deviceId(
                    Ed25519Pure.publicKeyFromSeed(request.harnessIdentitySeed),
                )
            },
            preVerifiedKnock = request.preVerifiedKnock,
        )
        session = p2pSession
        try {
            p2pSession.run()
        } catch (t: Throwable) {
            log("LDAH_P2P_FAIL error=${t.javaClass.simpleName} detail=${t.message ?: ""}")
        } finally {
            streamSinkRef.set(null)
            runCatching { streamer.stop("session_end") }
            runCatching { socket.close("session_end") }
        }
        if (armed.isOpen) waitForWindowExpiry(armed)
        log("LDAH_P2P_DONE")
    }

    private fun waitForWindowExpiry(armed: ArmedWindow) {
        while (armed.isOpen && !stopRequested.get()) {
            if (armed.checkExpiry(sessionWasOpen = false)) break
            if (stopRequested.get()) break
            runCatching { Thread.sleep(200L) }
        }
        if (armed.isOpen) armed.close(ArmedWindow.REASON_DISARMED, sessionWasOpen = false)
    }

    /** D93: maps the session end reason to the stream stop_reason written in the audit row. */
    private fun videoStopReason(reason: String): String = when (reason) {
        "window_closed" -> "window_expired"
        "controller_closed" -> "session_ended"
        "device_disconnected" -> "channel_closed"
        else -> reason
    }

    /** Reads the device screen size through the shell (`wm size`); prefers the override size. */
    private fun probeScreenSize(shell: KadbShell): Pair<Int, Int> {
        val out = runCatching { shell.exec("wm size")?.output }.getOrNull().orEmpty()
        val override = Regex("Override size:\\s*(\\d+)x(\\d+)").find(out)
        val physical = Regex("Physical size:\\s*(\\d+)x(\\d+)").find(out)
        val m = override ?: physical ?: return DEFAULT_SCREEN
        val w = m.groupValues[1].toIntOrNull() ?: DEFAULT_SCREEN.first
        val h = m.groupValues[2].toIntOrNull() ?: DEFAULT_SCREEN.second
        return if (w in 1..4096 && h in 1..4096) Pair(w, h) else DEFAULT_SCREEN
    }

    private fun archiveInfo(context: Context, file: File): ArchiveInfo? {
        val info = runCatching { context.packageManager.getPackageArchiveInfo(file.absolutePath, 0) }
            .getOrNull() ?: return null
        val pkg = info.packageName ?: return null
        val version = info.versionName?.takeIf { it.isNotBlank() } ?: info.longVersionCode.toString()
        return ArchiveInfo(pkg, version)
    }

    companion object {
        const val TAG = "LdahP2p"
        private const val DEVICE_PORT = 5555
        // D94: hard budget caps from the launch options (scrcpy launch line and streamer).
        const val VIDEO_MAX_SIZE = 720
        const val VIDEO_BITRATE_BPS = 1_500_000
        const val VIDEO_MAX_FPS = 15
        private val DEFAULT_SCREEN = Pair(1080, 2400)
    }
}
