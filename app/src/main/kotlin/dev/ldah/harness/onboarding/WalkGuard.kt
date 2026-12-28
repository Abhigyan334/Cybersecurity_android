package dev.ldah.harness.onboarding

/**
 * D113 (Slice 23): abort checks for the bounded unattended walk.
 *
 * [abortReason] returns null while the walk may continue, else one of the abort reasons
 * (`timeout`, `device_locked`, `left_settings`, `session_active`). The deadline is the
 * walk's hard 90 s bound; the environment check aborts when the device locks or leaves the
 * Settings app mid-walk.
 */
class WalkGuard(
    private val deadlineElapsedMs: Long,
    private val clock: () -> Long,
    private val envAbort: () -> String?,
) {
    fun abortReason(): String? {
        envAbort()?.let { return it }
        if (clock() >= deadlineElapsedMs) return REASON_TIMEOUT
        return null
    }

    companion object {
        const val REASON_TIMEOUT = "timeout"

        /** Unbounded guard for the attended onboarding path (D49/D50 unchanged). */
        val NEVER = WalkGuard(Long.MAX_VALUE, { 0L }, { null })
    }
}
