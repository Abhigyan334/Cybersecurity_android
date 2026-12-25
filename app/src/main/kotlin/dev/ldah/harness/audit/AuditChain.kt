package dev.ldah.harness.audit

import java.security.MessageDigest

/**
 * Origin hash chain for audit rows (slice 4; contracts/README.md, D20c).
 *
 *   this_hash = lowercase_hex( SHA-256( prev_material || canonical_row ) )
 *   prev_material = 32 raw bytes of the previous row's this_hash,
 *                   or 32 zero bytes for seq 1 (schema prev_hash is null)
 *   canonical_row = RFC 8785 canonical JSON of the row object, excluding this_hash
 *                   and the relay-assigned fields relay_chain and ingest_status
 */
object AuditChain {
    const val FIELD_THIS_HASH = "this_hash"
    const val FIELD_PREV_HASH = "prev_hash"
    const val FIELD_SEQ = "seq"
    const val FIELD_INGEST_STATUS = "ingest_status"
    const val FIELD_RELAY_CHAIN = "relay_chain"

    /** Fields that are not part of the canonical row for hashing. */
    val EXCLUDED_FIELDS: Set<String> = setOf(FIELD_THIS_HASH, FIELD_INGEST_STATUS, FIELD_RELAY_CHAIN)

    private val ZERO_MATERIAL = ByteArray(32)
    private val HEX_64 = Regex("^[0-9a-f]{64}$")

    fun prevMaterial(prevThisHash: String?): ByteArray {
        if (prevThisHash == null) return ZERO_MATERIAL.copyOf()
        require(HEX_64.matches(prevThisHash)) { "prev_hash must be 64 lowercase hex characters" }
        return hexToBytes(prevThisHash)
    }

    /** RFC 8785 canonical JSON of the row without this_hash, ingest_status, relay_chain. */
    fun canonicalRow(row: JsonValue.Obj): String {
        val fields = row.fields.filterKeys { it !in EXCLUDED_FIELDS }
        return Rfc8785.canonicalize(JsonValue.Obj(fields))
    }

    /**
     * Computes this_hash for [row]. [row] may contain this_hash, ingest_status or
     * relay_chain; they are ignored. [prevThisHash] is null only for seq 1.
     */
    fun thisHash(prevThisHash: String?, row: JsonValue.Obj): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(prevMaterial(prevThisHash))
        md.update(canonicalRow(row).toByteArray(Charsets.UTF_8))
        return md.digest().toHex()
    }

    /** Result of checking a list of ledger rows against the chain rule. */
    data class Check(val valid: Boolean, val brokenAtSeq: Int?, val reason: String?)

    /**
     * Recomputes the chain from row 0. Rows must be in seq order starting at 1.
     * Returns the first broken row, or valid when every link and hash matches.
     */
    fun verify(rows: List<JsonValue.Obj>): Check {
        var expectedSeq = 1
        var prevThisHash: String? = null
        for (row in rows) {
            val seq = (row.fields[FIELD_SEQ] as? JsonValue.Num)?.value
            if (seq == null || seq != seq.toLong().toDouble()) {
                return Check(false, expectedSeq, "seq is missing or not an integer")
            }
            val seqInt = seq.toLong().toInt()
            if (seqInt != expectedSeq) {
                return Check(false, seqInt, "seq $seqInt is not expected $expectedSeq")
            }
            val prevHashValue = row.fields[FIELD_PREV_HASH]
            val prevHash = when {
                expectedSeq == 1 -> {
                    if (prevHashValue != JsonValue.Null) return Check(false, 1, "seq 1 must have prev_hash null")
                    null
                }
                else -> {
                    val actual = (prevHashValue as? JsonValue.Str)?.value
                        ?: return Check(false, expectedSeq, "prev_hash is missing")
                    if (actual != prevThisHash) return Check(false, expectedSeq, "prev_hash does not match previous this_hash")
                    actual
                }
            }
            val storedHash = (row.fields[FIELD_THIS_HASH] as? JsonValue.Str)?.value
                ?: return Check(false, expectedSeq, "this_hash is missing")
            val recomputed = thisHash(prevHash, row)
            if (storedHash != recomputed) {
                return Check(false, expectedSeq, "this_hash does not match the row content")
            }
            prevThisHash = storedHash
            expectedSeq++
        }
        return Check(true, null, null)
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    private fun ByteArray.toHex(): String {
        val digits = "0123456789abcdef"
        return buildString(size * 2) {
            for (b in this@toHex) {
                val v = b.toInt() and 0xFF
                append(digits[v ushr 4])
                append(digits[v and 0x0F])
            }
        }
    }
}
