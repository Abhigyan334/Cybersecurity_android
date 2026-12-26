package dev.ldah.harness.relay

import android.content.Context
import android.os.Build
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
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
import dev.ldah.harness.enrollment.EnrollmentLoad
import dev.ldah.harness.persistence.HarnessAccessibilityService
import dev.ldah.harness.persistence.KeepAliveController
import dev.ldah.harness.persistence.PersistenceController
import dev.ldah.harness.persistence.PersistenceRuntime
import dev.ldah.harness.session.KeepAliveService
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * D55: starts the relay channel on a worker thread.
 *
 * D71 B: the channel runs from the keep-alive foreground service ([KeepAliveService], specialUse
 * with a notification), not from an Activity. When persistence is disarmed the service is not
 * started; an explicit launch still starts the channel thread without keep-alive.
 *
 * Config: release uses the hard-coded constants; debug reads the app-private
 * `files/relay/config.json` so CI can pin a per-run certificate and relay key.
 * Without a provisioned config the channel stays off (fail closed).
 */
object RelayRunner {
    const val TAG = "LdahRelay"

    @Volatile
    private var started = false

    @Volatile
    private var channelThread: Thread? = null

    /** Starts the relay channel from the keep-alive foreground service (D71 B). */
    fun start(context: Context) {
        val app = context.applicationContext ?: context
        if (PersistenceRuntime.isDisarmed(app)) {
            Log.i(TAG, "LDAH_RELAY_START_WITHOUT_FGS reason=persistence_disarmed")
            startChannel(app)
            return
        }
        val fgs = runCatching { KeepAliveService.start(app) }.getOrDefault(false)
        if (!fgs) startChannel(app)
    }

    /** Starts the relay channel worker thread once (called by [KeepAliveService.onCreate]). */
    fun startChannel(context: Context) {
        synchronized(this) {
            if (started && channelThread?.isAlive == true) return
            started = true
        }
        val app = context.applicationContext ?: context
        val thread = Thread({ channelMain(app) }, "ldah-relay")
        channelThread = thread
        thread.start()
    }

    /** D74: stops the relay channel worker (Transport.stop for RelayTransport). */
    fun stop(context: Context) {
        val old: Thread?
        synchronized(this) {
            old = channelThread
            channelThread = null
            started = false
        }
        old?.interrupt()
    }

    /** D71 B: watchdog restart of the channel worker (retry-capped 3 per hour by the caller). */
    fun restartChannel(context: Context) {
        val app = context.applicationContext ?: context
        val old = channelThread
        synchronized(this) {
            started = false
            channelThread = null
        }
        old?.interrupt()
        startChannel(app)
    }

