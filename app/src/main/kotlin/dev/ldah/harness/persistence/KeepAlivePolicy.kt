package dev.ldah.harness.persistence

/** D71 B/C: sliding-window retry cap (3 per hour by default). */
class RetryCap(private val maxRetries: Int = 3, private val windowMs: Long = 3_600_000L) {
    private val attempts = ArrayDeque<Long>()

    private fun prune(nowMs: Long) {
        while (attempts.isNotEmpty() && nowMs - attempts.first() >= windowMs) attempts.removeFirst()
    }

    fun count(nowMs: Long): Int {
        prune(nowMs)
        return attempts.size
    }

    fun canAttempt(nowMs: Long): Boolean = count(nowMs) < maxRetries

    fun record(nowMs: Long) {
        prune(nowMs)
        attempts.addLast(nowMs)
    }

    /** Records one retry if the cap allows it. */
    fun tryAcquire(nowMs: Long): Boolean {
        if (!canAttempt(nowMs)) return false
        record(nowMs)
        return true
    }
}

enum class WatchdogDecision { OK, WAIT, RESTART, OFFLINE }

/**
 * D71 B: watchdog policy. When the relay channel is not connected for longer than
 * [disconnectThresholdMs], request a restart while the retry cap allows it (3 per hour);
 * after that report offline (no further restarts in the window).
 */
class WatchdogPolicy(
    private val retries: RetryCap = RetryCap(3, 3_600_000L),
    private val disconnectThresholdMs: Long = 15_000L,
) {
    private var disconnectedSinceMs: Long? = null
    private var gaveUp = false

    fun onTick(connected: Boolean, nowMs: Long): WatchdogDecision {
        if (connected) {
            disconnectedSinceMs = null
            gaveUp = false
            return WatchdogDecision.OK
        }
        if (gaveUp) return WatchdogDecision.OFFLINE
        val since = disconnectedSinceMs
        if (since == null) {
            disconnectedSinceMs = nowMs
            return WatchdogDecision.WAIT
        }
        if (nowMs - since < disconnectThresholdMs) return WatchdogDecision.WAIT
        disconnectedSinceMs = nowMs
        return if (retries.tryAcquire(nowMs)) {
            WatchdogDecision.RESTART
        } else {
            gaveUp = true
            WatchdogDecision.OFFLINE
        }
    }

    fun attemptsInWindow(nowMs: Long): Int = retries.count(nowMs)
}
