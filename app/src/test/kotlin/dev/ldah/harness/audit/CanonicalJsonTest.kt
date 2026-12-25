package dev.ldah.harness.audit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CanonicalJsonTest {

    private fun canon(json: String) = Rfc8785.canonicalize(JsonParser.parse(json))

    @Test
    fun keyOrderingIsSortedByUtf16CodeUnits() {
        assertEquals("{\"a\":2,\"b\":1}", canon("{\"b\":1,\"a\":2}"))
        assertEquals(
            "{\"a\":{\"x\":1,\"y\":[3,{\"k\":true}]},\"b\":null}",
            canon("{\"b\":null,\"a\":{\"y\":[3,{\"k\":true}],\"x\":1}}"),
        )
    }

    @Test
    fun rfc8785UnicodeKeySortVector() {
        // RFC 8785 section 3.2.3 sorting example, keys given in input order.
        val input = "{\"\u20ac\":\"Euro Sign\",\"\\r\":\"Carriage Return\",\"1\":\"One\"," +
            "\"\ud83d\ude00\":\"Emoji\",\"\u0080\":\"Control\",\"\u00f6\":\"Latin Small Letter O With Diaeresis\"}"
        // UTF-16 code unit order: \r (000D), 1 (0031), 0080, 00F6, 20AC, D83D DE00.
        val expected = "{\"\\r\":\"Carriage Return\",\"1\":\"One\",\"\u0080\":\"Control\"," +
            "\"\u00f6\":\"Latin Small Letter O With Diaeresis\",\"\u20ac\":\"Euro Sign\"," +
            "\"\ud83d\ude00\":\"Emoji\"}"
        assertEquals(expected, canon(input))
    }

    @Test
    fun stringEscapingIsMinimal() {
        assertEquals("\"a/b\"", canon("\"a\\/b\""))
        assertEquals("\"quote\\\" backslash\\\\\"", canon("\"quote\\\" backslash\\\\\""))
        assertEquals("\"\\b\\t\\n\\f\\r\"", canon("\"\\u0008\\u0009\\u000a\\u000c\\u000d\""))
        assertEquals("\"\\u0000\\u001f\"", canon("\"\\u0000\\u001F\""))
        assertEquals("\"caf\u00e9 \u20ac \ud83d\ude00\"", canon("\"caf\\u00e9 \\u20ac \\ud83d\\ude00\""))
    }

    @Test
    fun numbersFollowEcmaScriptFormatting() {
        assertEquals("0", canon("0"))
        assertEquals("0", canon("-0.0"))
        assertEquals("1", canon("1.0"))
        assertEquals("4.5", canon("4.50"))
        assertEquals("-1.5", canon("-1.5"))
        assertEquals("0.002", canon("2e-3"))
        assertEquals("0.000001", canon("1e-6"))
        assertEquals("1e-7", canon("1e-7"))
        assertEquals("100000000000000000000", canon("1e20"))
        assertEquals("1e+21", canon("1e21"))
        assertEquals("1e+30", canon("1e30"))
        assertEquals("333333333.3333333", canon("333333333.33333329"))
        assertEquals("[0,1,1e+21,0.000001]", canon("[0.0, 1.0, 1e21, 1e-6]"))
    }

    @Test
    fun canonicalOutputIsByteStableAndHasNoWhitespace() {
        val input = "{ \"z\" : [ 1 , 2 ] , \"a\" : { \"b\" : \"x y\" } }"
        val out = canon(input)
        assertEquals("{\"a\":{\"b\":\"x y\"},\"z\":[1,2]}", out)
        // Parsing the canonical form and canonicalising again gives the same bytes.
        assertEquals(out, canon(out))
        assertEquals(out, String(Rfc8785.toUtf8(JsonParser.parse(input)), Charsets.UTF_8))
    }

    @Test
    fun nonFiniteNumbersAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { Rfc8785.formatNumber(Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { Rfc8785.formatNumber(Double.POSITIVE_INFINITY) }
    }
}
