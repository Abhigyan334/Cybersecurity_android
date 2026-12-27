package dev.ldah.harness.transport

import dev.ldah.harness.relay.Ed25519Pure
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/** D75/D77/D78/D84 (Slice 17/18): room id v2, arm proof, session binding, Ed25519 and framing. */
class TransportCoreTest {

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun hexOf(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun sha256Hex(text: String) =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private val harnessSeed = ByteArray(32) { 0x11 }
    private val seatSeed = ByteArray(32) { 0x22 }
    private val otherSeed = ByteArray(32) { 0x33 }
    private val harnessPub = Ed25519Pure.publicKeyFromSeed(harnessSeed)
    private val seatPub = Ed25519Pure.publicKeyFromSeed(seatSeed)
    private val armBytes = hex("123456789abcdef0")
    private val otherArmBytes = hex("fffffffffffffff0")
    private val room = RoomId.derive(armBytes, seatPub)
    private val nonce = ByteArray(32) { 0x44 }
    private val harnessFp = sha256Hex("harness-dtls-cert")
    private val peerFp = sha256Hex("peer-dtls-cert")

    @Test
    fun ed25519SignMatchesRfc8032TestVector1() {
        val seed = hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
        assertEquals(
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
            hexOf(Ed25519Pure.publicKeyFromSeed(seed)),
        )
        val sig = Ed25519Pure.sign(seed, ByteArray(0))
        assertEquals(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
            hexOf(sig),
        )
        assertTrue(Ed25519Pure.verify(Ed25519Pure.publicKeyFromSeed(seed), ByteArray(0), sig))
    }

    @Test
    fun ed25519SignRoundTripAndRejectsTampering() {
        val msg = "ldah/p2p/1-test-message".toByteArray()
        val sig = Ed25519Pure.sign(harnessSeed, msg)
        assertEquals(64, sig.size)
        assertTrue(Ed25519Pure.verify(harnessPub, msg, sig))
        val flipped = sig.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertFalse(Ed25519Pure.verify(harnessPub, msg, flipped))
        assertFalse(Ed25519Pure.verify(seatPub, msg, sig))
    }

    @Test
    fun hkdfMatchesRfc5869TestCase1() {
        val okm = HkdfSha256.derive(
            ikm = ByteArray(22) { 0x0b },
            salt = hex("000102030405060708090a0b0c"),
            info = hex("f0f1f2f3f4f5f6f7f8f9"),
            length = 42,
        )
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            hexOf(okm),
        )
    }

    @Test
    fun base32LowerMatchesRfc4648() {
        assertEquals("mzxw6ytboi", Base32Lower.encode("foobar".toByteArray()))
    }

    @Test
    fun roomIdIsBase32OfHkdfOverArmCodeAndSeatKeyWithFixedVectors() {
        assertEquals("ldah/p2p/room/v2", RoomId.INFO)
        // D84: room = base32(HKDF-SHA256(arm_code_bytes || seat_pubkey, "ldah/p2p/room/v2", 16)).
        val zeroSeat = ByteArray(32) { it.toByte() }
        assertEquals("v6zibekypqsb3qq4lo24fgyj7a", RoomId.derive(armBytes, zeroSeat))
        assertEquals("fl7tmdzuexnrc4xaypmolj5mbe", RoomId.derive(ByteArray(8), ByteArray(32)))
        assertEquals(26, room.length)
        assertTrue(Regex("^[a-z2-7]{26}$").matches(room))
        assertFalse(room.contains("seat"))
        assertFalse(room.contains("emulator"))
        // Depends on both inputs.
        assertFalse(RoomId.derive(otherArmBytes, seatPub) == room)
        assertFalse(RoomId.derive(armBytes, otherSeed) == room)
    }

    @Test
    fun armProofMatchesFixedVectorAndBindsArmKeyAndRoom() {
        val harnessKey = ByteArray(32) { 0xaa.toByte() }
        // Fixed vector uses the 0..31 seat key (room v6zibekypqsb3qq4lo24fgyj7a).
        val zeroSeat = ByteArray(32) { it.toByte() }
        val vectorRoom = RoomId.derive(armBytes, zeroSeat)
        assertEquals("d57536d2504c4f90cbe5e6b799234ee091969b3409cac2e9dada76a9f3f976c6", hexOf(P2pArmProof.compute(armBytes, harnessKey, vectorRoom)))
        val proof = P2pArmProof.compute(armBytes, harnessKey, room)
        assertNotEquals("d57536d2504c4f90cbe5e6b799234ee091969b3409cac2e9dada76a9f3f976c6", hexOf(proof))
        assertTrue(P2pArmProof.verify(armBytes, harnessKey, room, proof))
        assertFalse(P2pArmProof.verify(otherArmBytes, harnessKey, room, proof))
        assertFalse(P2pArmProof.verify(armBytes, harnessPub, room, proof))
        assertFalse(P2pArmProof.verify(armBytes, harnessKey, RoomId.derive(ByteArray(8), ByteArray(32)), proof))
        assertFalse(P2pArmProof.verify(armBytes, harnessKey, room, ByteArray(0)))
        assertFalse(P2pArmProof.verify(armBytes, harnessKey, room, P2pArmProof.compute(armBytes, harnessKey, vectorRoom)))
    }

