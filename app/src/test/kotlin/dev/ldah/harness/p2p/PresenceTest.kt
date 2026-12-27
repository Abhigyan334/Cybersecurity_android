package dev.ldah.harness.p2p

import dev.ldah.harness.relay.Ed25519Pure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** D105-D108 (Slice 22): presence room, room v3, device id, knock transcript, frame and backoff vectors. */
class PresenceTest {
    private val inventoryBytes = ByteArray(16) { i -> i.toByte() }
    private val inventoryId = "aaaqeayeaudaocajbifqydiob4"
    private val rfcPublicKey = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
    private val rfcSeed = hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")

    private fun hex(text: String): ByteArray =
        text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun hexOf(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    @Test
    fun presenceRoomVector() {
        assertEquals("5r7rph3q2juroempapg4htxl5i", PresenceRoom.derive(inventoryBytes))
        assertEquals(26, PresenceRoom.derive(inventoryBytes).length)
    }

    @Test
    fun deviceIdIsFirst8HexOfSha256OfPublicKey() {
        assertEquals("21fe31df", PresenceProtocol.deviceId(rfcPublicKey))
        assertEquals(8, PresenceProtocol.deviceId(rfcPublicKey).length)
    }

    @Test
    fun sessionRoomV3Vector() {
        assertEquals("2vbryrdsfhxuigthedkxw27tfm", SessionRoomV3.derive(inventoryBytes, "21fe31df"))
    }

    @Test
    fun presenceFrameIsCanonicalJsonWithOnlyDeviceIdStateProtocolAndRoom() {
        assertEquals(
            """{"device_id":"21fe31df","protocol":"ldah/presence/1","room":"5r7rph3q2juroempapg4htxl5i","state":"idle","type":"presence"}""",
            PresenceFrame.build("5r7rph3q2juroempapg4htxl5i", "21fe31df", "idle"),
        )
        assertEquals(
            """{"device_id":"21fe31df","protocol":"ldah/presence/1","room":"5r7rph3q2juroempapg4htxl5i","state":"busy","type":"presence"}""",
            PresenceFrame.build("5r7rph3q2juroempapg4htxl5i", "21fe31df", "busy"),
        )
    }

    @Test
    fun presenceKnockTranscriptVectorAndSignature() {
        val nonce = ByteArray(16) { 0x11 }
        val transcript = PresenceKnock.transcript("5r7rph3q2juroempapg4htxl5i", "21fe31df", nonce)
        assertEquals(
            "6c6461682f7032702f317c6b6e6f636b2f70726573656e63652f76317c3572377270683371326a75726f656d70617067346874786c35697c3231666533316466" +
                "11111111111111111111111111111111",
            hexOf(transcript),
        )
        val sig = Ed25519Pure.sign(rfcSeed, transcript)
        assertTrue(PresenceKnock.verify(rfcPublicKey, "5r7rph3q2juroempapg4htxl5i", "21fe31df", nonce, sig))
        assertFalse(PresenceKnock.verify(rfcPublicKey, "5r7rph3q2juroempapg4htxl5i", "00000000", nonce, sig))
        assertFalse(PresenceKnock.verify(rfcPublicKey, "5r7rph3q2juroempapg4htxl5i", "21fe31df", ByteArray(16) { 0x22 }, sig))
    }

    @Test
    fun backoffIsExponentialCappedAt60s() {
        assertEquals(1_000L, PresenceProtocol.backoffMs(1))
        assertEquals(2_000L, PresenceProtocol.backoffMs(2))
        assertEquals(4_000L, PresenceProtocol.backoffMs(3))
        assertEquals(8_000L, PresenceProtocol.backoffMs(4))
        assertEquals(32_000L, PresenceProtocol.backoffMs(6))
        assertEquals(60_000L, PresenceProtocol.backoffMs(7))
        assertEquals(60_000L, PresenceProtocol.backoffMs(20))
    }

    @Test
    fun windowMinutesClampedTo1Through30() {
        assertEquals(1, PresenceProtocol.clampWindowMinutes(0.0))
        assertEquals(1, PresenceProtocol.clampWindowMinutes(-4.0))
        assertEquals(5, PresenceProtocol.clampWindowMinutes(null))
        assertEquals(13, PresenceProtocol.clampWindowMinutes(13.9))
        assertEquals(30, PresenceProtocol.clampWindowMinutes(31.0))
        assertEquals(30, PresenceProtocol.clampWindowMinutes(999.0))
    }

    @Test
    fun inventoryIdConstantMatchesRoomVector() {
        assertEquals(inventoryId, dev.ldah.harness.transport.Base32.encode(inventoryBytes, dev.ldah.harness.transport.Base32.LOWER))
    }
}
