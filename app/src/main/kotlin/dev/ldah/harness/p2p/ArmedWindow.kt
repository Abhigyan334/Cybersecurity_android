package dev.ldah.harness.p2p

/** D80/D83: audit hooks for the armed window. Implemented by the P2P transport. */
interface ArmedWindowAudit {
    fun p2pArmOpened(deadlineMs: Long, budgetMs: Long, initiator: String)
    fun p2pArmClosed(reason: String, initiator: String, sessionWasOpen: Boolean)
}

/**
 * D80/D83/D85: bounded reachability. The harness joins a P2P room only while an armed window
 * is open.
 *
 * - Opened explicitly, bounded by the D22 block budget: max 5 minutes ([MAX_WINDOW_MS]).
 * - D83: the window means "reachable now" and ends with the session: a successful bind
 *   [consume]s the arm, and a session end closes the window (`session_ended`). A new session
 *   needs a new window and a new arm code. No renewal, no rejoin.
 * - D85: a successful bind consumes the arm; max [MAX_FAILED_KNOCKS] failed knocks close the
 *   window early (`knock_flood`).
 * - There is no renewal: a fresh [open] after [close] needs a fresh indicator and a fresh
 *   arm code.
 * - The window auto-closes at its deadline (via [checkExpiry]); the caller ends any open
 *   session and closes the signalling socket with it.
 * - Audits `p2p_arm_opened` and `p2p_arm_closed`.
 */
class ArmedWindow(
    private val clock: () -> Long,
    private val audit: ArmedWindowAudit,
    val maxWindowMs: Long = MAX_WINDOW_MS,
) {
    @Volatile
    private var open: Boolean = false

    @Volatile
    private var consumed: Boolean = false

    @Volatile
    private var deadline: Long = 0

    @Volatile
    private var budget: Long = 0

    @Volatile
    private var initiatorValue: String = ""

    val isOpen: Boolean get() = open
    val isConsumed: Boolean get() = consumed
    val deadlineMs: Long get() = deadline
    val budgetMs: Long get() = budget
    val initiator: String get() = initiatorValue

    /** Opens the window for [requestedMs] (clamped to [maxWindowMs]), bound to [initiator]. Returns the deadline. */
    @Synchronized
    fun open(initiator: String, requestedMs: Long): Long {
        require(!open) { "p2p armed window is already open" }
        val bounded = requestedMs.coerceIn(MIN_WINDOW_MS, maxWindowMs)
        val now = clock()
        open = true
        consumed = false
        deadline = now + bounded
        budget = bounded
        initiatorValue = initiator
        audit.p2pArmOpened(deadline, bounded, initiator)
        return deadline
    }

    /** D85: a successful bind consumes the arm. Returns true only for the first consume of this window. */
    @Synchronized
    fun consume(): Boolean {
        if (!open || consumed) return false
        consumed = true
        return true
    }

    /** Closes the window if it is open. Returns true when this call closed it. */
    @Synchronized
    fun close(reason: String, sessionWasOpen: Boolean = false): Boolean {
        if (!open) return false
        open = false
        audit.p2pArmClosed(reason, initiatorValue, sessionWasOpen)
        return true
    }

    /** Auto-closes at the deadline. Returns true when this call closed the window. */
    @Synchronized
    fun checkExpiry(sessionWasOpen: Boolean = false): Boolean {
        if (!open) return false
        if (clock() < deadline) return false
        open = false
        audit.p2pArmClosed(REASON_WINDOW_EXPIRED, initiatorValue, sessionWasOpen)
        return true
    }

    /** Milliseconds left, or 0 when closed/expired. */
    fun remainingMs(): Long = if (!open) 0 else (deadline - clock()).coerceAtLeast(0)

    companion object {
        /** D22 block budget: 5 minutes maximum. */
        const val MAX_WINDOW_MS: Long = 5 * 60 * 1000L
        const val MIN_WINDOW_MS: Long = 1_000L
        const val REASON_WINDOW_EXPIRED = "window_expired"
        const val REASON_SESSION_ENDED = "session_ended"
        const val REASON_KNOCK_FLOOD = "knock_flood"
        const val REASON_DISARMED = "disarmed"
        /** D85: max failed knocks per window, then the window closes early. */
        const val MAX_FAILED_KNOCKS = 5
    }
}
