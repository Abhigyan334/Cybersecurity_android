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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** D52 D + D59: dispatcher consults the gate, writes received/finished or rejected rows. */
class CommandDispatcherTest {

    private fun dispatcher(
        deviceClass: DeviceClass,
        ledgerHealthy: Boolean = true,
    ): Pair<CommandDispatcher, AuditLedger> {
        val ledger = AuditLedger(InMemoryAuditRowSink())
        val gate = ScopeGate(deviceClass, ledgerHealthy)
        return CommandDispatcher(ledger, gate, "LAB-DEV-01", "campaign-1", "ldah-admin@LAB-01") to ledger
    }

    private fun eventType(row: JsonValue.Obj): String = (row.fields["event_type"] as JsonValue.Str).value

    private fun resultOf(row: JsonValue.Obj): JsonValue.Obj = row.fields["result"] as JsonValue.Obj

    @Test
    fun allowedFamilyWithoutHandlerWritesReceivedAndFinishedRows() {
        val (dispatcher, ledger) = dispatcher(DeviceClass.TEST_TARGET)
        val result = dispatcher.dispatch(
            family = CommandFamily.CREDENTIAL_VAULT,
            action = "vault.capture",
            args = mapOf("pin" to JsonValue.Str("1234")),
        )

        assertTrue(result.allowed)
        assertEquals("failed", result.status)
        assertEquals(CommandDispatcher.NOT_IMPLEMENTED, result.errorCode)
        assertEquals(2, ledger.size)

        val received = ledger.rows()[0]
        assertEquals("command_received", eventType(received))
        assertEquals("queued", (resultOf(received).fields["status"] as JsonValue.Str).value)
        assertEquals("vault.capture", (received.fields["action"] as JsonValue.Str).value)
        assertEquals("credential_vault", (received.fields["command_family"] as JsonValue.Str).value)

        val finished = ledger.rows()[1]
        assertEquals(result.auditId, (finished.fields["audit_id"] as JsonValue.Str).value)
        assertEquals("command_finished", eventType(finished))
        assertEquals("failed", (resultOf(finished).fields["status"] as JsonValue.Str).value)
        assertEquals(
            CommandDispatcher.NOT_IMPLEMENTED,
            (resultOf(finished).fields["error_code"] as JsonValue.Str).value,
        )
        assertTrue((finished.fields["duration_ms"] as JsonValue.Num).value >= 0.0)

        val optionsHash = (finished.fields["options_hash"] as JsonValue.Str).value
        assertEquals(64, optionsHash.length)
        assertEquals(dispatcher.optionsHash(mapOf("pin" to JsonValue.Str("1234"))), optionsHash)
        assertEquals(optionsHash, (received.fields["options_hash"] as JsonValue.Str).value)
        // D28: arguments are hashed, never stored.
        assertFalse(Rfc8785.canonicalize(finished).contains("1234"))
    }

