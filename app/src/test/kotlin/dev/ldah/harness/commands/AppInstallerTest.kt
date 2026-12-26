package dev.ldah.harness.commands

import dev.ldah.harness.audit.AuditLedger
import dev.ldah.harness.audit.InMemoryAuditRowSink
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.enrollment.DeviceClass
import dev.ldah.harness.relay.RelayConfig
import dev.ldah.harness.scope.CommandFamily
import dev.ldah.harness.scope.ScopeGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** D70 A: app.install (sha256, wrong package, pm install -r via shell, self-update recovery). */
class AppInstallerTest {
    private val sha = "a".repeat(64)
    private val apkId = "11111111-2222-4333-8444-555555555555"
    private val url = "https://10.0.2.2:8443/v1/apk/$apkId?token=abc"

    private class FakeShell(var respond: (String) -> ShellResult?) : ShellConnection {
        val calls = ArrayList<String>()
        override fun exec(command: String): ShellResult? {
            calls.add(command)
            return respond(command)
        }
    }

    private class FakeTransfer(var ok: Boolean = true) : ShellTransfer {
        val pushed = ArrayList<String>()
        override fun push(file: File, remotePath: String): Boolean {
            pushed.add(remotePath)
            return ok
        }
    }

    private fun args(
        apkSha: String = sha,
        size: Int = 12,
        pkg: String = "dev.ldah.harness",
        deviceUrl: String = url,
    ): Map<String, JsonValue> = mapOf(
        "apk_id" to JsonValue.Str(apkId),
        "package" to JsonValue.Str(pkg),
        "sha256" to JsonValue.Str(apkSha),
        "size" to JsonValue.Num(size.toDouble()),
        "url" to JsonValue.Str(deviceUrl),
    )

    private inner class Fixture(
        val downloadSha: String = sha,
        val downloadBytes: Long = 12,
        val downloadFail: Boolean = false,
        val archive: ArchiveInfo? = ArchiveInfo("dev.ldah.harness", "0.1.0"),
        val installOutput: String = "Success\n",
        val installedVersion: String? = "0.1.0",
    ) {
        val dir: File = Files.createTempDirectory("ldah-install-test").toFile()
        val pending = PendingInstallStore(File(File(dir, "install"), "pending.json"))
        val transfer = FakeTransfer()
        val shell = FakeShell { command ->
            when {
                command.startsWith("pm install") -> ShellResult(0, installOutput)
                command.startsWith("dumpsys package") ->
                    ShellResult(0, installedVersion?.let { "versionName=$it\n" } ?: "")
                else -> ShellResult(0, "")
            }
        }
        var downloads = 0

        val installer = AppInstaller(
            tempDir = File(dir, "tmp"),
            download = { _, dest, _ ->
                downloads += 1
                if (downloadFail) {
                    DownloadOutcome.Failed("timeout")
                } else {
                    dest.parentFile?.mkdirs()
                    dest.writeBytes(ByteArray(downloadBytes.toInt()))
                    DownloadOutcome.Ok(downloadBytes, downloadSha)
                }
            },
            archiveInfo = { archive },
            transfer = transfer,
            shell = shell,
            pending = pending,
            log = {},
            clock = { 1000L },
        )

        fun run(argsMap: Map<String, JsonValue> = args(), commandId: String = "cmd-1"): ExecutionOutcome =
            installer.install(argsMap, commandId, "sess-1", "opts-hash", "relay-test-1")

        fun tempFile(commandId: String = "cmd-1"): File = File(File(dir, "tmp"), "install-$commandId.apk")
    }

    @Test
    fun installDownloadsVerifiesStagesRunsPmInstallAndCleansUp() {
        val f = Fixture()
        val outcome = f.run()
        assertTrue(outcome.ok)
        assertNull(outcome.errorCode)
        assertEquals("shell", outcome.implementation)
        assertEquals("dev.ldah.harness", (outcome.after!!["package"] as JsonValue.Str).value)
        assertEquals(sha, (outcome.after!!["sha256"] as JsonValue.Str).value)
        assertEquals("0.1.0", (outcome.after!!["version"] as JsonValue.Str).value)
        assertEquals(apkId, (outcome.after!!["apk_id"] as JsonValue.Str).value)
        assertEquals("0.1.0", (outcome.response!!["version"] as JsonValue.Str).value)
        // Temp file deleted, pending marker cleared, staged file removed.
        assertFalse(f.tempFile().exists())
        assertFalse(f.pending.exists())
        assertEquals(listOf("/data/local/tmp/ldah-install-cmd-1.apk"), f.transfer.pushed)
        assertTrue(f.shell.calls.contains("pm install -r /data/local/tmp/ldah-install-cmd-1.apk"))
        assertTrue(f.shell.calls.contains("rm -f /data/local/tmp/ldah-install-cmd-1.apk"))
    }

