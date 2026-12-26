package dev.ldah.harness.commands

import dev.ldah.harness.audit.JsonValue

/**
 * D63 (Slice 12): device state and app management through the UID-2000 shell connection.
 *
 * Commands:
 * - `state.get` (state_inventory): battery, charging, storage, uptime, lock state,
 *   foreground package, display size.
 * - `app.list` (app_management): package, label, version, uid, installed at, enabled.
 * - `app.action` (app_management): force-stop | clear-data | enable | disable.
 * - `perm.action` (app_management): grant | revoke a runtime permission.
 * - `app.uninstall` (app_management, D66): pm uninstall --user 0 <package>. This is a D8
 *   destructive action: the dispatcher rejects it unless the envelope carries two distinct
 *   approval_refs (error approval_required). Other D8 destructive actions are wired to the
 *   same gate when they are added.
 *
 * Arguments are validated and hashed, never stored. Packages and permissions are
 * checked against a strict name pattern, so nothing from the request reaches the shell
 * as free text.
 */
object DeviceParsers {
    val PACKAGE_RE = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")
    val PERMISSION_RE = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")

    fun sections(output: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var current: String? = null
        val buffer = StringBuilder()
        fun flush() {
            val name = current ?: return
            out[name] = buffer.toString()
        }
        for (line in output.lines()) {
            if (line.startsWith("@@")) {
                flush()
                current = line.removePrefix("@@").trim()
                buffer.setLength(0)
            } else if (current != null) {
                buffer.append(line).append('\n')
            }
        }
        flush()
        return out
    }

