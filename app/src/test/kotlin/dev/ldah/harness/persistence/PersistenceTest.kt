package dev.ldah.harness.persistence

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * D71 unit tests: the D22 §0 never list (D71 D), the bounded block budget (D22 §0(b)), the
 * keep-alive watchdog retry cap (D71 B/C) and the persisted disarm/guard config.
 */
class PersistenceTest {

    // ---- D71 D: the "never" list (D22 §0) ----

    private fun decide(pkg: String?, cls: String?, texts: List<String> = emptyList(), disarmed: Boolean = false) =
        GuardPolicy.decide(ScreenSignal(pkg, cls, texts), disarmed)

    @Test
    fun neverInterceptSettingsNavigation() {
        assertEquals(GuardAction.NONE, decide("com.android.settings", "com.android.settings.Settings"))
        assertEquals(
            GuardAction.NONE,
            decide("com.android.settings", "com.android.settings.SubSettings", listOf("Settings", "Network & internet", "LDAH")),
        )
        assertEquals(GuardAction.NONE, decide("com.android.settings", "com.android.settings.applications.ManageApplications"))
    }

    @Test
    fun neverInterceptDialerAndEmergencyDialer() {
        assertEquals(GuardAction.NONE, decide("com.android.dialer", "com.android.dialer.DialtactsActivity", listOf("Phone")))
        assertEquals(GuardAction.NONE, decide("com.google.android.dialer", "com.google.android.dialer.DialtactsActivity"))
        assertEquals(GuardAction.NONE, decide("com.android.server.telecom", "com.android.server.telecom.ui.EmergencyDialer"))
        assertEquals(
            GuardAction.NONE,
            decide("com.android.emergency", "com.android.emergency.EmergencyDialer", listOf("Emergency", "LDAH")),
        )
    }

    @Test
    fun neverInterceptRebootAndSafeMode() {
        // Power menu (global actions dialog) is in the system UI / android package.
        assertEquals(
            GuardAction.NONE,
            decide("android", "android.app.GlobalActionsDialog", listOf("Power off", "Restart", "Emergency", "LDAH")),
        )
        assertEquals(
            GuardAction.NONE,
            decide("com.android.systemui", "com.android.systemui.globalactions.GlobalActionsDialog", listOf("Reboot", "Safe mode")),
        )
    }

    @Test
    fun neverInterceptHarnessSettingsScreenAndReleaseCodeEntry() {
        // The harness Settings screen holds the release-code input and the un-hide control.
        assertEquals(
            GuardAction.NONE,
            decide("dev.ldah.harness", "dev.ldah.harness.settings.SettingsActivity", listOf("LDAH Settings", "Enter release code")),
        )
        assertEquals(
            GuardAction.NONE,
            decide("dev.ldah.harness", "dev.ldah.harness.settings.SettingsActivity", listOf("LDAH", "6-digit release code")),
        )
        assertEquals(
            GuardAction.NONE,
            decide("dev.ldah.harness", "dev.ldah.harness.relay.RelayDebugActivity", listOf("LDAH relay debug")),
        )
    }

    @Test
    fun neverInterceptOtherAppsUninstallDialog() {
        assertEquals(
            GuardAction.NONE,
            decide("com.google.android.packageinstaller", "com.android.packageinstaller.UninstallerActivity", listOf("Do you want to uninstall this app?", "Calculator")),
        )
        assertEquals(
            GuardAction.NONE,
            decide("com.android.packageinstaller", "com.android.packageinstaller.UninstallerActivity", listOf("Uninstall")),
        )
    }

    @Test
    fun neverInterceptAnotherAppsDeviceAdminScreen() {
        assertEquals(
            GuardAction.NONE,
            decide("com.android.settings", "com.android.settings.DeviceAdminAdd", listOf("Device admin", "Find My Device", "Activate")),
        )
        // Settings screen with our label in a list is still Settings navigation.
        assertEquals(
            GuardAction.NONE,
            decide("com.android.settings", "com.android.settings.Settings", listOf("LDAH")),
        )
    }

    // ---- D71 D: the ONLY two actions ----

    @Test
    fun blocksOnlyTheUninstallDialogForOurPackage() {
        assertEquals(
            GuardAction.BLOCK_UNINSTALL,
            decide(
                "com.google.android.packageinstaller",
                "com.android.packageinstaller.UninstallerActivity",
                listOf("Do you want to uninstall this app?", "LDAH"),
            ),
        )
        assertEquals(
            GuardAction.BLOCK_UNINSTALL,
            decide(
                "com.android.packageinstaller",
                "com.android.packageinstaller.UninstallerActivity",
                listOf("Uninstall dev.ldah.harness?"),
            ),
        )
    }

