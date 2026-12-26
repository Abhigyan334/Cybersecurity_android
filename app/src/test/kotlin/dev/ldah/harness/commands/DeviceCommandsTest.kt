package dev.ldah.harness.commands

import dev.ldah.harness.audit.AuditLedger
import dev.ldah.harness.audit.InMemoryAuditRowSink
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.enrollment.DeviceClass
import dev.ldah.harness.scope.CommandFamily
import dev.ldah.harness.scope.ScopeGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** D63: device state and app management command parsing, validation and gating. */
class DeviceCommandsTest {

    private class FakeShell(var result: ShellResult?) : ShellConnection {
        val calls = ArrayList<String>()
        override fun exec(command: String): ShellResult? {
            calls.add(command)
            return result
        }
    }

    private val stateOutput = """
        @@BATTERY
        Current Battery Service state:
          AC powered: false
          USB powered: true
          status: 2
          health: 2
          level: 87
          scale: 100
        @@STORAGE
        Filesystem     1K-blocks     Used Available Use% Mounted on
        /dev/block/dm-6   5904896  1180532   4724364  21% /data
        @@UPTIME
        12345.67 45678.90
        @@WINDOW
          mDreamingLockscreen=false
          isStatusBarKeyguard=false
        @@FOREGROUND
          mResumedActivity: ActivityRecord{abc u0 dev.ldah.harness/.relay.RelayDebugActivity t12}
        @@SIZE
        Physical size: 1080x2400
    """.trimIndent()

    private val dumpsysOutput = """
        Package [dev.ldah.harness] (1a2b3c):
          userId=10209
          versionName=0.1.0
          firstInstallTime=2026-12-26 05:12:33
          Application Label: LDAH Harness
          User 0: ceDataInode=123 installed=true hidden=false stopped=false notLaunched=false enabled=0 instant=false
        Package [com.android.settings] (4d5e6f):
          userId=1000
          versionName=15
          firstInstallTime=2025-01-01 00:00:00
          User 0: ceDataInode=456 installed=true hidden=false stopped=false notLaunched=false enabled=1 instant=false
    """.trimIndent()

    @Test
    fun parsersReadStateSecondsAndPackages() {
        val s = DeviceParsers.sections(stateOutput)
        assertEquals(87, DeviceParsers.batteryLevel(s.getValue("BATTERY")))
        assertEquals(true, DeviceParsers.charging(s.getValue("BATTERY")))
        assertEquals(5904896L to 4724364L, DeviceParsers.storageKb(s.getValue("STORAGE")))
        assertEquals(12345L, DeviceParsers.uptimeSec(s.getValue("UPTIME")))
        assertEquals(false, DeviceParsers.locked(s.getValue("WINDOW")))
        assertEquals("dev.ldah.harness", DeviceParsers.foregroundPackage(s.getValue("FOREGROUND")))
        assertEquals(1080 to 2400, DeviceParsers.displaySize(s.getValue("SIZE")))
        // Override size wins over physical size.
        assertEquals(720 to 1600, DeviceParsers.displaySize("Physical size: 1080x2400\nOverride size: 720x1600\n"))
        assertEquals(false, DeviceParsers.charging("status: 3"))
        assertEquals(true, DeviceParsers.charging("status: 5"))

        val uids = DeviceParsers.packageUids("package:dev.ldah.harness uid:10209\npackage:com.android.settings uid:1000\n")
        assertEquals(10209, uids["dev.ldah.harness"])
        val packages = DeviceParsers.packages(dumpsysOutput, uids)
        assertEquals(2, packages.size)
        val harness = packages.first { it.packageName == "dev.ldah.harness" }
        assertEquals("0.1.0", harness.version)
        assertEquals(10209, harness.uid)
        assertEquals("2026-12-26 05:12:33", harness.installedAt)
        assertEquals(true, harness.enabled)
        assertEquals("LDAH Harness", harness.label)
        val settings = DeviceParsers.packages(dumpsysOutput.replace("enabled=1", "enabled=2")).first { it.packageName == "com.android.settings" }
        assertEquals(false, settings.enabled)
    }

