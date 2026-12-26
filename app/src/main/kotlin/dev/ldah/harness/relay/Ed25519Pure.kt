package dev.ldah.harness.relay

import java.math.BigInteger
import java.security.MessageDigest

/** Pinned relay Ed25519 public key: the raw 32-byte key from its SPKI DER encoding. */
class Ed25519PublicKey(val raw: ByteArray)

/**
 * Ed25519 signature verification (RFC 8032 §5.1.7) in pure Kotlin.
 *
 * Why not a JCA provider: the platform has no Ed25519 provider below API 33, and the shipped
 * Conscrypt 2.5.2 (D36, pinned for pairing) has no "Ed25519" algorithm either
 * (NoSuchAlgorithmException: no such algorithm: Ed25519 for provider Conscrypt, seen in CI).
 * This verifier is the same math as Node's Ed25519 and keeps the dependency set unchanged.
 *
 * Points use extended twisted Edwards coordinates (X, Y, Z, T) with x = X/Z, y = Y/Z and
 * x*y = T/Z. Group operations use only field multiplications and additions, so no modular
 * inversion runs inside the scalar multiplication loop (one verification takes milliseconds
 * on the emulator instead of seconds with affine coordinates).
 */
object Ed25519Pure {
    private val ZERO: BigInteger = BigInteger.ZERO
    private val ONE: BigInteger = BigInteger.ONE
    private val TWO: BigInteger = BigInteger.valueOf(2)
    private val P: BigInteger = ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val L: BigInteger = ONE.shiftLeft(252).add(
        BigInteger("27742317777372353535851937790883648493"),
    )
    private val D: BigInteger = BigInteger.valueOf(-121665).mod(P)
        .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val D2: BigInteger = D.shiftLeft(1).mod(P)
    // sqrt(-1) = 2^((p-1)/4) mod p
    private val SQRT_M1: BigInteger = TWO.modPow(P.subtract(ONE).shiftRight(2), P)
    private val EXPONENT: BigInteger = P.subtract(BigInteger.valueOf(5)).shiftRight(3)
    private val EIGHT: BigInteger = BigInteger.valueOf(8)
    private val MASK_BYTE: BigInteger = BigInteger.valueOf(255)

    private class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    private val IDENTITY = Point(ZERO, ONE, ONE, ZERO)

    // Base point B: y = 4/5 mod p, x even (RFC 8032 §5.1).
    private val BASE: Point = run {
        val x = BigInteger("15112221349535400772501151409588531511454012693041857206046113283949847762202")
        val y = BigInteger("46316835694926478169428394003475163141307993866256225615783033603165251855960")
        Point(x, y, ONE, x.multiply(y).mod(P))
    }