    @Test
    fun interceptsBackOnlyOnOurDeviceAdminScreen() {
        assertEquals(
            GuardAction.INTERCEPT_ADMIN_BACK,
            decide(
                "com.android.settings",
                "com.android.settings.DeviceAdminAdd",
                listOf("Device admin", "LDAH", "dev.ldah.harness", "Deactivate"),
            ),
        )
        assertEquals(
            GuardAction.INTERCEPT_ADMIN_BACK,
            decide(
                "com.android.settings",
                "com.android.settings.DeviceAdminAdd",
                listOf("HarnessDeviceAdminReceiver"),
            ),
        )
    }

    @Test
    fun disarmedGuardNeverActs() {
        assertEquals(
            GuardAction.NONE,
            decide(
                "com.google.android.packageinstaller",
                "com.android.packageinstaller.UninstallerActivity",
                listOf("LDAH"),
                disarmed = true,
            ),
        )
        assertEquals(
            GuardAction.NONE,
            decide(
                "com.android.settings",
                "com.android.settings.DeviceAdminAdd",
                listOf("LDAH", "dev.ldah.harness"),
                disarmed = true,
            ),
        )
    }

    @Test
    fun neverListHelperCoversTheNeverTargets() {
        assertTrue(GuardPolicy.isNeverTarget(ScreenSignal("com.android.settings", "com.android.settings.Settings")))
        assertTrue(GuardPolicy.isNeverTarget(ScreenSignal("com.android.dialer", "com.android.dialer.DialtactsActivity")))
        assertTrue(GuardPolicy.isNeverTarget(ScreenSignal("android", "android.app.GlobalActionsDialog")))
        assertTrue(GuardPolicy.isNeverTarget(ScreenSignal("dev.ldah.harness", GuardPolicy.OUR_SETTINGS_ACTIVITY)))
        assertFalse(
            GuardPolicy.isNeverTarget(
                ScreenSignal("com.android.settings", "com.android.settings.DeviceAdminAdd", listOf("dev.ldah.harness")),
            ),
        )
    }

    // ---- D71 D: bounded block budget (D22 §0(b)) ----

    @Test
    fun budgetArmsOnTheFirstAttemptAndExpiresAtTheDeadline() {
        val budget = BlockBudget(budgetMs = 5_000L, maxBlocks = 3)
        val first = budget.onAttempt(1_000L)
        assertTrue(first.armedNow)
        assertTrue(first.block)
        assertFalse(first.exhausted)
        assertEquals(6_000L, first.expiresAtMs)
        assertTrue(budget.armed)
        assertEquals(2, budget.remaining)

        val second = budget.onAttempt(2_000L)
        assertFalse(second.armedNow)
        assertTrue(second.block)
        assertFalse(second.exhausted)
        assertEquals(1, budget.remaining)

        assertFalse(budget.checkDeadline(5_999L))
        assertTrue(budget.checkDeadline(6_000L))
        assertFalse(budget.armed)
        // A later removal attempt starts a new bounded window.
        val third = budget.onAttempt(9_000L)
        assertTrue(third.armedNow)
        assertTrue(third.block)
        assertEquals(14_000L, third.expiresAtMs)
    }

    @Test
    fun budgetExhaustsWhenAttemptsAreUsedUp() {
        val budget = BlockBudget(budgetMs = 60_000L, maxBlocks = 2)
        val first = budget.onAttempt(0L)
        assertFalse(first.exhausted)
        val second = budget.onAttempt(1_000L)
        assertTrue(second.block)
        assertTrue(second.exhausted)
        assertFalse(budget.armed)
        assertTrue(budget.remaining <= 0)
        assertFalse(budget.checkDeadline(2_000L))
    }

    @Test
    fun budgetOfOneBlockIsExhaustedOnTheFirstAttempt() {
        val budget = BlockBudget(budgetMs = 60_000L, maxBlocks = 1)
        val only = budget.onAttempt(500L)
        assertTrue(only.armedNow)
        assertTrue(only.block)
        assertTrue(only.exhausted)
        assertFalse(budget.armed)
    }