    @Test
    fun stateGetRunsOneShellScriptAndReturnsTheStateFields() {
        val shell = FakeShell(ShellResult(0, stateOutput))
        val out = DeviceExecutor(shell).stateGet(emptyMap())
        assertTrue(out.ok)
        assertEquals("shell", out.implementation)
        assertEquals(1, shell.calls.size)
        assertTrue(shell.calls.single().contains("dumpsys battery"))
        val data = out.response!!
        assertEquals(87.0, (data["battery_percent"] as JsonValue.Num).value, 0.0)
        assertEquals(true, (data["charging"] as JsonValue.Bool).value)
        assertEquals(4724364.0, (data["storage_free_kb"] as JsonValue.Num).value, 0.0)
        assertEquals("dev.ldah.harness", (data["foreground_pkg"] as JsonValue.Str).value)
        assertEquals(false, (data["locked"] as JsonValue.Bool).value)
        val display = data["display"] as JsonValue.Obj
        assertEquals(1080.0, (display.fields["w"] as JsonValue.Num).value, 0.0)
        assertEquals(2400.0, (display.fields["h"] as JsonValue.Num).value, 0.0)
        assertEquals(data, out.after)
    }

    @Test
    fun appListReturnsPackagesAndKeepsTheListOutOfTheLedgerAfterState() {
        // The real script prints pm list packages -U and the filtered dumpsys; uid comes from pm when absent.
        val scriptOutput = "@@PACKAGES\npackage:dev.ldah.harness uid:10209\npackage:com.android.settings uid:1000\n" +
            "@@DUMPSYS\n" + dumpsysOutput.replace("  userId=10209\n", "")
        val shell = FakeShell(ShellResult(0, scriptOutput))
        val out = DeviceExecutor(shell).appList(emptyMap())
        assertTrue(out.ok)
        val packages = (out.response!!["packages"] as JsonValue.Arr).items
        assertEquals(2, packages.size)
        val harness = (packages.first { (it as JsonValue.Obj).fields["package"] == JsonValue.Str("dev.ldah.harness") } as JsonValue.Obj).fields
        assertEquals("dev.ldah.harness", (harness["package"] as JsonValue.Str).value)
        assertEquals("LDAH Harness", (harness["label"] as JsonValue.Str).value)
        assertEquals(10209.0, (harness["uid"] as JsonValue.Num).value, 0.0)
        // When the dumpsys block has no userId line either, pm list packages -U still supplies it.
        val dumpsysOnly = DeviceExecutor(FakeShell(ShellResult(0, dumpsysOutput))).appList(emptyMap())
        assertTrue(dumpsysOnly.ok)
        assertEquals(2, (dumpsysOnly.response!!["packages"] as JsonValue.Arr).items.size)
        assertEquals("0.1.0", (harness["version"] as JsonValue.Str).value)
        assertEquals("2026-12-26 05:12:33", (harness["installed_at"] as JsonValue.Str).value)
        assertEquals(true, (harness["enabled"] as JsonValue.Bool).value)
        // The ledger after_state keeps only the count, not the package list.
        assertEquals(2.0, (out.after!!["package_count"] as JsonValue.Num).value, 0.0)
    }

    @Test
    fun appActionAndPermActionBuildValidatedCommandsOnly() {
        val shell = FakeShell(ShellResult(0, "Success"))
        val executor = DeviceExecutor(shell)

        val stop = executor.appAction(mapOf("package" to JsonValue.Str("com.example.testapp"), "action" to JsonValue.Str("force-stop")))
        assertTrue(stop.ok)
        assertEquals("am force-stop com.example.testapp", shell.calls.last())

        val clear = executor.appAction(mapOf("package" to JsonValue.Str("com.example.testapp"), "action" to JsonValue.Str("clear-data")))
        assertTrue(clear.ok)
        assertEquals("pm clear com.example.testapp", shell.calls.last())

        val disable = executor.appAction(mapOf("package" to JsonValue.Str("com.example.testapp"), "action" to JsonValue.Str("disable")))
        assertTrue(disable.ok)
        assertEquals("pm disable-user --user 0 com.example.testapp", shell.calls.last())

        val grant = executor.permAction(
            mapOf(
                "package" to JsonValue.Str("com.example.testapp"),
                "permission" to JsonValue.Str("android.permission.CAMERA"),
                "action" to JsonValue.Str("grant"),
            ),
        )
        assertTrue(grant.ok)
        assertEquals("pm grant com.example.testapp android.permission.CAMERA", shell.calls.last())

        val revoke = executor.permAction(
            mapOf(
                "package" to JsonValue.Str("com.example.testapp"),
                "permission" to JsonValue.Str("android.permission.CAMERA"),
                "action" to JsonValue.Str("revoke"),
            ),
        )
        assertTrue(revoke.ok)
        assertEquals("pm revoke com.example.testapp android.permission.CAMERA", shell.calls.last())

        val before = shell.calls.size
        val injection = executor.appAction(mapOf("package" to JsonValue.Str("com.example; rm -rf /data"), "action" to JsonValue.Str("force-stop")))
        assertEquals("invalid_args", injection.errorCode)
        val badAction = executor.appAction(mapOf("package" to JsonValue.Str("com.example.app"), "action" to JsonValue.Str("uninstall")))
        assertEquals("invalid_args", badAction.errorCode)
        val badPerm = executor.permAction(
            mapOf(
                "package" to JsonValue.Str("com.example.app"),
                "permission" to JsonValue.Str("android.permission.CAMERA; id"),
                "action" to JsonValue.Str("grant"),
            ),
        )
        assertEquals("invalid_args", badPerm.errorCode)
        val extra = executor.appAction(
            mapOf("package" to JsonValue.Str("com.example.app"), "action" to JsonValue.Str("enable"), "extra" to JsonValue.Str("x")),
        )
        assertEquals("invalid_args", extra.errorCode)
        assertEquals(before, shell.calls.size)
    }

