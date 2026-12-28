package dev.ldah.harness.onboarding

import android.content.Context
import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import java.io.File

/**
 * D110 (Slice 23): onboarding supervisor states.
 *
 * - DONE: enrolment finished and the shell is durable; supervisor idle.
 * - WAITING: not started, waiting for the D111 preconditions.
 * - CURTAIN: overlay up, walk running.
 * - BACKOFF: last attempt failed; waiting out the backoff (or the 24 h cap).
 */
enum class SupervisorState(val wire: String) {
    DONE("done"),
    WAITING("waiting"),
    CURTAIN("curtain"),
    BACKOFF("backoff"),
    ;

    companion object {
        fun fromWire(value: String?): SupervisorState? = entries.firstOrNull { it.wire == value }
    }
}

/** D110: persisted supervisor state (`files/onboarding/state.json`, survives reboot). */
data class SupervisorRecord(
    val state: SupervisorState = SupervisorState.WAITING,
    val doneAtMs: Long = 0L,
    val consecutiveFailures: Int = 0,
    val nextAttemptAtMs: Long = 0L,
    val attemptTimesMs: List<Long> = emptyList(),
    val lastWaitReason: String? = null,
    val transport: String? = null,
    val transportPort: Int = 0,
    val transportDecided: Boolean = false,
    // D120 (Slice 24): a boot happened while the durable shell was gone; the restore path
    // waits for the first Wi-Fi to bring 5555 back over TLS (no pairing UI, no curtain).
    val restorePending: Boolean = false,
)

/** Pure file store for [SupervisorRecord]. */
class SupervisorStore(private val file: File) {
    fun load(): SupervisorRecord {
        if (!file.isFile) return SupervisorRecord()
        val text = runCatching { file.readText() }.getOrNull() ?: return SupervisorRecord()
        val obj = runCatching { JsonParser.parse(text) as? JsonValue.Obj }.getOrNull() ?: return SupervisorRecord()
        val fields = obj.fields
        val state = SupervisorState.fromWire((fields["state"] as? JsonValue.Str)?.value) ?: SupervisorState.WAITING
        val attempts = (fields["attempts"] as? JsonValue.Arr)?.items
            ?.mapNotNull { (it as? JsonValue.Num)?.value?.toLong() } ?: emptyList()
        return SupervisorRecord(
            state = state,
            doneAtMs = (fields["done_at_ms"] as? JsonValue.Num)?.value?.toLong() ?: 0L,
            consecutiveFailures = (fields["failures"] as? JsonValue.Num)?.value?.toInt() ?: 0,
            nextAttemptAtMs = (fields["next_attempt_ms"] as? JsonValue.Num)?.value?.toLong() ?: 0L,
            attemptTimesMs = attempts.takeLast(32),
            lastWaitReason = (fields["last_wait_reason"] as? JsonValue.Str)?.value,
            transport = (fields["transport"] as? JsonValue.Str)?.value,
            transportPort = (fields["transport_port"] as? JsonValue.Num)?.value?.toInt() ?: 0,
            transportDecided = (fields["transport_decided"] as? JsonValue.Bool)?.value ?: false,
            restorePending = (fields["restore_pending"] as? JsonValue.Bool)?.value ?: false,
        )
    }

    fun save(record: SupervisorRecord) {
        runCatching {
            file.parentFile?.mkdirs()
            val fields = linkedMapOf<String, JsonValue>(
                "state" to JsonValue.Str(record.state.wire),
                "failures" to JsonValue.Num(record.consecutiveFailures.toDouble()),
                "next_attempt_ms" to JsonValue.Num(record.nextAttemptAtMs.toDouble()),
                "attempts" to JsonValue.Arr(record.attemptTimesMs.map { JsonValue.Num(it.toDouble()) }),
                "transport_decided" to JsonValue.Bool(record.transportDecided),
            )
            if (record.doneAtMs > 0) fields["done_at_ms"] = JsonValue.Num(record.doneAtMs.toDouble())
            record.lastWaitReason?.let { fields["last_wait_reason"] = JsonValue.Str(it) }
            record.transport?.let { fields["transport"] = JsonValue.Str(it) }
            if (record.transportPort > 0) fields["transport_port"] = JsonValue.Num(record.transportPort.toDouble())
            if (record.restorePending) fields["restore_pending"] = JsonValue.Bool(true)
            file.writeText(Rfc8785.canonicalize(JsonValue.Obj(fields)))
        }
    }

    companion object {
        fun file(context: Context): File = File(File(context.filesDir, "onboarding"), "state.json")
    }
}

/** D111 (Slice 23): the precondition environment for one evaluation. */
data class OnboardingEnv(
    val provisioned: Boolean = false,
    val unattended: Boolean = false,
    val accessibilityBound: Boolean = false,
    val sessionActive: Boolean = false,
    val onboardingRunning: Boolean = false,
    val wifiConnected: Boolean = false,
    val unlocked: Boolean = false,
    val screenOn: Boolean = false,
)

