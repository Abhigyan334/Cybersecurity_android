package dev.ldah.harness.p2p

import android.content.Context
import android.util.Log
import dev.ldah.harness.HarnessGuardrails
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.enrollment.EnrollmentLoad
import dev.ldah.harness.provisioning.Provisioning
import dev.ldah.harness.provisioning.ProvisioningLoad
import dev.ldah.harness.provisioning.ProvisioningMode
import dev.ldah.harness.provisioning.ProvisioningStore
import dev.ldah.harness.relay.Ed25519Pure
import dev.ldah.harness.relay.RelayAudit
import dev.ldah.harness.relay.RelayBase64
import dev.ldah.harness.seats.SeatStore

/**
 * D104-D106 (Slice 22): unattended operation runtime.
 *
 * For a provisioned unit in mode `unattended` this object runs the presence client (D105)
 * and answers a `knock` in the presence room (D106): the knocker's signature must verify
 * against an enrolled seat, no session may be active, and the console supplies the window
 * length (clamped to 1..30 minutes). No arm code is generated or shown. On session end the
 * presence state returns to `idle` without dropping the presence socket.
 */
object PresenceRuntime {
    private const val TAG = P2pRuntime.TAG

    @Volatile
    private var client: PresenceClient? = null

    @Volatile
    private var startedFor: String = ""

    @Volatile
    var presenceState: String = "idle"
        private set

    @Volatile
    var lastKnockReason: String? = null
        private set

    private fun provisioning(app: Context): Provisioning? =
        (ProvisioningStore.load(app) as? ProvisioningLoad.Valid)?.provisioning

    @Synchronized
    fun start(context: Context): Boolean {
        val app = context.applicationContext ?: context
        val prov = provisioning(app)
        if (prov == null || prov.mode != ProvisioningMode.UNATTENDED) {
            stopInternal("not_unattended")
            return false
        }
        val key = prov.signallingUrl + "|" + prov.inventoryId
        val existing = client
        if (existing != null && startedFor == key) return true
        stopInternal("restart")
        val seed = P2pIdentity.loadOrCreate(app)
        val publicKey = Ed25519Pure.publicKeyFromSeed(seed)
        val deviceId = PresenceProtocol.deviceId(publicKey)
        val presenceRoom = PresenceRoom.derive(prov.inventoryIdBytes)
        presenceState = if (P2pRuntime.state == "OFF") "idle" else "busy"
        val c = PresenceClient(
            signallingUrl = prov.signallingUrl,
            presenceRoom = presenceRoom,
            deviceId = deviceId,
            stateProvider = { presenceState },
            onFrame = { frame -> onPresenceFrame(app, prov, seed, presenceRoom, deviceId, frame) },
            log = { line -> Log.i(TAG, line) },
        )
        client = c
        startedFor = key
        Log.i(TAG, "LDAH_PRESENCE_START mode=unattended device_id=$deviceId room_len=${presenceRoom.length}")
        c.start()
        return true
    }

    @Synchronized
    fun stop() {
        stopInternal("stopped")
    }

    private fun stopInternal(reason: String) {
        val c = client
        client = null
        startedFor = ""
        if (c != null) {
            runCatching { c.stop() }
            Log.i(TAG, "LDAH_PRESENCE_STOPPED reason=$reason")
        }
    }

    internal fun clientForService(): PresenceClient? = client

    /** Called when an unattended armed window or session closes (P2pRuntime.finishOff). */
    fun onArmClosed() {
        val c = client ?: return
        presenceState = "idle"
        c.sendNow()
        Log.i(TAG, "LDAH_PRESENCE_STATE state=idle")
    }

