package dev.ldah.harness.p2p

import dev.ldah.harness.audit.AuditLedger
import dev.ldah.harness.audit.InMemoryAuditRowSink
import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import dev.ldah.harness.commands.CommandDispatcher
import dev.ldah.harness.commands.CommandHandler
import dev.ldah.harness.commands.ExecutionOutcome
import dev.ldah.harness.enrollment.DeviceClass
import dev.ldah.harness.relay.Ed25519Pure
import dev.ldah.harness.relay.Ed25519PublicKey
import dev.ldah.harness.relay.EnvelopeCommands
import dev.ldah.harness.relay.RelayAudit
import dev.ldah.harness.relay.RelayBase64
import dev.ldah.harness.relay.RelayClient
import dev.ldah.harness.relay.RelayTunnel
import dev.ldah.harness.scope.ScopeGate
import dev.ldah.harness.transport.EnvelopeSink
import dev.ldah.harness.transport.FramedChannel
import dev.ldah.harness.transport.MessagePort
import dev.ldah.harness.transport.RoomId
import dev.ldah.harness.transport.SessionBinding
import dev.ldah.harness.transport.Transport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * D74/D75/D77/D78/D80 (Slice 17): P2P handshake, session binding, framing and command path
 * over an in-process loopback link that uses the identical P2pSession / Framing / EnvelopeCommands
 * code paths as the WebRTC data channel, plus the negative matrix.
 */
class P2pSessionTest {
    private companion object {
        const val SEAT_ID = "seat-ci"
        const val DEVICE_ID = "emulator-5554"
        const val CAMPAIGN_ID = "campaign-ci"
        val SEAT_SECRET = ByteArray(32) { 0x55 }
        val SEAT_SEED = ByteArray(32) { 0x22 }
        val OTHER_SEED = ByteArray(32) { 0x33 }
        val HARNESS_SEED = ByteArray(32) { 0x11 }
        val NONCE = ByteArray(32) { 0x44 }
        val ROOM = RoomId.derive(SEAT_SECRET)
        fun sha256Hex(text: String) =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
        val HARNESS_FP = sha256Hex("harness-dtls-cert")
        val PEER_FP = sha256Hex("peer-dtls-cert")

        fun str(o: JsonValue.Obj, key: String): String? = (o.fields[key] as? JsonValue.Str)?.value
        fun b64(bytes: ByteArray): String = RelayBase64.encode(bytes)
        fun colon(hex: String) = hex.chunked(2).joinToString(":")
        fun sdpFor(fp: String) = "v=0\r\no=- 1 1 IN IP4 0.0.0.0\r\ns=-\r\na=fingerprint:sha-256 ${colon(fp)}\r\n"
    }

    private val seatPub = Ed25519Pure.publicKeyFromSeed(SEAT_SEED)
    private val harnessPub = Ed25519Pure.publicKeyFromSeed(HARNESS_SEED)

    // ---------------------------------------------------------------- helpers

    private class QueueSignalling : Signalling {
        val sent = CopyOnWriteArrayList<String>()
        val queue = LinkedBlockingQueue<SignallingEvent>()

        @Volatile
        var closed = false
        var closeReason: String? = null

        fun peerSend(text: String) {
            queue.offer(SignallingEvent.Text(text))
        }

        override fun send(text: String) {
            sent.add(text)
        }

        override fun close(reason: String) {
            if (closed) return
            closed = true
            closeReason = reason
            queue.offer(SignallingEvent.Closed)
        }

        override fun next(timeoutMs: Long): SignallingEvent =
            queue.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: SignallingEvent.Timeout
    }

    private class MemoryPort : MessagePort {
        @Volatile
        var mate: MemoryPort? = null

        @Volatile
        private var handler: ((ByteArray) -> Unit)? = null

        @Volatile
        private var closeHandler: ((String) -> Unit)? = null

        private val pending = ArrayList<ByteArray>()
        val sentCount = java.util.concurrent.atomic.AtomicInteger(0)

        override fun send(data: ByteArray) {
            sentCount.incrementAndGet()
            mate?.deliver(data)
        }

        fun deliver(data: ByteArray) {
            val h = synchronized(this) {
                val hh = handler
                if (hh == null) pending.add(data)
                hh
            }
            h?.invoke(data)
        }

