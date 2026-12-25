package dev.ldah.harness.audit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditLedgerTest {

    private fun fields(action: String): JsonValue.Obj =
        JsonValue.Obj(
            linkedMapOf(
                "audit_id" to JsonValue.Str("id-$action"),
                "campaign_id" to JsonValue.Str("campaign-1"),
                "device_id" to JsonValue.Str("device-1"),
                "action" to JsonValue.Str(action),
            ),
        )

    @Test
    fun pendingRowsHavePendingIngestStatusAndNullRelayChain() {
        val sink = InMemoryAuditRowSink()
        val ledger = AuditLedger(sink)
        val row = ledger.append(fields("session.start"))

        assertEquals(JsonValue.Str("pending"), row.fields["ingest_status"])
        assertEquals(JsonValue.Null, row.fields["relay_chain"])
        assertEquals(1.0, (row.fields["seq"] as JsonValue.Num).value, 0.0)
        assertEquals(JsonValue.Null, row.fields["prev_hash"])

        // The sink holds the canonical JSON of the row as appended.
        assertEquals(listOf(Rfc8785.canonicalize(row)), sink.lines())
    }

    @Test
    fun acceptedShapeDoesNotChangeTheOriginHash() {
        val ledger = AuditLedger(InMemoryAuditRowSink())
        val pending = ledger.append(fields("session.start"))
        val pendingHash = (pending.fields["this_hash"] as JsonValue.Str).value

        // Relay-assigned fields: ingest_status changes and relay_chain gets the server chain link.
        val acceptedFields = LinkedHashMap(pending.fields)
        acceptedFields["ingest_status"] = JsonValue.Str("accepted")
        acceptedFields["relay_chain"] = JsonValue.Obj(
            linkedMapOf(
                "seq" to JsonValue.Num(7.0),
                "prev_hash" to JsonValue.Str("a".repeat(64)),
                "this_hash" to JsonValue.Str("b".repeat(64)),
            ),
        )
        val accepted = JsonValue.Obj(acceptedFields)
        assertEquals(pendingHash, AuditChain.thisHash(null, accepted))
        assertEquals(AuditChain.canonicalRow(pending), AuditChain.canonicalRow(accepted))

        // Pending vs accepted differ only in the relay-assigned fields.
        val pendingKeys = pending.fields.keys
        val acceptedKeys = accepted.fields.keys
        assertEquals(pendingKeys, acceptedKeys)
        assertEquals(JsonValue.Str("pending"), pending.fields["ingest_status"])
        assertEquals(JsonValue.Str("accepted"), accepted.fields["ingest_status"])
        assertEquals(JsonValue.Null, pending.fields["relay_chain"])
        assertTrue(accepted.fields["relay_chain"] is JsonValue.Obj)
    }

    @Test
    fun rowsAreAppendedInOrderAndNeverMutated() {
        val sink = InMemoryAuditRowSink()
        val ledger = AuditLedger(sink, NoopOriginSigner())
        val r1 = ledger.append(fields("a"))
        val r2 = ledger.append(fields("b"))
        val snapshot = ledger.rows()
        val r3 = ledger.append(fields("c"))

        assertEquals(3, ledger.size)
        assertEquals(snapshot, ledger.rows().take(2))
        assertEquals(listOf(1.0, 2.0, 3.0), ledger.rows().map { (it.fields["seq"] as JsonValue.Num).value })
        assertEquals(3, sink.lines().size)
        assertEquals((r1.fields["this_hash"] as JsonValue.Str).value, (r2.fields["prev_hash"] as JsonValue.Str).value)
        assertEquals((r2.fields["this_hash"] as JsonValue.Str).value, (r3.fields["prev_hash"] as JsonValue.Str).value)
        assertEquals((r3.fields["this_hash"] as JsonValue.Str).value, ledger.lastHash)
        assertTrue(AuditChain.verify(ledger.rows()).valid)

        // The returned list is a copy: changing it does not change the ledger.
        (snapshot as MutableList<JsonValue.Obj>).clear()
        assertEquals(3, ledger.rows().size)
    }

    @Test
    fun ledgerRefusesCallerSuppliedReservedFields() {
        val ledger = AuditLedger(InMemoryAuditRowSink())
        val bad = JsonValue.Obj(
            linkedMapOf(
                "audit_id" to JsonValue.Str("id-1"),
                "this_hash" to JsonValue.Str("0".repeat(64)),
            ),
        )
        assertThrows(IllegalArgumentException::class.java) { ledger.append(bad) }
        assertEquals(0, ledger.size)
    }

    @Test
    fun noopSignerProducesNoSignature() {
        val signer = NoopOriginSigner()
        assertEquals("noop", signer.keyId)
        assertEquals(0, signer.sign(ByteArray(32)).size)
        assertEquals("noop", AuditLedger(InMemoryAuditRowSink(), signer).originSignerKeyId)
    }
}