    @Test
    fun shellFailureIsReportedAsFailedWithShellImplementation() {
        val shell = FakeShell(ShellResult(1, "Error: package not found"))
        val out = DeviceExecutor(shell).appAction(
            mapOf("package" to JsonValue.Str("com.example.missing"), "action" to JsonValue.Str("clear-data")),
        )
        assertFalse(out.ok)
        assertEquals("shell_failed", out.errorCode)
        assertEquals("shell", out.implementation)

        val none = DeviceExecutor(FakeShell(null)).stateGet(emptyMap())
        assertFalse(none.ok)
        assertEquals("shell_unavailable", none.errorCode)
    }

    @Test
    fun stateGetRetriesOnceWhenTheShellConnectionCloses() {
        var calls = 0
        val flaky = ShellConnection {
            calls += 1
            if (calls == 1) null else ShellResult(0, stateOutput)
        }
        val out = DeviceExecutor(flaky).stateGet(emptyMap())
        assertTrue(out.ok)
        assertEquals(2, calls)
        assertEquals(87.0, ((out.after ?: emptyMap())["battery_percent"] as JsonValue.Num).value, 0.0)
    }

    @Test
    fun d66AppUninstallRunsPmUninstallForUserZeroAndRejectsBadArgs() {
        val shell = FakeShell(ShellResult(0, "Success"))
        val out = DeviceExecutor(shell).appUninstall(mapOf("package" to JsonValue.Str("com.android.calculator2")))
        assertTrue(out.ok)
        assertEquals("shell", out.implementation)
        assertEquals(1, shell.calls.size)
        assertTrue(shell.calls.single().contains("pm uninstall --user 0 com.android.calculator2"))
        val after = out.after ?: emptyMap()
        assertEquals("com.android.calculator2", (after["package"] as JsonValue.Str).value)
        assertEquals("uninstall", (after["action"] as JsonValue.Str).value)

        val missing = DeviceExecutor(FakeShell(ShellResult(0, "Success"))).appUninstall(emptyMap())
        assertFalse(missing.ok)
        assertEquals("invalid_args", missing.errorCode)

        val injection = DeviceExecutor(FakeShell(ShellResult(0, "Success")))
            .appUninstall(mapOf("package" to JsonValue.Str("com.x; rm -rf /")))
        assertFalse(injection.ok)
        assertEquals("invalid_args", injection.errorCode)

        val extra = DeviceExecutor(FakeShell(ShellResult(0, "Success")))
            .appUninstall(mapOf("package" to JsonValue.Str("com.x.y"), "user" to JsonValue.Num(0.0)))
        assertFalse(extra.ok)
        assertEquals("invalid_args", extra.errorCode)

        val failed = DeviceExecutor(FakeShell(ShellResult(1, "Failure [DELETE_FAILED_INTERNAL_ERROR]")))
            .appUninstall(mapOf("package" to JsonValue.Str("com.x.y")))
        assertFalse(failed.ok)
        assertEquals("shell_failed", failed.errorCode)
    }

