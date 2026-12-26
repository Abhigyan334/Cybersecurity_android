package dev.ldah.harness.persistence

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.commands.CommandContext
import dev.ldah.harness.commands.CommandHandler
import dev.ldah.harness.commands.ContextCommandHandler
import dev.ldah.harness.commands.ExecutionOutcome
import dev.ldah.harness.commands.ShellConnection
import dev.ldah.harness.enrollment.EnrollmentStore
import dev.ldah.harness.relay.RelayAudit

/**
 * D71: command handlers for the persistence layer.
 *
 * - `persistence.privileges` (family persistence): `dpm set-active-admin` of
 *   HarnessDeviceAdminReceiver and `pm grant WRITE_SECURE_SETTINGS` through the UID-2000 shell.
 * - `persistence.keepalive` (family persistence): one keep-alive activation.
 * - `persistence.guard` (family persistence): configures the uninstall-dialog block budget
 *   (`budget_ms`, optional `max_blocks`).
 * - `persistence.disarm` (family persistence, D8 destructive `disarm_persistence`, two
 *   approvals): suspends guards, self-heal, keep-alive FGS and the watchdog; enrollment, pairing
 *   and the ADB session stay. Writes the `disarm_persistence` row.
 * - `app.display_mode` (family app_management): visible | hidden via the launcher activity-alias;
 *   writes `launcher_visibility_changed`.
 */
