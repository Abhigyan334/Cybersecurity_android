package dev.ldah.harness.p2p

import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import dev.ldah.harness.relay.Ed25519Pure
import dev.ldah.harness.relay.EnvelopeCommands
import dev.ldah.harness.relay.RelayAudit
import dev.ldah.harness.relay.RelayBase64
import dev.ldah.harness.seats.SeatKey
import dev.ldah.harness.transport.FramedChannel
import dev.ldah.harness.transport.MessagePort
import dev.ldah.harness.transport.P2pArmProof
import dev.ldah.harness.transport.RoomId
import dev.ldah.harness.transport.SessionBinding
import java.util.concurrent.atomic.AtomicBoolean

/**
 * D75/D77/D78: the link under the P2P session. Production: [dev.ldah.harness.transport.WebRtcLink]
 * (WebRTC data channel `ldah/ctrl`). Tests: an in-process loopback link that uses the same
 * handshake, framing and reassembly code paths.
 */
interface P2pLink {
    /** Creates the offer (the harness is the offerer), gathers candidates and returns the local SDP. */
    fun createOffer(): String

    /** Applies the remote answer and blocks until the data channel is open (or throws [P2pLinkException]). */
    fun acceptAnswer(sdp: String, timeoutMs: Long): MessagePort

    /** Selected candidate-pair type: host | prflx | srflx | relay | unknown (best effort). */
    fun candidatePairType(): String

    fun close()
}

class P2pLinkException(val code: String, message: String) : Exception(message)

/**
 * D75-D85 (Slice 17/18): one P2P session attempt over a signalling socket while the armed
 * window is open.
 *
 * Ordering:
 *  1. Controller knocks with a signature by the enrolled seat key over
 *     `ldah/p2p/1 | knock | room | nonce_c`. The harness verifies the knock BEFORE it generates
 *     any SDP; an unknown or unenrolled knocker is refused (`p2p_handshake_rejected`,
 *     `bye unkown_knocker`). D85: a failed knock does NOT consume the arm; max 5 failed
 *     knocks per window close the window early (`p2p_arm_closed` reason `knock_flood`).
 *  2. The harness generates a 32-byte single-use nonce (30 s TTL), creates the offer and
 *     sends `offer` {sdp, nonce, harness_pub, harness_proof}. D84/D87: the room id comes from
 *     the per-arm code and the seat public key (`ldah/p2p/room/v2`); `harness_proof` is an
 *     HMAC over the harness identity key keyed by the arm code, so a party that only knows
 *     the room id (the signalling service) cannot impersonate the harness.
 *  3. The controller answers and signs, with the seat key,
 *     `Ed25519(protocol_id || peer_dtls_fingerprint || harness_dtls_fingerprint || nonce)`.
 *     The harness verifies it against the enrolled seat key BEFORE any envelope. A mismatch,
 *     a replay, an expired nonce or a stale fingerprint rejects the handshake, closes the
 *     channel and writes `p2p_handshake_rejected`.
 *  4. A successful bind consumes the arm (D85). The harness signs
 *     `Ed25519(protocol_id || harness_fp || peer_fp || nonce)` and sends it as the first
 *     control frame (`kind 0x01`, `{"type":"binding",...,"device_id":...,"campaign_id":...,
 *     "seat_id":...}`) on the data channel; the controller verifies it before sending envelopes.
 *  5. Framed envelopes go to the shared [EnvelopeCommands] handler (seat/approval checks, scope
 *     gate, ledger) with transport `p2p`.
 *  6. D83: session end leaves the room, closes the signalling socket, takes the indicator
 *     down and closes the armed window (`p2p_arm_closed` reason `session_ended`). No rejoin;
 *     a new session needs a new window and a new arm code.
 */
/** D106: a knock verified in the presence room before the unattended session starts. */
data class PreKnock(val seatId: String, val nonce: ByteArray)

