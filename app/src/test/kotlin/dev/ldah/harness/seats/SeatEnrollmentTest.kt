package dev.ldah.harness.seats

import dev.ldah.harness.audit.AuditLedger
import dev.ldah.harness.audit.InMemoryAuditRowSink
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.relay.Ed25519Pure
import dev.ldah.harness.relay.RelayAudit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * D87 (Slice 18): local seat enrollment without a relay. The browser public key (base32 +
 * 4-character checksum) is pasted on the harness; add and remove go through the existing
 * two-approval mechanism (two distinct approver ids, the requester cannot approve).
 */
class SeatEnrollmentTest {
    private val dir: File = Files.createTempDirectory("ldah-seats-test").toFile()
    private val seatsFile = File(dir, "seats.json")
    private val pendingFile = File(dir, "pending.json")
    private val ledger = AuditLedger(InMemoryAuditRowSink())
    private val audit = RelayAudit(ledger, "emulator-5554", "campaign-ci", "ldah-admin@LAB-01")
    private val store = SeatStore(seatsFile)
    private val enrollment = SeatEnrollment(store, pendingFile, audit)

    private val seatSeed = ByteArray(32) { 0x42 }
    private val seatPub = Ed25519Pure.publicKeyFromSeed(seatSeed)
    private val display = SeatKey.display(seatPub)
    private val seatId = SeatKey.seatId(seatPub)

    private fun rows(event: String): List<JsonValue.Obj> =
        ledger.rows().filter { (it.fields["event_type"] as? JsonValue.Str)?.value == event }

    private fun str(row: JsonValue.Obj, key: String): String? = (row.fields[key] as? JsonValue.Str)?.value
    private fun after(row: JsonValue.Obj, key: String): JsonValue? =
        (row.fields["after_state"] as? JsonValue.Obj)?.fields?.get(key)

    @Test
    fun seatDisplayIsBase32PlusFourCharacterChecksum() {
        assertTrue(display, Regex("^[A-Z2-7]{52}-[A-Z2-7]{4}$").matches(display))
        val parsed = SeatKey.parse(display)
        assertTrue(parsed is SeatKey.Parse.Valid)
        val valid = parsed as SeatKey.Parse.Valid
        assertEquals(32, valid.publicKey.size)
        assertEquals(display, SeatKey.display(valid.publicKey))
        // Wrong checksum rejected with a distinct reason.
        val wrong = display.dropLast(1) + (if (display.last() == 'A') 'B' else 'A')
        assertEquals(SeatKey.Parse.Invalid("checksum_mismatch"), SeatKey.parse(wrong))
        assertEquals(SeatKey.Parse.Invalid("key_format"), SeatKey.parse("not-a-key"))
        assertEquals(SeatKey.Parse.Invalid("empty"), SeatKey.parse("  "))
        // Fixed vector (same as the console core-check).
        val fixed = ByteArray(32) { it.toByte() }
        assertEquals("AAAQEAYEAUDAOCAJBIFQYDIOB4IBCEQTCQKRMFYYDENBWHA5DYPQ-P3A3", SeatKey.display(fixed))
        assertEquals("seat-07c44cfc9b9cfdcf", SeatKey.seatId(fixed))
    }

    @Test
    fun enrollmentRequiresTwoDistinctApprovalsAndWritesTheExistingApprovalRows() {
        val request = enrollment.requestAdd(display)
        assertTrue(request is SeatEnrollment.RequestResult.Pending)
        val pending = (request as SeatEnrollment.RequestResult.Pending).pending
        assertEquals(SeatEnrollment.ACTION_ENROLL, pending.action)
        assertEquals(seatId, pending.seatId)
        val requested = rows("approval_requested")
        assertEquals(1, requested.size)
        assertEquals("operator", str(requested[0], "actor_type"))
        assertEquals("approval", str(requested[0], "command_family"))
        assertEquals("p2p", str(requested[0], "transport"))
        assertEquals("device-operator", str(requested[0], "operator_id"))
        assertEquals(1, (requested[0].fields["approval_refs"] as JsonValue.Arr).items.size)
        assertTrue(store.active().isEmpty())
        // A second request while one is pending is refused.
        assertTrue(enrollment.requestAdd(display) is SeatEnrollment.RequestResult.Rejected)

        // The requester cannot approve.
        val self = enrollment.decide(SeatEnrollment.OPERATOR_ID, grant = true)
        assertEquals(SeatEnrollment.DecideResult.Rejected("self_approval", "the requester cannot approve"), self)
        assertTrue(rows("approval_granted").isEmpty())

        val first = enrollment.decide("approver-a", grant = true)
        assertEquals(SeatEnrollment.DecideResult.AwaitingSecond("approver-a"), first)
        assertEquals(1, rows("approval_granted").size)
        val granted = rows("approval_granted")[0]
        assertEquals("approver", str(granted, "actor_type"))
        assertEquals("approver-a", str(granted, "operator_id"))
        assertEquals("approval", str(granted, "command_family"))
        assertEquals("p2p", str(granted, "transport"))
        assertTrue(store.active().isEmpty())

        // Same approver again is refused (distinct approvers required).
        assertEquals(
            SeatEnrollment.DecideResult.Rejected("approval_duplicate", "approver approver-a has already decided"),
            enrollment.decide("approver-a", grant = true),
        )
        assertTrue(store.active().isEmpty())

        val second = enrollment.decide("approver-b", grant = true)
        assertEquals(SeatEnrollment.DecideResult.Enrolled(seatId, listOf("approver-a", "approver-b")), second)
        val seats = store.active()
        assertEquals(1, seats.size)
        assertEquals(seatId, seats[0].seatId)
        assertEquals(SeatKey.keyBase32(seatPub), seats[0].keyBase32)
        assertEquals(display.split("-")[1], seats[0].checksum)
        assertNull(enrollment.loadPending())

        val enrolled = rows("p2p_seat_enrolled")
        assertEquals(1, enrolled.size)
        assertEquals("p2p", str(enrolled[0], "transport"))
        assertEquals(seatId, (after(enrolled[0], "seat_id") as JsonValue.Str).value)
        assertEquals("enrollment", str(enrolled[0], "command_family"))
        assertEquals("operator", str(enrolled[0], "actor_type"))
        assertEquals(listOf("approver-a", "approver-b"), (after(enrolled[0], "approvers") as JsonValue.Arr).items.map { (it as JsonValue.Str).value })
        assertEquals(display.split("-")[1], (after(enrolled[0], "key_checksum") as JsonValue.Str).value)
        assertEquals(SeatKey.fingerprint(seatPub), (after(enrolled[0], "key_fingerprint") as JsonValue.Str).value)

        // Enrolling the same key again while active is refused.
        assertTrue(enrollment.requestAdd(display) is SeatEnrollment.RequestResult.Rejected)
    }

