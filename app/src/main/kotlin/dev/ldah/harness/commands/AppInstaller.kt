package dev.ldah.harness.commands

import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import dev.ldah.harness.relay.PinnedTls
import dev.ldah.harness.relay.RelayConfig
import java.io.File
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest

/**
 * D70 A (Slice 15): APK install / update (`app.install`, family `app_management`).
 *
 * The relay sends a signed `app.install` with a download URL + sha256 (never the APK bytes
 * over the command channel). The harness:
 * 1. downloads over HTTPS to app-private temp (pinned relay certificate, bounded size);
 * 2. verifies the sha256 (`install_sha_mismatch` on mismatch);
 * 3. checks the archive package name and version (`getPackageArchiveInfo`);
 * 4. stages the verified file to `/data/local/tmp` over the UID-2000 ADB connection and
 *    runs `pm install -r` through the UID-2000 shell;
 * 5. deletes the temp file and the staged file, and returns package + version.
 *
 * Self-update (D24): `pm install -r` of the harness's own package kills the running process
 * before the result can be returned. A [PendingInstall] marker is written before `pm install`;
 * the next process start reconciles it ([recoverPending]) and reports the finished command.
 */

/** Package name and version read from an APK archive file. */
data class ArchiveInfo(val packageName: String, val version: String)

/** Pushes a verified file to a device path the UID-2000 shell can read (/data/local/tmp). */
fun interface ShellTransfer {
    fun push(file: File, remotePath: String): Boolean
}

sealed class DownloadOutcome {
    data class Ok(val bytes: Long, val sha256: String) : DownloadOutcome()
    data class Failed(val reason: String) : DownloadOutcome()
}

/** D70 A: written before `pm install -r`; cleared when the command finishes normally. */
data class PendingInstall(
    val commandId: String,
    val sessionId: String,
    val optionsHash: String,
    val signingKeyId: String?,
    val apkId: String,
    val packageName: String,
    val sha256: String,
    val version: String,
    val tempPath: String,
    val remotePath: String,
    val startedAtMs: Long,
)

/** Persists the pending self-update marker in `files/install/pending.json`. */
class PendingInstallStore(private val file: File) {
    fun exists(): Boolean = file.isFile

    fun load(): PendingInstall? {
        if (!file.isFile) return null
        val text = runCatching { file.readText() }.getOrNull() ?: return null
        val obj = runCatching { JsonParser.parse(text) as? JsonValue.Obj }.getOrNull() ?: return null
        val f = obj.fields
        val commandId = (f["command_id"] as? JsonValue.Str)?.value ?: return null
        val apkId = (f["apk_id"] as? JsonValue.Str)?.value ?: return null
        val pkg = (f["package"] as? JsonValue.Str)?.value ?: return null
        val sha = (f["sha256"] as? JsonValue.Str)?.value ?: return null
        val version = (f["version"] as? JsonValue.Str)?.value ?: return null
        val tempPath = (f["temp_path"] as? JsonValue.Str)?.value ?: return null
        val remotePath = (f["remote_path"] as? JsonValue.Str)?.value ?: return null
        return PendingInstall(
            commandId = commandId,
            sessionId = (f["session_id"] as? JsonValue.Str)?.value ?: "",
            optionsHash = (f["options_hash"] as? JsonValue.Str)?.value ?: "",
            signingKeyId = (f["signing_key_id"] as? JsonValue.Str)?.value,
            apkId = apkId,
            packageName = pkg,
            sha256 = sha,
            version = version,
            tempPath = tempPath,
            remotePath = remotePath,
            startedAtMs = (f["started_at_ms"] as? JsonValue.Num)?.value?.toLong() ?: 0L,
        )
    }

    fun save(pending: PendingInstall) {
        runCatching {
            file.parentFile?.mkdirs()
            val fields = linkedMapOf<String, JsonValue>(
                "command_id" to JsonValue.Str(pending.commandId),
                "session_id" to JsonValue.Str(pending.sessionId),
                "options_hash" to JsonValue.Str(pending.optionsHash),
                "apk_id" to JsonValue.Str(pending.apkId),
                "package" to JsonValue.Str(pending.packageName),
                "sha256" to JsonValue.Str(pending.sha256),
                "version" to JsonValue.Str(pending.version),
                "temp_path" to JsonValue.Str(pending.tempPath),
                "remote_path" to JsonValue.Str(pending.remotePath),
                "started_at_ms" to JsonValue.Num(pending.startedAtMs.toDouble()),
            )
            pending.signingKeyId?.let { fields["signing_key_id"] = JsonValue.Str(it) }
            file.writeText(Rfc8785.canonicalize(JsonValue.Obj(fields)))
        }
    }

