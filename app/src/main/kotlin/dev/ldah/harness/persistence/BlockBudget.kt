package dev.ldah.harness.persistence

/** Outcome of one removal attempt (OS uninstall dialog for our package) against the budget. */
data class AttemptOutcome(
    val armedNow: Boolean,
    val block: Boolean,
    val exhausted: Boolean,
    val expiredFirst: Boolean,
    val expiresAtMs: Long?,
)

/**
 * D71 D / D22 §0(b): bounded uninstall-dialog block budget.
 *
 * Each removal attempt opens one budget window of at most [budgetMs] (default 5 minutes) and at
 * most [maxBlocks] blocks. When the window runs out the guard stands down (`block_budget_expired`);
 * when the attempts are used up it stands down (`block_budget_exhausted`). A later removal attempt
 * starts a new bounded window, unless persistence is disarmed.
 */
class BlockBudget(
    val budgetMs: Long = PersistenceConfig.DEFAULT_GUARD_BUDGET_MS,
    val maxBlocks: Int = PersistenceConfig.DEFAULT_GUARD_MAX_BLOCKS,
) {
    var armed: Boolean = false
        private set
    var expiresAtMs: Long = 0L
        private set
    var remaining: Int = 0
        private set
    var blocks: Int = 0
        private set

    fun onAttempt(nowMs: Long): AttemptOutcome {
        var expiredFirst = false
        if (armed && nowMs >= expiresAtMs) {
            // The deadline passed before the timer ran: that window is expired, start a new one.
            armed = false
            remaining = 0
            expiredFirst = true
        }
        if (!armed) {
            armed = true
            expiresAtMs = nowMs + budgetMs
            remaining = maxBlocks
            blocks = 0
            remaining -= 1
            blocks += 1
            val exhaust = remaining <= 0
            if (exhaust) armed = false
            return AttemptOutcome(
                armedNow = true,
                block = true,
                exhausted = exhaust,
                expiredFirst = expiredFirst,
                expiresAtMs = expiresAtMs,
            )
        }
        remaining -= 1
        blocks += 1
        val exhaust = remaining <= 0
        if (exhaust) armed = false
        return AttemptOutcome(
            armedNow = false,
            block = true,
            exhausted = exhaust,
            expiredFirst = false,
            expiresAtMs = expiresAtMs,
        )
    }

    /** Deadline check: true when the armed window has run out (the guard stands down). */
    fun checkDeadline(nowMs: Long): Boolean {
        if (armed && nowMs >= expiresAtMs) {
            armed = false
            remaining = 0
            return true
        }
        return false
    }
}
