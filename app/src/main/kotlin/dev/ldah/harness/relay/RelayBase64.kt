package dev.ldah.harness.relay

/**
 * Pure-Kotlin Base64 (standard alphabet, padding). `android.util.Base64` is Android-only and
 * `java.util.Base64` needs API 26, while minSdk is 24. Also keeps the relay protocol testable
 * on the plain JVM.
 */
object RelayBase64 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun encode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size + 2) / 3 * 4)
        var i = 0
        while (i + 2 < bytes.size) {
            val v = ((bytes[i].toInt() and 0xFF) shl 16) or
                ((bytes[i + 1].toInt() and 0xFF) shl 8) or
                (bytes[i + 2].toInt() and 0xFF)
            out.append(ALPHABET[(v ushr 18) and 0x3F])
            out.append(ALPHABET[(v ushr 12) and 0x3F])
            out.append(ALPHABET[(v ushr 6) and 0x3F])
            out.append(ALPHABET[v and 0x3F])
            i += 3
        }
        val rest = bytes.size - i
        if (rest == 1) {
            val v = (bytes[i].toInt() and 0xFF) shl 16
            out.append(ALPHABET[(v ushr 18) and 0x3F])
            out.append(ALPHABET[(v ushr 12) and 0x3F])
            out.append("==")
        } else if (rest == 2) {
            val v = ((bytes[i].toInt() and 0xFF) shl 16) or ((bytes[i + 1].toInt() and 0xFF) shl 8)
            out.append(ALPHABET[(v ushr 18) and 0x3F])
            out.append(ALPHABET[(v ushr 12) and 0x3F])
            out.append(ALPHABET[(v ushr 6) and 0x3F])
            out.append('=')
        }
        return out.toString()
    }

    /** Returns null when the text is not valid padded standard Base64. */
    fun decode(text: String): ByteArray? {
        val clean = text.filterNot { it == '\n' || it == '\r' || it == ' ' || it == '\t' }
        if (clean.length % 4 != 0) return null
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < clean.length) {
            val c0 = clean[i]
            val c1 = clean[i + 1]
            val c2 = clean[i + 2]
            val c3 = clean[i + 3]
            val v0 = index(c0)
            val v1 = index(c1)
            if (v0 < 0 || v1 < 0) return null
            if (c2 == '=' && c3 == '=') {
                if (i + 4 != clean.length) return null
                out.write((v0 shl 2) or (v1 ushr 4))
            } else if (c3 == '=') {
                if (i + 4 != clean.length) return null
                val v2 = index(c2)
                if (v2 < 0) return null
                out.write((v0 shl 2) or (v1 ushr 4))
                out.write(((v1 and 0x0F) shl 4) or (v2 ushr 2))
            } else {
                val v2 = index(c2)
                val v3 = index(c3)
                if (v2 < 0 || v3 < 0) return null
                out.write((v0 shl 2) or (v1 ushr 4))
                out.write(((v1 and 0x0F) shl 4) or (v2 ushr 2))
                out.write(((v2 and 0x03) shl 6) or v3)
            }
            i += 4
        }
        return out.toByteArray()
    }

    private fun index(c: Char): Int = when (c) {
        in 'A'..'Z' -> c - 'A'
        in 'a'..'z' -> c - 'a' + 26
        in '0'..'9' -> c - '0' + 52
        '+' -> 62
        '/' -> 63
        else -> -1
    }
}
