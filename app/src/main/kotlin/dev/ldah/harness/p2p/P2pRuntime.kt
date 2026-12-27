package dev.ldah.harness.p2p

import android.content.Context
import android.provider.Settings
import android.util.Log
import dev.ldah.harness.devoptions.DeveloperOptions
import dev.ldah.harness.relay.RelayBase64
import dev.ldah.harness.seats.SeatStore
import dev.ldah.harness.session.HarnessSessionService
import dev.ldah.harness.settings.HarnessSettingsStore
import dev.ldah.harness.settings.SignallingUrl
import dev.ldah.harness.settings.SignallingUrlCheck
import dev.ldah.harness.transport.P2pTransport

/** One arm request: everything the transport needs for one armed window. The code stays in memory. */
data class P2pArmRequest(
    val signallingUrl: String,
    val signallingToken: String? = null,
    val iceServers: List<P2pIceServer> = emptyList(),
    val armCode: ArmCode,
    val armWindowMs: Long,
    val seatId: String,
    val seatPublicKey: ByteArray,
    val harnessIdentitySeed: ByteArray,
    val deviceId: String = "",
    val campaignId: String = "",
)

sealed interface P2pArmResult {
    data class Armed(val armCodeDisplay: String, val seatId: String, val deadlineMs: Long) : P2pArmResult
    data class Refused(val code: String, val message: String) : P2pArmResult
}

/** D83/D86: indicator and lifecycle callbacks from the transport worker to the runtime. */
interface P2pTransportListener {
    fun onIndicator(state: String, seatFingerprint: String?)
    fun onArmClosed(reason: String)
}

/**
 * D83-D86 (Slice 18): the P2P armed-window runtime for the normal path.
 *
 * - Arm: requires a configured and validated signalling URL (D86: no default; fail closed),
 *   an active enrolled seat (D87), overlay permission for the on-device indicator, and opens
 *   a fresh 60-bit arm code (D84). Starts [HarnessSessionService] (the real specialUse
 *   foreground service) and shows the system-overlay indicator.
 * - The window ends with the session: the transport closes the window (`session_ended`), the
 *   indicator goes down, the service stops and the arm code is dropped (D83).
 * - The debug entry (`armDebug`) is gated by developer options (D86).
 */
object P2pRuntime {
    const val TAG = "LdahP2p"
    const val DEFAULT_ARM_MS = 60_000L
    const val MIN_ARM_MS = 5_000L
    const val MAX_ARM_MS = ArmedWindow.MAX_WINDOW_MS

    @Volatile
    private var transport: P2pTransport? = null

    @Volatile
    private var overlay: P2pIndicatorOverlay? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    var state: String = "OFF"
        private set

    @Volatile
    var indicatorUp: Boolean = false
        private set

    @Volatile
    var armCodeDisplay: String? = null
        private set

    @Volatile
    var seatId: String? = null
        private set

    @Volatile
    var armDeadlineMs: Long = 0
        private set

    @Volatile
    var lastRefusal: String? = null
        private set

    private fun refuse(code: String, message: String): P2pArmResult.Refused {
        lastRefusal = code
        Log.i(TAG, "LDAH_P2P_ARM_REFUSED reason=$code")
        return P2pArmResult.Refused(code, message)
    }

    /** D86/D87: normal arm path from the harness Settings screen. */
    @Synchronized
    fun arm(context: Context, requestedMs: Long, seatIdInput: String? = null): P2pArmResult {
        val app = context.applicationContext ?: context
        if (state != "OFF") return refuse("already_armed", "A P2P armed window is already open.")
        val settings = HarnessSettingsStore.load(app)
        val url = when (val check = SignallingUrl.validate(settings.signallingUrl)) {
            is SignallingUrlCheck.Empty -> return refuse(
                "no_signalling_url",
                "No signalling URL configured. Open Settings and enter a wss:// URL (or ws://127.0.0.1 for local tests).",
            )
            is SignallingUrlCheck.Invalid -> return refuse(
                check.code,
                "Signalling URL rejected: ${check.message}",
            )
            is SignallingUrlCheck.Valid -> check.url
        }
        val seats = SeatStore(SeatStore.file(app)).active()
        if (seats.isEmpty()) return refuse("no_seat", "No active seat enrolled. Enroll a seat key first.")
        val wanted = seatIdInput?.trim().orEmpty()
        val seat = when {
            wanted.isNotEmpty() -> seats.firstOrNull { it.seatId == wanted }
                ?: return refuse("seat_not_found", "No active seat with id $wanted.")
            seats.size == 1 -> seats[0]
            else -> return refuse("seat_required", "Multiple seats are enrolled: enter the seat id to arm for.")
        }
        if (!Settings.canDrawOverlays(app)) {
            return refuse("overlay_permission_missing", "Overlay permission is needed for the on-device indicator.")
        }
        val publicKey = RelayBase64.decode(seat.publicKeyBase64)
            ?: return refuse("no_seat", "Enrolled seat key is unreadable.")
        val armCode = ArmCode.generate()
        val request = P2pArmRequest(
            signallingUrl = url,
            armCode = armCode,
            armWindowMs = requestedMs,
            seatId = seat.seatId,
            seatPublicKey = publicKey,
            harnessIdentitySeed = P2pIdentity.loadOrCreate(app),
        )
        return startArm(app, request, requireOverlay = true)
    }

