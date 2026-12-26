package dev.ldah.harness.transport

import android.content.Context
import android.util.Log
import dev.ldah.harness.HarnessGuardrails
import dev.ldah.harness.audit.JsonValue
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
import dev.ldah.harness.enrollment.EnrollmentLoad
import dev.ldah.harness.p2p.ArmedWindow
import dev.ldah.harness.p2p.ArmedWindowAudit
import dev.ldah.harness.p2p.P2pConfig
import dev.ldah.harness.p2p.P2pConfigStore
import dev.ldah.harness.p2p.P2pSession
import dev.ldah.harness.p2p.SignallingClient
import dev.ldah.harness.persistence.HarnessAccessibilityService
import dev.ldah.harness.persistence.PersistenceController
import dev.ldah.harness.relay.EnvelopeCommands
import dev.ldah.harness.relay.RelayAudit
import dev.ldah.harness.relay.RelayClient
import dev.ldah.harness.relay.RelayConfigStore
import dev.ldah.harness.relay.RelayTunnel
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * D74/D80/D81: P2P transport. Bounded reachability: it starts only when a debug arm request
 * opens an armed window (max 5 minutes, D22 block budget) with the indicator bound to the
 * controller. While the window is open the harness joins the room (hashed room id only),
 * verifies the knock and the session binding, and hands verified envelopes to the shared
 * [EnvelopeCommands] handler with transport `p2p`. At session end the harness leaves the room
 * and closes the signalling socket; the window auto-closes at its deadline.
 *
 * Off by default: no runtime config (release builds never load one) means the transport never
 * starts and no socket is opened.
 */
class P2pTransport(
    context: Context,
    private val config: P2pConfig,
    private val log: (String) -> Unit = { line -> Log.i(TAG, line) },
) : Transport {
    override val id: String = Transport.P2P

    private val app: Context = context.applicationContext ?: context
    private val stopRequested = java.util.concurrent.atomic.AtomicBoolean(false)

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
    }

    private fun runWorker() {
        val guard = HarnessGuardrails.init(app)
        val record = (guard.enrollment as? EnrollmentLoad.Enrolled)?.record
        val deviceId = record?.deviceId ?: config.deviceId.ifEmpty { guard.asset }
        val campaignId = guard.campaignId.ifEmpty { config.campaignId }
        val audit = RelayAudit(guard.ledger, deviceId, campaignId, guard.hostName)
        val sinkRef = AtomicReference<EnvelopeSink?>(null)
        val tunnel = RelayTunnel(
            audit = audit,
            gate = guard.scopeGate,
            devicePort = DEVICE_PORT,
            sendBinary = { bytes -> sinkRef.get()?.sendBinary(bytes) },
            sendText = { text -> sinkRef.get()?.sendJson(text) },
            log = log,
        )
        val shell = KadbShell(context = app, asset = guard.asset, port = DEVICE_PORT, log = log)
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
        val seatKey = dev.ldah.harness.relay.Ed25519PublicKey(config.seatPublicKey)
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
            campaignHooks = null,
            transportId = Transport.P2P,
            publicKey = { seatKey },
        )
        val windowAudit = object : ArmedWindowAudit {
            override fun p2pArmOpened(deadlineMs: Long, budgetMs: Long, initiator: String) {
                audit.p2pArmOpened(deadlineMs, budgetMs, initiator)
                log("LDAH_P2P_ARM_OPENED budget_ms=$budgetMs initiator=$initiator deadline_ms=$deadlineMs")
                log("LDAH_INDICATOR_UP bound_to=$initiator indicator_location=controller")
            }

            override fun p2pArmClosed(reason: String, initiator: String, sessionWasOpen: Boolean) {
                audit.p2pArmClosed(reason, initiator, sessionWasOpen)
                log("LDAH_P2P_ARM_CLOSED reason=$reason initiator=$initiator session_was_open=$sessionWasOpen")
                log("LDAH_INDICATOR_DOWN bound_to=$initiator")
            }
        }
        val armed = ArmedWindow({ System.currentTimeMillis() }, windowAudit)
        window = armed
        armed.open("controller", config.armWindowMs)
        val socket = SignallingClient.connect(
            signallingUrl = config.signallingUrl,
            roomId = dev.ldah.harness.transport.RoomId.derive(config.seatSecret),
            token = config.signallingToken,
            log = log,
        )
        if (socket == null) {
            log("LDAH_P2P_DISABLED reason=signalling_unreachable")
            waitForWindowExpiry(armed)
            return
        }
        signalling = socket
        val p2pSession = P2pSession(
            seatId = config.seatId,
            seatSecret = config.seatSecret,
            seatPublicKey = config.seatPublicKey,
            harnessIdentitySeed = config.harnessIdentitySeed,
            newLink = { WebRtcLink(app, config.iceServers, log) },
            signalling = socket,
            window = armed,
            handler = commands,
            audit = audit,
            log = log,
            onSink = { sink -> sinkRef.set(sink) },
        )
        session = p2pSession
        try {
            p2pSession.run()
        } catch (t: Throwable) {
            log("LDAH_P2P_FAIL error=${t.javaClass.simpleName} detail=${t.message ?: ""}")
        } finally {
            runCatching { socket.close("session_end") }
        }
        // D79/D80: the socket is closed at session end. The armed window stays up until its
        // deadline (indicator up, no room membership) and auto-closes there.
        waitForWindowExpiry(armed)
        log("LDAH_P2P_DONE")
    }

    private fun waitForWindowExpiry(armed: ArmedWindow) {
        while (armed.isOpen && !stopRequested.get()) {
            if (armed.checkExpiry(sessionWasOpen = false)) break
            if (stopRequested.get()) {
                armed.close("disarmed")
                break
            }
            runCatching { Thread.sleep(200L) }
        }
        if (armed.isOpen) armed.close("disarmed")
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
    }
}

/**
 * D80/D82: debug entry used by the CI `p2p-control` job (and any debug build with a
 * `files/p2p/config.json`). No release path calls it.
 */
object P2pRuntime {
    const val TAG = "LdahP2p"

    @Volatile
    private var transport: P2pTransport? = null

    @Volatile
    var armed: Boolean = false
        private set

    @Volatile
    var indicatorUp: Boolean = false
        private set

    /** Opens an armed window (bounded to 5 minutes) and starts the P2P transport. */
    fun arm(context: Context, requestedMs: Long): Boolean {
        val app = context.applicationContext ?: context
        val config = P2pConfigStore.load(app)
        if (config == null) {
            Log.i(TAG, "LDAH_P2P_DISABLED reason=not_provisioned")
            return false
        }
        val cfg = if (requestedMs > 0) config.copy(armWindowMs = requestedMs) else config
        val t = P2pTransport(app, cfg)
        transport = t
        armed = true
        indicatorUp = true
        t.start()
        return true
    }

    fun disarm(context: Context, reason: String = "disarmed") {
        transport?.stop()
        transport = null
        armed = false
        indicatorUp = false
        Log.i(TAG, "LDAH_P2P_DISARM reason=$reason")
    }
}
