package dev.ldah.harness.seats

import dev.ldah.harness.transport.Base32
import java.security.MessageDigest

/**
 * D87 (Slice 18): browser-generated Ed25519 seat key, shown as base32 plus a 4-character
 * checksum. Only the public key leaves the browser; the seed stays in IndexedDB (export is
 * shown once, never logged).
 *
 * Display/paste form: `<52 base32 chars>-<4 checksum chars>` (uppercase). The checksum is
 * the first 20 bits of SHA-256("ldah/seat-key/v1" || public_key), base32, 4 characters.
 * Seat id = "seat-" + first 16 hex characters of SHA-256("ldah/seat-id/v1" || public_key).
 */
object SeatKey {
    const val PUB_BYTES = 32
    const val KEY_CHARS = 52
    const val CHECKSUM_CHARS = 4
    const val PREFIX = "ldah/seat-key/v1"
    const val ID_PREFIX = "ldah/seat-id/v1"
    private val KEY_RE = Regex("^[A-Z2-7]{52}$")
    private val CHK_RE = Regex("^[A-Z2-7]{4}$")

    sealed interface Parse {
        data class Valid(val publicKey: ByteArray, val keyBase32: String, val checksum: String) : Parse
        data class Invalid(val reason: String) : Parse
    }

    fun keyBase32(publicKey: ByteArray): String = Base32.encode(publicKey, Base32.UPPER)

    fun checksum(keyBase32: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((PREFIX + keyBase32).toByteArray(Charsets.UTF_8))
        val value = ((digest[0].toInt() and 0xFF) shl 12) or
            ((digest[1].toInt() and 0xFF) shl 4) or
            ((digest[2].toInt() and 0xFF) ushr 4)
        val out = StringBuilder()
        for (i in 3 downTo 0) out.append(Base32.UPPER[(value shr (i * 5)) and 0x1F])
        return out.toString()
    }

    fun display(publicKey: ByteArray): String {
        val key = keyBase32(publicKey)
        return "$key-${checksum(key)}"
    }

    fun seatId(publicKey: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(ID_PREFIX.toByteArray(Charsets.UTF_8) + publicKey)
        return "seat-" + digest.joinToString("") { "%02x".format(it) }.substring(0, 16)
    }

    /** Short fingerprint for the on-device ACTIVE indicator (8 hex characters of SHA-256(pubkey)). */
    fun fingerprint(publicKey: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(publicKey)
            .joinToString("") { "%02x".format(it) }.substring(0, 8)

    /** Parses `<52>-<4>` or `<52><4>`; case-insensitive, spaces ignored. */
    fun parse(input: String): Parse {
        val compact = input.trim().uppercase().replace(" ", "").replace("\n", "").replace("\r", "")
        if (compact.isEmpty()) return Parse.Invalid("empty")
        val sep = compact.lastIndexOf('-')
        val key: String
        val chk: String
        if (sep >= 0) {
            key = compact.substring(0, sep).replace("-", "")
            chk = compact.substring(sep + 1)
        } else if (compact.length == KEY_CHARS + CHECKSUM_CHARS) {
            key = compact.substring(0, KEY_CHARS)
            chk = compact.substring(KEY_CHARS)
        } else {
            return Parse.Invalid("format")
        }
        if (!KEY_RE.matches(key)) return Parse.Invalid("key_format")
        if (!CHK_RE.matches(chk)) return Parse.Invalid("checksum_format")
        val pub = Base32.decode(key, Base32.UPPER) ?: return Parse.Invalid("key_format")
        if (pub.size != PUB_BYTES) return Parse.Invalid("key_length")
        if (keyBase32(pub) != key) return Parse.Invalid("key_format")
        if (checksum(key) != chk) return Parse.Invalid("checksum_mismatch")
        return Parse.Valid(pub, key, chk)
    }
}
