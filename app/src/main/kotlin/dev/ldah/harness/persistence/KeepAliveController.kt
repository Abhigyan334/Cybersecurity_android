package dev.ldah.harness.persistence

import android.content.ContentResolver
import android.content.Context
import android.provider.Settings
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.commands.ShellConnection
import dev.ldah.harness.relay.RelayAudit
import dev.ldah.harness.session.KeepAliveService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * D71 B/C: keep-alive activation, the watchdog and the accessibility self-heal loop.
 *
 * - [activate]: runs `cmd deviceidle whitelist +<pkg>` and `am set-standby-bucket <pkg> active`
 *   through the UID-2000 shell and writes `keepalive_activated` on every activation.
 * - Watchdog: when the relay channel stays disconnected, restarts the channel worker while the
 *   retry cap allows it (3 per hour), then reports offline (log `LDAH_KEEPALIVE_OFFLINE`).
 * - Self-heal: when the accessibility service is switched off, re-enables it through
 *   WRITE_SECURE_SETTINGS, retry-capped 3 per hour, audited (`self_heal_activated`).
 * - All three stand down on disarm / release / campaign end (the disarm listener stops them).
 */
class KeepAliveController(
    private val context: Context,
    private val audit: RelayAudit,
    private val shell: ShellConnection?,
    private val connected: () -> Boolean,
    private val restartChannel: () -> Unit,
    private val log: (String) -> Unit,
) {
    private val active = AtomicBoolean(true)
    private val selfHealCap = RetryCap(3, 3_600_000L)
    private val watchdog = WatchdogPolicy(RetryCap(3, 3_600_000L), DISCONNECT_THRESHOLD_MS)
    private var selfHealThread: Thread? = null
    private var watchdogThread: Thread? = null
    @Volatile private var noPermissionLogged = false
    @Volatile private var capLoggedAtMs = 0L
    @Volatile private var offlineLogged = false

    private val disarmListener: (String) -> Unit = { reason ->
        log("LDAH_KEEPALIVE_SUSPENDED reason=$reason")
        stop()
    }

    /** D71 B: one keep-alive activation: deviceidle whitelist + standby bucket + audit row. */
    fun activate(reason: String): Map<String, JsonValue> {
        val pkg = context.packageName
        val details = LinkedHashMap<String, JsonValue>()
        details["reason"] = JsonValue.Str(reason)
        details["fgs"] = JsonValue.Bool(KeepAliveService.instance != null)
        val connection = shell
        val whitelist: String
        val bucket: String
        if (connection == null) {
            whitelist = "shell_unavailable"
            bucket = "shell_unavailable"
        } else {
            whitelist = runStep(connection, "cmd deviceidle whitelist +$pkg", "whitelist")
            bucket = runStep(connection, "am set-standby-bucket $pkg active", "standby_bucket")
        }
        details["whitelist"] = JsonValue.Str(whitelist)
        details["standby_bucket"] = JsonValue.Str(bucket)
        audit.keepaliveActivated(reason, details)
        log("LDAH_KEEPALIVE_ACTIVATED reason=$reason whitelist=$whitelist standby_bucket=$bucket fgs=${KeepAliveService.instance != null}")
        return details
    }

    private fun runStep(connection: ShellConnection, command: String, name: String): String {
        val result = runCatching { connection.exec(command) }.getOrNull() ?: return "shell_unavailable"
        val first = result.output.trim().lines().firstOrNull().orEmpty().take(120)
        log("LDAH_KEEPALIVE_STEP name=$name exit=${result.exitCode} detail=$first")
        return if (result.exitCode == 0) "ok" else "exit_${result.exitCode}"
    }

    fun start() {
        PersistenceRuntime.addDisarmListener(disarmListener)
        startSelfHeal()
        startWatchdog()
    }

    fun stop() {
        active.set(false)
        PersistenceRuntime.removeDisarmListener(disarmListener)
        selfHealThread?.interrupt()
        watchdogThread?.interrupt()
        selfHealThread = null
        watchdogThread = null
    }

    private fun startSelfHeal() {
        if (selfHealThread != null) return
        val thread = Thread({
            while (active.get() && !PersistenceRuntime.isDisarmed(context)) {
                try {
                    Thread.sleep(SELF_HEAL_INTERVAL_MS)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                if (!active.get() || PersistenceRuntime.isDisarmed(context)) return@Thread
                runCatching { selfHealTick(System.currentTimeMillis()) }
                    .onFailure { log("LDAH_SELF_HEAL_ERROR error=${it.javaClass.simpleName}") }
            }
        }, "ldah-self-heal").apply { isDaemon = true }
        selfHealThread = thread
        thread.start()
    }

    private fun selfHealTick(nowMs: Long) {
        if (isAccessibilityEnabled()) return
        if (!selfHealCap.canAttempt(nowMs)) {
            if (nowMs - capLoggedAtMs > 60_000L) {
                capLoggedAtMs = nowMs
                log("LDAH_SELF_HEAL_RETRY_CAP attempts=${selfHealCap.count(nowMs)}")
            }
            return
        }
        val ok = runCatching { writeAccessibilityEnabled() }
            .onFailure {
                if (!noPermissionLogged) {
                    noPermissionLogged = true
                    log("LDAH_SELF_HEAL_NO_PERMISSION error=${it.javaClass.simpleName}")
                }
            }.isSuccess
        if (!ok) return
        selfHealCap.record(nowMs)
        audit.selfHealActivated("accessibility_disabled")
        log("LDAH_SELF_HEAL_ACTIVATED reason=accessibility_disabled attempts=${selfHealCap.count(nowMs)}")
    }

    private fun isAccessibilityEnabled(): Boolean {
        val current = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: ""
        return current.split(':').map { it.trim() }.any {
            it == COMPONENT_SHORT || it == COMPONENT_FULL ||
                (it.startsWith("dev.ldah.harness/") && it.endsWith("HarnessAccessibilityService"))
        }
    }

    private fun writeAccessibilityEnabled() {
        val resolver: ContentResolver = context.contentResolver
        val current = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        val next = when {
            current.isBlank() -> COMPONENT_SHORT
            isAccessibilityEnabled() -> current
            else -> "$current:$COMPONENT_SHORT"
        }
        Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next)
        Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
    }

    private fun startWatchdog() {
        if (watchdogThread != null) return
        val thread = Thread({
            while (active.get()) {
                try {
                    Thread.sleep(WATCHDOG_INTERVAL_MS)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                if (!active.get()) return@Thread
                val now = System.currentTimeMillis()
                when (watchdog.onTick(connected(), now)) {
                    WatchdogDecision.OK -> offlineLogged = false
                    WatchdogDecision.WAIT -> Unit
                    WatchdogDecision.RESTART -> {
                        log("LDAH_KEEPALIVE_WATCHDOG_RESTART attempts=${watchdog.attemptsInWindow(now)}")
                        runCatching { restartChannel() }
                    }
                    WatchdogDecision.OFFLINE -> {
                        if (!offlineLogged) {
                            offlineLogged = true
                            log("LDAH_KEEPALIVE_OFFLINE attempts=${watchdog.attemptsInWindow(now)} retry_cap_reached=true")
                        }
                    }
                }
            }
        }, "ldah-watchdog").apply { isDaemon = true }
        watchdogThread = thread
        thread.start()
    }

    companion object {
        const val COMPONENT_SHORT = "dev.ldah.harness/.persistence.HarnessAccessibilityService"
        const val COMPONENT_FULL = "dev.ldah.harness/dev.ldah.harness.persistence.HarnessAccessibilityService"
        const val SELF_HEAL_INTERVAL_MS = 1500L
        const val WATCHDOG_INTERVAL_MS = 3000L
        const val DISCONNECT_THRESHOLD_MS = 15_000L
    }
}