/**
 * D111/D116 (Slice 23): pure decision policy of the onboarding supervisor.
 *
 * Preconditions (all must hold): provisioned, unattended mode, Accessibility granted and
 * bound, enrolment not DONE, no session active, no onboarding already running, a Wi-Fi
 * network connected, device unlocked, screen on.
 *
 * Retry limits (D116): at most one attempt per 30 min, at most 6 attempts per 24 h,
 * exponential backoff after failures (1, 2, 4, 8, 16, 30 min cap).
 */
object SupervisorPolicy {
    /** D113: the walk must abort and clean up within 90 s. */
    const val WALK_MAX_MS = 90_000L
    /** D112: the curtain has a hard cap of 120 s. */
    const val CURTAIN_MAX_MS = 120_000L
    /** D116: at most one attempt per 30 min. */
    const val ATTEMPT_SPACING_MS = 30 * 60_000L
    /** D116: at most 6 attempts per 24 h. */
    const val MAX_ATTEMPTS_24H = 6
    const val DAY_MS = 24 * 60 * 60_000L
    /** D111: the periodic safety-net job runs every 15 min. */
    const val PERIODIC_JOB_MS = 15 * 60_000L

    /** D116: backoff ladder after failures, in milliseconds (1, 2, 4, 8, 16, 30 min cap). */
    private val BACKOFF_MS = listOf(60_000L, 120_000L, 240_000L, 480_000L, 960_000L, 1_800_000L)

    fun backoffMs(failures: Int): Long = BACKOFF_MS[failures.coerceIn(1, BACKOFF_MS.size) - 1]

    /**
     * D116: both retry rules apply: the 30-minute minimum spacing and the exponential
     * backoff (cap 30 min). The 30-minute floor dominates the lower ladder steps, so the
     * effective spacing after a failed attempt is 30 minutes.
     */
    fun nextAllowedAtMs(lastAttemptMs: Long, failures: Int): Long =
        maxOf(lastAttemptMs + ATTEMPT_SPACING_MS, lastAttemptMs + backoffMs(failures))

    fun attemptsInWindow(attemptTimesMs: List<Long>, nowMs: Long): List<Long> =
        attemptTimesMs.filter { it <= nowMs && nowMs - it < DAY_MS }

    /** D111: returns the first precondition that does not hold, or null when all hold. */
    fun preconditionFailure(env: OnboardingEnv): String? = when {
        !env.provisioned -> "not_provisioned"
        !env.unattended -> "not_unattended"
        env.onboardingRunning -> "already_running"
        env.sessionActive -> "session_active"
        !env.accessibilityBound -> "accessibility_not_bound"
        !env.wifiConnected -> "no_wifi"
        !env.unlocked -> "device_locked"
        !env.screenOn -> "screen_off"
        else -> null
    }

    sealed interface Decision {
        data object Done : Decision
        data class Wait(val reason: String) : Decision
        data class Hold(val reason: String) : Decision
        data class Attempt(val reason: String) : Decision
    }

    fun decide(
        nowMs: Long,
        env: OnboardingEnv,
        record: SupervisorRecord,
        triggerReason: String,
    ): Decision {
        val failure = preconditionFailure(env)
        if (failure != null) return Decision.Wait(failure)
        if (record.state == SupervisorState.DONE) return Decision.Done
        if (attemptsInWindow(record.attemptTimesMs, nowMs).size >= MAX_ATTEMPTS_24H) {
            return Decision.Hold("attempts_24h")
        }
        if (nowMs < record.nextAttemptAtMs) return Decision.Hold("backoff")
        return Decision.Attempt(triggerReason)
    }

    /**
     * D116: record for a failed attempt. Returns the updated record and whether the 24 h
     * cap is now reached (`onboard_backoff` with the count).
     */
    fun afterFailure(
        nowMs: Long,
        record: SupervisorRecord,
        attemptStartMs: Long,
        reason: String,
    ): Pair<SupervisorRecord, Boolean> {
        val failures = record.consecutiveFailures + 1
        val recent = attemptsInWindow(record.attemptTimesMs, nowMs)
        val capped = recent.size >= MAX_ATTEMPTS_24H
        val next = if (capped) {
            val oldest = recent.minOrNull() ?: attemptStartMs
            oldest + DAY_MS
        } else {
            nextAllowedAtMs(attemptStartMs, failures)
        }
        val updated = record.copy(
            state = SupervisorState.BACKOFF,
            consecutiveFailures = failures,
            nextAttemptAtMs = next,
            lastWaitReason = reason,
        )
        return Pair(updated, capped)
    }
}
