package dev.ldah.harness.audit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class AuditChainTest {

    private fun row(auditId: String, eventType: String, action: String): JsonValue.Obj =
        JsonValue.Obj(
            linkedMapOf(
                "audit_id" to JsonValue.Str(auditId),
                "event_type" to JsonValue.Str(eventType),
                "action" to JsonValue.Str(action),
                "campaign_id" to JsonValue.Str("campaign-1"),
                "device_id" to JsonValue.Str("device-1"),
            ),
        )

    private fun ledgerWithThreeRows(): AuditLedger {
        val ledger = AuditLedger(InMemoryAuditRowSink())
        ledger.append(row("id-1", "command", "session.start"))
        ledger.append(row("id-2", "session_started", "session.start"))
        ledger.append(row("id-3", "command", "media.list"))
        return ledger
    }

    @Test
    fun seq1UsesZeroPrevMaterial() {
        val ledger = ledgerWithThreeRows()
        val first = ledger.rows()[0]
        assertEquals(1.0, (first.fields["seq"] as JsonValue.Num).value, 0.0)
        assertEquals(JsonValue.Null, first.fields["prev_hash"])

        // Independent check: SHA-256(32 zero bytes || RFC 8785 canonical row minus this_hash / relay fields).
        val expected = MessageDigest.getInstance("SHA-256").run {
            update(ByteArray(32))
            update(AuditChain.canonicalRow(first).toByteArray(Charsets.UTF_8))
            digest().joinToString("") { "%02x".format(it) }
        }
        assertEquals(expected, (first.fields["this_hash"] as JsonValue.Str).value)
        assertEquals(64, expected.length)
        assertEquals(expected.lowercase(), expected)
    }

    @Test
    fun laterRowsChainToPreviousThisHash() {
        val rows = ledgerWithThreeRows().rows()
        for (i in 1 until rows.size) {
            val prevHash = (rows[i - 1].fields["this_hash"] as JsonValue.Str).value
            val thisHash = (rows[i].fields["this_hash"] as JsonValue.Str).value
            assertEquals(JsonValue.Str(prevHash), rows[i].fields["prev_hash"])

            val expected = MessageDigest.getInstance("SHA-256").run {
                update(AuditChain.prevMaterial(prevHash))
                update(AuditChain.canonicalRow(rows[i]).toByteArray(Charsets.UTF_8))
                digest().joinToString("") { "%02x".format(it) }
            }
            assertEquals(expected, thisHash)
        }
    }

    @Test
    fun chainIsDeterministicForSameRows() {
        val a = ledgerWithThreeRows().rows()
        val b = ledgerWithThreeRows().rows()
        assertEquals(a.map { it.fields["this_hash"] }, b.map { it.fields["this_hash"] })
        assertEquals(a.map { it.fields["prev_hash"] }, b.map { it.fields["prev_hash"] })
        assertTrue(AuditChain.verify(a).valid)
        assertTrue(AuditChain.verify(b).valid)
    }

    @Test
    fun tamperingWithARowBreaksTheChainAtThatRow() {
        val rows = ledgerWithThreeRows().rows().toMutableList()
        val original = rows[1]
        val tamperedFields = LinkedHashMap(original.fields)
        tamperedFields["action"] = JsonValue.Str("app.uninstall") // changed after append
        rows[1] = JsonValue.Obj(tamperedFields)

        val check = AuditChain.verify(rows)
        assertFalse(check.valid)
        assertEquals(2, check.brokenAtSeq)
        assertEquals("this_hash does not match the row content", check.reason)
        // The stored this_hash of row 2 no longer equals the recomputed hash.
        val recomputed = AuditChain.thisHash(
            (original.fields["prev_hash"] as JsonValue.Str).value,
            rows[1],
        )
        assertNotEquals((original.fields["this_hash"] as JsonValue.Str).value, recomputed)
    }

    @Test
    fun removingARowBreaksTheSeqAndLinkChecks() {
        val rows = ledgerWithThreeRows().rows()
        val withoutMiddle = listOf(rows[0], rows[2])
        val check = AuditChain.verify(withoutMiddle)
        assertFalse(check.valid)
        assertEquals(3, check.brokenAtSeq)
    }

    @Test
    fun wrongPrevMaterialIsRejected() {
        val rows = ledgerWithThreeRows().rows()
        val second = rows[1]
        val fields = LinkedHashMap(second.fields)
        fields["prev_hash"] = JsonValue.Str("0".repeat(64))
        val check = AuditChain.verify(listOf(rows[0], JsonValue.Obj(fields)))
        assertFalse(check.valid)
        assertEquals(2, check.brokenAtSeq)
        assertEquals("prev_hash does not match previous this_hash", check.reason)
    }

    @Test
    fun emptyLedgerIsValid() {
        val check = AuditChain.verify(emptyList())
        assertTrue(check.valid)
        assertNull(check.brokenAtSeq)
        assertNull(check.reason)
    }
}