    @Test
    fun fingerprintNormalizationAndSdpParsing() {
        val sdp = "v=0\r\no=- 1 1 IN IP4 0.0.0.0\r\ns=-\r\na=fingerprint:sha-256 " +
            peerFp.uppercase().chunked(2).joinToString(":") + "\r\n"
        assertEquals(peerFp, SessionBinding.fingerprintFromSdp(sdp))
        assertNull(SessionBinding.fingerprintFromSdp("v=0\r\na=fingerprint:sha-1 AB:CD\r\n"))
        assertNull(SessionBinding.normalizeFingerprint("not-a-fingerprint"))
    }

    @Test
    fun sessionBindingSignsAndVerifiesBothDirections() {
        val harnessTranscript = SessionBinding.transcript("ldah/p2p/1", harnessFp, peerFp, nonce)
        val peerTranscript = SessionBinding.transcript("ldah/p2p/1", peerFp, harnessFp, nonce)
        val hSig = SessionBinding.sign(harnessSeed, harnessTranscript)
        val pSig = SessionBinding.sign(seatSeed, peerTranscript)
        assertTrue(SessionBinding.verify(harnessPub, harnessTranscript, hSig))
        assertTrue(SessionBinding.verify(seatPub, peerTranscript, pSig))
        // Reflecting one side's signature onto the other direction must not verify.
        assertFalse(SessionBinding.verify(seatPub, peerTranscript, hSig))
        assertFalse(SessionBinding.verify(harnessPub, harnessTranscript, pSig))
    }

    @Test
    fun malformedSignatureMatrixIsRejected() {
        val transcript = SessionBinding.transcript("ldah/p2p/1", harnessFp, peerFp, nonce)
        val good = SessionBinding.sign(seatSeed, transcript)

        // Wrong seat key: signed by a valid but different Ed25519 key.
        val wrongKeySig = SessionBinding.sign(otherSeed, transcript)
        assertFalse(SessionBinding.verify(seatPub, transcript, wrongKeySig))

        // Wrong protocol id.
        assertFalse(SessionBinding.verify(seatPub, SessionBinding.transcript("ldah/p2p/2", harnessFp, peerFp, nonce), good))

        // Mismatched fingerprint: the answered SDP carries another fingerprint.
        val otherFp = sha256Hex("spliced-dtls-cert")
        assertFalse(SessionBinding.verify(seatPub, SessionBinding.transcript("ldah/p2p/1", harnessFp, otherFp, nonce), good))
        assertFalse(SessionBinding.verify(seatPub, SessionBinding.transcript("ldah/p2p/1", otherFp, harnessFp, nonce), good))

        // Different nonce (replay/expired session material).
        assertFalse(SessionBinding.verify(seatPub, SessionBinding.transcript("ldah/p2p/1", harnessFp, peerFp, ByteArray(32) { 0x45 }), good))

        // Tampered signature bytes, short signature, empty signature, garbage key lengths.
        assertFalse(SessionBinding.verify(seatPub, transcript, good.copyOf().also { it[10] = (it[10].toInt() xor 0x01).toByte() }))
        assertFalse(SessionBinding.verify(seatPub, transcript, good.copyOf(32)))
        assertFalse(SessionBinding.verify(seatPub, transcript, ByteArray(0)))
        assertFalse(SessionBinding.verify(ByteArray(31), transcript, good))
        assertFalse(SessionBinding.verify(ByteArray(32), transcript, good))

        // A signature over the transcript without the nonce (truncated transcript).
        val truncatedSig = SessionBinding.sign(seatSeed, transcript.copyOf(transcript.size - 32))
        assertTrue(SessionBinding.verify(seatPub, transcript.copyOf(transcript.size - 32), truncatedSig))
        assertFalse(SessionBinding.verify(seatPub, transcript, truncatedSig))
    }