        override fun onMessage(handler: (ByteArray) -> Unit) {
            val queued = synchronized(this) {
                this.handler = handler
                pending.toList().also { pending.clear() }
            }
            queued.forEach { handler(it) }
        }

        override fun onOpen(handler: () -> Unit) {
            handler()
        }

        override fun onClose(handler: (reason: String) -> Unit) {
            closeHandler = handler
        }

        override fun close() {
            closeHandler?.invoke("closed")
            mate?.closeHandler?.invoke("peer_closed")
        }
    }

    private inner class LoopbackLink(private val port: MemoryPort) : P2pLink {
        @Volatile
        var closed = false

        override fun createOffer(): String = sdpFor(HARNESS_FP)

        override fun acceptAnswer(sdp: String, timeoutMs: Long): MessagePort = port

        override fun candidatePairType(): String = "host"

        override fun close() {
            closed = true
            port.close()
        }
    }

    private inner class Env {
        val clock = AtomicLong(1_000_000L)
        val ledger = AuditLedger(InMemoryAuditRowSink())
        val audit = RelayAudit(ledger, DEVICE_ID, CAMPAIGN_ID, "ldah-admin@LAB-01")
        val gate = ScopeGate(DeviceClass.TEST_TARGET, ledgerHealthy = true)
        val dispatcher = CommandDispatcher(
            ledger = ledger,
            gate = gate,
            deviceId = DEVICE_ID,
            campaignId = CAMPAIGN_ID,
            actorId = "ldah-admin@LAB-01",
            executors = mapOf(
                "state.get" to CommandHandler { _ ->
                    ExecutionOutcome(
                        ok = true,
                        implementation = "test_device",
                        after = linkedMapOf("packages" to JsonValue.Str("[]")),
                        response = linkedMapOf("ok" to JsonValue.Bool(true)),
                    )
                },
            ),
        )
        val tunnel = RelayTunnel(audit, gate, 5555, {}, {}, {})
        val commands = EnvelopeCommands(
            devicePort = 5555,
            info = RelayClient.RegisterInfo(DEVICE_ID, "LAB-01", "TEST_TARGET", CAMPAIGN_ID),
            audit = audit,
            tunnel = tunnel,
            dispatcher = dispatcher,
            sessionGate = { null },
            log = {},
            campaignHooks = null,
            transportId = Transport.P2P,
            publicKey = { Ed25519PublicKey(seatPub) },
        )
        val sig = QueueSignalling()
        val harnessPort = MemoryPort()
        val peerPort = MemoryPort().also { it.mate = harnessPort }
        val windowEvents = CopyOnWriteArrayList<String>()
        val window = ArmedWindow({ clock.get() }, object : ArmedWindowAudit {
            override fun p2pArmOpened(deadlineMs: Long, budgetMs: Long, initiator: String) {
                audit.p2pArmOpened(deadlineMs, budgetMs, initiator)
                windowEvents.add("opened:$initiator")
            }

            override fun p2pArmClosed(reason: String, initiator: String, sessionWasOpen: Boolean) {
                audit.p2pArmClosed(reason, initiator, sessionWasOpen)
                windowEvents.add("closed:$reason")
            }
        })
        val logs = CopyOnWriteArrayList<String>()
        val peerMessages = CopyOnWriteArrayList<String>()
        val peerRejects = CopyOnWriteArrayList<String>()
        val link = LoopbackLink(harnessPort)
        lateinit var peerFramed: FramedChannel
        var session: P2pSession? = null
        var thread: Thread? = null

        init {
            harnessPort.mate = peerPort
        }

        fun start(armMs: Long = 15_000L, nonce: ByteArray = NONCE) {
            peerFramed = FramedChannel(peerPort, { clock.get() }, { peerMessages.add(it) }, { peerRejects.add(it) })
            window.open("controller", armMs)
            val s = P2pSession(
                seatId = SEAT_ID,
                seatSecret = SEAT_SECRET,
                seatPublicKey = seatPub,
                harnessIdentitySeed = HARNESS_SEED,
                newLink = { link },
                signalling = sig,
                window = window,
                handler = commands,
                audit = audit,
                iceTimeoutMs = 2_000L,
                nonceGenerator = { nonce },
                clock = { clock.get() },
                log = { logs.add(it) },
            )
            session = s
            val t = Thread({ s.run() }, "ldah-p2p-test")
            thread = t
            t.start()
        }

        fun knock(signer: ByteArray = SEAT_SEED, seat: String = SEAT_ID) {
            val n = ByteArray(16) { 0x11 }
            val sigBytes = SessionBinding.sign(signer, SessionBinding.knockTranscript(ROOM, n))
            sig.peerSend(
                Rfc8785.canonicalize(
                    JsonValue.Obj(
                        linkedMapOf(
                            "type" to JsonValue.Str("knock"),
                            "room" to JsonValue.Str(ROOM),
                            "seat_id" to JsonValue.Str(seat),
                            "nonce" to JsonValue.Str(b64(n)),
                            "sig" to JsonValue.Str(b64(sigBytes)),
                        ),
                    ),
                ),
            )
        }

        fun awaitFrame(type: String, from: Int = 0, timeoutMs: Long = 5_000L): Pair<Int, JsonValue.Obj> {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val snapshot = sig.sent.toList()
                for (i in from until snapshot.size) {
                    val o = JsonParser.parse(snapshot[i]) as? JsonValue.Obj ?: continue
                    if (str(o, "type") == type) return i to o
                }
                Thread.sleep(15)
            }
            throw AssertionError("no '$type' frame within ${timeoutMs}ms; sent=${sig.sent.toList()}")
        }