    /** D86: debug entry, gated by the developer-options gate and the debug config store. */
    @Synchronized
    fun armDebug(context: Context, requestedMs: Long): P2pArmResult {
        val app = context.applicationContext ?: context
        if (state != "OFF") return refuse("already_armed", "A P2P armed window is already open.")
        if (!DeveloperOptions.isEnabled(app)) {
            return refuse("developer_options_off", "Developer options are disabled.")
        }
        val config = P2pConfigStore.load(app) ?: return refuse("not_provisioned", "No debug P2P config.")
        val url = config.signallingUrl
        if (!(url.startsWith("ws://") || url.startsWith("wss://"))) {
            return refuse("url_scheme", "Debug signalling URL must start with ws:// or wss://.")
        }
        val armCode = config.armCode?.let { ArmCode.parse(it) } ?: ArmCode.generate()
        val request = P2pArmRequest(
            signallingUrl = url,
            signallingToken = config.signallingToken,
            iceServers = config.iceServers,
            armCode = armCode,
            armWindowMs = if (requestedMs > 0) requestedMs else config.armWindowMs,
            seatId = config.seatId,
            seatPublicKey = config.seatPublicKey,
            harnessIdentitySeed = config.harnessIdentitySeed,
            deviceId = config.deviceId,
            campaignId = config.campaignId,
        )
        return startArm(app, request, requireOverlay = false)
    }

    private fun startArm(app: Context, request: P2pArmRequest, requireOverlay: Boolean): P2pArmResult {
        val boundedMs = request.armWindowMs.coerceIn(ArmedWindow.MIN_WINDOW_MS, MAX_ARM_MS)
        val deadline = System.currentTimeMillis() + boundedMs
        val ov = P2pIndicatorOverlay(app)
        val shown = ov.update("ARMED", "seat=${request.seatId}", request.armCode.display)
        if (requireOverlay && !shown) {
            return refuse("indicator_unavailable", "The on-device indicator could not be shown.")
        }
        appContext = app
        overlay = ov
        state = "ARMED"
        indicatorUp = true
        armCodeDisplay = request.armCode.display
        seatId = request.seatId
        armDeadlineMs = deadline
        lastRefusal = null
        HarnessSessionService.start(app)
        val listener = object : P2pTransportListener {
            override fun onIndicator(state: String, seatFingerprint: String?) {
                when (state) {
                    "ARMED" -> {
                        P2pRuntime.state = "ARMED"
                        overlay?.update("ARMED", "seat=${P2pRuntime.seatId}", armCodeDisplay)
                    }
                    "ACTIVE" -> {
                        P2pRuntime.state = "ACTIVE"
                        armCodeDisplay = null
                        overlay?.update("ACTIVE", "seat=${P2pRuntime.seatId} fp=${seatFingerprint ?: ""}", null)
                    }
                    // "DOWN" only takes the indicator down: it arrives just after the window
                    // close callback, and finishOff/onArmClosed already set the state to OFF.
                    // Writing another state here would leave the runtime stuck out of OFF.
                    else -> Unit
                }
            }

            override fun onArmClosed(reason: String) {
                finishOff(reason)
            }
        }
        val t = P2pTransport(app, request.copy(armWindowMs = boundedMs), listener)
        transport = t
        t.start()
        Log.i(TAG, "LDAH_P2P_RUNTIME state=ARMED seat=${request.seatId} budget_ms=$boundedMs code_len=12")
        return P2pArmResult.Armed(request.armCode.display, request.seatId, deadline)
    }

    private fun finishOff(reason: String) {
        val app = appContext
        state = "OFF"
        indicatorUp = false
        armCodeDisplay = null
        armDeadlineMs = 0
        runCatching { overlay?.close() }
        overlay = null
        transport = null
        if (app != null) HarnessSessionService.stop(app)
        Log.i(TAG, "LDAH_P2P_RUNTIME state=OFF reason=$reason")
    }

    /** Explicit disarm: closes the window reason=disarmed, takes the indicator down, stops the service. */
    @Synchronized
    fun disarm(context: Context, reason: String = ArmedWindow.REASON_DISARMED): Boolean {
        val t = transport
        if (t == null && state == "OFF") return false
        runCatching { t?.stop() }
        if (state != "OFF") finishOff(reason)
        return true
    }
}