class PersistenceController(
    private val context: Context,
    private val audit: RelayAudit,
    private val shell: ShellConnection?,
    private val keepAlive: () -> Map<String, JsonValue>,
    private val log: (String) -> Unit,
) {
    private val pkg = context.packageName

    fun privileges(args: Map<String, JsonValue>): ExecutionOutcome {
        if (args.isNotEmpty()) return invalid("persistence.privileges takes no arguments")
        val connection = shell ?: return shellUnavailable()
        val component = "$pkg/.persistence.HarnessDeviceAdminReceiver"
        val admin = shellStep(connection, "dpm set-active-admin $component", "device_admin")
        val grant = shellStep(connection, "pm grant $pkg android.permission.WRITE_SECURE_SETTINGS", "write_secure_settings")
        val after = linkedMapOf<String, JsonValue>(
            "device_admin" to JsonValue.Str(admin),
            "write_secure_settings" to JsonValue.Str(grant),
        )
        val ok = admin == "ok" && grant == "ok"
        log("LDAH_PRIVILEGES device_admin=$admin write_secure_settings=$grant")
        return ExecutionOutcome(
            ok = ok,
            errorCode = if (ok) null else "privileges_failed",
            implementation = IMPL_SHELL,
            summary = "device_admin=$admin write_secure_settings=$grant",
            after = after,
            response = after,
        )
    }

    fun keepalive(args: Map<String, JsonValue>): ExecutionOutcome {
        if (args.isNotEmpty()) return invalid("persistence.keepalive takes no arguments")
        if (PersistenceRuntime.isDisarmed(context)) return failed("persistence_disarmed", "persistence is disarmed")
        val details = keepAlive()
        if ((details["result"] as? JsonValue.Str)?.value == "unavailable") {
            return failed("keepalive_unavailable", "keep-alive controller is not running")
        }
        return ExecutionOutcome(
            ok = true,
            implementation = IMPL_SHELL,
            summary = "keepalive activated",
            after = details,
            response = details,
        )
    }

    fun guardConfig(args: Map<String, JsonValue>): ExecutionOutcome {
        if (args.isEmpty() || args.keys.any { it != "budget_ms" && it != "max_blocks" }) {
            return invalid("expected budget_ms and optional max_blocks")
        }
        val budget = (args["budget_ms"] as? JsonValue.Num)?.value
        val maxBlocks = (args["max_blocks"] as? JsonValue.Num)?.value
        if (budget == null || budget % 1.0 != 0.0 ||
            budget < PersistenceConfig.MIN_GUARD_BUDGET_MS || budget > PersistenceConfig.MAX_GUARD_BUDGET_MS
        ) {
            return invalid("budget_ms must be an integer in 500..600000")
        }
        if (maxBlocks != null && (maxBlocks % 1.0 != 0.0 ||
                maxBlocks < PersistenceConfig.MIN_GUARD_MAX_BLOCKS || maxBlocks > PersistenceConfig.MAX_GUARD_MAX_BLOCKS)
        ) {
            return invalid("max_blocks must be an integer in 1..20")
        }
        val config = PersistenceRuntime.updateGuardConfig(context, budget.toLong(), maxBlocks?.toInt())
        val after = linkedMapOf<String, JsonValue>(
            "guard_budget_ms" to JsonValue.Num(config.guardBudgetMs.toDouble()),
            "guard_max_blocks" to JsonValue.Num(config.guardMaxBlocks.toDouble()),
        )
        log("LDAH_GUARD_CONFIG budget_ms=${config.guardBudgetMs} max_blocks=${config.guardMaxBlocks}")
        return ExecutionOutcome(
            ok = true,
            implementation = IMPL_APP,
            summary = "budget_ms=${config.guardBudgetMs} max_blocks=${config.guardMaxBlocks}",
            after = after,
            response = after,
        )
    }

    fun disarm(args: Map<String, JsonValue>, ctx: CommandContext): ExecutionOutcome {
        if (args.isNotEmpty()) return invalid("persistence.disarm takes no arguments")
        if (ctx.approvalRefs.filter { it.isNotEmpty() }.distinct().size < 2) {
            return failed("approval_required", "disarm_persistence requires two distinct approval_refs")
        }
        val enrollmentKept = runCatching { EnrollmentStore.file(context).isFile }.getOrDefault(false)
        audit.disarmPersistence(
            commandId = ctx.commandId,
            signingKeyId = ctx.signingKeyId,
            approvalRefs = ctx.approvalRefs,
            optionsHash = ctx.optionsHash,
        )
        PersistenceRuntime.disarm(context, "disarm_persistence")
        val after = linkedMapOf<String, JsonValue>(
            "reason" to JsonValue.Str("disarm_persistence"),
            "guard" to JsonValue.Str("suspended"),
            "self_heal" to JsonValue.Str("stopped"),
            "keepalive" to JsonValue.Str("stopped"),
            "watchdog" to JsonValue.Str("stopped"),
            "enrollment_kept" to JsonValue.Bool(enrollmentKept),
        )
        log("LDAH_PERSISTENCE_DISARMED enrollment_kept=$enrollmentKept approval_refs=${ctx.approvalRefs.size}")
        return ExecutionOutcome(
            ok = true,
            implementation = IMPL_APP,
            summary = "disarmed",
            after = after,
            response = after,
        )
    }

    /**
     * D71 A: deactivates the harness device admin through DevicePolicyManager.removeActiveAdmin
     * (the admin app may remove its own admin). `dpm remove-active-admin` only works for
     * test-only admins on Android 15, so this is the admin step that lets `pm uninstall` succeed.
     */
    fun adminOff(args: Map<String, JsonValue>): ExecutionOutcome {
        if (args.isNotEmpty()) return invalid("persistence.admin_off takes no arguments")
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        if (dpm == null) return failed("device_admin_failed", "device policy service unavailable")
        val component = ComponentName(pkg, ADMIN_RECEIVER_CLASS)
        val activeBefore = runCatching { dpm.isAdminActive(component) }.getOrDefault(false)
        if (activeBefore) {
            val removed = runCatching { dpm.removeActiveAdmin(component) }
            if (removed.isFailure) {
                return failed(
                    "device_admin_failed",
                    removed.exceptionOrNull()?.javaClass?.simpleName ?: "remove_failed",
                )
            }
            // removeActiveAdmin is asynchronous: give DPM a moment to drop the admin.
            var waited = 0
            while (waited < 20 && runCatching { dpm.isAdminActive(component) }.getOrDefault(true)) {
                runCatching { Thread.sleep(100L) }
                waited += 1
            }
        }
        val activeAfter = runCatching { dpm.isAdminActive(component) }.getOrDefault(true)
        if (activeAfter) return failed("device_admin_failed", "admin still active after removeActiveAdmin")
        val after = linkedMapOf<String, JsonValue>(
            "device_admin" to JsonValue.Str("removed"),
            "was_active" to JsonValue.Bool(activeBefore),
        )
        log("LDAH_ADMIN_OFF was_active=$activeBefore")
        return ExecutionOutcome(
            ok = true,
            implementation = IMPL_APP,
            summary = "device_admin=removed",
            after = after,
            response = after,
        )
    }

    fun displayMode(args: Map<String, JsonValue>, ctx: CommandContext): ExecutionOutcome {
        if (args.keys != setOf("mode")) return invalid("expected mode (visible | hidden)")
        val mode = (args["mode"] as? JsonValue.Str)?.value
        if (mode != "visible" && mode != "hidden") return invalid("expected mode (visible | hidden)")
        val alias = ComponentName(pkg, ALIAS_CLASS)
        val wanted = if (mode == "visible") {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        val pm = context.packageManager
        val set = runCatching { pm.setComponentEnabledSetting(alias, wanted, PackageManager.DONT_KILL_APP) }
        if (set.isFailure) return failed("display_mode_failed", set.exceptionOrNull()?.javaClass?.simpleName ?: "error")
        val state = runCatching { pm.getComponentEnabledSetting(alias) }
            .getOrDefault(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
        val enabled = state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        if (enabled != (mode == "visible")) {
            return failed("display_mode_failed", "launcher alias state is enabled=$enabled after mode=$mode")
        }
        audit.launcherVisibilityChanged(ctx.commandId, ctx.optionsHash, ctx.signingKeyId, mode, enabled)
        val after = linkedMapOf<String, JsonValue>(
            "mode" to JsonValue.Str(mode),
            "enabled" to JsonValue.Bool(enabled),
            "alias" to JsonValue.Str(ALIAS_CLASS),
        )
        log("LDAH_LAUNCHER_VISIBILITY mode=$mode enabled=$enabled")
        return ExecutionOutcome(
            ok = true,
            implementation = IMPL_APP,
            summary = "mode=$mode enabled=$enabled",
            after = after,
            response = after,
        )
    }

    private fun shellStep(connection: ShellConnection, command: String, name: String): String {
        val result = runCatching { connection.exec(command) }.getOrNull() ?: return "shell_unavailable"
        val out = result.output.trim()
        val first = out.lines().firstOrNull()?.trim().orEmpty().take(160)
        val bad = result.exitCode != 0 || out.contains("Error", ignoreCase = true) ||
            out.contains("Failure", ignoreCase = true) || out.contains("Failed", ignoreCase = true) ||
            out.contains("Exception", ignoreCase = true)
        val value = when {
            !bad -> "ok"
            out.contains("already", ignoreCase = true) -> "ok"
            else -> "exit_${result.exitCode}"
        }
        log("LDAH_PERSISTENCE_STEP name=$name exit=${result.exitCode} result=$value detail=$first")
        return value
    }

    private fun shellUnavailable(): ExecutionOutcome =
        ExecutionOutcome(false, "shell_unavailable", "none", "shell connection unavailable")

    private fun failed(code: String, detail: String): ExecutionOutcome =
        ExecutionOutcome(false, code, IMPL_APP, detail)

    private fun invalid(expected: String): ExecutionOutcome =
        ExecutionOutcome(false, "invalid_args", "none", "expected $expected")

    fun persistenceHandlers(): Map<String, CommandHandler> = mapOf(
        ACTION_PRIVILEGES to CommandHandler { args -> privileges(args) },
        ACTION_KEEPALIVE to CommandHandler { args -> keepalive(args) },
        ACTION_GUARD to CommandHandler { args -> guardConfig(args) },
        ACTION_ADMIN_OFF to CommandHandler { args -> adminOff(args) },
    )

    fun persistenceContextHandlers(): Map<String, ContextCommandHandler> = mapOf(
        ACTION_DISARM to ContextCommandHandler { args, ctx -> disarm(args, ctx) },
    )

    fun deviceContextHandlers(): Map<String, ContextCommandHandler> = mapOf(
        ACTION_DISPLAY_MODE to ContextCommandHandler { args, ctx -> displayMode(args, ctx) },
    )

    companion object {
        const val ACTION_PRIVILEGES = "persistence.privileges"
        const val ACTION_KEEPALIVE = "persistence.keepalive"
        const val ACTION_GUARD = "persistence.guard"
        const val ACTION_DISARM = "persistence.disarm"
        const val ACTION_ADMIN_OFF = "persistence.admin_off"
        const val ACTION_DISPLAY_MODE = "app.display_mode"
        const val ADMIN_RECEIVER_CLASS = "dev.ldah.harness.persistence.HarnessDeviceAdminReceiver"
        const val ALIAS_CLASS = "dev.ldah.harness.settings.LauncherAlias"
        const val IMPL_SHELL = "shell"
        const val IMPL_APP = "app"
    }
}