    @Test
    fun shaMismatchRejectsAndNeverRunsPmInstall() {
        val f = Fixture(downloadSha = "b".repeat(64))
        val outcome = f.run()
        assertFalse(outcome.ok)
        assertEquals("install_sha_mismatch", outcome.errorCode)
        assertEquals(sha, (outcome.after!!["sha256"] as JsonValue.Str).value)
        assertEquals("b".repeat(64), (outcome.after!!["actual_sha256"] as JsonValue.Str).value)
        assertFalse(f.tempFile().exists())
        assertFalse(f.pending.exists())
        assertTrue(f.shell.calls.none { it.startsWith("pm install") })
        assertTrue(f.transfer.pushed.isEmpty())
    }

    @Test
    fun wrongPackageRejectsAndNeverRunsPmInstall() {
        val f = Fixture(archive = ArchiveInfo("com.example.other", "9.9"))
        val outcome = f.run()
        assertFalse(outcome.ok)
        assertEquals("install_package_mismatch", outcome.errorCode)
        assertEquals("com.example.other", (outcome.after!!["actual_package"] as JsonValue.Str).value)
        assertFalse(f.tempFile().exists())
        assertTrue(f.shell.calls.none { it.startsWith("pm install") })
    }

    @Test
    fun downloadFailureAndInvalidArgsAreRejected() {
        val failed = Fixture(downloadFail = true).run()
        assertFalse(failed.ok)
        assertEquals("install_download_failed", failed.errorCode)

        val f = Fixture()
        val bad = f.run(args().minus("url"))
        assertFalse(bad.ok)
        assertEquals("invalid_args", bad.errorCode)
        assertEquals(0, f.downloads)

        val badSize = f.run(args(size = 0))
        assertEquals("invalid_args", badSize.errorCode)
        val badUrl = f.run(args(deviceUrl = "http://10.0.2.2:8443/x"))
        assertEquals("invalid_args", badUrl.errorCode)
    }

    @Test
    fun failedPmInstallClearsMarkerAndReportsFailure() {
        val f = Fixture(installOutput = "Failure [INSTALL_FAILED_INVALID_APK]\n")
        val outcome = f.run()
        assertFalse(outcome.ok)
        assertEquals("install_failed", outcome.errorCode)
        assertFalse(f.pending.exists())
        assertFalse(f.tempFile().exists())
    }

    @Test
    fun selfUpdateMarkerIsReconciledOnNextStart() {
        val dir: File = Files.createTempDirectory("ldah-install-recover").toFile()
        val pending = PendingInstallStore(File(File(dir, "install"), "pending.json"))
        val dyingShell = FakeShell { command -> if (command.startsWith("pm install")) null else ShellResult(0, "") }
        val death = AppInstaller(
            tempDir = File(dir, "tmp"),
            download = { _, dest, _ ->
                dest.parentFile?.mkdirs()
                dest.writeBytes(ByteArray(12))
                DownloadOutcome.Ok(12, sha)
            },
            archiveInfo = { ArchiveInfo("dev.ldah.harness", "0.2.0") },
            transfer = FakeTransfer(),
            shell = dyingShell,
            pending = pending,
            log = {},
            clock = { 1000L },
        )
        // Self-update: pm install -r kills the process; the shell result is lost, marker stays.
        val killed = death.install(args(), "cmd-self", "sess-self", "opts-self", "relay-test-1")
        assertFalse(killed.ok)
        assertTrue(pending.exists())

        // Next process start: dumpsys shows the new version -> recovered success.
        val shell = FakeShell { command ->
            when {
                command.startsWith("dumpsys package") -> ShellResult(0, "versionName=0.2.0\n")
                else -> ShellResult(0, "")
            }
        }
        val next = AppInstaller(
            tempDir = File(dir, "tmp"),
            download = { _, _, _ -> DownloadOutcome.Failed("unused") },
            archiveInfo = { null },
            transfer = FakeTransfer(),
            shell = shell,
            pending = pending,
            log = {},
            clock = { 5000L },
        )
        val recovered = next.recoverPending()
        assertNotNull(recovered)
        assertEquals("cmd-self", recovered!!.marker.commandId)
        assertEquals("sess-self", recovered.marker.sessionId)
        assertEquals("opts-self", recovered.marker.optionsHash)
        assertEquals("relay-test-1", recovered.marker.signingKeyId)
        assertTrue(recovered.ok)
        assertEquals("0.2.0", recovered.installedVersion)
        assertEquals(4000L, recovered.durationMs)
        assertEquals("dev.ldah.harness", (recovered.data["package"] as JsonValue.Str).value)
        assertEquals(sha, (recovered.data["sha256"] as JsonValue.Str).value)
        assertEquals("0.2.0", (recovered.data["version"] as JsonValue.Str).value)
        assertEquals(true, (recovered.data["recovered"] as JsonValue.Bool).value)
        assertFalse(pending.exists())
        assertNull(next.recoverPending())
    }