    @Test
    fun wrongChecksumIsRejectedWithoutAnyRowOrPendingRequest() {
        val wrong = display.dropLast(1) + (if (display.last() == 'A') 'B' else 'A')
        val before = ledger.rows().size
        val res = enrollment.requestAdd(wrong)
        assertTrue(res is SeatEnrollment.RequestResult.Rejected)
        assertEquals("checksum_mismatch", (res as SeatEnrollment.RequestResult.Rejected).code)
        assertEquals(before, ledger.rows().size)
        assertNull(enrollment.loadPending())
        assertTrue(store.active().isEmpty())
    }

    @Test
    fun denialWritesApprovalDeniedAndCancelsTheRequest() {
        enrollment.requestAdd(display)
        val denied = enrollment.decide("approver-x", grant = false)
        assertEquals(SeatEnrollment.DecideResult.Denied("approver-x"), denied)
        assertEquals(1, rows("approval_denied").size)
        assertEquals("approver", str(rows("approval_denied")[0], "actor_type"))
        assertNull(enrollment.loadPending())
        assertTrue(store.active().isEmpty())
        assertTrue(rows("p2p_seat_enrolled").isEmpty())
    }

    @Test
    fun removalIsSymmetricAndAudited() {
        enrollment.requestAdd(display)
        enrollment.decide("approver-a", true)
        enrollment.decide("approver-b", true)
        assertEquals(1, store.active().size)

        val remove = enrollment.requestRemove(seatId)
        assertTrue(remove is SeatEnrollment.RequestResult.Pending)
        assertEquals(SeatEnrollment.ACTION_REVOKE, (remove as SeatEnrollment.RequestResult.Pending).pending.action)
        assertEquals(1, rows("approval_requested").count { (after(it, "action") as? JsonValue.Str)?.value == "seat.revoke" })

        assertEquals(SeatEnrollment.DecideResult.AwaitingSecond("approver-c"), enrollment.decide("approver-c", true))
        assertEquals(1, store.active().size)
        assertEquals(SeatEnrollment.DecideResult.Revoked(seatId, listOf("approver-c", "approver-d")), enrollment.decide("approver-d", true))
        assertTrue(store.active().isEmpty())
        assertFalse(store.load().first { it.seatId == seatId }.active)
        val revoked = rows("p2p_seat_revoked")
        assertEquals(1, revoked.size)
        assertEquals("p2p", str(revoked[0], "transport"))
        assertEquals(seatId, (after(revoked[0], "seat_id") as JsonValue.Str).value)
        assertEquals("approval", str(rows("approval_granted").last(), "command_family"))
        // Removing a seat that is not active is refused.
        assertTrue(enrollment.requestRemove(seatId) is SeatEnrollment.RequestResult.Rejected)
    }

    @Test
    fun pendingRequestSurvivesAReload() {
        enrollment.requestAdd(display)
        val reloaded = SeatEnrollment(SeatStore(seatsFile), pendingFile, audit)
        val pending = reloaded.loadPending()
        assertNotNull(pending)
        assertEquals(seatId, pending!!.seatId)
        assertEquals(SeatEnrollment.DecideResult.AwaitingSecond("approver-a"), reloaded.decide("approver-a", true))
        assertEquals(SeatEnrollment.DecideResult.Enrolled(seatId, listOf("approver-a", "approver-b")), reloaded.decide("approver-b", true))
    }
}