    @Test
    fun knockTranscriptBindsRoomAndNonce() {
        val knockNonce = ByteArray(16) { 0x01 }
        val t = SessionBinding.knockTranscript(room, knockNonce)
        assertArrayEquals("ldah/p2p/1|knock|$room".toByteArray() + knockNonce, t)
        val sig = SessionBinding.sign(seatSeed, t)
        assertTrue(SessionBinding.verify(seatPub, t, sig))
        // A knock for another room or with another nonce does not verify.
        assertFalse(SessionBinding.verify(seatPub, SessionBinding.knockTranscript(RoomId.derive(otherArmBytes, seatPub), knockNonce), sig))
        assertFalse(SessionBinding.verify(seatPub, SessionBinding.knockTranscript(room, ByteArray(16) { 0x02 }), sig))
    }

    // ------------------------------------------------------------------ framing

    @Test
    fun frameHeaderLayoutAndRoundTrip() {
        val payload = "{\"a\":1}".toByteArray()
        val frame = Framing.frame(Framing.KIND_JSON, 0x1234, payload)
        assertEquals(0x01, frame[0].toInt())
        assertEquals(payload.size, ((frame[1].toInt() and 0xFF) shl 24) or ((frame[2].toInt() and 0xFF) shl 16) or
            ((frame[3].toInt() and 0xFF) shl 8) or (frame[4].toInt() and 0xFF))
        assertEquals(0x12, frame[5].toInt())
        assertEquals(0x34, frame[6].toInt())
        val r = Framing.Reassembler()
        val out = r.accept(frame, 0L)
        assertEquals(Framing.Inbound.Complete(Framing.KIND_JSON, 0x1234, payload).messageId, (out as Framing.Inbound.Complete).messageId)
        assertArrayEquals(payload, out.payload)
    }

    @Test
    fun largeMessageIsSplitAndReassembled() {
        val payload = ByteArray(40_000) { (it % 251).toByte() }
        val frames = Framing.encode(Framing.KIND_JSON, 0x107, payload)
        assertEquals(4, frames.size) // 16384 + 16384 + 7232 + terminator
        val r = Framing.Reassembler()
        var complete: Framing.Inbound.Complete? = null
        for (frame in frames) {
            when (val out = r.accept(frame, 0L)) {
                is Framing.Inbound.Complete -> complete = out
                is Framing.Inbound.Incomplete -> Unit
                else -> throw AssertionError("unexpected $out")
            }
        }
        assertNotNull(complete)
        assertEquals(0x107, complete!!.messageId)
        assertArrayEquals(payload, complete.payload)
        assertFalse(r.inProgress)
    }

    @Test
    fun framingRejectsOverCapOversizedOutOfOrderAndDuplicate() {
        // Oversized single chunk: length 16385 in the header.
        val header = byteArrayOf(0x02, 0, 0, 0x40, 0x01, 0, 1) + ByteArray(3)
        val r1 = Framing.Reassembler()
        assertEquals(Framing.Inbound.Rejected("oversized_chunk"), r1.accept(header, 0L))

        // Truncated payload (declared length 10, 3 bytes present).
        val lying = byteArrayOf(0x01, 0, 0, 0, 10, 0, 1, 1, 2, 3)
        assertEquals(Framing.Inbound.Rejected("malformed_frame"), Framing.Reassembler().accept(lying, 0L))

        // Over cap: reassembled total above 1 MiB (smaller cap in this instance).
        val small = Framing.Reassembler(maxMessageBytes = 100)
        assertEquals(Framing.Inbound.Incomplete, small.accept(Framing.frame(Framing.KIND_CHUNK, 0x101, ByteArray(60) { 1 }), 0L))
        assertEquals(Framing.Inbound.Rejected("over_cap"), small.accept(Framing.frame(Framing.KIND_CHUNK, 0x101, ByteArray(60) { 2 }), 0L))

        // Out-of-order id: a chunk for id 0x102 arrives while id 0x101 is open.
        val ooo = Framing.Reassembler()
        assertEquals(Framing.Inbound.Incomplete, ooo.accept(Framing.frame(Framing.KIND_CHUNK, 0x101, ByteArray(10)), 0L))
        assertEquals(Framing.Inbound.Rejected("out_of_order_id"), ooo.accept(Framing.frame(Framing.KIND_CHUNK, 0x102, ByteArray(10)), 0L))

        // Duplicate id: frames for id 0x101 again after id 0x101 completed, and a second JSON.
        val dup = Framing.Reassembler()
        assertEquals(Framing.Inbound.Incomplete, dup.accept(Framing.frame(Framing.KIND_CHUNK, 0x101, ByteArray(10)), 0L))
        assertTrue(dup.accept(Framing.frame(Framing.KIND_CHUNK, 0x101, ByteArray(0)), 0L) is Framing.Inbound.Complete)
        assertEquals(Framing.Inbound.Rejected("duplicate_id"), dup.accept(Framing.frame(Framing.KIND_CHUNK, 0x101, ByteArray(10)), 0L))
        val dupJson = Framing.Reassembler()
        assertTrue(dupJson.accept(Framing.frame(Framing.KIND_JSON, 0x105, ByteArray(2)), 0L) is Framing.Inbound.Complete)
        assertEquals(Framing.Inbound.Rejected("duplicate_id"), dupJson.accept(Framing.frame(Framing.KIND_JSON, 0x105, ByteArray(2)), 0L))

        // Out-of-order: an older message id after a newer one completed.
        assertEquals(Framing.Inbound.Rejected("out_of_order_id"), dupJson.accept(Framing.frame(Framing.KIND_JSON, 0x104, ByteArray(2)), 0L))

        // D91: kind 0x02 with a tag in 1..255 is a stream chunk, not a control reassembly.
        val sc = Framing.Reassembler().accept(Framing.frame(Framing.KIND_CHUNK, 5, ByteArray(4)), 0L)
        assertTrue(sc is Framing.Inbound.StreamChunk)
    }

