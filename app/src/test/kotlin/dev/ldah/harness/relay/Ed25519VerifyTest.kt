package dev.ldah.harness.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/**
 * D56 A: negative tests for the pure-Kotlin Ed25519 verifier, the command trust anchor.
 * Every malformed, malleable or torsion-keyed input must be rejected and never throw.
 */
class Ed25519VerifyTest {

    private companion object {
        // RFC 8032 section 7.1 test vector 1 (empty message).
        const val PUB1 = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
        const val SIG1 = "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
            "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"
        // RFC 8032 test vector 2 public key: a different valid key (1-byte message 0x72).
        const val PUB2 = "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c"
        // Ed25519 base point B encoding: y = 4/5, x even.
        const val BASE_ENCODED = "5866666666666666666666666666666666666666666666666666666666666666"
        // Identity public key encoding: y = 1, x = 0.
        const val IDENTITY_ENCODED = "0100000000000000000000000000000000000000000000000000000000000000"
        val L: BigInteger = BigInteger.ONE.shiftLeft(252)
            .add(BigInteger("27742317777372353535851937790883648493"))
    }

    private fun hex(text: String): ByteArray =
        ByteArray(text.length / 2) { i -> text.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    private fun littleEndian(value: BigInteger, size: Int): ByteArray {
        val out = ByteArray(size)
        var v = value
        for (i in 0 until size) {
            out[i] = v.and(BigInteger.valueOf(255)).toInt().toByte()
            v = v.shiftRight(8)
        }
        return out
    }

    private fun scalar(signature: ByteArray): BigInteger =
        BigInteger(1, signature.copyOfRange(32, 64).reversedArray())

    @Test
    fun rfc8032Vector1StillVerifies() {
        assertTrue(Ed25519Pure.verify(hex(PUB1), ByteArray(0), hex(SIG1)))
    }

    @Test
    fun signatureWithSAtOrAboveGroupOrderIsRejected() {
        val pub = hex(PUB1)
        val valid = hex(SIG1)

        val atL = valid.copyOf()
        System.arraycopy(littleEndian(L, 32), 0, atL, 32, 32)
        assertFalse("S = L must be rejected", Ed25519Pure.verify(pub, ByteArray(0), atL))

        // Malleable signature: S_valid + L gives the same [S]B, so it would verify if the
        // canonical S < L check were missing.
        val malleable = scalar(valid).add(L)
        assertTrue("S_valid + L must still fit in 32 bytes", malleable.bitLength() <= 256)
        val plusL = valid.copyOf()
        System.arraycopy(littleEndian(malleable, 32), 0, plusL, 32, 32)
        assertFalse("S = S_valid + L must be rejected", Ed25519Pure.verify(pub, ByteArray(0), plusL))

        val aboveL = valid.copyOf()
        System.arraycopy(littleEndian(L.add(BigInteger.ONE), 32), 0, aboveL, 32, 32)
        assertFalse("S = L + 1 must be rejected", Ed25519Pure.verify(pub, ByteArray(0), aboveL))
    }

    @Test
    fun smallOrderAndIdentityPublicKeysAreRejected() {
        // The eight small-order (torsion) points of Ed25519, including the identity.
        val torsionKeys = listOf(
            IDENTITY_ENCODED, // identity
            "ecffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f", // order 2
            "0000000000000000000000000000000000000000000000000000000000000000", // order 4
            "0000000000000000000000000000000000000000000000000000000000000080", // order 4
            "c7176a703d4dd84fba3c0b760d10670f2a2053fa2c39ccc64ec7fd7792ac037a", // order 8
            "c7176a703d4dd84fba3c0b760d10670f2a2053fa2c39ccc64ec7fd7792ac03fa", // order 8
            "26e8958fc2b227b045c3f489f2ef98f0d5dfac05d3c63339b13802886d53fc05", // order 8
            "26e8958fc2b227b045c3f489f2ef98f0d5dfac05d3c63339b13802886d53fc85", // order 8
        )
        for (key in torsionKeys) {
            assertFalse(
                "small-order key $key must be rejected",
                Ed25519Pure.verify(hex(key), ByteArray(0), hex(SIG1)),
            )
        }
        // Forgery that would verify if the identity public key were accepted:
        // A = identity, S = 1, R = [1]B, so [S]B = R and [k]A = identity.
        val forged = hex(BASE_ENCODED) + byteArrayOf(1) + ByteArray(31)
        assertFalse(
            "identity public key with a forged signature must be rejected",
            Ed25519Pure.verify(hex(IDENTITY_ENCODED), ByteArray(0), forged),
        )
    }

    @Test
    fun wrongLengthKeysAndSignaturesAreRejected() {
        val pub = hex(PUB1)
        val sig = hex(SIG1)
        assertFalse("truncated key", Ed25519Pure.verify(pub.copyOf(31), ByteArray(0), sig))
        assertFalse("key with trailing byte", Ed25519Pure.verify(pub + byteArrayOf(0), ByteArray(0), sig))
        assertFalse("empty key", Ed25519Pure.verify(ByteArray(0), ByteArray(0), sig))
        assertFalse("truncated signature", Ed25519Pure.verify(pub, ByteArray(0), sig.copyOf(63)))
        assertFalse("signature with trailing byte", Ed25519Pure.verify(pub, ByteArray(0), sig + byteArrayOf(0)))
        assertFalse("empty signature", Ed25519Pure.verify(pub, ByteArray(0), ByteArray(0)))
        assertFalse("oversized signature", Ed25519Pure.verify(pub, ByteArray(0), ByteArray(128)))
    }

    @Test
    fun validSignatureUnderTheWrongKeyIsRejected() {
        val sig = hex(SIG1)
        assertFalse("valid signature, different valid key", Ed25519Pure.verify(hex(PUB2), ByteArray(0), sig))
        val near = hex(PUB1).also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertFalse("valid signature, key with one flipped bit", Ed25519Pure.verify(near, ByteArray(0), sig))
    }

    @Test
    fun allZeroInputsAreRejectedAndNeverCrash() {
        val zeros32 = ByteArray(32)
        val zeros64 = ByteArray(64)
        assertFalse("zero key and zero signature", Ed25519Pure.verify(zeros32, ByteArray(0), zeros64))
        assertFalse("valid key and zero signature", Ed25519Pure.verify(hex(PUB1), ByteArray(0), zeros64))
        assertFalse("zero key and valid signature", Ed25519Pure.verify(zeros32, ByteArray(0), hex(SIG1)))
        assertFalse("all empty", Ed25519Pure.verify(ByteArray(0), ByteArray(0), ByteArray(0)))
        assertFalse(
            "all 0xff key (y >= p) and signature",
            Ed25519Pure.verify(ByteArray(32) { 0xFF.toByte() }, ByteArray(0), ByteArray(64) { 0xFF.toByte() }),
        )
        assertFalse(
            "valid key, all 0xff R and zero S",
            Ed25519Pure.verify(hex(PUB1), ByteArray(0), ByteArray(32) { 0xFF.toByte() } + ByteArray(32)),
        )
    }

    @Test
    fun pointComparisonUsesConstantTimeByteCompare() {
        val a = ByteArray(32) { it.toByte() }
        assertEquals(true, Ed25519Pure.constantTimeEquals(a, ByteArray(32) { it.toByte() }))
        val firstDiff = a.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        val lastDiff = a.copyOf().also { it[31] = (it[31].toInt() xor 1).toByte() }
        assertEquals(false, Ed25519Pure.constantTimeEquals(a, firstDiff))
        assertEquals(false, Ed25519Pure.constantTimeEquals(a, lastDiff))
        assertEquals(false, Ed25519Pure.constantTimeEquals(a, ByteArray(31)))
    }
}