    fun clear() {
        runCatching { file.delete() }
    }

    companion object {
        fun file(context: android.content.Context): File =
            File(File(context.filesDir, "install"), "pending.json")
    }
}

/** D70 A: outcome of reconciling a pending self-update marker on process start. */
data class RecoveredInstall(
    val marker: PendingInstall,
    val ok: Boolean,
    val installedVersion: String?,
    val errorCode: String?,
    val durationMs: Long,
    val data: Map<String, JsonValue>,
)

/**
 * D70 A: `app.install` handler. All Android/network parts are injected so the logic
 * (validation, sha256 mismatch, wrong package, install, self-update recovery) is unit-tested.
 */
class AppInstaller(
    private val tempDir: File,
    private val download: (url: String, dest: File, maxBytes: Long) -> DownloadOutcome,
    private val archiveInfo: (File) -> ArchiveInfo?,
    private val transfer: ShellTransfer?,
    private val shell: ShellConnection?,
    private val pending: PendingInstallStore,
    private val log: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun install(
        args: Map<String, JsonValue>,
        commandId: String,
        sessionId: String?,
        optionsHash: String,
        signingKeyId: String?,
    ): ExecutionOutcome {
        val parsed = parseArgs(args) ?: return invalid()
        val apkId = parsed.apkId
        val pkg = parsed.packageName
        val expectedSha = parsed.sha256
        val temp = File(tempDir, "install-$commandId.apk")
        runCatching { tempDir.mkdirs() }
        val outcome = runCatching { download(parsed.url, temp, MAX_APK_BYTES) }
            .getOrElse { DownloadOutcome.Failed(it.javaClass.simpleName) }
        if (outcome is DownloadOutcome.Failed) {
            runCatching { temp.delete() }
            log("LDAH_INSTALL_DOWNLOAD_FAILED command_id=$commandId apk_id=$apkId reason=${outcome.reason}")
            return ExecutionOutcome(
                ok = false,
                errorCode = "install_download_failed",
                implementation = IMPL_HTTPS,
                summary = outcome.reason,
                after = linkedMapOf(
                    "apk_id" to JsonValue.Str(apkId),
                    "package" to JsonValue.Str(pkg),
                    "sha256" to JsonValue.Str(expectedSha),
                    "detail" to JsonValue.Str(outcome.reason),
                ),
                response = linkedMapOf(
                    "apk_id" to JsonValue.Str(apkId),
                    "package" to JsonValue.Str(pkg),
                    "detail" to JsonValue.Str(outcome.reason),
                ),
            )
        }
        val ok = outcome as DownloadOutcome.Ok
        if (ok.bytes > parsed.size || ok.sha256 != expectedSha) {
            runCatching { temp.delete() }
            log("LDAH_INSTALL_SHA_MISMATCH command_id=$commandId apk_id=$apkId package=$pkg expected=$expectedSha actual=${ok.sha256}")
            return ExecutionOutcome(
                ok = false,
                errorCode = "install_sha_mismatch",
                implementation = IMPL_NONE,
                summary = "sha256 mismatch",
                after = linkedMapOf(
                    "apk_id" to JsonValue.Str(apkId),
                    "package" to JsonValue.Str(pkg),
                    "sha256" to JsonValue.Str(expectedSha),
                    "actual_sha256" to JsonValue.Str(ok.sha256),
                ),
                response = linkedMapOf(
                    "apk_id" to JsonValue.Str(apkId),
                    "package" to JsonValue.Str(pkg),
                    "sha256" to JsonValue.Str(expectedSha),
                    "actual_sha256" to JsonValue.Str(ok.sha256),
                ),
            )
        }
        val info = runCatching { archiveInfo(temp) }.getOrNull()
        if (info == null) {
            runCatching { temp.delete() }
            log("LDAH_INSTALL_INVALID_APK command_id=$commandId apk_id=$apkId package=$pkg")
            return ExecutionOutcome(
                ok = false,
                errorCode = "install_invalid_apk",
                implementation = IMPL_NONE,
                summary = "archive has no package info",
                after = linkedMapOf(
                    "apk_id" to JsonValue.Str(apkId),
                    "package" to JsonValue.Str(pkg),
                    "sha256" to JsonValue.Str(expectedSha),
                ),
                response = linkedMapOf("apk_id" to JsonValue.Str(apkId), "package" to JsonValue.Str(pkg)),
            )
        }
        if (info.packageName != pkg) {
            runCatching { temp.delete() }
            log("LDAH_INSTALL_PACKAGE_MISMATCH command_id=$commandId apk_id=$apkId expected=$pkg actual=${info.packageName}")
            return ExecutionOutcome(
                ok = false,
                errorCode = "install_package_mismatch",
                implementation = IMPL_NONE,
                summary = "archive package ${info.packageName} does not match $pkg",
                after = linkedMapOf(
                    "apk_id" to JsonValue.Str(apkId),
                    "package" to JsonValue.Str(pkg),
                    "actual_package" to JsonValue.Str(info.packageName),
                    "sha256" to JsonValue.Str(expectedSha),
                    "version" to JsonValue.Str(info.version),
                ),
                response = linkedMapOf(
                    "apk_id" to JsonValue.Str(apkId),
                    "package" to JsonValue.Str(pkg),
                    "actual_package" to JsonValue.Str(info.packageName),
                    "version" to JsonValue.Str(info.version),
                ),
            )
        }
        val version = info.version
        val connection = shell
        val mover = transfer
        if (connection == null || mover == null) {
            runCatching { temp.delete() }
            log("LDAH_INSTALL_SHELL_UNAVAILABLE command_id=$commandId package=$pkg")
            return ExecutionOutcome(
                ok = false,
                errorCode = "install_shell_unavailable",
                implementation = IMPL_NONE,
                summary = "shell connection unavailable",
                after = afterFields(apkId, pkg, expectedSha, version),
                response = responseFields(apkId, pkg, expectedSha, version),
            )
        }
        val remote = "$STAGING_DIR/ldah-install-$commandId.apk"
        val pushed = runCatching { mover.push(temp, remote) }.getOrDefault(false)
        if (!pushed) {
            runCatching { temp.delete() }
            runCatching { connection.exec("rm -f $remote") }
            log("LDAH_INSTALL_STAGE_FAILED command_id=$commandId package=$pkg")
            return ExecutionOutcome(
                ok = false,
                errorCode = "install_stage_failed",
                implementation = IMPL_SHELL,
                summary = "could not stage the APK for the shell user",
                after = afterFields(apkId, pkg, expectedSha, version),
                response = responseFields(apkId, pkg, expectedSha, version),
            )
        }
        val marker = PendingInstall(
            commandId = commandId,
            sessionId = sessionId ?: "",
            optionsHash = optionsHash,
            signingKeyId = signingKeyId,
            apkId = apkId,
            packageName = pkg,
            sha256 = expectedSha,
            version = version,
            tempPath = temp.absolutePath,
            remotePath = remote,
            startedAtMs = clock(),
        )
        // Persist before pm install: a self-update kills this process before pm returns.
        pending.save(marker)
        val result = runCatching { connection.exec("pm install -r $remote") }.getOrNull()
        if (result == null) {
            log("LDAH_INSTALL_PENDING command_id=$commandId package=$pkg (shell result unavailable; recovery on restart)")
            return ExecutionOutcome(
                ok = false,
                errorCode = "install_shell_unavailable",
                implementation = IMPL_SHELL,
                summary = "shell connection lost during install",
                after = afterFields(apkId, pkg, expectedSha, version),
                response = responseFields(apkId, pkg, expectedSha, version),
            )
        }
        val output = result.output.trim()
        val installed = result.exitCode == 0 && output.contains("Success")
        runCatching { temp.delete() }
        runCatching { connection.exec("rm -f $remote") }
        if (!installed) {
            pending.clear()
            val detail = output.lines().firstOrNull { it.isNotBlank() }?.trim()?.take(200)
                ?: "exit_${result.exitCode}"
            log("LDAH_INSTALL_FAILED command_id=$commandId package=$pkg exit=${result.exitCode} detail=$detail")
            val after = afterFields(apkId, pkg, expectedSha, version)
            after["detail"] = JsonValue.Str(detail)
            val response = responseFields(apkId, pkg, expectedSha, version)
            response["detail"] = JsonValue.Str(detail)
            return ExecutionOutcome(false, "install_failed", IMPL_SHELL, detail, after = after, response = response)
        }
        val installedVersion = installedVersion(connection, pkg) ?: version
        pending.clear()
        val after = afterFields(apkId, pkg, expectedSha, installedVersion)
        val response = responseFields(apkId, pkg, expectedSha, installedVersion)
        log("LDAH_INSTALL_OK command_id=$commandId package=$pkg version=$installedVersion sha256=$expectedSha apk_id=$apkId")
        return ExecutionOutcome(
            ok = true,
            implementation = IMPL_SHELL,
            summary = "installed $pkg $installedVersion",
            after = after,
            response = response,
        )
    }

    /**
     * D70 A / D24: reconcile a pending self-update marker left by a killed process. Confirms
     * the installed version with `dumpsys package`, cleans up temp and staged files and
     * returns the result that the caller writes to the ledger and reports to the relay.
     */
    fun recoverPending(): RecoveredInstall? {
        if (!pending.exists()) return null
        val marker = pending.load() ?: run {
            pending.clear()
            return null
        }
        val connection = shell
        val version = if (connection != null) installedVersion(connection, marker.packageName) else null
        val ok = version != null && version == marker.version
        connection?.let { runCatching { it.exec("rm -f ${marker.remotePath}") } }
        runCatching { File(marker.tempPath).delete() }
        pending.clear()
        val durationMs = (clock() - marker.startedAtMs).coerceAtLeast(0L)
        val data = linkedMapOf<String, JsonValue>(
            "package" to JsonValue.Str(marker.packageName),
            "sha256" to JsonValue.Str(marker.sha256),
            "apk_id" to JsonValue.Str(marker.apkId),
            "recovered" to JsonValue.Bool(true),
        )
        version?.let { data["version"] = JsonValue.Str(it) }
        log(
            "LDAH_INSTALL_RECOVERED command_id=${marker.commandId} package=${marker.packageName} " +
                "status=${if (ok) "ok" else "failed"} version=${version ?: "?"}",
        )
        return RecoveredInstall(
            marker = marker,
            ok = ok,
            installedVersion = version,
            errorCode = if (ok) null else "install_failed",
            durationMs = durationMs,
            data = data,
        )
    }

    private fun installedVersion(connection: ShellConnection, pkg: String): String? {
        val result = runCatching { connection.exec("dumpsys package $pkg | grep -m1 versionName=") }.getOrNull()
            ?: return null
        val line = result.output.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("versionName=") }
        return line?.removePrefix("versionName=")?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun afterFields(
        apkId: String,
        pkg: String,
        sha256: String,
        version: String,
    ): LinkedHashMap<String, JsonValue> = linkedMapOf(
        "package" to JsonValue.Str(pkg),
        "sha256" to JsonValue.Str(sha256),
        "version" to JsonValue.Str(version),
        "apk_id" to JsonValue.Str(apkId),
    )

    private fun responseFields(
        apkId: String,
        pkg: String,
        sha256: String,
        version: String,
    ): LinkedHashMap<String, JsonValue> = linkedMapOf(
        "package" to JsonValue.Str(pkg),
        "version" to JsonValue.Str(version),
        "sha256" to JsonValue.Str(sha256),
        "apk_id" to JsonValue.Str(apkId),
    )

    private fun invalid(): ExecutionOutcome =
        ExecutionOutcome(false, "invalid_args", IMPL_NONE, "expected apk_id, package, sha256, size, url")

    private data class InstallArgs(
        val apkId: String,
        val packageName: String,
        val sha256: String,
        val size: Long,
        val url: String,
    )

    private fun parseArgs(args: Map<String, JsonValue>): InstallArgs? {
        if (args.keys != ARG_KEYS) return null
        val apkId = (args["apk_id"] as? JsonValue.Str)?.value ?: return null
        val pkg = (args["package"] as? JsonValue.Str)?.value ?: return null
        val sha = (args["sha256"] as? JsonValue.Str)?.value ?: return null
        val size = (args["size"] as? JsonValue.Num)?.value?.toLong() ?: return null
        val url = (args["url"] as? JsonValue.Str)?.value ?: return null
        if (!APK_ID_RE.matches(apkId)) return null
        if (!DeviceParsers.PACKAGE_RE.matches(pkg)) return null
        if (!HEX_64.matches(sha)) return null
        if (size <= 0 || size > MAX_APK_BYTES) return null
        if (!url.startsWith("https://")) return null
        return InstallArgs(apkId, pkg, sha, size, url)
    }

    companion object {
        const val ACTION_APP_INSTALL = "app.install"
        const val IMPL_SHELL = "shell"
        const val IMPL_HTTPS = "https"
        const val IMPL_NONE = "none"
        const val STAGING_DIR = "/data/local/tmp"
        const val MAX_APK_BYTES = 64L * 1024 * 1024
        val ARG_KEYS = setOf("apk_id", "package", "sha256", "size", "url")
        val HEX_64 = Regex("^[0-9a-f]{64}$")
        val APK_ID_RE = Regex("^[a-zA-Z0-9-]{8,64}$")
    }
}

