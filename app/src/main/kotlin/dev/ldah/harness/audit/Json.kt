package dev.ldah.harness.audit

/**
 * Minimal JSON value model for the audit ledger (slice 4).
 * Pure Kotlin, no Android or third-party dependency.
 */
sealed interface JsonValue {
    data object Null : JsonValue
    data class Bool(val value: Boolean) : JsonValue
    data class Num(val value: Double) : JsonValue
    data class Str(val value: String) : JsonValue
    data class Arr(val items: List<JsonValue>) : JsonValue
    data class Obj(val fields: Map<String, JsonValue>) : JsonValue
}

/** Small strict JSON parser used to read rows from the append-only store. */
object JsonParser {
    fun parse(text: String): JsonValue {
        val p = Reader(text)
        val value = p.readValue()
        p.skipWhitespace()
        require(p.atEnd()) { "trailing data at offset ${p.pos}" }
        return value
    }

    private class Reader(private val s: String) {
        var pos = 0

        fun atEnd() = pos >= s.length

        fun skipWhitespace() {
            while (pos < s.length && (s[pos] == ' ' || s[pos] == '\t' || s[pos] == '\n' || s[pos] == '\r')) pos++
        }

        fun readValue(): JsonValue {
            skipWhitespace()
            require(pos < s.length) { "unexpected end of input" }
            return when (val c = s[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> JsonValue.Str(readString())
                't' -> { expect("true"); JsonValue.Bool(true) }
                'f' -> { expect("false"); JsonValue.Bool(false) }
                'n' -> { expect("null"); JsonValue.Null }
                else -> {
                    require(c == '-' || c in '0'..'9') { "unexpected character '$c' at offset $pos" }
                    readNumber()
                }
            }
        }

        private fun expect(word: String) {
            require(s.startsWith(word, pos)) { "expected '$word' at offset $pos" }
            pos += word.length
        }

        private fun readObject(): JsonValue.Obj {
            pos++ // {
            val fields = LinkedHashMap<String, JsonValue>()
            skipWhitespace()
            if (pos < s.length && s[pos] == '}') { pos++; return JsonValue.Obj(fields) }
            while (true) {
                skipWhitespace()
                require(pos < s.length && s[pos] == '"') { "expected object key at offset $pos" }
                val key = readString()
                skipWhitespace()
                require(pos < s.length && s[pos] == ':') { "expected ':' at offset $pos" }
                pos++
                fields[key] = readValue()
                skipWhitespace()
                require(pos < s.length) { "unterminated object" }
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> { pos++; return JsonValue.Obj(fields) }
                    else -> error("expected ',' or '}' at offset $pos")
                }
            }
        }

        private fun readArray(): JsonValue.Arr {
            pos++ // [
            val items = ArrayList<JsonValue>()
            skipWhitespace()
            if (pos < s.length && s[pos] == ']') { pos++; return JsonValue.Arr(items) }
            while (true) {
                items.add(readValue())
                skipWhitespace()
                require(pos < s.length) { "unterminated array" }
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> { pos++; return JsonValue.Arr(items) }
                    else -> error("expected ',' or ']' at offset $pos")
                }
            }
        }

        private fun readString(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (true) {
                require(pos < s.length) { "unterminated string" }
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        require(pos < s.length) { "unterminated escape" }
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                require(pos + 4 <= s.length) { "short unicode escape" }
                                val hex = s.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16) ?: error("bad unicode escape '$hex'")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> error("bad escape '\\$e' at offset ${pos - 1}")
                        }
                    }
                    else -> {
                        require(c >= ' ') { "raw control character in string at offset ${pos - 1}" }
                        sb.append(c)
                    }
                }
            }
        }

        private fun readNumber(): JsonValue.Num {
            val start = pos
            if (s[pos] == '-') pos++
            while (pos < s.length && s[pos] in '0'..'9') pos++
            if (pos < s.length && s[pos] == '.') {
                pos++
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            val raw = s.substring(start, pos)
            val value = raw.toDoubleOrNull() ?: error("bad number '$raw'")
            require(value.isFinite()) { "number out of range '$raw'" }
            return JsonValue.Num(value)
        }
    }
}

/**
 * RFC 8785 (JSON Canonicalization Scheme) serializer.
 * - Object keys: sorted by UTF-16 code units (RFC 8785 3.2.3).
 * - Strings: minimal escaping, control characters as \b \t \n \f \r or \u00xx (lowercase hex),
 *   no escaping of '/', non-ASCII characters stay literal (RFC 8785 3.2.2.2).
 * - Numbers: ECMAScript Number::toString formatting (RFC 8785 3.2.2.3).
 * - No whitespace (RFC 8785 3.2.1).
 */