    @Test
    fun deniedCallWritesACommandRejectedRowAndReturnsTheDenial() {
        val (dispatcher, ledger) = dispatcher(DeviceClass.UNENROLLED)
        val result = dispatcher.dispatch(CommandFamily.SCREEN, "screen.screenshot")

        assertFalse(result.allowed)
        assertEquals("denied", result.status)
        assertEquals(ScopeGate.DENY_SCOPE, result.errorCode)
        assertEquals(1, ledger.size)

        val row = ledger.rows().single()
        assertEquals("command_rejected", eventType(row))
        assertEquals("screen", (row.fields["command_family"] as JsonValue.Str).value)
        assertEquals("denied", (resultOf(row).fields["status"] as JsonValue.Str).value)
        assertEquals(
            ScopeGate.DENY_SCOPE,
            (resultOf(row).fields["error_code"] as JsonValue.Str).value,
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
        assertEquals(3, ledger.size)
    }

    @Test
    fun brokenLedgerDeniesCaptureFamiliesWithTheLedgerReason() {
        val (dispatcher, ledger) = dispatcher(DeviceClass.TEST_TARGET, ledgerHealthy = false)
        val denied = dispatcher.dispatch(CommandFamily.CREDENTIAL_VAULT, "vault.capture")
        assertFalse(denied.allowed)
        assertEquals(ScopeGate.DENY_LEDGER_CHAIN_BROKEN, denied.errorCode)
        assertEquals(1, ledger.size)
        assertEquals("command_rejected", eventType(ledger.rows().single()))

        val enrollment = dispatcher.dispatch(CommandFamily.ENROLLMENT, "enrollment.status")
        assertTrue(enrollment.allowed)
        assertEquals(3, ledger.size)
    }

    @Test
    fun everyDispatchWritesOneRejectedRowOrAReceivedFinishedPair() {
        val (dispatcher, ledger) = dispatcher(DeviceClass.LAB_INFRA)
        dispatcher.dispatch(CommandFamily.STATE_INVENTORY, "state.inventory")
        dispatcher.dispatch(CommandFamily.SENSOR_PROBES, "sensor.read")
        dispatcher.dispatch(CommandFamily.SCREEN, "screen.snapshot")
        assertEquals(5, ledger.size)
        assertEquals(
            listOf("command_received", "command_finished", "command_rejected", "command_received", "command_finished"),
            ledger.rows().map { eventType(it) },
        )
        assertEquals(listOf(1.0, 2.0, 3.0, 4.0, 5.0), ledger.rows().map { (it.fields["seq"] as JsonValue.Num).value })
    }

    @Test
    fun tapOptionsHashMatchesTheNodeRelay() {
        val (dispatcher, _) = dispatcher(DeviceClass.TEST_TARGET)
        // Node-computed: SHA-256 of RFC 8785 {"x":540,"y":960} (relay inputOptionsHash).
        assertEquals(
            "97d45d59a37ff5daa83a1658168ef98ad02f1d8d3b1861e913a3dc42791401a4",
            dispatcher.optionsHash(mapOf("x" to JsonValue.Num(540.0), "y" to JsonValue.Num(960.0))),
        )
    }

    @Test
    fun registeredHandlerRecordsDurationAndImplementation() {
        val (base, ledger) = dispatcher(DeviceClass.TEST_TARGET)
        val dispatcher = base.withExecutors(
            mapOf("input.tap" to CommandHandler { ExecutionOutcome(true, implementation = "accessibility") }),
        )
        val result = dispatcher.dispatch(
            family = CommandFamily.INPUT_AUTOMATION,
            action = "input.tap",
            args = mapOf("x" to JsonValue.Num(540.0), "y" to JsonValue.Num(960.0)),
            signingKeyId = "relay-ci-1",
            sessionId = "11111111-1111-4111-8111-111111111111",
        )
        assertTrue(result.allowed)
        assertEquals("success", result.status)
        assertNull(result.errorCode)
        assertEquals("accessibility", result.implementation)

        val finished = ledger.rows()[1]
        assertEquals("command_finished", eventType(finished))
        assertEquals("success", (resultOf(finished).fields["status"] as JsonValue.Str).value)
        assertEquals("relay-ci-1", (finished.fields["signing_key_id"] as JsonValue.Str).value)
        assertEquals("controller", (finished.fields["initiator"] as JsonValue.Str).value)
        assertEquals("controller", (finished.fields["indicator_location"] as JsonValue.Str).value)
        val after = finished.fields["after_state"] as JsonValue.Obj
        assertEquals("accessibility", (after.fields["implementation"] as JsonValue.Str).value)
        val canonicalFinished = Rfc8785.canonicalize(finished)
        assertFalse(canonicalFinished.contains("\"x\":540"))
        assertFalse(canonicalFinished.contains("\"y\":960"))
        assertFalse(canonicalFinished.contains("\"args\""))
    }

    @Test
    fun failedHandlerAndThrowingHandlerWriteFailedRows() {
        val (base, ledger) = dispatcher(DeviceClass.TEST_TARGET)
        val dispatcher = base.withExecutors(
            mapOf(
                "input.tap" to CommandHandler { ExecutionOutcome(false, "input_failed", "none", "accessibility failed; shell failed") },
                "input.swipe" to CommandHandler { throw IllegalStateException("boom") },
            ),
        )
        val failed = dispatcher.dispatch(CommandFamily.INPUT_AUTOMATION, "input.tap", mapOf("x" to JsonValue.Num(1.0)))
        assertEquals("failed", failed.status)
        assertEquals("input_failed", failed.errorCode)
        assertEquals("none", failed.implementation)

        val thrown = dispatcher.dispatch(CommandFamily.INPUT_AUTOMATION, "input.swipe")
        assertEquals("failed", thrown.status)
        assertEquals(CommandDispatcher.EXECUTION_FAILED, thrown.errorCode)
        assertEquals(4, ledger.size)
        assertEquals(
            "failed",
            (resultOf(ledger.rows()[3]).fields["status"] as JsonValue.Str).value,
        )
    }
}