    @Test
    fun d66DispatcherRejectsUninstallWithoutTwoApprovalRefsBeforeTheHandlerRuns() {
        val ledger = AuditLedger(InMemoryAuditRowSink())
        val shell = FakeShell(ShellResult(0, "Success"))
        val dispatcher = CommandDispatcher(
            ledger = ledger,
            gate = ScopeGate(DeviceClass.TEST_TARGET, true),
            deviceId = "LAB-DEV-01",
            campaignId = "campaign-1",
            actorId = "ldah-admin@LAB-01",
            executors = DeviceExecutor.handlers(DeviceExecutor(shell)),
        )
        val args = mapOf("package" to JsonValue.Str("com.android.calculator2"))
        val denied = dispatcher.dispatch(
            CommandFamily.APP_MANAGEMENT,
            "app.uninstall",
            args,
            approvalRefs = emptyList(),
            destructiveAction = "uninstall_enrolled_app",
        )
        assertFalse(denied.allowed)
        assertEquals("approval_required", denied.errorCode)
        assertEquals(0, shell.calls.size)
        assertEquals("command_rejected", (ledger.rows().single().fields["event_type"] as JsonValue.Str).value)

        val ok = dispatcher.dispatch(
            CommandFamily.APP_MANAGEMENT,
            "app.uninstall",
            args,
            approvalRefs = listOf("approval-record-1", "approval-record-2"),
            destructiveAction = "uninstall_enrolled_app",
        )
        assertTrue(ok.allowed)
        assertEquals("success", ok.status)
        assertEquals(1, shell.calls.size)
        assertTrue(shell.calls.single().contains("pm uninstall --user 0 com.android.calculator2"))
    }

    @Test
    fun dispatcherGatesStateAndAppFamiliesAndPassesResponseSeparately() {
        val ledger = AuditLedger(InMemoryAuditRowSink())
        val shell = object : ShellConnection {
            override fun exec(command: String): ShellResult? =
                if (command.contains("dumpsys package")) {
                    ShellResult(0, "@@PACKAGES\npackage:dev.ldah.harness uid:10209\n@@DUMPSYS\n" + dumpsysOutput)
                } else {
                    ShellResult(0, stateOutput)
                }
        }
        val executor = DeviceExecutor(shell)

        val enrolled = CommandDispatcher(
            ledger = ledger,
            gate = ScopeGate(DeviceClass.LAB_INFRA, true),
            deviceId = "LAB-DEV-01",
            campaignId = "campaign-1",
            actorId = "ldah-admin@LAB-01",
            executors = DeviceExecutor.handlers(executor),
        )
        val ok = enrolled.dispatch(
            CommandFamily.STATE_INVENTORY,
            "state.get",
            emptyMap(),
            commandId = "11111111-1111-4111-8111-111111111111",
            signingKeyId = "relay-ci-1",
            sessionId = "22222222-2222-4222-8222-222222222222",
        )
        assertTrue(ok.allowed)
        assertEquals("success", ok.status)
        assertNotNull(ok.response)
        val finished = ledger.rows().last()
        assertEquals("command_finished", (finished.fields["event_type"] as JsonValue.Str).value)
        val after = finished.fields["after_state"] as JsonValue.Obj
        assertEquals(87.0, (after.fields["battery_percent"] as JsonValue.Num).value, 0.0)
        assertEquals("shell", (after.fields["implementation"] as JsonValue.Str).value)

        // TEST_TARGET allows app management too; UNENROLLED denies both families.
        val target = CommandDispatcher(
            ledger = ledger,
            gate = ScopeGate(DeviceClass.TEST_TARGET, true),
            deviceId = "LAB-DEV-01",
            campaignId = "campaign-1",
            actorId = "ldah-admin@LAB-01",
            executors = DeviceExecutor.handlers(executor),
        )
        val list = target.dispatch(CommandFamily.APP_MANAGEMENT, "app.list")
        assertEquals("success", list.status)
        // The package list goes back in the response only, never into the ledger.
        assertTrue(list.response != null)
        assertFalse(ledger.rows().any { (it.fields["after_state"] as? JsonValue.Obj)?.fields?.containsKey("packages") == true })

        val unenrolled = CommandDispatcher(
            ledger = ledger,
            gate = ScopeGate(DeviceClass.UNENROLLED, true),
            deviceId = "LAB-DEV-01",
            campaignId = "campaign-1",
            actorId = "ldah-admin@LAB-01",
            executors = DeviceExecutor.handlers(executor),
        )
        val deniedState = unenrolled.dispatch(CommandFamily.STATE_INVENTORY, "state.get")
        assertEquals("denied", deniedState.status)
        assertEquals("scope_denied", deniedState.errorCode)
        val deniedApp = unenrolled.dispatch(CommandFamily.APP_MANAGEMENT, "app.list")
        assertEquals("scope_denied", deniedApp.errorCode)
    }
}
