package dev.ldah.harness.commands

import dev.ldah.harness.audit.AuditLedger
import dev.ldah.harness.audit.InMemoryAuditRowSink
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import dev.ldah.harness.enrollment.DeviceClass
import dev.ldah.harness.scope.CommandFamily
import dev.ldah.harness.scope.ScopeGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** D52 D: dispatcher stub consults the gate, writes one row, returns result or denial. */
class CommandDispatcherTest {

    private fun dispatcher(
        deviceClass: DeviceClass,
        ledgerHealthy: Boolean = true,
    ): Pair<CommandDispatcher, AuditLedger> {
        val ledger = AuditLedger(InMemoryAuditRowSink())
        val gate = ScopeGate(deviceClass, ledgerHealthy)
        return CommandDispatcher(ledger, gate, "LAB-DEV-01", "campaign-1", "ldah-admin@LAB-01") to ledger
    }

    @Test
    fun allowedFamilyWritesACommandRowWithHashedArgsOnly() {
        val (dispatcher, ledger) = dispatcher(DeviceClass.TEST_TARGET)
        val result = dispatcher.dispatch(
            family = CommandFamily.CREDENTIAL_VAULT,
            action = "vault.capture",
            args = mapOf("pin" to JsonValue.Str("1234")),
        )

        assertTrue(result.allowed)
        assertEquals("failed", result.status)
        assertEquals(CommandDispatcher.NOT_IMPLEMENTED, result.errorCode)
        assertEquals(1, ledger.size)

        val row = ledger.rows().single()
        assertEquals(result.auditId, (row.fields["audit_id"] as JsonValue.Str).value)
        assertEquals("command", (row.fields["event_type"] as JsonValue.Str).value)
        assertEquals("vault.capture", (row.fields["action"] as JsonValue.Str).value)
        assertEquals("credential_vault", (row.fields["command_family"] as JsonValue.Str).value)
        assertEquals("failed", ((row.fields["result"] as JsonValue.Obj).fields["status"] as JsonValue.Str).value)
        assertEquals(
            CommandDispatcher.NOT_IMPLEMENTED,
            ((row.fields["result"] as JsonValue.Obj).fields["error_code"] as JsonValue.Str).value,
        )
        val optionsHash = (row.fields["options_hash"] as JsonValue.Str).value
        assertEquals(64, optionsHash.length)
        assertEquals(dispatcher.optionsHash(mapOf("pin" to JsonValue.Str("1234"))), optionsHash)
        // D28: arguments are hashed, never stored.
        assertFalse(Rfc8785.canonicalize(row).contains("1234"))
    }

    @Test
    fun deniedCallWritesADeniedRowAndReturnsTheDenial() {
        val (dispatcher, ledger) = dispatcher(DeviceClass.UNENROLLED)
        val result = dispatcher.dispatch(CommandFamily.SCREEN, "screen.screenshot")

        assertFalse(result.allowed)
        assertEquals("denied", result.status)
        assertEquals(ScopeGate.DENY_SCOPE, result.errorCode)
        assertEquals(1, ledger.size)

        val row = ledger.rows().single()
        assertEquals("command", (row.fields["event_type"] as JsonValue.Str).value)
        assertEquals("screen", (row.fields["command_family"] as JsonValue.Str).value)
        assertEquals("denied", ((row.fields["result"] as JsonValue.Obj).fields["status"] as JsonValue.Str).value)
        assertEquals(
            ScopeGate.DENY_SCOPE,
            ((row.fields["result"] as JsonValue.Obj).fields["error_code"] as JsonValue.Str).value,
        )
    }

    @Test
    fun labInfraDeniesTestTargetOnlyFamilies() {
        val (dispatcher, ledger) = dispatcher(DeviceClass.LAB_INFRA)
        val result = dispatcher.dispatch(CommandFamily.TEXT_NOTIFICATION_CAPTURE, "capture.text")
        assertFalse(result.allowed)
        assertEquals(ScopeGate.DENY_SCOPE, result.errorCode)
        assertEquals(1, ledger.size)

        val allowed = dispatcher.dispatch(CommandFamily.APP_MANAGEMENT, "app.list")
        assertTrue(allowed.allowed)
        assertEquals(2, ledger.size)
    }

    @Test
    fun brokenLedgerDeniesCaptureFamiliesWithTheLedgerReason() {
        val (dispatcher, ledger) = dispatcher(DeviceClass.TEST_TARGET, ledgerHealthy = false)
        val denied = dispatcher.dispatch(CommandFamily.CREDENTIAL_VAULT, "vault.capture")
        assertFalse(denied.allowed)
        assertEquals(ScopeGate.DENY_LEDGER_CHAIN_BROKEN, denied.errorCode)
        assertEquals(1, ledger.size)

        val enrollment = dispatcher.dispatch(CommandFamily.ENROLLMENT, "enrollment.status")
        assertTrue(enrollment.allowed)
        assertEquals(2, ledger.size)
    }

    @Test
    fun everyDispatchWritesExactlyOneRow() {
        val (dispatcher, ledger) = dispatcher(DeviceClass.LAB_INFRA)
        dispatcher.dispatch(CommandFamily.STATE_INVENTORY, "state.inventory")
        dispatcher.dispatch(CommandFamily.SENSOR_PROBES, "sensor.read")
        dispatcher.dispatch(CommandFamily.SCREEN, "screen.snapshot")
        assertEquals(3, ledger.size)
        assertEquals(listOf(1.0, 2.0, 3.0), ledger.rows().map { (it.fields["seq"] as JsonValue.Num).value })
    }
}
