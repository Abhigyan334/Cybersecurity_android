package dev.ldah.harness.transport

/**
 * RFC 4648 base32 without padding, in a caller-chosen alphabet (lowercase for room ids,
 * uppercase for the D84 arm code and the D87 seat key). Decoding is strict: invalid
 * characters and non-zero padding bits return null.
 */
object Base32 {
    const val UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    const val LOWER = "abcdefghijklmnopqrstuvwxyz234567"

    /** Result of decoding: whole bytes plus the trailing bits that did not fill a byte. */
    data class Decoded(val bytes: ByteArray, val trailingBits: Int, val trailingCount: Int)

    /** Encodes all bits of [data]; the final (possibly partial) 5-bit group is padded with zeros. */
    fun encode(data: ByteArray, alphabet: String = LOWER): String {
        require(alphabet.length == 32) { "base32 alphabet must have 32 characters" }
        val out = StringBuilder()
        var buffer = 0
        var bits = 0
        for (byte in data) {
            buffer = (buffer shl 8) or (byte.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                out.append(alphabet[(buffer shr bits) and 0x1F])
            }
        }
        if (bits > 0) out.append(alphabet[(buffer shl (5 - bits)) and 0x1F])
        return out.toString()
    }

    /** Decodes [text], keeping any trailing partial bits (0..4). Null on invalid characters. */
    fun decodePartial(text: String, alphabet: String = LOWER): Decoded? {
        require(alphabet.length == 32) { "base32 alphabet must have 32 characters" }
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (ch in text) {
            val value = alphabet.indexOf(ch)
            if (value < 0) return null
            buffer = (buffer shl 5) or value
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out.write((buffer shr bits) and 0xFF)
            }
        }
        val trailing = if (bits > 0) buffer and ((1 shl bits) - 1) else 0
        return Decoded(out.toByteArray(), trailing, bits)
    }

    /** Decodes [text]; null when a character is invalid or the dangling padding bits are not zero. */
    fun decode(text: String, alphabet: String = LOWER): ByteArray? {
        val d = decodePartial(text, alphabet) ?: return null
        if (d.trailingCount > 0 && d.trailingBits != 0) return null
        return d.bytes
    }
}