    @Test
    fun framingRejectsReassemblyTimeout() {
        val r = Framing.Reassembler(timeoutMs = 5_000L)
        assertEquals(Framing.Inbound.Incomplete, r.accept(Framing.frame(Framing.KIND_CHUNK, 0x103, ByteArray(20)), 1_000L))
        // Next chunk after the deadline: timeout, not appended.
        assertEquals(Framing.Inbound.Rejected("reassembly_timeout"), r.accept(Framing.frame(Framing.KIND_CHUNK, 0x103, ByteArray(20)), 6_500L))
        assertFalse(r.inProgress)
        // A fresh message with a new id works after the timeout.
        assertEquals(Framing.Inbound.Incomplete, r.accept(Framing.frame(Framing.KIND_CHUNK, 0x104, ByteArray(20)), 6_600L))
        assertTrue(r.accept(Framing.frame(Framing.KIND_CHUNK, 0x104, ByteArray(0)), 6_700L) is Framing.Inbound.Complete)
        // An open reassembly reported by expire() at the deadline.
        assertEquals(Framing.Inbound.Incomplete, r.accept(Framing.frame(Framing.KIND_CHUNK, 0x105, ByteArray(20)), 7_000L))
        assertEquals(Framing.Inbound.Rejected("reassembly_timeout"), r.expire(12_001L))
    }

    @Test
    fun framedChannelSplitsLargeJsonOverThePort() {
        val a = MemoryTestPort()
        val b = MemoryTestPort()
        a.mate = b
        b.mate = a
        val received = ArrayList<String>()
        val rejects = ArrayList<String>()
        val cb = FramedChannel(b, { 0L }, { received.add(it) }, { rejects.add(it) })
        val ca = FramedChannel(a, { 0L }, {}, { rejects.add(it) })
        val big = "{\"type\":\"command_result\",\"data\":\"" + "x".repeat(50_000) + "\"}"
        ca.sendJson(big)
        assertEquals(1, received.size)
        assertEquals(big, received[0])
        assertTrue(rejects.isEmpty())
        // A small message after a split one uses the next id and still arrives.
        ca.sendJson("{\"type\":\"binding\"}")
        assertEquals(2, received.size)
        assertEquals("{\"type\":\"binding\"}", received[1])
        // Ack frame kind 0x03 is consumed without delivery.
        a.send(Framing.frame(Framing.KIND_ACK, 99, byteArrayOf(1)))
        assertEquals(2, received.size)
        // A protocol violation reaches onReject.
        a.send(Framing.frame(Framing.KIND_JSON, 0x102, byteArrayOf(1)))
        a.send(Framing.frame(Framing.KIND_JSON, 0x102, byteArrayOf(1)))
        assertEquals(listOf("duplicate_id"), rejects)
    }

    private class MemoryTestPort : MessagePort {
        var mate: MemoryTestPort? = null
        private var handler: ((ByteArray) -> Unit)? = null
        private val pending = ArrayList<ByteArray>()
        override fun send(data: ByteArray) {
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

        override fun onOpen(handler: () -> Unit) = handler()
        override fun onClose(handler: (String) -> Unit) {}
        override fun close() {}
    }
}