    private fun channelMain(app: Context) {
        val log: (String) -> Unit = { line -> Log.i(TAG, line) }
        try {
            PersistenceRuntime.init(app)
            val config = RelayConfigStore.load(app)
            log(
                "LDAH_RELAY_CONFIG endpoint=${config.endpoint} provisioned=${config.isProvisioned()} " +
                    "device_port=${config.devicePort} heartbeat_ms=${config.heartbeatMs}",
            )
            if (!config.isProvisioned()) {
                log("LDAH_RELAY_DISABLED reason=not_provisioned")
                return
            }
            val guard = HarnessGuardrails.init(app)
            val record = (guard.enrollment as? EnrollmentLoad.Enrolled)?.record
            val deviceId = record?.deviceId ?: guard.asset
            val deviceClass = guard.deviceClass.name
            val publicKey = Ed25519Keys.publicKeyFromSpki(config.relayPublicKeySpki)
            log("LDAH_RELAY_KEY_LOADED signing_key_id=${config.signingKeyId}")
            val audit = RelayAudit(guard.ledger, deviceId, guard.campaignId, guard.hostName)
            val clientRef = AtomicReference<RelayClient?>(null)
            // D71 B: the keep-alive controller is created after the channel client exists.
            val keepAliveRef = AtomicReference<KeepAliveController?>(null)
            // D58: poll for scrcpy-server while a tunnel is open.
            val scrcpyWatcher = ScrcpyServerWatcher(audit = audit, log = log)
            val tunnel = RelayTunnel(
                audit = audit,
                gate = guard.scopeGate,
                devicePort = config.devicePort,
                sendBinary = { bytes -> clientRef.get()?.sendBinary(bytes) },
                sendText = { text -> clientRef.get()?.sendText(text) },
                log = log,
                scrcpyWatcher = scrcpyWatcher,
            )
            // D60/D63: the shell connection (Kadb, UID 2000) serves the input fallback and the
            // device state / app management commands.
            val shell = KadbShell(context = app, asset = guard.asset, port = config.devicePort, log = log)
            val inputExecutor = InputExecutor(
                accessibility = { HarnessAccessibilityService.instance?.let { AccessibilityInput(it) } },
                shell = KadbShellInput(shell, log),
            )
            val deviceExecutor = DeviceExecutor(shell, log)
            // D70 A: app.install downloads the APK over HTTPS (pinned relay), verifies sha256,
            // runs pm install -r through the UID-2000 shell and recovers after a self-update.
            val pendingInstall = PendingInstallStore(PendingInstallStore.file(app))
            val installer = AppInstaller(
                tempDir = File(app.cacheDir, "install"),
                download = { url, dest, maxBytes -> HttpsApkDownloader.download(config, url, dest, maxBytes) },
                archiveInfo = { file -> archiveInfo(app, file) },
                transfer = shell,
                shell = shell,
                pending = pendingInstall,
                log = log,
            )
            // D71: persistence layer commands (privileges, keep-alive, guard budget, disarm) and
            // app.display_mode.
            val persistenceController = PersistenceController(
                context = app,
                audit = audit,
                shell = shell,
                keepAlive = {
                    val controller = keepAliveRef.get()
                    if (controller == null) {
                        linkedMapOf("result" to JsonValue.Str("unavailable"))
                    } else {
                        controller.activate("command")
                    }
                },
                log = log,
            )
            val dispatcher = CommandDispatcher(
                ledger = guard.ledger,
                gate = guard.scopeGate,
                deviceId = deviceId,
                campaignId = guard.campaignId,
                actorId = guard.hostName,
                executors = InputExecutor.handlers(inputExecutor) + DeviceExecutor.handlers(deviceExecutor) +
                    persistenceController.persistenceHandlers(),
                contextExecutors = mapOf(
                    AppInstaller.ACTION_APP_INSTALL to ContextCommandHandler { args, ctx ->
                        installer.install(args, ctx.commandId, ctx.sessionId, ctx.optionsHash, ctx.signingKeyId)
                    },
                ) + persistenceController.persistenceContextHandlers() + persistenceController.deviceContextHandlers(),
            )
            // D70 A / D24: a pending self-update marker (process killed by pm install -r of
            // its own package) is reconciled here and reported after registration.
            val recoveredResults = ArrayList<RecoveredResult>()
            val recovered = runCatching { installer.recoverPending() }.getOrNull()
            if (recovered != null) {
                audit.installRecovered(
                    commandId = recovered.marker.commandId,
                    sessionId = recovered.marker.sessionId,
                    optionsHash = recovered.marker.optionsHash,
                    signingKeyId = recovered.marker.signingKeyId,
                    packageName = recovered.marker.packageName,
                    apkId = recovered.marker.apkId,
                    sha256 = recovered.marker.sha256,
                    version = recovered.installedVersion,
                    ok = recovered.ok,
                    errorCode = recovered.errorCode,
                    durationMs = recovered.durationMs,
                )
                recoveredResults.add(
                    RecoveredResult(
                        commandId = recovered.marker.commandId,
                        sessionId = recovered.marker.sessionId,
                        status = if (recovered.ok) "ok" else "failed",
                        errorCode = recovered.errorCode,
                        durationMs = recovered.durationMs,
                        implementation = AppInstaller.IMPL_SHELL,
                        data = recovered.data,
                    ),
                )
            }
            // D61: report the display size so the controller can map a touch on the video to device pixels.
            val display = displaySize(app)
            log("LDAH_DISPLAY width=${display.first} height=${display.second}")
            // D68: campaign lifecycle and the D13 release flow (Settings screen + relay commands).
            val campaignController = CampaignController(
                context = app,
                audit = audit,
                gate = guard.scopeGate,
                store = CampaignStore(CampaignStore.file(app)),
                challengeStore = ReleaseChallengeStore(ReleaseChallengeStore.file(app)),
                shell = shell,
                deviceId = deviceId,
                closeTunnel = { reason -> tunnel.closeAll(reason) },
                endSessions = { reason -> clientRef.get()?.endSessionsLocally(reason) },
                // D71 F: release and campaign end also disarm (all stop conditions).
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
            val client = RelayClient(
                config = config,
                publicKey = publicKey,
                info = RelayClient.RegisterInfo(
                    deviceId = deviceId,
                    assetTag = guard.asset,
                    deviceClass = deviceClass,
                    campaignId = guard.campaignId,
                    displayWidth = display.first,
                    displayHeight = display.second,
                ),
                audit = audit,
                tunnel = tunnel,
                dispatcher = dispatcher,
                sessionGate = { guard.scopeGate.relayTunnelDenial() },
                log = log,
                campaignHooks = campaignHooks,
                recoveredResults = recoveredResults,
            )
            clientRef.set(client)
            // D71 B/C: keep-alive activation (deviceidle whitelist + standby bucket + audit row),
            // watchdog and accessibility self-heal loop. Not when persistence is disarmed.
            if (!PersistenceRuntime.isDisarmed(app)) {
                val keepAlive = KeepAliveController(
                    context = app,
                    audit = audit,
                    shell = shell,
                    connected = { clientRef.get()?.registered == true },
                    restartChannel = { restartChannel(app) },
                    log = log,
                )
                keepAliveRef.set(keepAlive)
                keepAlive.activate("fgs_start")
                keepAlive.start()
            } else {
                log("LDAH_KEEPALIVE_DISABLED reason=persistence_disarmed")
            }
            log("LDAH_RELAY_START device_id=$deviceId asset_tag=${guard.asset} device_class=$deviceClass campaign=${guard.campaignId}")
            client.runForever()
        } catch (t: Throwable) {
            log("LDAH_RELAY_FAIL error=${t.javaClass.simpleName} detail=${t.message ?: ""}")
        }
    }

    /** D70 A: package name and version of an APK archive in app-private storage. */
    private fun archiveInfo(context: Context, file: File): ArchiveInfo? {
        val info = runCatching { context.packageManager.getPackageArchiveInfo(file.absolutePath, 0) }
            .getOrNull() ?: return null
        val pkg = info.packageName ?: return null
        val version = info.versionName?.takeIf { it.isNotBlank() } ?: info.longVersionCode.toString()
        return ArchiveInfo(pkg, version)
    }

    /** Current display size in pixels (portrait or landscape as reported now). */
    private fun displaySize(context: Context): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return 0 to 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val bounds = wm.currentWindowMetrics.bounds
                if (bounds.width() > 0 && bounds.height() > 0) return bounds.width() to bounds.height()
            }
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        return metrics.widthPixels to metrics.heightPixels
    }
}
