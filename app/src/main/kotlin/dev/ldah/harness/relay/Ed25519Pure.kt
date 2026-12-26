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
        val r = decodePoint(signature.copyOfRange(0, 32)) ?: return false
        val s = fromLittleEndian(signature.copyOfRange(32, 64))
        if (s >= L) return false
        val digest = MessageDigest.getInstance("SHA-512").digest(
            signature.copyOfRange(0, 32) + publicKey + message,
        )
        val k = fromLittleEndian(digest).mod(L)
        val lhs = scalarMult(s, BASE)
        val rhs = add(r, scalarMult(k, publicPoint))
        return samePoint(lhs, rhs)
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

    private fun samePoint(p: Point, q: Point): Boolean =
        p.x.multiply(q.z).mod(P) == q.x.multiply(p.z).mod(P) &&
            p.y.multiply(q.z).mod(P) == q.y.multiply(p.z).mod(P)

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
