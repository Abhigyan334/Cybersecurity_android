package dev.ldah.harness.scope

import dev.ldah.harness.enrollment.DeviceClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** D52 C: every cell of the device class x command family matrix. */
class ScopeGateTest {

    private val expectedForClass: Map<DeviceClass, Set<CommandFamily>> = mapOf(
        DeviceClass.UNENROLLED to setOf(CommandFamily.ENROLLMENT),
        DeviceClass.LAB_INFRA to setOf(
            CommandFamily.ENROLLMENT,
            CommandFamily.STATE_INVENTORY,
            CommandFamily.APP_MANAGEMENT,
            CommandFamily.INPUT_AUTOMATION,
            CommandFamily.SCREEN,
            CommandFamily.NOTIFICATION_LAUNCH_FIXTURES,
            // D71: persistence layer allowed on enrolled lab devices.
            CommandFamily.PERSISTENCE,
        ),
        DeviceClass.TEST_TARGET to setOf(
            CommandFamily.ENROLLMENT,
            CommandFamily.STATE_INVENTORY,
            CommandFamily.APP_MANAGEMENT,
            CommandFamily.INPUT_AUTOMATION,
            CommandFamily.SCREEN,
            CommandFamily.NOTIFICATION_LAUNCH_FIXTURES,
            CommandFamily.PERSISTENCE,
            CommandFamily.SENSOR_PROBES,
            CommandFamily.TEXT_NOTIFICATION_CAPTURE,
            CommandFamily.CREDENTIAL_VAULT,
            CommandFamily.MEDIA_BROWSER,
        ),
    )

    @Test
    fun everyClassAndFamilyCellMatchesTheMatrix() {
        var cells = 0
        for (deviceClass in DeviceClass.entries) {
            val gate = ScopeGate(deviceClass)
            val expected = expectedForClass.getValue(deviceClass)
            for (family in CommandFamily.entries) {
                val shouldAllow = family in expected
                assertEquals(
                    "$deviceClass x ${family.wire}: allows",
                    shouldAllow,
                    gate.allows(family),
                )
                assertEquals(
                    "$deviceClass x ${family.wire}: denialReason",
                    if (shouldAllow) null else ScopeGate.DENY_SCOPE,
                    gate.denialReason(family),
                )
                cells++
            }
        }
        assertEquals(DeviceClass.entries.size * CommandFamily.entries.size, cells)
    }

    @Test
    fun testTargetGetsEveryLabInfraFamily() {
        val infra = ScopeGate(DeviceClass.LAB_INFRA)
        val target = ScopeGate(DeviceClass.TEST_TARGET)
        for (family in CommandFamily.entries) {
            if (infra.allows(family)) assertTrue("TEST_TARGET must allow ${family.wire}", target.allows(family))
        }
    }

    @Test
    fun unenrolledAllowsOnlyEnrollment() {
        val gate = ScopeGate(DeviceClass.UNENROLLED)
        val allowed = CommandFamily.entries.filter { gate.allows(it) }
        assertEquals(listOf(CommandFamily.ENROLLMENT), allowed)
    }

    @Test
    fun testTargetOnlyFamiliesAreDeniedOnLabInfra() {
        val gate = ScopeGate(DeviceClass.LAB_INFRA)
        for (family in setOf(
            CommandFamily.SENSOR_PROBES,
            CommandFamily.TEXT_NOTIFICATION_CAPTURE,
            CommandFamily.CREDENTIAL_VAULT,
            CommandFamily.MEDIA_BROWSER,
        )) {
            assertFalse("LAB_INFRA must deny ${family.wire}", gate.allows(family))
            assertEquals(ScopeGate.DENY_SCOPE, gate.denialReason(family))
        }
    }

    @Test
    fun brokenLedgerChainRefusesEveryFamilyExceptEnrollment() {
        for (deviceClass in DeviceClass.entries) {
            val gate = ScopeGate(deviceClass, ledgerHealthy = false)
            for (family in CommandFamily.entries) {
                if (family == CommandFamily.ENROLLMENT) {
                    assertTrue("enrollment stays allowed ($deviceClass)", gate.allows(family))
                    assertNull(gate.denialReason(family))
                } else {
                    assertFalse("$deviceClass x ${family.wire} must be denied on a broken chain", gate.allows(family))
                    assertEquals(ScopeGate.DENY_LEDGER_CHAIN_BROKEN, gate.denialReason(family))
                }
            }
        }
    }

    @Test
    fun everySchemaCommandFamilyHasAWireName() {
        assertEquals(CommandFamily.entries.size, CommandFamily.entries.map { it.wire }.toSet().size)
        assertEquals(CommandFamily.CREDENTIAL_VAULT, CommandFamily.fromWire("credential_vault"))
        assertNull(CommandFamily.fromWire("audit"))
    }
}
