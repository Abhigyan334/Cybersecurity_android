package dev.ldah.harness.p2p

import dev.ldah.harness.transport.Base32
import java.security.SecureRandom

/**
 * D84 (Slice 18): per-arm code. The harness generates 60 bits at arm time as base32,
 * displayed as `XXXX-XXXX-XXXX`. It is valid only for the life of the armed window and is
 * single use. It is never logged, never written to an audit row and never written to disk.
 *
 * Raw bytes: 8 bytes = the 60 bits (bytes 0..6 and the high nibble of byte 7) followed by
 * four zero bits. The base32 form is the 12 characters that encode those 60 bits (the base32
 * encoding of the 8 bytes is 13 characters; the 13th is always 'a'/'A' and is dropped).
 *
 * Room id (D84): base32(HKDF-SHA256(arm_code_bytes || seat_pubkey, "ldah/p2p/room/v2", 16)).
 */
class ArmCode private constructor(val bytes: ByteArray, val code: String) {
    /** Display form XXXX-XXXX-XXXX (uppercase). */
    val display: String
        get() {
            val upper = code.uppercase()
            return "${upper.substring(0, 4)}-${upper.substring(4, 8)}-${upper.substring(8, 12)}"
        }

    override fun toString(): String = display

    companion object {
        const val CODE_CHARS = 12
        const val BITS = 60
        const val BYTES = 8
        private val CANONICAL = Regex("^[a-z2-7]{12}$")
        private val rng = SecureRandom()

        /** Generates a fresh random 60-bit arm code. */
        fun generate(): ArmCode = fromRandomBytes(ByteArray(BYTES).also { rng.nextBytes(it) })

        /** Deterministic constructor for tests and CI: uses the top 60 bits of the 8-byte input. */
        fun fromRandomBytes(random: ByteArray): ArmCode {
            require(random.size == BYTES) { "arm code needs $BYTES random bytes" }
            val raw = random.copyOf()
            // Keep the top 60 bits; the low nibble of the last byte is the zero padding.
            raw[BYTES - 1] = (raw[BYTES - 1].toInt() and 0xF0).toByte()
            val code = Base32.encode(raw, Base32.LOWER).substring(0, CODE_CHARS)
            return ArmCode(raw, code)
        }

        /** Parses user input (`xxxx-xxxx-xxxx`, any case, spaces/hyphens ignored); null when invalid. */
        fun parse(input: String): ArmCode? {
            val normalized = input.trim().lowercase().replace("-", "").replace(" ", "")
            if (!CANONICAL.matches(normalized)) return null
            // 12 chars = 60 bits = 7 whole bytes plus the 4 bits that are the high nibble of byte 8.
            val decoded = Base32.decodePartial(normalized, Base32.LOWER) ?: return null
            if (decoded.bytes.size != 7 || decoded.trailingCount != 4) return null
            val raw = ByteArray(BYTES)
            System.arraycopy(decoded.bytes, 0, raw, 0, 7)
            raw[7] = ((decoded.trailingBits and 0x0F) shl 4).toByte()
            val rebuilt = Base32.encode(raw, Base32.LOWER).substring(0, CODE_CHARS)
            if (rebuilt != normalized) return null
            return ArmCode(raw, normalized)
        }

        /** Reconstructs an arm code from its raw 8 bytes (for example a debug config value). */
        fun fromBytes(raw: ByteArray): ArmCode {
            val code = Base32.encode(raw, Base32.LOWER).substring(0, CODE_CHARS)
            require(code.length == CODE_CHARS) { "arm code bytes must be $BYTES bytes" }
            return ArmCode(raw.copyOf(), code)
        }
    }
}