        fun frames(): List<JsonValue.Obj> = sig.sent.toList().map { JsonParser.parse(it) as JsonValue.Obj }

        fun awaitPeerMessage(
            type: String,
            commandId: String? = null,
            timeoutMs: Long = 5_000L,
        ): JsonValue.Obj {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                for (m in peerMessages) {
                    val o = runCatching { JsonParser.parse(m) as? JsonValue.Obj }.getOrNull() ?: continue
                    if (str(o, "type") != type) continue
                    if (commandId != null && str(o, "command_id") != commandId) continue
                    return o
                }
                Thread.sleep(15)
            }
            throw AssertionError("no peer '$type' message within ${timeoutMs}ms; got=${peerMessages.toList()}")
        }

        fun answerFrame(
            offer: JsonValue.Obj,
            peerFpInSdp: String = PEER_FP,
            signedPeerFp: String = PEER_FP,
            signer: ByteArray = SEAT_SEED,
            nonceOverride: ByteArray? = null,
        ): String {
            val offerNonce = RelayBase64.decode(str(offer, "nonce")!!)!!
            val harnessFp = SessionBinding.fingerprintFromSdp(str(offer, "sdp")!!)!!
            val n = nonceOverride ?: offerNonce
            val transcript = SessionBinding.transcript("ldah/p2p/1", signedPeerFp, harnessFp, n)
            val sigBytes = SessionBinding.sign(signer, transcript)
            return Rfc8785.canonicalize(
                JsonValue.Obj(
                    linkedMapOf(
                        "type" to JsonValue.Str("answer"),
                        "room" to JsonValue.Str(ROOM),
                        "nonce" to JsonValue.Str(b64(n)),
                        "sdp" to JsonValue.Str(sdpFor(peerFpInSdp)),
                        "sig" to JsonValue.Str(b64(sigBytes)),
                    ),
                ),
            )
        }

        fun envelope(
            commandId: String,
            command: String,
            family: String,
            params: Map<String, JsonValue> = emptyMap(),
            transport: String = "p2p",
            approvalRefs: List<String> = emptyList(),
            signer: ByteArray = SEAT_SEED,
            sessionId: String = "88888888-8888-4888-8888-888888888888",
        ): String {
            val env = JsonValue.Obj(
                linkedMapOf(
                    "envelope_version" to JsonValue.Num(1.0),
                    "command_id" to JsonValue.Str(commandId),
                    "command" to JsonValue.Str(command),
                    "command_family" to JsonValue.Str(family),
                    "device_id" to JsonValue.Str(DEVICE_ID),
                    "campaign_id" to JsonValue.Str(CAMPAIGN_ID),
                    "session_id" to JsonValue.Str(sessionId),
                    "params" to JsonValue.Obj(params),
                    "options_hash" to JsonValue.Str(dispatcher.optionsHash(params)),
                    "issued_at" to JsonValue.Str("2099-01-01T00:00:00.000Z"),
                    "expires_at" to JsonValue.Str("2099-01-01T00:01:00.000Z"),
                    "operator_id" to JsonValue.Null,
                    "seat_id" to JsonValue.Str(SEAT_ID),
                    "approval_refs" to JsonValue.Arr(approvalRefs.map { JsonValue.Str(it) }),
                    "signing_key_id" to JsonValue.Str("seat-ci-1"),
                    "transport" to JsonValue.Str(transport),
                ),
            )
            val sigBytes = Ed25519Pure.sign(signer, Rfc8785.canonicalize(env).toByteArray(Charsets.UTF_8))
            return Rfc8785.canonicalize(
                JsonValue.Obj(
                    linkedMapOf(
                        "type" to JsonValue.Str("command"),
                        "envelope" to env,
                        "signature" to JsonValue.Str(b64(sigBytes)),
                    ),
                ),
            )
        }

        fun rows(event: String): List<JsonValue.Obj> =
            ledger.rows().filter { (it.fields["event_type"] as? JsonValue.Str)?.value == event }

        fun transports(): List<String?> =
            ledger.rows().map { (it.fields["transport"] as? JsonValue.Str)?.value }

        fun awaitThreadExit(timeoutMs: Long = 5_000L) {
            thread?.join(timeoutMs)
            assertFalse("session thread did not exit", thread?.isAlive == true)
        }

        fun stop() {
            window.close("test_end")
            sig.peerSend("{\"type\":\"bye\",\"room\":\"$ROOM\",\"reason\":\"controller_closed\"}")
            thread?.join(3_000)
        }
    }

    /** Drives knock -> offer -> answer -> binding and asserts the binding signature. */
    private fun completeHandshake(env: Env): Pair<JsonValue.Obj, String> {
        env.knock()
        val (_, offer) = env.awaitFrame("offer")
        val offerNonce = RelayBase64.decode(str(offer, "nonce")!!)!!
        env.sig.peerSend(env.answerFrame(offer))
        val binding = env.awaitPeerMessage("binding")
        val sigBytes = RelayBase64.decode(str(binding, "sig")!!)!!
        val transcript = SessionBinding.transcript(
            "ldah/p2p/1",
            SessionBinding.fingerprintFromSdp(str(offer, "sdp")!!)!!,
            PEER_FP,
            offerNonce,
        )
        assertTrue(
            "harness binding signature must verify with the harness identity key",
            SessionBinding.verify(harnessPub, transcript, sigBytes),
        )
        assertEquals(b64(offerNonce), str(binding, "nonce"))
        assertEquals("p2p", str(binding, "transport"))
        return offer to b64(offerNonce)
    }

    // ---------------------------------------------------------------- tests

    @Test
    fun loopbackSessionHandshakeCommandsAndSessionEnd() {
        val env = Env()
        env.start()
        completeHandshake(env)
        assertEquals(1, env.rows("p2p_arm_opened").size)
        assertEquals("p2p", (env.rows("p2p_arm_opened")[0].fields["transport"] as JsonValue.Str).value)
        val established = env.rows("p2p_session_established")
        assertEquals(1, established.size)
        assertEquals("host", ((established[0].fields["after_state"] as JsonValue.Obj).fields["candidate_pair_type"] as JsonValue.Str).value)
        assertEquals("p2p", (established[0].fields["transport"] as JsonValue.Str).value)

        // One read-only envelope: state.get.
        val stateId = "aaaaaaaa-0000-4000-8000-000000000001"
        env.peerFramed.sendJson(env.envelope(stateId, "state.get", "state_inventory", mapOf("include" to JsonValue.Str("packages"))))
        val result = env.awaitPeerMessage("command_result", stateId)
        assertEquals("ok", str(result, "status"))
        assertTrue(result.fields["data"] is JsonValue.Obj)
        val received = env.rows("command_received").filter { str(it, "command_id") == stateId }
        val finished = env.rows("command_finished").filter { str(it, "command_id") == stateId }
        assertEquals(1, received.size)
        assertEquals(1, finished.size)
        assertEquals("p2p", (received[0].fields["transport"] as JsonValue.Str).value)
        assertEquals("p2p", (finished[0].fields["transport"] as JsonValue.Str).value)
        assertEquals("success", ((finished[0].fields["result"] as JsonValue.Obj).fields["status"] as JsonValue.Str).value)

        // One command that must be denied: app.uninstall without the two approval_refs.
        val deniedId = "aaaaaaaa-0000-4000-8000-000000000002"
        env.peerFramed.sendJson(
            env.envelope(deniedId, "app.uninstall", "app_management", mapOf("package" to JsonValue.Str("com.example.tool"))),
        )
        val denied = env.awaitPeerMessage("command_result", deniedId)
        assertEquals("denied", str(denied, "status"))
        assertEquals("approval_required", str(denied, "error_code"))
        val rejected = env.rows("command_rejected").filter { str(it, "command_id") == deniedId }
        assertEquals(1, rejected.size)
        assertEquals("p2p", (rejected[0].fields["transport"] as JsonValue.Str).value)
        assertEquals("approval_required", ((rejected[0].fields["result"] as JsonValue.Obj).fields["error_code"] as JsonValue.Str).value)

        // Every row written on this path carries transport = p2p; no row lacks the field.
        assertTrue(env.transports().all { it == "p2p" })
        assertTrue(env.logs.any { it.startsWith("LDAH_P2P_BINDING_SENT") })

        // Peer closes the data channel: session ends, harness leaves the room, socket closes.
        env.peerPort.close()
        env.awaitThreadExit()
        val ended = env.rows("session_ended")
        assertEquals(1, ended.size)
        assertEquals("p2p", (ended[0].fields["transport"] as JsonValue.Str).value)
        assertEquals("controller_closed", (ended[0].fields["reason"] as JsonValue.Str).value)
        assertTrue("signalling socket must be closed at session end", env.sig.closed)
        assertTrue(env.logs.any { it.startsWith("LDAH_P2P_SIGNAL_CLOSED") })
        assertTrue(env.link.closed)
    }

    @Test
    fun unknownKnockerIsRefusedBeforeAnyOfferAndEnrolledKnockStillGetsOne() {
        val env = Env()
        env.start()
        env.knock(signer = OTHER_SEED, seat = "seat-unknown")
        val (byeIndex, bye) = env.awaitFrame("bye")
        assertEquals("unknown_knocker", str(bye, "reason"))
        assertTrue("no offer may be generated for an unknown knocker", env.frames().none { str(it, "type") == "offer" })
        val rejected = env.rows("p2p_handshake_rejected")
        assertEquals(1, rejected.size)
        assertEquals("p2p", (rejected[0].fields["transport"] as JsonValue.Str).value)
        assertEquals("unknown_knocker", ((rejected[0].fields["result"] as JsonValue.Obj).fields["error_code"] as JsonValue.Str).value)
        assertEquals(0, env.rows("p2p_session_established").size)

        // The window is still armed: the enrolled seat can now knock and gets an offer.
        env.knock()
        val (_, offer) = env.awaitFrame("offer", from = byeIndex + 1)
        assertNotNull(SessionBinding.fingerprintFromSdp(str(offer, "sdp")!!))
        env.stop()
    }

    @Test
    fun mismatchedFingerprintIsRejectedAndThenTheSameNonceCountsAsReplay() {
        val env = Env()
        env.start()
        env.knock()
        val (_, offer) = env.awaitFrame("offer")
        // The answer SDP carries PEER_FP, but the signature covers another fingerprint.
        val wrongFp = sha256Hex("spliced-dtls-cert")
        val badAnswer = env.answerFrame(offer, peerFpInSdp = PEER_FP, signedPeerFp = wrongFp)
        env.sig.peerSend(badAnswer)
        val (firstByeIndex, bye) = env.awaitFrame("bye")
        assertEquals("signature_invalid", str(bye, "reason"))
        val rejected = env.rows("p2p_handshake_rejected")
        assertEquals(1, rejected.size)
        assertEquals("signature_invalid", ((rejected[0].fields["result"] as JsonValue.Obj).fields["error_code"] as JsonValue.Str).value)
        assertEquals(0, env.rows("p2p_session_established").size)
        assertTrue(env.peerMessages.isEmpty())

        // Replaying the same answer (same nonce) is refused as a replay.
        env.sig.peerSend(badAnswer)
        val (_, bye2) = env.awaitFrame("bye", from = firstByeIndex + 1)
        assertEquals("replayed_nonce", str(bye2, "reason"))
        val rejected2 = env.rows("p2p_handshake_rejected")
        assertEquals(2, rejected2.size)
        assertEquals("replayed_nonce", ((rejected2[1].fields["result"] as JsonValue.Obj).fields["error_code"] as JsonValue.Str).value)
        env.stop()
    }

    @Test
    fun wrongSeatKeySignatureOnAnswerIsRejected() {
        val env = Env()
        env.start()
        env.knock()
        val (_, offer) = env.awaitFrame("offer")
        env.sig.peerSend(env.answerFrame(offer, signer = OTHER_SEED))
        val (_, bye) = env.awaitFrame("bye")
        assertEquals("signature_invalid", str(bye, "reason"))
        assertEquals("signature_invalid", ((env.rows("p2p_handshake_rejected")[0].fields["result"] as JsonValue.Obj).fields["error_code"] as JsonValue.Str).value)
        env.stop()
    }

    @Test
    fun expiredNonceIsRejected() {
        val env = Env()
        env.start()
        env.knock()
        val (_, offer) = env.awaitFrame("offer")
        env.clock.addAndGet(SessionBinding.NONCE_TTL_MS + 1_001L)
        env.sig.peerSend(env.answerFrame(offer))
        val (_, bye) = env.awaitFrame("bye")
        assertEquals("expired_nonce", str(bye, "reason"))
        val rejected = env.rows("p2p_handshake_rejected")
        assertEquals(1, rejected.size)
        assertEquals("expired_nonce", ((rejected[0].fields["result"] as JsonValue.Obj).fields["error_code"] as JsonValue.Str).value)
        assertEquals(0, env.rows("p2p_session_established").size)
        env.stop()
    }

    @Test
    fun secondKnockerOnTheSameSeatIsRefusedWhileAnOfferIsPending() {
        val env = Env()
        env.start()
        env.knock()
        env.awaitFrame("offer")
        env.knock()
        val (_, bye) = env.awaitFrame("bye")
        assertEquals("session_active", str(bye, "reason"))
        assertEquals(1, env.frames().count { str(it, "type") == "offer" })
        val rejected = env.rows("p2p_handshake_rejected")
        assertEquals(1, rejected.size)
        assertEquals("session_active", ((rejected[0].fields["result"] as JsonValue.Obj).fields["error_code"] as JsonValue.Str).value)
        env.stop()
    }

    @Test
    fun envelopeWithRelayTransportIsRejectedOnTheP2pChannel() {
        val env = Env()
        env.start()
        completeHandshake(env)
        val id = "aaaaaaaa-0000-4000-8000-000000000003"
        env.peerFramed.sendJson(env.envelope(id, "state.get", "state_inventory", transport = "relay"))
        val result = env.awaitPeerMessage("command_result", id)
        assertEquals("denied", str(result, "status"))
        assertEquals("envelope_invalid", str(result, "error_code"))
        val rejected = env.rows("command_rejected").filter { str(it, "command_id") == id }
        assertEquals(1, rejected.size)
        assertEquals("p2p", (rejected[0].fields["transport"] as JsonValue.Str).value)
        assertEquals("envelope_invalid", ((rejected[0].fields["result"] as JsonValue.Obj).fields["error_code"] as JsonValue.Str).value)
        env.peerPort.close()
        env.awaitThreadExit()
    }

    @Test
    fun armedWindowExpiryEndsTheSessionAndAuditsWindowClosed() {
        val env = Env()
        env.start(armMs = 15_000L)
        completeHandshake(env)
        // D80: the window auto-closes at the deadline, ending the session mid-stream.
        env.clock.addAndGet(16_000L)
        env.awaitThreadExit()
        assertTrue(env.windowEvents.contains("closed:window_expired"))
        val armedClosed = env.rows("p2p_arm_closed")
        assertEquals(1, armedClosed.size)
        assertEquals("p2p", (armedClosed[0].fields["transport"] as JsonValue.Str).value)
        assertEquals("window_expired", ((armedClosed[0].fields["after_state"] as JsonValue.Obj).fields["reason"] as JsonValue.Str).value)
        assertEquals(true, (armedClosed[0].fields["after_state"] as JsonValue.Obj).fields["session_was_open"] is JsonValue.Bool)
        assertEquals(true, ((armedClosed[0].fields["after_state"] as JsonValue.Obj).fields["session_was_open"] as JsonValue.Bool).value)
        val ended = env.rows("session_ended")
        assertEquals(1, ended.size)
        assertEquals("window_closed", (ended[0].fields["reason"] as JsonValue.Str).value)
        assertEquals("p2p", (ended[0].fields["transport"] as JsonValue.Str).value)
        assertTrue(env.sig.closed)
        assertTrue(env.logs.any { it.startsWith("LDAH_P2P_ARM_CLOSED reason=window_expired") })
    }
}
