package dev.ldah.harness.onboarding

import android.Manifest
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import android.util.Log
import dev.ldah.harness.HarnessGuardrails
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.enrollment.EnrollmentLoad
import dev.ldah.harness.p2p.P2pRuntime
import dev.ldah.harness.pairing.PairingAudit
import dev.ldah.harness.pairing.SelfPairer
import dev.ldah.harness.persistence.AccessibilitySelfHeal
import dev.ldah.harness.persistence.HarnessAccessibilityService
import dev.ldah.harness.provisioning.ProvisioningLoad
import dev.ldah.harness.provisioning.ProvisioningMode
import dev.ldah.harness.provisioning.ProvisioningStore
import dev.ldah.harness.relay.RelayAudit
import dev.ldah.harness.settings.HarnessSettingsStore
import dev.ldah.harness.transport.ShellTransportRuntime
import dev.ldah.harness.transport.Transport
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * D110-D116 (Slice 23): operator-absent onboarding supervisor.
 *
 * A small persisted state machine hosted in the presence service process (the process that
 * is already running in unattended mode). For a provisioned unit in mode `unattended` it
 * finishes the one-time enrolment on its own:
 *
 * - D111: evaluates triggers (process start, BOOT_COMPLETED, presence service start, network
 *   available with TRANSPORT_WIFI, ACTION_USER_PRESENT while the process is alive, the 15 min
 *   periodic job). A locked device is never woken; `onboard_wait` is written once per state
 *   change, not per tick.
 * - D112: raises the setup curtain only when the walk actually starts; lowers it within 1 s
 *   of the walk ending; the curtain has its own 120 s watchdog.
 * - D113: runs the existing enrolment automation (D49) as one bounded, single-flight walk
 *   (90 s deadline; locks or leaves Settings -> abort -> BACKOFF).
 * - D114: after the first shell is available, grants WRITE_SECURE_SETTINGS and reads it
 *   back (`privilege_durability`). A failed grant never fails the enrolment. The self-heal
 *   loop restores the Accessibility service through Settings.Secure when it is off.
 * - D115: runs the shell transport experiments and stores the durable endpoint.
 * - D116: one attempt per 30 min, at most 6 per 24 h, exponential backoff (1..30 min cap),
 *   every attempt audited (`onboard_attempt`), `onboard_backoff` when the 24 h cap is hit.
 */
object OnboardingSupervisor {
    const val TAG = "LdahOnboard"
    private const val SELF_HEAL_TICK_MS = 5_000L

    private val lock = Any()
    private val attemptRunning = AtomicBoolean(false)

    @Volatile
    private var started = false

    @Volatile
    private var selfHealThread: Thread? = null
    @Volatile
    private var noPermissionLogged = false

    fun isRunning(): Boolean = attemptRunning.get()

    private fun store(context: Context): SupervisorStore = SupervisorStore(SupervisorStore.file(context))

    private fun audit(context: Context): RelayAudit {
        val guard = HarnessGuardrails.init(context)
        val record = (guard.enrollment as? EnrollmentLoad.Enrolled)?.record
        return RelayAudit(guard.ledger, record?.deviceId ?: guard.asset, guard.campaignId, guard.hostName)
    }

    private fun provisionedUnattended(context: Context): Boolean {
        val load = ProvisioningStore.load(context)
        return load is ProvisioningLoad.Valid && load.provisioning.mode == ProvisioningMode.UNATTENDED
    }

    /** D111: called at process start, boot and presence service start. Idempotent. */
    fun start(context: Context) {
        val app = context.applicationContext ?: context
        if (!provisionedUnattended(app)) {
            runCatching { OnboardingJobService.cancel(app) }
            return
        }
        val first = synchronized(lock) {
            if (started) {
                false
            } else {
                started = true
                true
            }
        }
        if (first) {
            runCatching { OnboardingJobService.schedule(app) }
            registerTriggers(app)
            startSelfHeal(app)
            recoverInterrupted(app)
        }
        trigger(app, "start")
    }

