package dev.ldah.harness.persistence

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import dev.ldah.harness.HarnessGuardrails
import dev.ldah.harness.enrollment.EnrollmentLoad
import dev.ldah.harness.relay.IsoTimeLocal
import dev.ldah.harness.relay.RelayAudit

/**
 * Accessibility service (C5 item 4 uninstall-dialog scope, D47b/D49 onboarding, D71 D guards).
 *
 * - Exposes the bound service instance to the onboarding state machine (unchanged).
 * - D71 D / D22 §0: acts ONLY on the OS uninstall dialog for the harness package (verified by
 *   the installer package and the dialog label/package text): arms the block budget for at most
 *   the configured duration (default 5 min) and presses Cancel/Back once. Back interception is
 *   scoped to OUR device-admin screen only. Everything else (Settings navigation, the dialer,
 *   reboot/safe mode, the harness Settings screen and release-code entry) is never intercepted.
 * - Audited through the local ledger: `block_budget_armed`, `uninstall_prompt_blocked`,
 *   `block_budget_expired`, `block_budget_exhausted`, `device_admin_back_intercepted`.
 */
class HarnessAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var budget: BlockBudget? = null
    private var budgetGeneration = -1L
    private val expiryCheck = Runnable { onBudgetDeadline() }
    @Volatile
    private var lastBlockAtMs = 0L
    @Volatile
    private var interceptAdminBack = false
    private var auditRef: RelayAudit? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "LDAH_A11Y_CONNECTED")
        // D111 (Slice 23): the service binding completes the `accessibility_bound` precondition.
        runCatching { dev.ldah.harness.onboarding.OnboardingSupervisor.trigger(applicationContext, "accessibility_bound") }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        val cls = event.className?.toString()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            interceptAdminBack = false
        }
        val interesting = pkg in GuardPolicy.UNINSTALL_DIALOG_PACKAGES ||
            (pkg == "com.android.settings" && cls?.contains("DeviceAdminAdd") == true) ||
            (pkg == GuardPolicy.OUR_PACKAGE && cls?.contains("SettingsActivity") == true)
        if (!interesting) return
        val signal = ScreenSignal(pkg, cls, windowTexts())
        if (PersistenceRuntime.isDisarmed(this)) {
            interceptAdminBack = false
            return
        }
        when (GuardPolicy.decide(signal, disarmed = false)) {
            GuardAction.BLOCK_UNINSTALL -> onUninstallPrompt(signal)
            GuardAction.INTERCEPT_ADMIN_BACK -> {
                interceptAdminBack = true
                Log.i(TAG, "LDAH_ADMIN_SCREEN_SEEN component=${GuardPolicy.OUR_ADMIN_RECEIVER}")
            }
            GuardAction.NONE -> interceptAdminBack = false
        }
    }

    private fun onUninstallPrompt(signal: ScreenSignal) {
        if (PersistenceRuntime.isDisarmed(this)) return
        val config = PersistenceRuntime.config(this)
        val now = System.currentTimeMillis()
        // One block per dialog episode: the OS dialog fires several window events before it closes.
        if (now - lastBlockAtMs < PROMPT_DEBOUNCE_MS) return
        lastBlockAtMs = now
        if (budgetGeneration != PersistenceRuntime.configGeneration) {
            val old = budget
            if (old != null && old.armed && now >= old.expiresAtMs) {
                audit().blockBudgetExpired()
                Log.i(TAG, "LDAH_BLOCK_BUDGET_EXPIRED")
            }
            budget = null
            handler.removeCallbacks(expiryCheck)
            budgetGeneration = PersistenceRuntime.configGeneration
        }
        val currentBudget = budget ?: BlockBudget(config.guardBudgetMs, config.guardMaxBlocks).also { budget = it }
        val outcome = currentBudget.onAttempt(now)
        val audit = audit()
        if (outcome.expiredFirst) {
            audit.blockBudgetExpired()
            Log.i(TAG, "LDAH_BLOCK_BUDGET_EXPIRED")
        }
        if (outcome.armedNow) {
            val expiresAt = outcome.expiresAtMs ?: (now + config.guardBudgetMs)
            audit.blockBudgetArmed(IsoTimeLocal.format(expiresAt), config.guardBudgetMs, config.guardMaxBlocks)
            handler.removeCallbacks(expiryCheck)
            handler.postDelayed(expiryCheck, (expiresAt - now).coerceAtLeast(0L) + 100L)
            Log.i(
                TAG,
                "LDAH_BLOCK_BUDGET_ARMED block_expires_at=${IsoTimeLocal.format(expiresAt)} " +
                    "budget_ms=${config.guardBudgetMs} max_blocks=${config.guardMaxBlocks}",
            )
        }
        if (outcome.block) {
            val cancelled = performGlobalAction(GLOBAL_ACTION_BACK)
            audit.uninstallPromptBlocked(GuardPolicy.OUR_LABEL)
            Log.i(
                TAG,
                "LDAH_UNINSTALL_PROMPT_BLOCKED action=back ok=$cancelled dialog_package=${signal.packageName}",
            )
        }
        if (outcome.exhausted) {
            handler.removeCallbacks(expiryCheck)
            audit.blockBudgetExhausted(currentBudget.blocks)
            Log.i(TAG, "LDAH_BLOCK_BUDGET_EXHAUSTED blocks=${currentBudget.blocks}")
        }
    }

    private fun onBudgetDeadline() {
        val currentBudget = budget ?: return
        if (PersistenceRuntime.isDisarmed(this)) return
        if (currentBudget.checkDeadline(System.currentTimeMillis())) {
            audit().blockBudgetExpired()
            Log.i(TAG, "LDAH_BLOCK_BUDGET_EXPIRED")
        }
    }

    /** D71 D: back interception is scoped to OUR device-admin screen only; everything else passes. */
    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event == null) return false
        if (event.keyCode != KeyEvent.KEYCODE_BACK) return false
        if (!interceptAdminBack) return false
        if (PersistenceRuntime.isDisarmed(this)) return false
        if (event.action == KeyEvent.ACTION_DOWN) {
            audit().deviceAdminBackIntercepted()
            Log.i(TAG, "LDAH_DEVICE_ADMIN_BACK_INTERCEPTED component=${GuardPolicy.OUR_ADMIN_RECEIVER}")
        }
        return true
    }

    private fun windowTexts(): List<String> {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return emptyList()
        val out = ArrayList<String>()
        collectTexts(root, out, 0)
        return out
    }

    private fun collectTexts(node: AccessibilityNodeInfo, out: MutableList<String>, depth: Int) {
        if (out.size >= MAX_TEXT_NODES || depth > MAX_TEXT_DEPTH) return
        val text = node.text?.toString()
        if (!text.isNullOrBlank()) out.add(text.trim())
        val desc = node.contentDescription?.toString()
        if (!desc.isNullOrBlank()) out.add(desc.trim())
        for (i in 0 until node.childCount) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            collectTexts(child, out, depth + 1)
            if (out.size >= MAX_TEXT_NODES) return
        }
    }

    private fun audit(): RelayAudit {
        auditRef?.let { return it }
        val guard = HarnessGuardrails.init(applicationContext)
        val record = (guard.enrollment as? EnrollmentLoad.Enrolled)?.record
        val deviceId = record?.deviceId ?: guard.asset
        return RelayAudit(guard.ledger, deviceId, guard.campaignId, guard.hostName).also { auditRef = it }
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        handler.removeCallbacks(expiryCheck)
        budget = null
        lastBlockAtMs = 0L
        interceptAdminBack = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        handler.removeCallbacks(expiryCheck)
        budget = null
        super.onDestroy()
    }

    companion object {
        const val TAG = "LdahAccessibility"
        private const val MAX_TEXT_NODES = 60
        private const val MAX_TEXT_DEPTH = 10
        private const val PROMPT_DEBOUNCE_MS = 2000L

        @Volatile
        var instance: HarnessAccessibilityService? = null
            private set
    }
}