/**
 * D70 A: HTTPS download from the pinned relay, writing to [dest] with a size bound and
 * computing the sha256 while streaming. Only the relay endpoint host/port is accepted, so
 * a signed command can never redirect the download to another host.
 */
object HttpsApkDownloader {
    fun download(config: RelayConfig, url: String, dest: File, maxBytes: Long): DownloadOutcome {
        val uri = runCatching { URI(url) }.getOrNull() ?: return DownloadOutcome.Failed("bad_url")
        val port = if (uri.port > 0) uri.port else 443
        if (uri.scheme != "https" || uri.host != config.host() || port != config.port()) {
            return DownloadOutcome.Failed("url_not_relay")
        }
        val target = (uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/") +
            (uri.rawQuery?.let { "?$it" } ?: "")
        return runCatching {
            PinnedTls.connect(config).use { socket ->
                socket.soTimeout = 30_000
                val request = "GET $target HTTP/1.1\r\n" +
                    "Host: ${config.host()}:${config.port()}\r\n" +
                    "User-Agent: ldah-harness\r\n" +
                    "Accept: application/vnd.android.package-archive\r\n" +
                    "Connection: close\r\n\r\n"
                socket.outputStream.write(request.toByteArray(Charsets.US_ASCII))
                socket.outputStream.flush()
                val input = socket.inputStream
                val head = readHead(input) ?: return@use DownloadOutcome.Failed("bad_response")
                val lines = head.split("\r\n")
                val status = lines.firstOrNull()?.split(" ")?.getOrNull(1)?.toIntOrNull()
                    ?: return@use DownloadOutcome.Failed("bad_status_line")
                if (status != 200) return@use DownloadOutcome.Failed("http_$status")
                val contentLength = lines.drop(1)
                    .mapNotNull { line ->
                        val idx = line.indexOf(':')
                        if (idx <= 0) null else line.substring(0, idx).trim().lowercase() to line.substring(idx + 1).trim()
                    }
                    .firstOrNull { it.first == "content-length" }
                    ?.second?.toLongOrNull()
                if (contentLength != null && contentLength > maxBytes) {
                    return@use DownloadOutcome.Failed("too_large")
                }
                dest.parentFile?.mkdirs()
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                val buffer = ByteArray(16 * 1024)
                dest.outputStream().use { out ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) return@use DownloadOutcome.Failed("too_large")
                        out.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                    }
                }
                if (contentLength != null && total != contentLength) {
                    return@use DownloadOutcome.Failed("truncated")
                }
                val sha = digest.digest().joinToString("") { "%02x".format(it) }
                DownloadOutcome.Ok(total, sha)
            }
        }.getOrElse { t -> DownloadOutcome.Failed(t.javaClass.simpleName) }
    }

    private fun readHead(input: InputStream): String? {
        val out = StringBuilder()
        var matched = 0
        val terminator = "\r\n\r\n"
        while (out.length < 16 * 1024) {
            val b = input.read()
            if (b < 0) return null
            out.append(b.toChar())
            if (b.toChar() == terminator[matched]) {
                matched++
                if (matched == terminator.length) return out.substring(0, out.length - terminator.length)
            } else {
                matched = if (b.toChar() == '\r') 1 else 0
            }
        }
        return null
    }
}