class P2pSession(
    private val seatId: String,
    private val armCodeBytes: ByteArray?,
    private val seatPublicKey: ByteArray,
    private val harnessIdentitySeed: ByteArray,
    private val newLink: () -> P2pLink,
    private val signalling: Signalling,
    private val window: ArmedWindow,
    private val handler: EnvelopeCommands,
    private val audit: RelayAudit,
    private val deviceId: String = "",
    private val campaignId: String = "",
    private val iceTimeoutMs: Long = DEFAULT_ICE_TIMEOUT_MS,
    private val nonceGenerator: () -> ByteArray = {
        ByteArray(SessionBinding.NONCE_BYTES).also { java.security.SecureRandom().nextBytes(it) }
    },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val onSink: (dev.ldah.harness.transport.EnvelopeSink?) -> Unit = {},
    private val onIndicatorState: (String, String?) -> Unit = { _, _ -> },
    private val onSessionBound: (dev.ldah.harness.transport.StreamSink?) -> Unit = {},
    private val onSessionEnded: (String) -> Unit = {},
    private val onVideoRestart: () -> Unit = {},
    private val log: (String) -> Unit = {},
    // D106 (Slice 22): unattended sessions use the presence-room knock (no arm code) and
    // the v3 session room supplied by the caller.
    private val sessionRoomId: String? = null,
    private val unattended: Boolean = false,
    private val presenceDeviceId: String = "",
    private val preVerifiedKnock: PreKnock? = null,
) {
    private enum class State { WAITING, OFFERED, ACTIVE }

    private val lock = Any()
    private val stopped = AtomicBoolean(false)

    @Volatile
    private var state = State.WAITING

    @Volatile
    private var left = false

    /** True once this side started closing (session end / knock flood): later Closed events are ours. */
    @Volatile
    private var closingLocally = false

    @Volatile
    private var failedKnocks = 0

    private var link: P2pLink? = null
    private var port: MessagePort? = null
    private var framed: FramedChannel? = null
    private var nonce: ByteArray? = null
    private var nonceIssuedAt: Long = 0
    private var localFp: String? = null
    private var lastNonceB64: String = ""

    val roomId: String = sessionRoomId
        ?: RoomId.derive(armCodeBytes ?: error("arm code or session room is required"), seatPublicKey)
    val sessionOpen: Boolean get() = state == State.ACTIVE
    val harnessPublicKey: ByteArray = Ed25519Pure.publicKeyFromSeed(harnessIdentitySeed)

    /** Requests the loop to stop (used by an explicit disarm). The armed window is not closed here. */
    fun stop(reason: String) {
        if (state == State.ACTIVE) sendWindowClosing("disarmed")
        stopped.set(true)
    }

    /** D97: pushes `window.closing` to the page so a window close reaches it without polling. */
    private fun sendWindowClosing(reason: String) {
        val ch = framed ?: return
        runCatching {
            ch.sendJson(
                Rfc8785.canonicalize(
                    JsonValue.Obj(
                        linkedMapOf(
                            "type" to JsonValue.Str("window.closing"),
                            "reason" to JsonValue.Str(reason),
                        ),
                    ),
                ),
            )
            log("LDAH_P2P_WINDOW_CLOSING_SENT reason=$reason")
        }
    }

    /**
     * Runs until the peer ends the session, the armed window closes/expires, or the knock
     * flood cap is hit. At session end the harness leaves the room and closes the socket (D79).
     */
    fun run() {
        try {
            // D106: unattended auto-arm already verified the knock in the presence room.
            val initial = preVerifiedKnock
            if (initial != null && state == State.WAITING && !window.isConsumed) {
                sendOffer()
            }
            while (!stopped.get() && !left) {
                if (window.checkExpiry(sessionWasOpen = state == State.ACTIVE)) {
                    if (state == State.ACTIVE) {
                        // D93/D97: window expiry mid-stream is a normal, visible stop: tell the
                        // page with window.closing, then end the session (which stops the stream).
                        sendWindowClosing("window_expired")
                        endSession("window_closed", peerInitiated = true, armAlreadyClosed = true)
                    }
                    onIndicatorState("DOWN", null)
                    left = true
                    break
                }
                when (val event = signalling.next(POLL_MS)) {
                    is SignallingEvent.Timeout -> {
                        if (state == State.OFFERED && clock() - nonceIssuedAt > SessionBinding.NONCE_TTL_MS) {
                            rejectOffer("expired_nonce", "nonce older than ${SessionBinding.NONCE_TTL_MS} ms")
                        }
                    }
                    is SignallingEvent.Closed -> {
                        if (closingLocally) {
                            // Our own close (session end / knock flood) was already handled.
                            left = true
                            break
                        }
                        log("LDAH_P2P_SIGNAL_CLOSED by=signalling")
                        if (state == State.ACTIVE) {
                            endSession("device_disconnected", peerInitiated = true)
                        } else {
                            window.close(REASON_SIGNALLING_CLOSED, sessionWasOpen = false)
                            onIndicatorState("DOWN", null)
                        }
                        left = true
                        break
                    }
                    is SignallingEvent.Text -> {
                        handleFrame(event.text)
                        if (left) break
                    }
                }
            }
        } finally {
            if (state == State.ACTIVE) endSession("device_disconnected", peerInitiated = true)
            closeLink()
            resetOffer()
            log("LDAH_P2P_SESSION_LOOP_EXIT")
        }
    }

    private fun handleFrame(text: String) {
        val obj = runCatching { JsonParser.parse(text) as? JsonValue.Obj }.getOrNull() ?: run {
            log("LDAH_P2P_SIGNAL_BAD_FRAME")
            return
        }
        val type = str(obj, "type") ?: return
        val room = str(obj, "room").orEmpty()
        if (room != roomId) {
            if (type == "knock" || type == "answer") rejectHandshake("wrong_room", "room id does not match this session")
            return
        }
        when (type) {
            "knock" -> onKnock(obj)
            "answer" -> onAnswer(obj)
            "candidate" -> log("LDAH_P2P_CANDIDATE_IGNORED non_trickle=true")
            "bye" -> onPeerBye(str(obj, "reason") ?: "controller_closed")
            else -> log("LDAH_P2P_SIGNAL_UNKNOWN_TYPE")
        }
    }

    private fun onKnock(obj: JsonValue.Obj) {
        if (unattended) {
            val seat = str(obj, "seat_id").orEmpty()
            audit.p2pHandshakeRejected(
                "session_active",
                "unattended sessions accept the knock in the presence room only",
                seatId = seat,
            )
            log("LDAH_P2P_HANDSHAKE_REJECTED reason=session_active unattended=true")
            sendBye("session_active")
            return
        }
        val seat = str(obj, "seat_id").orEmpty()
        val nonceC = RelayBase64.decode(str(obj, "nonce").orEmpty())
        val sig = RelayBase64.decode(str(obj, "sig").orEmpty())
        val transcript = if (nonceC != null && nonceC.size in 16..64) {
            SessionBinding.knockTranscript(roomId, nonceC)
        } else {
            null
        }
        val verified = seat == seatId && transcript != null && sig != null &&
            SessionBinding.verify(seatPublicKey, transcript, sig)
        if (!verified) {
            // D75/D85: a knock that fails identity verification is refused and does not consume the arm.
            failedKnocks += 1
            audit.p2pHandshakeRejected(
                reason = "unknown_knocker",
                detail = "knock signature does not verify against the enrolled seat key",
                seatId = seat,
            )
            log(
                "LDAH_P2P_HANDSHAKE_REJECTED reason=unknown_knocker seat_known=${seat == seatId} " +
                    "failed_knocks=$failedKnocks max=${ArmedWindow.MAX_FAILED_KNOCKS}",
            )
            sendBye("unknown_knocker")
            if (failedKnocks >= ArmedWindow.MAX_FAILED_KNOCKS) closeForKnockFlood()
            return
        }
        if (state == State.ACTIVE || window.isConsumed) {
            // D85: a successful bind consumes the arm; any further knock is refused.
            audit.p2pHandshakeRejected("arm_consumed", "the arm code was already consumed by a session", seatId = seat)
            log("LDAH_P2P_HANDSHAKE_REJECTED reason=arm_consumed")
            sendBye("arm_consumed")
            return
        }
        if (state != State.WAITING) {
            audit.p2pHandshakeRejected("session_active", "a session or offer is already in progress", seatId = seat)
            log("LDAH_P2P_HANDSHAKE_REJECTED reason=session_active")
            sendBye("session_active")
            return
        }
        sendOffer()
    }

    /** Creates the offer and its nonce and sends the `offer` frame. Two callers: onKnock (attended) and the pre-verified unattended knock. */
    private fun sendOffer() {
        val n = nonceGenerator()
        val l = newLink()
        val sdp: String
        val fp: String
        try {
            sdp = l.createOffer()
            fp = SessionBinding.fingerprintFromSdp(sdp)
                ?: throw P2pLinkException("fingerprint_missing", "offer SDP has no sha-256 fingerprint")
        } catch (t: Throwable) {
            runCatching { l.close() }
            rejectHandshake(
                if (t is P2pLinkException) t.code else "offer_failed",
                t.message ?: t.javaClass.simpleName,
            )
            return
        }
        link = l
        nonce = n
        nonceIssuedAt = clock()
        localFp = fp
        state = State.OFFERED
        val fields = linkedMapOf<String, JsonValue>(
            "type" to JsonValue.Str("offer"),
            "room" to JsonValue.Str(roomId),
            "sdp" to JsonValue.Str(sdp),
            "nonce" to JsonValue.Str(RelayBase64.encode(n)),
            "protocol" to JsonValue.Str(SessionBinding.PROTOCOL_ID),
            "harness_pub" to JsonValue.Str(RelayBase64.encode(harnessPublicKey)),
            // D106: the presence device_id lets the console check the offer belongs to the
            // device it knocked for: device_id = first 8 hex of SHA-256(harness_pub).
            "device_id" to JsonValue.Str(presenceDeviceId),
        )
        val code = armCodeBytes
        if (code != null) {
            // D84/D87: attended offers carry the arm-code proof. Unattended offers do not:
            // the DTLS fingerprint binding plus the scoped device_id are the whole proof.
            fields["harness_proof"] = JsonValue.Str(RelayBase64.encode(P2pArmProof.compute(code, harnessPublicKey, roomId)))
        }
        sendJson(fields)
        log(
            "LDAH_P2P_OFFER_SENT local_fp=${fp.take(12)} nonce_ttl_ms=${SessionBinding.NONCE_TTL_MS} " +
                "unattended=$unattended proof=${code != null}",
        )
    }

    /** D85: max failed knocks reached; close the window early and leave the room. */
    private fun closeForKnockFlood() {
        closingLocally = true
        sendBye(ArmedWindow.REASON_KNOCK_FLOOD)
        if (window.close(ArmedWindow.REASON_KNOCK_FLOOD, sessionWasOpen = false)) {
            log("LDAH_P2P_KNOCK_FLOOD failed_knocks=$failedKnocks window_closed=true")
        }
        onIndicatorState("DOWN", null)
        closeLink()
        resetOffer()
        signalling.close(ArmedWindow.REASON_KNOCK_FLOOD)
        log("LDAH_P2P_SIGNAL_CLOSED reason=${ArmedWindow.REASON_KNOCK_FLOOD}")
        left = true
    }

    private fun onAnswer(obj: JsonValue.Obj) {
        val nonceB64 = str(obj, "nonce").orEmpty()
        val sdp = str(obj, "sdp").orEmpty()
        val sig = RelayBase64.decode(str(obj, "sig").orEmpty())
        val current = state
        if (current == State.WAITING) {
            val reason = if (nonceB64.isNotEmpty() && nonceB64 == lastNonceB64) "replayed_nonce" else "unexpected_answer"
            rejectHandshake(reason, "no offer is pending for this answer")
            return
        }
        if (current != State.OFFERED) {
            rejectHandshake("arm_consumed", "the arm code was already consumed by a session", closeActive = false)
            return
        }
        val n = nonce ?: run {
            rejectOffer("unexpected_answer", "no nonce is pending")
            return
        }
        val expected = RelayBase64.encode(n)
        if (nonceB64 != expected) {
            if (nonceB64 == lastNonceB64) rejectOffer("replayed_nonce", "answer carries a used nonce")
            else rejectOffer("nonce_mismatch", "answer nonce does not match the offer nonce")
            return
        }
        if (clock() - nonceIssuedAt > SessionBinding.NONCE_TTL_MS) {
            rejectOffer("expired_nonce", "nonce older than ${SessionBinding.NONCE_TTL_MS} ms")
            return
        }
        val ownFp = localFp
        if (ownFp == null) {
            rejectOffer("fingerprint_missing", "local fingerprint missing")
            return
        }
        val peerFp = SessionBinding.fingerprintFromSdp(sdp)
        if (peerFp == null) {
            rejectOffer("fingerprint_missing", "answer SDP has no sha-256 fingerprint")
            return
        }
        // D77: the signer puts its own fingerprint first: the seat (answerer) signs
        // protocol || peer_fp (its own) || harness_fp (its peer) || nonce.
        val peerTranscript = SessionBinding.transcript(SessionBinding.PROTOCOL_ID, peerFp, ownFp, n)
        if (sig == null || !SessionBinding.verify(seatPublicKey, peerTranscript, sig)) {
            rejectOffer("signature_invalid", "answer binding signature does not verify against the enrolled seat key")
            return
        }
        val l = link
        if (l == null) {
            rejectOffer("offer_failed", "link is gone")
            return
        }
        val opened: MessagePort = try {
            l.acceptAnswer(sdp, iceTimeoutMs)
        } catch (t: Throwable) {
            rejectOffer(if (t is P2pLinkException) t.code else "ice_failed", t.message ?: t.javaClass.simpleName)
            return
        }
        // D85: a successful bind consumes the arm. Any further knock is refused (arm_consumed).
        if (!window.consume()) {
            runCatching { l.close() }
            rejectOffer("arm_consumed", "the arm code was already consumed")
            return
        }
        lastNonceB64 = expected
        val ch = FramedChannel(
            port = opened,
            clock = clock,
            onJson = ::onControlJson,
            onReject = { reason -> log("LDAH_P2P_FRAME_REJECTED reason=$reason") },
        )
        port = opened
        framed = ch
        state = State.ACTIVE
        nonce = null
        localFp = null
        val pairType = runCatching { l.candidatePairType() }.getOrDefault("unknown")
        audit.p2pSessionEstablished(pairType, seatId)
        if (unattended) {
            // D108: unattended has no overlay; the session_armed / session_active ledger rows
            // and the console banner are the record.
            audit.sessionActive(seatId, window.remainingMs())
            log("LDAH_SESSION_ACTIVE seat=$seatId window_remaining_ms=${window.remainingMs()}")
        }
        log("LDAH_P2P_SESSION_ESTABLISHED candidate_pair=$pairType")
        onIndicatorState("ACTIVE", SeatKey.fingerprint(seatPublicKey))
        val harnessSig = SessionBinding.sign(
            harnessIdentitySeed,
            SessionBinding.transcript(SessionBinding.PROTOCOL_ID, ownFp, peerFp, n),
        )
        ch.sendJson(
            Rfc8785.canonicalize(
                JsonValue.Obj(
                    linkedMapOf(
                        "type" to JsonValue.Str("binding"),
                        "sig" to JsonValue.Str(RelayBase64.encode(harnessSig)),
                        "nonce" to JsonValue.Str(expected),
                        "transport" to JsonValue.Str("p2p"),
                        "device_id" to JsonValue.Str(deviceId),
                        "campaign_id" to JsonValue.Str(campaignId),
                        "seat_id" to JsonValue.Str(seatId),
                        // D99 (Slice 20): seconds left in the armed window, relative to now so
                        // the page needs no clock sync with the harness for the countdown.
                        "window_remaining_ms" to JsonValue.Num(window.remainingMs().toDouble()),
                    ),
                ),
            ),
        )
        log("LDAH_P2P_BINDING_SENT")
        onSink(ch)
        runCatching { onSessionBound(ch) }
        opened.onClose { if (state == State.ACTIVE) onPeerClosed() }
    }

    private fun onControlJson(text: String) {
        val obj = runCatching { JsonParser.parse(text) as? JsonValue.Obj }.getOrNull() ?: run {
            log("LDAH_P2P_CONTROL_BAD_JSON")
            return
        }
        when (str(obj, "type")) {
            "command" -> {
                val ch = framed ?: return
                handler.handleCommand(ch, obj)
            }
            "binding" -> log("LDAH_P2P_CONTROL_BINDING_IGNORED")
            "video.restart" -> {
                // D98: no keyframe request path; the page asks for a stream restart after a decoder error.
                log("LDAH_P2P_CONTROL_VIDEO_RESTART")
                runCatching { onVideoRestart() }
            }
            "command_result" -> log("LDAH_P2P_CONTROL_COMMAND_RESULT_UNEXPECTED")
            else -> log("LDAH_P2P_CONTROL_UNKNOWN")
        }
    }

    private fun onPeerClosed() {
        synchronized(lock) {
            if (state != State.ACTIVE) return
            log("LDAH_P2P_CHANNEL_CLOSED by=peer")
            endSession("controller_closed", peerInitiated = true)
            left = true
        }
    }

    private fun onPeerBye(reason: String) {
        if (state == State.ACTIVE) {
            endSession("controller_closed", peerInitiated = true)
            left = true
        } else {
            log("LDAH_P2P_SIGNAL_BYE reason=$reason")
        }
    }

    /** D77: mismatch/replay/expired nonce closes the channel and audits `p2p_handshake_rejected`. */
    private fun rejectOffer(reason: String, detail: String) {
        val used = nonce?.let { RelayBase64.encode(it) } ?: lastNonceB64
        rejectHandshake(reason, detail)
        if (used.isNotEmpty()) lastNonceB64 = used
    }

    private fun rejectHandshake(reason: String, detail: String, closeActive: Boolean = true) {
        if (!closeActive && state == State.ACTIVE) {
            audit.p2pHandshakeRejected(reason, detail)
            log("LDAH_P2P_HANDSHAKE_REJECTED reason=$reason")
            sendBye(reason)
            return
        }
        audit.p2pHandshakeRejected(reason, detail)
        log("LDAH_P2P_HANDSHAKE_REJECTED reason=$reason")
        closeLink()
        resetOffer()
        state = State.WAITING
        sendBye(reason)
    }

    private fun resetOffer() {
        nonce = null
        nonceIssuedAt = 0
        localFp = null
    }

    private fun closeLink() {
        val l = link
        link = null
        runCatching { l?.close() }
    }

    /** D83: session end -> leave the room, close the socket, take the indicator down, close the window. */
    private fun endSession(reason: String, peerInitiated: Boolean, armAlreadyClosed: Boolean = false) {
        if (state != State.ACTIVE) return
        closingLocally = true
        state = State.WAITING
        val ch = framed
        framed = null
        val p = port
        port = null
        // D93: stop the stream before the channel closes (audit row, capture source killed).
        runCatching { onSessionBound(null) }
        runCatching { onSessionEnded(reason) }
        runCatching { onSink(null) }
        runCatching { p?.close() }
        handler.endActiveSessionsLocally(reason)
        runCatching { audit.p2pSessionEnded(reason) }
        log("LDAH_P2P_SESSION_ENDED reason=$reason")
        if (!peerInitiated) sendBye(reason)
        closeLink()
        // D83: close the armed window before the signalling socket so a concurrent signal
        // Closed event cannot close it with another reason.
        if (!armAlreadyClosed) {
            if (window.close(ArmedWindow.REASON_SESSION_ENDED, sessionWasOpen = true)) {
                onIndicatorState("DOWN", null)
            }
        }
        signalling.close(reason)
        log("LDAH_P2P_SIGNAL_CLOSED reason=$reason")
    }

    private fun sendBye(reason: String) {
        sendJson(
            linkedMapOf(
                "type" to JsonValue.Str("bye"),
                "room" to JsonValue.Str(roomId),
                "reason" to JsonValue.Str(reason),
            ),
        )
    }

    private fun sendJson(fields: Map<String, JsonValue>) {
        signalling.send(Rfc8785.canonicalize(JsonValue.Obj(fields)))
    }

    private fun str(obj: JsonValue.Obj, key: String): String? = (obj.fields[key] as? JsonValue.Str)?.value

    companion object {
        const val DEFAULT_ICE_TIMEOUT_MS = 15_000L
        private const val POLL_MS = 200L
        private const val REASON_SIGNALLING_CLOSED = "signalling_closed"
    }
}