object Rfc8785 {
    fun canonicalize(value: JsonValue): String = StringBuilder().also { write(value, it) }.toString()

    fun toUtf8(value: JsonValue): ByteArray = canonicalize(value).toByteArray(Charsets.UTF_8)

    private fun write(value: JsonValue, sb: StringBuilder) {
        when (value) {
            is JsonValue.Null -> sb.append("null")
            is JsonValue.Bool -> sb.append(if (value.value) "true" else "false")
            is JsonValue.Num -> sb.append(formatNumber(value.value))
            is JsonValue.Str -> writeString(value.value, sb)
            is JsonValue.Arr -> {
                sb.append('[')
                value.items.forEachIndexed { i, item ->
                    if (i > 0) sb.append(',')
                    write(item, sb)
                }
                sb.append(']')
            }
            is JsonValue.Obj -> {
                sb.append('{')
                // Kotlin String natural order compares UTF-16 code units, as RFC 8785 requires.
                val keys = value.fields.keys.sorted()
                keys.forEachIndexed { i, key ->
                    if (i > 0) sb.append(',')
                    writeString(key, sb)
                    sb.append(':')
                    write(value.fields.getValue(key), sb)
                }
                sb.append('}')
            }
        }
    }

    private fun writeString(s: String, sb: StringBuilder) {
        sb.append('"')
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\b' -> sb.append("\\b")
                c == '\t' -> sb.append("\\t")
                c == '\n' -> sb.append("\\n")
                c == '\u000C' -> sb.append("\\f")
                c == '\r' -> sb.append("\\r")
                c < ' ' -> sb.append("\\u").append(hex4(c.code))
                c.isHighSurrogate() -> {
                    require(i + 1 < s.length && s[i + 1].isLowSurrogate()) { "unpaired high surrogate at index $i" }
                    sb.append(c).append(s[i + 1])
                    i++
                }
                c.isLowSurrogate() -> error("unpaired low surrogate at index $i")
                else -> sb.append(c)
            }
            i++
        }
        sb.append('"')
    }

    private fun hex4(code: Int): String {
        val digits = "0123456789abcdef"
        return buildString(4) {
            append(digits[(code ushr 12) and 0xF])
            append(digits[(code ushr 8) and 0xF])
            append(digits[(code ushr 4) and 0xF])
            append(digits[code and 0xF])
        }
    }

    /**
     * ECMAScript Number::toString (base 10) for finite IEEE 754 doubles.
     * The shortest round-trip digits come from java.lang.Double.toString; this function
     * only reformats them to the ECMAScript layout rules.
     */
    fun formatNumber(value: Double): String {
        require(value.isFinite()) { "non-finite number" }
        if (value == 0.0) return "0" // covers -0.0
        val negative = value < 0.0
        val abs = if (negative) -value else value
        val raw = java.lang.Double.toString(abs)

        val eIdx = raw.indexOfFirst { it == 'E' || it == 'e' }
        val mantissa = if (eIdx >= 0) raw.substring(0, eIdx) else raw
        val exp10 = if (eIdx >= 0) raw.substring(eIdx + 1).toInt() else 0
        val dot = mantissa.indexOf('.')
        val fracDigits = if (dot >= 0) mantissa.length - dot - 1 else 0

        var digits = mantissa.replace(".", "")
        var e = exp10 - fracDigits

        // strip leading zeros
        var lead = 0
        while (lead < digits.length - 1 && digits[lead] == '0') lead++
        digits = digits.substring(lead)

        // strip trailing zeros, moving them into the exponent
        var end = digits.length
        while (end > 1 && digits[end - 1] == '0') end--
        e += digits.length - end
        digits = digits.substring(0, end)

        val k = digits.length
        val n = k + e
        val body = when {
            k <= n && n <= 21 -> digits + "0".repeat(n - k)
            n in 1..21 -> digits.substring(0, n) + "." + digits.substring(n)
            n in -5..0 -> "0." + "0".repeat(-n) + digits
            else -> {
                val expPart = "e" + (if (n - 1 >= 0) "+" else "-") + kotlin.math.abs(n - 1)
                if (k == 1) digits + expPart else digits[0] + "." + digits.substring(1) + expPart
            }
        }
        return (if (negative) "-" else "") + body
    }
}