    @Test
    fun budgetMarksAnExpiredWindowWhenTheDeadlineWasNotObserved() {
        val budget = BlockBudget(budgetMs = 1_000L, maxBlocks = 3)
        budget.onAttempt(0L)
        val late = budget.onAttempt(5_000L)
        assertTrue(late.expiredFirst)
        assertTrue(late.armedNow)
        assertEquals(6_000L, late.expiresAtMs)
    }

    // ---- D71 B/C: retry caps ----

    @Test
    fun retryCapAllowsThreePerHourThenBlocks() {
        val cap = RetryCap(maxRetries = 3, windowMs = 3_600_000L)
        val start = 10_000_000L
        assertTrue(cap.tryAcquire(start))
        assertTrue(cap.tryAcquire(start + 1_000L))
        assertTrue(cap.tryAcquire(start + 2_000L))
        assertFalse(cap.tryAcquire(start + 3_000L))
        assertEquals(3, cap.count(start + 4_000L))
        // One hour after the first retry, the window frees up again.
        assertTrue(cap.tryAcquire(start + 3_600_001L))
    }

    @Test
    fun watchdogRestartsThreeTimesThenReportsOffline() {
        val policy = WatchdogPolicy(RetryCap(3, 3_600_000L), disconnectThresholdMs = 15_000L)
        var now = 1_000_000L
        assertEquals(WatchdogDecision.OK, policy.onTick(connected = true, nowMs = now))
        // Disconnect: wait for the threshold, then three restarts one threshold apart.
        assertEquals(WatchdogDecision.WAIT, policy.onTick(connected = false, nowMs = now))
        now += 15_000L
        assertEquals(WatchdogDecision.RESTART, policy.onTick(connected = false, nowMs = now))
        now += 15_000L
        assertEquals(WatchdogDecision.RESTART, policy.onTick(connected = false, nowMs = now))
        now += 15_000L
        assertEquals(WatchdogDecision.RESTART, policy.onTick(connected = false, nowMs = now))
        now += 15_000L
        assertEquals(WatchdogDecision.OFFLINE, policy.onTick(connected = false, nowMs = now))
        assertEquals(WatchdogDecision.OFFLINE, policy.onTick(connected = false, nowMs = now + 5_000L))
        assertEquals(3, policy.attemptsInWindow(now))
        // Reconnect resets the watchdog state.
        now += 60_000L
        assertEquals(WatchdogDecision.OK, policy.onTick(connected = true, nowMs = now))
    }

    @Test
    fun watchdogWaitsBeforeTheDisconnectThreshold() {
        val policy = WatchdogPolicy(RetryCap(3), disconnectThresholdMs = 15_000L)
        assertEquals(WatchdogDecision.WAIT, policy.onTick(false, 0L))
        assertEquals(WatchdogDecision.WAIT, policy.onTick(false, 14_999L))
        assertEquals(WatchdogDecision.RESTART, policy.onTick(false, 15_000L))
    }

    // ---- D71: persisted config ----

    @Test
    fun configStoreRoundTripsDisarmAndGuardBudget() {
        val dir = Files.createTempDirectory("ldah-persistence").toFile()
        val file = File(dir, "state.json")
        val store = PersistenceConfigStore(file)
        val empty = store.load()
        assertFalse(empty.disarmed)
        assertEquals(PersistenceConfig.DEFAULT_GUARD_BUDGET_MS, empty.guardBudgetMs)
        assertEquals(PersistenceConfig.DEFAULT_GUARD_MAX_BLOCKS, empty.guardMaxBlocks)

        store.save(PersistenceConfig(disarmed = true, guardBudgetMs = 8_000L, guardMaxBlocks = 2))
        val loaded = store.load()
        assertTrue(loaded.disarmed)
        assertEquals(8_000L, loaded.guardBudgetMs)
        assertEquals(2, loaded.guardMaxBlocks)

        // Out-of-range values are clamped on load.
        file.writeText("{\"disarmed\":false,\"guard_budget_ms\":1,\"guard_max_blocks\":999}")
        val clamped = store.load()
        assertEquals(PersistenceConfig.MIN_GUARD_BUDGET_MS, clamped.guardBudgetMs)
        assertEquals(PersistenceConfig.MAX_GUARD_MAX_BLOCKS, clamped.guardMaxBlocks)
        dir.deleteRecursively()
        assertNull(dir.takeIf { it.exists() })
    }
}