    fun batteryLevel(text: String): Int? =
        Regex("level:\\s*(\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull()

    /** Charging when the battery status is 2 (charging) or 5 (full). */
    fun charging(text: String): Boolean? {
        val status = Regex("status:\\s*(\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        return status == 2 || status == 5
    }

    /** `df -k /data`: total and available in 1K blocks from the data line. */
    fun storageKb(text: String): Pair<Long, Long>? {
        for (line in text.lines().reversed()) {
            val cols = line.trim().split(Regex("\\s+"))
            if (cols.size < 4) continue
            val total = cols[1].toLongOrNull() ?: continue
            val available = cols[3].toLongOrNull() ?: continue
            return total to available
        }
        return null
    }

    fun uptimeSec(text: String): Long? =
        Regex("^\\s*([0-9]+(?:\\.[0-9]+)?)").find(text)?.groupValues?.get(1)?.toDoubleOrNull()?.toLong()

    /** Keyguard / lock state from `dumpsys window` lines (first recognised flag). */
    fun locked(text: String): Boolean? {
        val match = Regex("(?:mDreamingLockscreen|isStatusBarKeyguard|mKeyguardShowing)=(true|false)").find(text)
            ?: return null
        return match.groupValues[1] == "true"
    }

    fun foregroundPackage(text: String): String? {
        val line = text.lines().firstOrNull { it.contains("ResumedActivity") || it.contains("mCurrentFocus") }
            ?: return null
        return Regex("([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+)/").find(line)?.groupValues?.get(1)
    }

    /** `wm size`: Override size wins over Physical size. */
    fun displaySize(text: String): Pair<Int, Int>? {
        val match = Regex("Override size:\\s*(\\d+)x(\\d+)").find(text)
            ?: Regex("Physical size:\\s*(\\d+)x(\\d+)").find(text)
            ?: return null
        val w = match.groupValues[1].toIntOrNull() ?: return null
        val h = match.groupValues[2].toIntOrNull() ?: return null
        return w to h
    }

    data class PackageRecord(
        val packageName: String,
        val label: String?,
        val version: String?,
        val uid: Int?,
        val installedAt: String?,
        val enabled: Boolean?,
    )

    /** `pm list packages -U` lines: `package:<name> uid:<uid>`. */
    fun packageUids(text: String): Map<String, Int> {
        val out = LinkedHashMap<String, Int>()
        for (raw in text.lines()) {
            val m = Regex("package:([A-Za-z0-9_.]+)\\s+uid:(\\d+)").find(raw.trim()) ?: continue
            out[m.groupValues[1]] = m.groupValues[2].toIntOrNull() ?: continue
        }
        return out
    }

    /**
     * Parses the filtered `dumpsys package packages` output. Android has no shell command
     * for application labels: the label is read from an `Application Label:` line when a
     * build prints it, otherwise it is the package name. `uids` (from `pm list packages -U`)
     * fills the uid where the dumpsys block does not print one.
     */
    fun packages(dumpsys: String, uids: Map<String, Int> = emptyMap()): List<PackageRecord> {
        val out = LinkedHashMap<String, PackageRecord>()
        var name: String? = null
        var label: String? = null
        var version: String? = null
        var uid: Int? = null
        var installed: String? = null
        var enabled: Boolean? = null
        fun flush() {
            val n = name ?: return
            out[n] = PackageRecord(n, label, version, uid, installed, enabled)
        }
        for (raw in dumpsys.lines()) {
            val line = raw.trim()
            val start = Regex("^Package \\[([A-Za-z0-9_.]+)\\] \\(").find(line)
            if (start != null) {
                flush()
                name = start.groupValues[1]
                label = null
                version = null
                uid = null
                installed = null
                enabled = null
                continue
            }
            if (name == null) continue
            when {
                line.startsWith("versionName=") ->
                    version = line.removePrefix("versionName=").trim().takeIf { it.isNotEmpty() && it != "null" }
                line.startsWith("firstInstallTime=") ->
                    installed = line.removePrefix("firstInstallTime=").trim().takeIf { it.isNotEmpty() }
                line.startsWith("userId=") ->
                    uid = line.removePrefix("userId=").trim().toIntOrNull()
                line.startsWith("User 0:") -> {
                    val value = Regex("enabled=(\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull()
                    if (value != null) enabled = value == 0 || value == 1
                }
                line.startsWith("Application Label:") ->
                    label = line.removePrefix("Application Label:").trim().takeIf { it.isNotEmpty() }
            }
        }
        flush()
        return out.values
            .map { if (it.uid == null && uids.containsKey(it.packageName)) it.copy(uid = uids[it.packageName]) else it }
            .sortedBy { it.packageName }
    }
}

class DeviceExecutor(private val shell: ShellConnection, private val log: (String) -> Unit = {}) {

    fun stateGet(args: Map<String, JsonValue>): ExecutionOutcome {
        if (args.isNotEmpty()) return invalid("state.get takes no arguments")
        // The paired-key ADB shell can close right after an app restart (EOF on the first
        // command); state.get is read-only, so one retry is safe (D70 queued replay).
        var result = shell.exec(STATE_SCRIPT)
        if (result == null) {
            runCatching { Thread.sleep(SHELL_RETRY_MS) }
            result = shell.exec(STATE_SCRIPT)
        }
        if (result == null) return shellUnavailable()
        if (result.exitCode != 0) return failed("shell_exit_${result.exitCode}")
        val s = DeviceParsers.sections(result.output)
        val battery = s["BATTERY"].orEmpty()
        val level = DeviceParsers.batteryLevel(battery)
        val charging = DeviceParsers.charging(battery)
        val storage = DeviceParsers.storageKb(s["STORAGE"].orEmpty())
        val uptime = DeviceParsers.uptimeSec(s["UPTIME"].orEmpty())
        val locked = DeviceParsers.locked(s["WINDOW"].orEmpty())
        val foreground = DeviceParsers.foregroundPackage(s["FOREGROUND"].orEmpty())
        val display = DeviceParsers.displaySize(s["SIZE"].orEmpty())

        val data = LinkedHashMap<String, JsonValue>()
        level?.let { data["battery_percent"] = JsonValue.Num(it.toDouble()) }
        charging?.let { data["charging"] = JsonValue.Bool(it) }
        storage?.let {
            data["storage_free_kb"] = JsonValue.Num(it.second.toDouble())
            data["storage_total_kb"] = JsonValue.Num(it.first.toDouble())
        }
        uptime?.let { data["uptime_sec"] = JsonValue.Num(it.toDouble()) }
        locked?.let { data["locked"] = JsonValue.Bool(it) }
        foreground?.let { data["foreground_pkg"] = JsonValue.Str(it) }
        display?.let {
            data["display"] = JsonValue.Obj(
                linkedMapOf("w" to JsonValue.Num(it.first.toDouble()), "h" to JsonValue.Num(it.second.toDouble())),
            )
        }
        if (level == null && storage == null && foreground == null) {
            log("LDAH_STATE_GET_EMPTY bytes=${result.output.length}")
            return failed("state_unavailable")
        }
        val summary = "battery=${level ?: "?"}% charging=${charging ?: "?"} storage_free_kb=${storage?.second ?: "?"} " +
            "foreground=${foreground ?: "?"} display=${display?.let { "${it.first}x${it.second}" } ?: "?"}"
        log("LDAH_STATE_GET $summary")
        return ExecutionOutcome(ok = true, implementation = IMPL_SHELL, summary = summary, after = data, response = data)
    }

    fun appList(args: Map<String, JsonValue>): ExecutionOutcome {
        if (args.isNotEmpty()) return invalid("app.list takes no arguments")
        val result = shell.exec(APP_LIST_SCRIPT) ?: return shellUnavailable()
        if (result.exitCode != 0) return failed("shell_exit_${result.exitCode}")
        val sections = DeviceParsers.sections(result.output)
        val dumpsys = sections["DUMPSYS"] ?: result.output
        val records = DeviceParsers.packages(dumpsys, DeviceParsers.packageUids(sections["PACKAGES"].orEmpty()))
        if (records.isEmpty()) return failed("app_list_empty")
        val packages = records.map { r ->
            JsonValue.Obj(
                linkedMapOf(
                    "package" to JsonValue.Str(r.packageName),
                    "label" to JsonValue.Str(r.label ?: r.packageName),
                    "version" to (r.version?.let { JsonValue.Str(it) } ?: JsonValue.Null),
                    "uid" to (r.uid?.let { JsonValue.Num(it.toDouble()) } ?: JsonValue.Null),
                    "installed_at" to (r.installedAt?.let { JsonValue.Str(it) } ?: JsonValue.Null),
                    "enabled" to (r.enabled?.let { JsonValue.Bool(it) } ?: JsonValue.Null),
                ),
            )
        }
        val response = linkedMapOf<String, JsonValue>("packages" to JsonValue.Arr(packages))
        val after = linkedMapOf<String, JsonValue>("package_count" to JsonValue.Num(records.size.toDouble()))
        log("LDAH_APP_LIST packages=${records.size} bytes=${result.output.length}")
        return ExecutionOutcome(
            ok = true,
            implementation = IMPL_SHELL,
            summary = "${records.size} packages",
            after = after,
            response = response,
        )
    }

    fun appAction(args: Map<String, JsonValue>): ExecutionOutcome {
        if (args.keys != setOf("package", "action")) {
            return invalid("expected package and action (force-stop | clear-data | enable | disable)")
        }
        val pkg = (args["package"] as? JsonValue.Str)?.value
        val action = (args["action"] as? JsonValue.Str)?.value
        if (pkg == null || !DeviceParsers.PACKAGE_RE.matches(pkg) || action == null || action !in APP_ACTIONS) {
            return invalid("expected package and action (force-stop | clear-data | enable | disable)")
        }
        val command = when (action) {
            "force-stop" -> "am force-stop $pkg"
            "clear-data" -> "pm clear $pkg"
            "enable" -> "pm enable $pkg"
            "disable" -> "pm disable-user --user 0 $pkg"
            else -> return invalid("unsupported action")
        }
        return runShell(
            command,
            linkedMapOf("package" to JsonValue.Str(pkg), "action" to JsonValue.Str(action)),
            "app.action",
        )
    }

    fun permAction(args: Map<String, JsonValue>): ExecutionOutcome {
        if (args.keys != setOf("package", "permission", "action")) {
            return invalid("expected package, permission and action (grant | revoke)")
        }
        val pkg = (args["package"] as? JsonValue.Str)?.value
        val permission = (args["permission"] as? JsonValue.Str)?.value
        val action = (args["action"] as? JsonValue.Str)?.value
        if (pkg == null || !DeviceParsers.PACKAGE_RE.matches(pkg) ||
            permission == null || !DeviceParsers.PERMISSION_RE.matches(permission) ||
            action == null || action !in PERM_ACTIONS
        ) {
            return invalid("expected package, permission and action (grant | revoke)")
        }
        return runShell(
            "pm $action $pkg $permission",
            linkedMapOf(
                "package" to JsonValue.Str(pkg),
                "permission" to JsonValue.Str(permission),
                "action" to JsonValue.Str(action),
            ),
            "perm.action",
        )
    }

    /** D66: destructive `app.uninstall` (D8); the dispatcher already checked the two approval_refs. */
    fun appUninstall(args: Map<String, JsonValue>): ExecutionOutcome {
        if (args.keys != setOf("package")) return invalid("expected package")
        val pkg = (args["package"] as? JsonValue.Str)?.value
        if (pkg == null || !DeviceParsers.PACKAGE_RE.matches(pkg)) return invalid("expected a valid package name")
        return runShell(
            "pm uninstall --user 0 $pkg",
            linkedMapOf("package" to JsonValue.Str(pkg), "action" to JsonValue.Str("uninstall")),
            ACTION_APP_UNINSTALL,
        )
    }

    private fun runShell(command: String, fields: Map<String, JsonValue>, action: String): ExecutionOutcome {
        val result = shell.exec(command) ?: return shellUnavailable()
        val output = result.output.trim()
        val firstLine = output.lines().firstOrNull()?.trim().orEmpty().take(200)
        val failed = result.exitCode != 0 || output.contains("Exception") || output.contains("Error") ||
            output.contains("Failure") || output.contains("Failed") || output.contains("not found")
        val after = LinkedHashMap<String, JsonValue>(fields)
        after["detail"] = JsonValue.Str(firstLine)
        val response = LinkedHashMap<String, JsonValue>(fields)
        response["output"] = JsonValue.Str(firstLine)
        log("LDAH_DEVICE_ACTION action=$action exit=${result.exitCode} failed=$failed")
        return if (failed) {
            ExecutionOutcome(false, "shell_failed", IMPL_SHELL, firstLine, after = after, response = response)
        } else {
            ExecutionOutcome(true, implementation = IMPL_SHELL, summary = firstLine, after = after, response = response)
        }
    }

    private fun shellUnavailable(): ExecutionOutcome =
        ExecutionOutcome(false, "shell_unavailable", IMPL_NONE, "shell connection unavailable")

    private fun failed(code: String): ExecutionOutcome =
        ExecutionOutcome(false, code, IMPL_SHELL, code)

    private fun invalid(expected: String): ExecutionOutcome =
        ExecutionOutcome(false, "invalid_args", IMPL_NONE, "expected $expected")

    companion object {
        const val ACTION_STATE_GET = "state.get"
        const val ACTION_APP_LIST = "app.list"
        const val ACTION_APP_ACTION = "app.action"
        const val ACTION_PERM_ACTION = "perm.action"
        const val ACTION_APP_UNINSTALL = "app.uninstall"
        val APP_ACTIONS = setOf("force-stop", "clear-data", "enable", "disable")
        val PERM_ACTIONS = setOf("grant", "revoke")

        const val IMPL_SHELL = "shell"
        const val IMPL_NONE = "none"
        private const val SHELL_RETRY_MS = 250L

        const val STATE_SCRIPT =
            "echo @@BATTERY; dumpsys battery; " +
                "echo @@STORAGE; df -k /data; " +
                "echo @@UPTIME; cat /proc/uptime; " +
                "echo @@WINDOW; dumpsys window | grep -m 3 -E 'mDreamingLockscreen|isStatusBarKeyguard|mKeyguardShowing'; " +
                "echo @@FOREGROUND; dumpsys activity activities | grep -m 1 -E 'mResumedActivity|topResumedActivity'; " +
                "echo @@SIZE; wm size"

        const val APP_LIST_SCRIPT =
            "echo @@PACKAGES; pm list packages -U; " +
                "echo @@DUMPSYS; dumpsys package packages | grep -E 'Package \\[|versionName=|firstInstallTime=|userId=|User 0:|Application Label'"

        fun handlers(executor: DeviceExecutor): Map<String, CommandHandler> = mapOf(
            ACTION_STATE_GET to CommandHandler { args -> executor.stateGet(args) },
            ACTION_APP_LIST to CommandHandler { args -> executor.appList(args) },
            ACTION_APP_ACTION to CommandHandler { args -> executor.appAction(args) },
            ACTION_PERM_ACTION to CommandHandler { args -> executor.permAction(args) },
            ACTION_APP_UNINSTALL to CommandHandler { args -> executor.appUninstall(args) },
        )
    }
}