    /** Raw Ed25519 public key: 32 bytes. */
    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != 32 || signature.size != 64) return false
        val publicPoint = decodePoint(publicKey) ?: return false
        // Reject the identity and the other small-order (torsion) public keys: [8]A must not be
        // the identity. A torsion key would otherwise verify forged signatures (D56 A).
        if (isIdentity(scalarMult(EIGHT, publicPoint))) return false
        val r = decodePoint(signature.copyOfRange(0, 32)) ?: return false
        val s = fromLittleEndian(signature.copyOfRange(32, 64))
        // RFC 8032 requires a canonical S: S >= L is a malleable, non-canonical signature.
        if (s >= L) return false
        val digest = MessageDigest.getInstance("SHA-512").digest(
            signature.copyOfRange(0, 32) + publicKey + message,
        )
        val k = fromLittleEndian(digest).mod(L)
        val lhs = scalarMult(s, BASE)
        val rhs = add(r, scalarMult(k, publicPoint))
        return samePoint(lhs, rhs)
    }

    /**
     * D77: raw 32-byte Ed25519 public key from a 32-byte seed (RFC 8032 §5.1.5).
     * Used for the harness identity key in the P2P session binding.
     */
    fun publicKeyFromSeed(seed: ByteArray): ByteArray {
        require(seed.size == 32) { "Ed25519 seed must be 32 bytes" }
        val h = MessageDigest.getInstance("SHA-512").digest(seed)
        return encodePoint(scalarMult(clampedScalar(h), BASE))
    }

    /**
     * D77: deterministic Ed25519 signature, 64 bytes, from a 32-byte seed (RFC 8032 §5.1.6).
     * Same math as Node `crypto.sign(null, message, ed25519Key)`.
     */
    fun sign(seed: ByteArray, message: ByteArray): ByteArray {
        require(seed.size == 32) { "Ed25519 seed must be 32 bytes" }
        val h = MessageDigest.getInstance("SHA-512").digest(seed)
        val a = clampedScalar(h)
        val prefix = h.copyOfRange(32, 64)
        val publicKey = encodePoint(scalarMult(a, BASE))
        val r = fromLittleEndian(
            MessageDigest.getInstance("SHA-512").digest(prefix + message),
        ).mod(L)
        val rEncoded = encodePoint(scalarMult(r, BASE))
        val k = fromLittleEndian(
            MessageDigest.getInstance("SHA-512").digest(rEncoded + publicKey + message),
        ).mod(L)
        val s = r.add(k.multiply(a)).mod(L)
        return rEncoded + toLittleEndian(s)
    }

    // RFC 8032 §5.1.5: clamp the first 32 bytes of SHA-512(seed) into a scalar.
    private fun clampedScalar(h: ByteArray): BigInteger {
        h[0] = (h[0].toInt() and 248).toByte()
        h[31] = ((h[31].toInt() and 127) or 64).toByte()
        return fromLittleEndian(h.copyOfRange(0, 32))
    }

    // Addition on twisted Edwards a = -1 (extended coordinates, RFC 8032 §5.1.4).
    private fun add(p: Point, q: Point): Point {
        val a = p.y.subtract(p.x).multiply(q.y.subtract(q.x)).mod(P)
        val b = p.y.add(p.x).multiply(q.y.add(q.x)).mod(P)
        val c = p.t.multiply(D2).mod(P).multiply(q.t).mod(P)
        val d = p.z.shiftLeft(1).mod(P).multiply(q.z).mod(P)
        val e = b.subtract(a).mod(P)
        val f = d.subtract(c).mod(P)
        val g = d.add(c).mod(P)
        val h = b.add(a).mod(P)
        return Point(e.multiply(f).mod(P), g.multiply(h).mod(P), f.multiply(g).mod(P), e.multiply(h).mod(P))
    }

    // Doubling on twisted Edwards a = -1 (extended coordinates, RFC 8032 §5.1.4).
    private fun double(p: Point): Point {
        val a = p.x.multiply(p.x).mod(P)
        val b = p.y.multiply(p.y).mod(P)
        val c = p.z.multiply(p.z).mod(P).shiftLeft(1).mod(P)
        val h = a.add(b).mod(P)
        val xy = p.x.add(p.y).mod(P)
        val e = h.subtract(xy.multiply(xy).mod(P)).mod(P)
        val g = a.subtract(b).mod(P)
        val f = c.add(g).mod(P)
        return Point(e.multiply(f).mod(P), g.multiply(h).mod(P), f.multiply(g).mod(P), e.multiply(h).mod(P))
    }

    private fun scalarMult(scalar: BigInteger, point: Point): Point {
        var result = IDENTITY
        var addend = point
        var e = scalar
        while (e > ZERO) {
            if (e.testBit(0)) result = add(result, addend)
            addend = double(addend)
            e = e.shiftRight(1)
        }
        return result
    }

    private fun isIdentity(p: Point): Boolean =
        p.x.mod(P) == ZERO && p.y.subtract(p.z).mod(P) == ZERO

    // Final point comparison: compress both points to 32 bytes and compare every byte with
    // no early return (D56 A). The JVM BigInteger arithmetic underneath is not formally
    // constant-time, but this comparison does not leak where two encodings differ.
    private fun samePoint(p: Point, q: Point): Boolean = constantTimeEquals(encodePoint(p), encodePoint(q))

    /** Compressed 32-byte encoding: y little-endian with the top bit set to the parity of x. */
    private fun encodePoint(p: Point): ByteArray {
        val zInv = p.z.modInverse(P)
        val x = p.x.multiply(zInv).mod(P)
        val y = p.y.multiply(zInv).mod(P)
        val out = toLittleEndian(y)
        if (x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
        return out
    }

    /** Fixed-length comparison that always reads every byte. */
    internal fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }

    private fun toLittleEndian(value: BigInteger): ByteArray {
        val out = ByteArray(32)
        for (i in 0 until 32) out[i] = value.shiftRight(8 * i).and(MASK_BYTE).toByte()
        return out
    }

    private fun decodePoint(bytes: ByteArray): Point? {
        val copy = bytes.copyOf()
        val sign = (copy[31].toInt() shr 7) and 1
        copy[31] = (copy[31].toInt() and 0x7F).toByte()
        val y = fromLittleEndian(copy)
        if (y >= P) return null
        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(ONE).mod(P)
        val v = D.multiply(y2).add(ONE).mod(P)
        val v3 = v.pow(3).mod(P)
        val v7 = v.pow(7).mod(P)
        var x = u.multiply(v3).mod(P)
            .multiply(u.multiply(v7).mod(P).modPow(EXPONENT, P)).mod(P)
        val vx2 = v.multiply(x.multiply(x).mod(P)).mod(P)
        if (vx2 != u) {
            if (vx2 == P.subtract(u).mod(P)) {
                x = x.multiply(SQRT_M1).mod(P)
            } else {
                return null
            }
        }
        if (x == ZERO && sign == 1) return null
        if ((if (x.testBit(0)) 1 else 0) != sign) x = P.subtract(x).mod(P)
        return Point(x, y, ONE, x.multiply(y).mod(P))
    }

    private fun fromLittleEndian(bytes: ByteArray): BigInteger {
        val reversed = ByteArray(bytes.size)
        for (i in bytes.indices) reversed[i] = bytes[bytes.size - 1 - i]
        return BigInteger(1, reversed)
    }
}

/**
 * Relay public key parsing and signature verification (D55 B).
 * The pinned key is Ed25519 SPKI DER, Base64 (44 bytes DER: 12-byte prefix + 32-byte key).
 */
object Ed25519Keys {
    private val SPKI_PREFIX = byteArrayOf(
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
    )

    fun publicKeyFromSpki(spkiBase64: String): Ed25519PublicKey {
        val der = RelayBase64.decode(spkiBase64) ?: error("relay public key is not base64")
        require(der.size == 44 && der.copyOfRange(0, 12).contentEquals(SPKI_PREFIX)) {
            "relay public key is not an Ed25519 SPKI key"
        }
        return Ed25519PublicKey(der.copyOfRange(12, 44))
    }

    fun verify(publicKey: Ed25519PublicKey, message: ByteArray, signature: ByteArray): Boolean =
        Ed25519Pure.verify(publicKey.raw, message, signature)
}