    private fun onPresenceFrame(
        app: Context,
        prov: Provisioning,
        harnessSeed: ByteArray,
        presenceRoom: String,
        deviceId: String,
        frame: JsonValue.Obj,
    ) {
        val type = (frame.fields["type"] as? JsonValue.Str)?.value ?: return
        if (type != "knock") return
        val target = (frame.fields["device_id"] as? JsonValue.Str)?.value
        // D106/D109: a knock for an unknown device_id is ignored with no reply.
        if (target != deviceId) return
        val seatId = (frame.fields["seat_id"] as? JsonValue.Str)?.value.orEmpty()
        val nonce = (frame.fields["nonce"] as? JsonValue.Str)?.value?.let { RelayBase64.decode(it) }
        val sig = (frame.fields["sig"] as? JsonValue.Str)?.value?.let { RelayBase64.decode(it) }
        val seat = SeatStore(SeatStore.file(app)).active().firstOrNull { it.seatId == seatId }
        val seatPublicKey = seat?.publicKeyBase64?.let { RelayBase64.decode(it) }
        val verified = seat != null && seatPublicKey != null && seatPublicKey.size == 32 &&
            nonce != null && nonce.size in 16..64 && sig != null &&
            PresenceKnock.verify(seatPublicKey, presenceRoom, deviceId, nonce, sig)
        if (!verified) {
            audit(app).p2pHandshakeRejected(
                reason = "unknown_knocker",
                detail = "presence knock signature does not verify against an enrolled seat key",
                seatId = seatId,
            )
            lastKnockReason = "unknown_knocker"
            Log.i(TAG, "LDAH_PRESENCE_KNOCK_REJECTED reason=unknown_knocker seat_known=${seat != null}")
            client?.sendText(PresenceFrame.bye(presenceRoom, deviceId, "unknown_knocker"))
            return
        }
        // D106 (c): no session active on this device.
        if (P2pRuntime.state != "OFF" || presenceState == "busy") {
            audit(app).p2pHandshakeRejected(
                reason = "session_active",
                detail = "a session or armed window is already open",
                seatId = seatId,
            )
            lastKnockReason = "session_active"
            Log.i(TAG, "LDAH_PRESENCE_KNOCK_REJECTED reason=session_active")
            client?.sendText(PresenceFrame.bye(presenceRoom, deviceId, "session_active"))
            return
        }
        val requested = (frame.fields["window_min"] as? JsonValue.Num)?.value
        val windowMin = PresenceProtocol.clampWindowMinutes(requested)
        val sessionRoom = SessionRoomV3.derive(prov.inventoryIdBytes, deviceId)
        val request = P2pArmRequest(
            signallingUrl = prov.signallingUrl,
            // D127 (Slice 25): the provisioned ICE list (absent = one public STUN entry).
            iceServers = prov.iceServers.map { P2pIceServer(it.urls, it.username, it.credential) },
            armCode = null,
            armWindowMs = windowMin * 60_000L,
            seatId = seat.seatId,
            seatPublicKey = seatPublicKey!!,
            harnessIdentitySeed = harnessSeed,
            unattended = true,
            indicator = prov.indicatorOn,
            sessionRoomId = sessionRoom,
            preVerifiedKnock = PreKnock(seat.seatId, nonce!!),
            presenceRoom = presenceRoom,
            presenceDeviceId = deviceId,
        )
        presenceState = "busy"
        client?.sendNow()
        Log.i(TAG, "LDAH_PRESENCE_KNOCK_ACCEPTED seat=${seat.seatId} window_min=$windowMin")
        lastKnockReason = null
        val outcome = P2pRuntime.autoArm(app, request)
        if (outcome is P2pArmResult.Refused) {
            presenceState = "idle"
            lastKnockReason = outcome.code
            client?.sendNow()
            Log.i(TAG, "LDAH_PRESENCE_KNOCK_REFUSED reason=${outcome.code}")
        }
    }

    private fun audit(app: Context): RelayAudit {
        val guard = HarnessGuardrails.init(app)
        val record = (guard.enrollment as? EnrollmentLoad.Enrolled)?.record
        return RelayAudit(guard.ledger, record?.deviceId ?: guard.asset, guard.campaignId, guard.hostName)
    }
}