    /** D110: a state left CURTAIN after a process kill counts as an interrupted attempt. */
    private fun recoverInterrupted(app: Context) {
        runCatching {
            val record = store(app).load()
            if (record.state != SupervisorState.CURTAIN) return@runCatching
            val now = System.currentTimeMillis()
            val lastAttempt = record.attemptTimesMs.lastOrNull() ?: now
            val result = SupervisorPolicy.afterFailure(now, record, lastAttempt, "interrupted")
            val updated = result.first
            store(app).save(updated)
            audit(app).onboardAttempt(
                startReason = "recovered",
                endReason = "interrupted",
                ok = false,
                curtainMs = 0,
                walkMs = 0,
                transport = record.transport ?: "none",
                transportPort = record.transportPort,
                privilegeGranted = null,
                detail = emptyMap(),
            )
            if (result.second) {
                audit(app).onboardBackoff(SupervisorPolicy.MAX_ATTEMPTS_24H, updated.consecutiveFailures)
                Log.i(TAG, "LDAH_ONBOARD_BACKOFF failures=6 window_h=24")
            }
            Log.i(TAG, "LDAH_ONBOARD_RECOVERED state=curtain->backoff reason=interrupted")
        }
    }

    /** D111: registers the network callback (TRANSPORT_WIFI) and ACTION_USER_PRESENT. */
    private fun registerTriggers(app: Context) {
        runCatching {
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@runCatching
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    onNetworkChanged(app, isWifi(cm, network))
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    onNetworkChanged(app, caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
                }

                override fun onLost(network: Network) {
                    onNetworkChanged(app, false)
                }
            }
            cm.registerDefaultNetworkCallback(callback)
        }
        runCatching {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action == Intent.ACTION_USER_PRESENT) trigger(app, "user_present")
                }
            }
            val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                app.registerReceiver(receiver, filter)
            }
        }
    }

    private fun isWifi(cm: ConnectivityManager, network: Network): Boolean = runCatching {
        cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }.getOrDefault(false)

    /** D111/D115: a network change re-evaluates the state (and re-probes the durable shell when DONE). */
    private fun onNetworkChanged(app: Context, wifi: Boolean) {
        trigger(app, if (wifi) "network_available" else "network_lost")
    }

    /** D111/D116: evaluate the state machine. Single-flight; the attempt runs on a thread. */
    fun trigger(context: Context, reason: String) {
        val app = context.applicationContext ?: context
        if (!provisionedUnattended(app)) return
        Thread({ evaluateAndMaybeRun(app, reason) }, "ldah-onboard-eval").start()
    }

    private fun evaluateAndMaybeRun(app: Context, reason: String) {
        var startAttempt = false
        var probeDurable = false
        var triggerReason = reason
        synchronized(lock) {
            if (attemptRunning.get()) return
            val record = store(app).load()
            // D115/D117: once DONE, every trigger (boot, presence start, periodic job, network
            // change) re-probes the durable shell endpoint and logs one LDAH_SHELL_TRANSPORT
            // line. Triggers are infrequent (network changes, boot, job), so no extra throttle.
            if (record.state == SupervisorState.DONE && record.transportDecided) {
                probeDurable = true
            }
            val env = OnboardingPreconditions.probe(app, false)
            val decision = SupervisorPolicy.decide(System.currentTimeMillis(), env, record, reason)
            when (decision) {
                is SupervisorPolicy.Decision.Done -> Unit
                is SupervisorPolicy.Decision.Hold -> Unit
                is SupervisorPolicy.Decision.Wait -> handleWait(app, record, env, decision.reason, reason)
                is SupervisorPolicy.Decision.Attempt -> {
                    val now = System.currentTimeMillis()
                    val next = record.copy(
                        state = SupervisorState.CURTAIN,
                        attemptTimesMs = (record.attemptTimesMs + now).takeLast(32),
                        lastWaitReason = null,
                    )
                    store(app).save(next)
                    if (attemptRunning.compareAndSet(false, true)) {
                        startAttempt = true
                        triggerReason = decision.reason
                    }
                }
            }
        }
        if (startAttempt) {
            try {
                runAttempt(app, triggerReason)
            } finally {
                attemptRunning.set(false)
            }
        } else if (probeDurable) {
            // D120 (Slice 24): a boot probes and, if the durable port is gone, restores it
            // over the wireless-debugging TLS path (or audits shell_unavailable without
            // Wi-Fi). Later triggers finish a pending restore once Wi-Fi is back.
            runCatching {
                if (triggerReason == "boot_completed") {
                    ShellTransportRuntime.onBoot(app)
                } else {
                    ShellTransportRuntime.probe(app)
                    ShellTransportRuntime.maybeRestoreAfterBoot(app, triggerReason)
                }
            }
        }
    }

    /** D111: `onboard_wait` is written once per state change, not per tick. */
    private fun handleWait(
        app: Context,
        record: SupervisorRecord,
        env: OnboardingEnv,
        waitReason: String,
        trigger: String,
    ) {
        if (record.state == SupervisorState.DONE) return
        if (record.lastWaitReason == waitReason) return
        runCatching {
            store(app).save(record.copy(lastWaitReason = waitReason))
            audit(app).onboardWait(waitReason, trigger)
            Log.i(TAG, "LDAH_ONBOARD_WAIT reason=$waitReason trigger=$trigger")
        }
    }

    private fun runAttempt(app: Context, triggerReason: String) {
        val startedAt = System.currentTimeMillis()
        Log.i(TAG, "LDAH_ONBOARD_ATTEMPT start reason=$triggerReason")
        var curtain: SetupCurtain? = null
        var raised = false
        var curtainMs = 0L
        var walkMs = 0L
        var transportMode = "none"
        var transportPort = 0
        var privilege: Boolean? = null
        var detail: Map<String, JsonValue> = emptyMap()
        try {
            // D116: re-check the preconditions immediately before raising the curtain.
            // Single-flight is held by attemptRunning, so the walk itself is not "running" here.
            val envNow = OnboardingPreconditions.probe(app, false)
            val blocked = SupervisorPolicy.preconditionFailure(envNow)
            if (blocked != null) {
                val record = store(app).load()
                val rolledBack = record.copy(
                    state = if (record.consecutiveFailures > 0) SupervisorState.BACKOFF else SupervisorState.WAITING,
                    attemptTimesMs = record.attemptTimesMs.dropLast(1),
                )
                store(app).save(rolledBack)
                handleWait(app, rolledBack, envNow, blocked, "$triggerReason/requeue")
                Log.i(TAG, "LDAH_ONBOARD_ABORT reason=$blocked phase=precheck")
                return
            }
            val service = waitForService(5000L)
            if (service == null) {
                endAttempt(app, triggerReason, "accessibility_not_connected", false, 0, 0, "none", 0, null, detail)
                return
            }
            val newCurtain = SetupCurtain(app)
            if (!newCurtain.raise()) {
                endAttempt(app, triggerReason, "curtain_unavailable", false, 0, 0, "none", 0, null, detail)
                return
            }
            curtain = newCurtain
            raised = true
            Log.i(TAG, "LDAH_ONBOARD_CURTAIN_UP")
            val phrasebook = Phrasebook.load(app)
            val settingsPackage = phrasebook.settingsPackage
            val seenSettings = AtomicBoolean(false)
            val abortRef = AtomicReference<String?>(null)
            val guard = WalkGuard(
                deadlineElapsedMs = SystemClock.elapsedRealtime() + SupervisorPolicy.WALK_MAX_MS,
                clock = { SystemClock.elapsedRealtime() },
                envAbort = {
                    val abort =
                        walkAbort(app, settingsPackage, service, seenSettings)
                    if (abort != null) abortRef.compareAndSet(null, abort)
                    abort
                },
            )
            val guardrails = HarnessGuardrails.init(app)
            val pairingAudit = PairingAudit(
                ledger = guardrails.ledger,
                asset = guardrails.asset,
                hostName = guardrails.hostName,
                campaignId = guardrails.campaignId,
                transport = Transport.P2P,
            )
            val controller = OnboardingController(
                app = app,
                ui = AccessibilityUi(service, phrasebook),
                pb = phrasebook,
                pairer = SelfPairer(app),
                audit = pairingAudit,
                overlay = null,
                asset = guardrails.asset,
                hostName = guardrails.hostName,
                guard = guard,
            )
            val walkStart = SystemClock.elapsedRealtime()
            val walkOk = runCatching { controller.run() }.getOrDefault(false)
            walkMs = SystemClock.elapsedRealtime() - walkStart
            val walkAbort = abortRef.get() ?: guard.abortReason()
            val raisedAt = newCurtain.raisedAtElapsedMs
            newCurtain.lower()
            raised = false
            curtainMs = (SystemClock.elapsedRealtime() - raisedAt).coerceAtLeast(0L)
            Log.i(TAG, "LDAH_ONBOARD_CURTAIN_DOWN curtain_ms=$curtainMs walk_ms=$walkMs")
            if (!walkOk || walkAbort != null) {
                val endReason = walkAbort ?: "walk_failed"
                Log.i(TAG, "LDAH_ONBOARD_WALK_FAIL reason=$endReason walk_ms=$walkMs")
                endAttempt(app, triggerReason, endReason, false, curtainMs, walkMs, "none", 0, null, detail)
                return
            }
            val wirelessPort = controller.verifiedPort
            Log.i(TAG, "LDAH_ONBOARD_WALK_OK port=$wirelessPort walk_ms=$walkMs curtain_ms=$curtainMs")
            // D114: post-pair privilege durability; a failed grant never fails the enrolment.
            privilege = grantWriteSecureSettings(app, guardrails.asset, wirelessPort)
            // D118 (Slice 24): ADB_ENABLED=1 + readback, so adbd stays alive when Wireless
            // debugging is switched off by the system (AOSP AdbService.stopAdbd).
            ShellTransportRuntime.ensureAdbEnabled(app, "grant")
            // D115: shell transport that survives Wi-Fi changes and a reboot.
            val setting = HarnessSettingsStore.load(app).shellTransport
            val report = runCatching {
                ShellTransportNegotiator(app, guardrails.asset) { line -> Log.i(TAG, line) }
                    .negotiate(setting, wirelessPort)
            }.getOrNull()
            if (report == null) {
                endAttempt(app, triggerReason, "transport_error", false, curtainMs, walkMs, "none", 0, privilege, detail)
                return
            }
            transportMode = report.chosen
            transportPort = report.port
            detail = report.toAuditMap()
            Log.i(
                TAG,
                "LDAH_ONBOARD_TRANSPORT setting=${report.setting} a_existing=${report.aExisting} " +
                    "a_fresh=${report.aFresh} b_fixed=${report.bFixedWorks} b_request=${report.bRequest} " +
                    "b_wifi_off=${report.bWifiOff} wifi_restore=${report.wifiRestoreOk} " +
                    "chosen=${report.chosen} port=${report.port}",
            )
            val ok = report.chosen != "none"
            val endReason = if (ok) "done" else "transport_failed"
            endAttempt(app, triggerReason, endReason, ok, curtainMs, walkMs, transportMode, transportPort, privilege, detail)
            if (ok) {
                Log.i(
                    TAG,
                    "LDAH_ONBOARD_DONE total_ms=${System.currentTimeMillis() - startedAt} " +
                        "transport=$transportMode port=$transportPort walk_ms=$walkMs curtain_ms=$curtainMs",
                )
            }
        } catch (t: Throwable) {
            Log.i(TAG, "LDAH_ONBOARD_ABORT reason=exception error=${t.javaClass.simpleName}")
            runCatching { curtain?.lower() }
            raised = false
            runCatching {
                endAttempt(app, triggerReason, "exception", false, curtainMs, walkMs, transportMode, transportPort, privilege, detail)
            }
        } finally {
            if (raised) runCatching { curtain?.lower() }
        }
    }

    /** D113: abort when the device locks, the active app is no longer Settings, or a session opens. */
    private fun walkAbort(
        app: Context,
        settingsPackage: String,
        service: HarnessAccessibilityService,
        seenSettings: AtomicBoolean,
    ): String? {
        val keyguard = app.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguard != null && runCatching { keyguard.isKeyguardLocked }.getOrDefault(false)) {
            return "device_locked"
        }
        if (P2pRuntime.state != "OFF") return "session_active"
        val pkg = runCatching { service.rootInActiveWindow?.packageName?.toString() }.getOrNull()
        if (pkg == settingsPackage) {
            seenSettings.set(true)
        } else if (seenSettings.get() && pkg != null && pkg !in ALLOWED_FOREGROUND) {
            return "left_settings"
        }
        return null
    }

    /** D114: `pm grant WRITE_SECURE_SETTINGS` over the shell, read back in-app, audited. */
    private fun grantWriteSecureSettings(app: Context, asset: String, port: Int): Boolean {
        val permission = Manifest.permission.WRITE_SECURE_SETTINGS
        val pairer = SelfPairer(app)
        runCatching { pairer.configureIdentity(asset) }
        var granted = runCatching {
            app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted && port > 0) {
            val command = "pm grant ${app.packageName} $permission"
            for (attempt in 1..2) {
                val result = runCatching { pairer.exec(port, command) }.getOrNull()
                val first = result?.output?.trim()?.lines()?.firstOrNull()?.take(120) ?: "none"
                Log.i(
                    TAG,
                    "LDAH_ONBOARD_GRANT attempt=$attempt port=$port exit=${result?.exitCode ?: -1} out=$first",
                )
                granted = runCatching {
                    app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
                }.getOrDefault(false)
                if (granted) break
                runCatching { Thread.sleep(500) }
            }
        }
        runCatching { audit(app).privilegeDurability(granted) }
        Log.i(TAG, "LDAH_PRIVILEGE_DURABILITY granted=$granted")
        return granted
    }

    private fun waitForService(timeoutMs: Long): HarnessAccessibilityService? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            HarnessAccessibilityService.instance?.let { return it }
            runCatching { Thread.sleep(200) }
        }
        return HarnessAccessibilityService.instance
    }

    /** D110/D116: persists the outcome and writes the `onboard_attempt` row. */
    private fun endAttempt(
        app: Context,
        startReason: String,
        endReason: String,
        ok: Boolean,
        curtainMs: Long,
        walkMs: Long,
        transport: String,
        port: Int,
        privilege: Boolean?,
        detail: Map<String, JsonValue>,
    ) {
        val now = System.currentTimeMillis()
        val record = store(app).load()
        if (ok) {
            store(app).save(
                record.copy(
                    state = SupervisorState.DONE,
                    doneAtMs = now,
                    consecutiveFailures = 0,
                    nextAttemptAtMs = 0,
                    lastWaitReason = null,
                    transport = transport,
                    transportPort = port,
                    transportDecided = true,
                ),
            )
        } else {
            val attemptStart = record.attemptTimesMs.lastOrNull() ?: now
            val result = SupervisorPolicy.afterFailure(now, record, attemptStart, endReason)
            val updated = result.first
            store(app).save(updated)
            if (result.second) {
                runCatching { audit(app).onboardBackoff(SupervisorPolicy.MAX_ATTEMPTS_24H, updated.consecutiveFailures) }
                Log.i(TAG, "LDAH_ONBOARD_BACKOFF failures=6 window_h=24 consecutive=${updated.consecutiveFailures}")
            }
            Log.i(
                TAG,
                "LDAH_ONBOARD_NEXT failures=${updated.consecutiveFailures} " +
                    "next_in_ms=${(updated.nextAttemptAtMs - now).coerceAtLeast(0L)} reason=$endReason",
            )
        }
        runCatching {
            audit(app).onboardAttempt(
                startReason = startReason,
                endReason = endReason,
                ok = ok,
                curtainMs = curtainMs,
                walkMs = walkMs,
                transport = transport,
                transportPort = port,
                privilegeGranted = privilege,
                detail = detail,
            )
        }
        Log.i(
            TAG,
            "LDAH_ONBOARD_ATTEMPT_END result=${if (ok) "success" else "failed"} end_reason=$endReason " +
                "walk_ms=$walkMs curtain_ms=$curtainMs transport=$transport port=$port",
        )
    }

    /**
     * D114: the unattended self-heal loop. With WRITE_SECURE_SETTINGS granted, restores the
     * Accessibility service through Settings.Secure after a reboot or when it was switched off.
     */
    private fun startSelfHeal(app: Context) {
        if (selfHealThread != null) return
        val thread = Thread({
            while (true) {
                try {
                    Thread.sleep(SELF_HEAL_TICK_MS)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                if (!provisionedUnattended(app)) return@Thread
                runCatching {
                    if (AccessibilitySelfHeal.isEnabled(app)) return@runCatching
                    val granted = app.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
                        PackageManager.PERMISSION_GRANTED
                    if (!granted) {
                        if (!noPermissionLogged) {
                            noPermissionLogged = true
                            Log.i(TAG, "LDAH_SELF_HEAL_NO_PERMISSION error=SecurityException")
                        }
                        return@runCatching
                    }
                    if (AccessibilitySelfHeal.writeEnabled(app)) {
                        Log.i(TAG, "LDAH_SELF_HEAL_ACTIVATED reason=accessibility_disabled source=unattended")
                        audit(app).selfHealActivated("accessibility_disabled", Transport.P2P)
                        trigger(app, "self_heal")
                    }
                }
            }
        }, "ldah-onboard-selfheal").apply { isDaemon = true }
        selfHealThread = thread
        thread.start()
    }

    private val ALLOWED_FOREGROUND = setOf(
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.systemui",
        "android",
        "dev.ldah.harness",
    )
}
