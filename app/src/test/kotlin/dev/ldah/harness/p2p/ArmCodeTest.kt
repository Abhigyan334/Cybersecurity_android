package dev.ldah.harness.p2p

import dev.ldah.harness.transport.P2pArmProof
import dev.ldah.harness.transport.RoomId
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** D84/D85 (Slice 18): per-arm code (60 bits, base32, XXXX-XXXX-XXXX), room id v2, arm proof. */
class ArmCodeTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun hexOf(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private val arm = ArmCode.fromRandomBytes(hex("123456789abcdef0"))
    private val seatPub = ByteArray(32) { it.toByte() }

    @Test
    fun armCodeIsSixtyBitsBase32AndDisplaysAsThreeGroups() {
        assertEquals("ci2fm6e2xtpp", arm.code)
        assertEquals("CI2F-M6E2-XTPP", arm.display)
        assertEquals(12, arm.code.length)
        assertArrayEquals(hex("123456789abcdef0"), arm.bytes)
        assertTrue(Regex("^[a-z2-7]{12}$").matches(arm.code))
    }

    @Test
    fun generatedArmCodesDifferAndKeepTheLowNibbleZero() {
        val a = ArmCode.generate()
        val b = ArmCode.generate()
        assertNotEquals(a.code, b.code)
        assertEquals(8, a.bytes.size)
        assertEquals(0, a.bytes[7].toInt() and 0x0F)
        assertTrue(Regex("^[A-Z2-7]{4}-[A-Z2-7]{4}-[A-Z2-7]{4}$").matches(a.display))
    }

    @Test
    fun parseAcceptsHyphenatedOrPlainAndRejectsTampering() {
        assertEquals("ci2fm6e2xtpp", ArmCode.parse("CI2F-M6E2-XTPP")?.code)
        assertEquals("ci2fm6e2xtpp", ArmCode.parse("ci2fm6e2xtpp")?.code)
        assertEquals("ci2fm6e2xtpp", ArmCode.parse(" ci2f m6e2 xtpp ")?.code)
        assertArrayEquals(arm.bytes, ArmCode.parse("CI2F-M6E2-XTPP")!!.bytes)
        assertNull(ArmCode.parse("ci2fm6e2xtp")) // 11 chars
        assertNull(ArmCode.parse("ci2fm6e2xtppq")) // 13 chars
        assertNull(ArmCode.parse("ci2fm6e2xt1p")) // '1' is not base32
        assertNull(ArmCode.parse(""))
        // Every 12-character base32 string is a canonical 60-bit code (12*5 = 60 bits, no
        // padding bits); a changed last character decodes to different arm bytes.
        val changed = ArmCode.parse("ci2fm6e2xtpb")
        assertNotNull(changed)
        assertEquals(0x10, changed!!.bytes[7].toInt() and 0xFF)
        assertEquals(0, changed.bytes[7].toInt() and 0x0F)
    }

    @Test
    fun roomIdV2MatchesFixedVectors() {
        assertEquals("ldah/p2p/room/v2", RoomId.INFO)
        assertEquals("v6zibekypqsb3qq4lo24fgyj7a", RoomId.derive(arm.bytes, seatPub))
        assertEquals("fl7tmdzuexnrc4xaypmolj5mbe", RoomId.derive(ByteArray(8), ByteArray(32)))
        val room = RoomId.derive(arm.bytes, seatPub)
        assertTrue(Regex("^[a-z2-7]{26}$").matches(room))
        // The room changes with the arm code and with the seat key (D84).
        assertNotEquals(room, RoomId.derive(ArmCode.generate().bytes, seatPub))
        assertNotEquals(room, RoomId.derive(arm.bytes, ByteArray(32) { 7 }))
    }

    @Test
    fun armProofMatchesFixedVectorAndBindsKeyAndRoom() {
        val room = RoomId.derive(arm.bytes, seatPub)
        val harnessPub = ByteArray(32) { 0xaa.toByte() }
        val proof = P2pArmProof.compute(arm.bytes, harnessPub, room)
        assertEquals("d57536d2504c4f90cbe5e6b799234ee091969b3409cac2e9dada76a9f3f976c6", hexOf(proof))
        assertTrue(P2pArmProof.verify(arm.bytes, harnessPub, room, proof))
        // Wrong arm code, wrong harness key or wrong room must not verify.
        assertFalse(P2pArmProof.verify(ArmCode.generate().bytes, harnessPub, room, proof))
        assertFalse(P2pArmProof.verify(arm.bytes, ByteArray(32) { 0xbb.toByte() }, room, proof))
        assertFalse(P2pArmProof.verify(arm.bytes, harnessPub, RoomId.derive(ByteArray(8), ByteArray(32)), proof))
        assertFalse(P2pArmProof.verify(arm.bytes, harnessPub, room, ByteArray(0)))
    }

    @Test
    fun fromBytesRoundTrips() {
        val c = ArmCode.fromBytes(hex("123456789abcdef0"))
        assertNotNull(ArmCode.parse(c.display))
        assertEquals(arm.code, c.code)
    }
}
