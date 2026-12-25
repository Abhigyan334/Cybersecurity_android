package dev.ldah.harness.audit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** D52 B: persistent ledger on disk, chain verify on load, broken chain event. */
class LocalAuditLogTest {

    private fun tempLedgerFile(): File =
        File(Files.createTempDirectory("ldah-ledger-test").toFile(), "audit/ledger.jsonl")

    private fun fields(action: String): JsonValue.Obj = AuditRows.build(
        commandId = "cmd-1",
        deviceId = "LAB-DEV-01",
        campaignId = "campaign-1",
        eventType = "onboarding_step",
        action = action,
        commandFamily = "enrollment",
        actorId = "ldah-admin@LAB-01",
        status = "success",
    )

    @Test
    fun ledgerSurvivesProcessDeathAndResumesTheChain() {
        val file = tempLedgerFile()
        val first = AuditLedger(FileAuditRowSink(file))
        first.append(fields("onboarding.step1.a"))
        first.append(fields("onboarding.step2.b"))
        assertEquals(2, file.readLines().count { it.isNotBlank() })

        // New process: load and verify from disk.
        val load = LocalAuditLog.loadAndVerify(file, "LAB-DEV-01", "campaign-1", "ldah-admin@LAB-01")
        assertTrue(load.healthy)
        assertTrue(load.check.valid)
        assertEquals(2, load.ledger.size)

        // Append continues at seq 3 and chains to the on-disk rows.
        val third = load.ledger.append(fields("onboarding.step3.c"))
        assertEquals(3.0, (third.fields["seq"] as JsonValue.Num).value, 0.0)
        val secondHash = (load.ledger.rows()[1].fields["this_hash"] as JsonValue.Str).value
        assertEquals(JsonValue.Str(secondHash), third.fields["prev_hash"])
        assertEquals(3, file.readLines().count { it.isNotBlank() })

        val again = LocalAuditLog.loadAndVerify(file, "LAB-DEV-01", "campaign-1", "ldah-admin@LAB-01")
        assertTrue(again.healthy)
        assertTrue(AuditChain.verify(again.ledger.rows()).valid)
        assertEquals(3, again.ledger.size)
    }

    @Test
    fun reloadedRowsParseToTheSameCanonicalContent() {
        val file = tempLedgerFile()
        val ledger = AuditLedger(FileAuditRowSink(file))
        ledger.append(fields("onboarding.step1.a"))
        val load = LocalAuditLog.loadAndVerify(file, "LAB-DEV-01", "campaign-1", "ldah-admin@LAB-01")
        assertEquals(ledger.rows(), load.ledger.rows())
    }

    @Test
    fun tamperedRowBreaksTheChainAndWritesAnAuditEvent() {
        val file = tempLedgerFile()
        val ledger = AuditLedger(FileAuditRowSink(file))
        ledger.append(fields("onboarding.step1.a"))
        ledger.append(fields("onboarding.step2.b"))
        ledger.append(fields("onboarding.step3.c"))

        // Tamper with row 2 on disk.
        val lines = file.readLines().filter { it.isNotBlank() }.toMutableList()
        lines[1] = lines[1].replace("onboarding.step2.b", "onboarding.step2.changed")
        file.writeText(lines.joinToString("\n") + "\n")

        val load = LocalAuditLog.loadAndVerify(file, "LAB-DEV-01", "campaign-1", "ldah-admin@LAB-01")
        assertFalse(load.healthy)
        assertEquals(2, load.check.brokenAtSeq)

        // The broken chain is an audit event: one appended audit_chain_broken row.
        val rows = load.ledger.rows()
        assertEquals(4, rows.size)
        val event = rows.last()
        assertEquals(JsonValue.Str("audit_chain_broken"), event.fields["event_type"])
        assertEquals(JsonValue.Str("audit.chain_verify"), event.fields["action"])
        assertEquals(JsonValue.Str("validation"), event.fields["command_family"])
        assertEquals(JsonValue.Str("failed"), (event.fields["result"] as JsonValue.Obj).fields["status"])
        val after = event.fields["after_state"] as JsonValue.Obj
        assertEquals(2.0, (after.fields["broken_at_seq"] as JsonValue.Num).value, 0.0)
        assertNotNull(after.fields["reason"])
        assertEquals(4, file.readLines().count { it.isNotBlank() })
    }

    @Test
    fun brokenChainStillAllowsTheNextLoadToReportUnhealthy() {
        val file = tempLedgerFile()
        val ledger = AuditLedger(FileAuditRowSink(file))
        ledger.append(fields("onboarding.step1.a"))
        val lines = file.readLines().filter { it.isNotBlank() }.toMutableList()
        lines[0] = lines[0].replace("onboarding.step1.a", "onboarding.step1.changed")
        file.writeText(lines.joinToString("\n") + "\n")

        val first = LocalAuditLog.loadAndVerify(file, "LAB-DEV-01", "campaign-1", "ldah-admin@LAB-01")
        assertFalse(first.healthy)
        // The chain remains broken: later rows chain from the last stored this_hash.
        val second = LocalAuditLog.loadAndVerify(file, "LAB-DEV-01", "campaign-1", "ldah-admin@LAB-01")
        assertFalse(second.healthy)
        assertEquals(1, second.check.brokenAtSeq)
    }

    @Test
    fun emptyOrMissingFileIsHealthy() {
        val file = tempLedgerFile()
        val load = LocalAuditLog.loadAndVerify(file, null, "campaign-1", "ldah-admin@LAB-01")
        assertTrue(load.healthy)
        assertTrue(load.check.valid)
        assertEquals(0, load.ledger.size)
        assertFalse(file.exists())
    }
}