    @Test
    fun recoveredInstallWithOldVersionIsReportedFailed() {
        val dir: File = Files.createTempDirectory("ldah-install-recover-fail").toFile()
        val pending = PendingInstallStore(File(File(dir, "install"), "pending.json"))
        val marker = PendingInstall(
            commandId = "cmd-old",
            sessionId = "sess-old",
            optionsHash = "opts-old",
            signingKeyId = "relay-test-1",
            apkId = apkId,
            packageName = "dev.ldah.harness",
            sha256 = sha,
            version = "0.3.0",
            tempPath = File(dir, "tmp/install-cmd-old.apk").absolutePath,
            remotePath = "/data/local/tmp/ldah-install-cmd-old.apk",
            startedAtMs = 1000L,
        )
        pending.save(marker)
        val installer = AppInstaller(
            tempDir = File(dir, "tmp"),
            download = { _, _, _ -> DownloadOutcome.Failed("unused") },
            archiveInfo = { null },
            transfer = FakeTransfer(),
            shell = FakeShell { ShellResult(0, "versionName=0.2.0\n") },
            pending = pending,
            log = {},
            clock = { 3000L },
        )
        val recovered = installer.recoverPending()
        assertNotNull(recovered)
        assertFalse(recovered!!.ok)
        assertEquals("install_failed", recovered.errorCode)
        assertEquals("0.2.0", recovered.installedVersion)
    }

    @Test
    fun dispatcherWritesInstallRowsWithPackageShaAndVersion() {
        val ledger = AuditLedger(InMemoryAuditRowSink())
        val gate = ScopeGate(DeviceClass.LAB_INFRA, true)
        val f = Fixture()
        val dispatcher = CommandDispatcher(
            ledger = ledger,
            gate = gate,
            deviceId = "LAB-DEV-01",
            campaignId = "campaign-1",
            actorId = "ldah-admin@LAB-01",
            contextExecutors = mapOf(
                "app.install" to ContextCommandHandler { a, ctx ->
                    f.installer.install(a, ctx.commandId, ctx.sessionId, ctx.optionsHash, ctx.signingKeyId)
                },
            ),
        )
        val result = dispatcher.dispatch(
            family = CommandFamily.APP_MANAGEMENT,
            action = "app.install",
            args = args(),
            commandId = "cmd-dispatch",
            signingKeyId = "relay-test-1",
            sessionId = "sess-dispatch",
        )
        assertTrue(result.allowed)
        assertEquals("success", result.status)
        assertEquals("shell", result.implementation)
        assertEquals(2, ledger.size)
        val received = ledger.rows()[0]
        val finished = ledger.rows()[1]
        assertEquals("command_received", (received.fields["event_type"] as JsonValue.Str).value)
        assertEquals("app.install", (finished.fields["action"] as JsonValue.Str).value)
        assertEquals("app_management", (finished.fields["command_family"] as JsonValue.Str).value)
        assertEquals("success", ((finished.fields["result"] as JsonValue.Obj).fields["status"] as JsonValue.Str).value)
        val after = finished.fields["after_state"] as JsonValue.Obj
        assertEquals("dev.ldah.harness", (after.fields["package"] as JsonValue.Str).value)
        assertEquals(sha, (after.fields["sha256"] as JsonValue.Str).value)
        assertEquals("0.1.0", (after.fields["version"] as JsonValue.Str).value)
        assertEquals("shell", (after.fields["implementation"] as JsonValue.Str).value)
        val opts = (finished.fields["options_hash"] as JsonValue.Str).value
        assertTrue(Regex("^[0-9a-f]{64}$").matches(opts))
    }

    @Test
    fun downloaderRejectsAnyHostOtherThanThePinnedRelay() {
        val config = RelayConfig(
            endpoint = "wss://10.0.2.2:8443",
            spkiSha256 = "1".repeat(64),
            relayPublicKeySpki = "key",
            devicePort = 5555,
            heartbeatMs = 3000,
            signingKeyId = "relay-test-1",
        )
        val dest = File(Files.createTempDirectory("ldah-dl").toFile(), "x.apk")
        val evil = HttpsApkDownloader.download(config, "https://evil.example/apk", dest, 1024)
        assertEquals(DownloadOutcome.Failed("url_not_relay"), evil)
        val plain = HttpsApkDownloader.download(config, "http://10.0.2.2:8443/apk", dest, 1024)
        assertEquals(DownloadOutcome.Failed("url_not_relay"), plain)
        val wrongPort = HttpsApkDownloader.download(config, "https://10.0.2.2:9443/apk", dest, 1024)
        assertEquals(DownloadOutcome.Failed("url_not_relay"), wrongPort)
        assertFalse(dest.exists())
    }
}
