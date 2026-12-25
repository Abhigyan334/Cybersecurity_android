package dev.ldah.harness.onboarding

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.ldah.harness.HarnessGuardrails
import dev.ldah.harness.pairing.PairingAudit
import dev.ldah.harness.pairing.SelfPairer
import dev.ldah.harness.persistence.HarnessAccessibilityService
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Starts the D49 onboarding run on a worker thread. Called by the debug-only
 * OnboardingDebugActivity (or any in-app trigger). Waits for the bound Accessibility
 * service, then runs the state machine. No Activity is started here.
 *
 * D52: enrollment and ledger come from the startup guardrails (validated enrollment
 * supplies the asset tag and campaign; a broken ledger is recorded before any row).
 */
object OnboardingLauncher {
    const val TAG = "LdahOnboarding"
    const val MARKER_OK = "LDAH_ONBOARD_OK"
    const val MARKER_FAIL = "LDAH_ONBOARD_FAIL"

    private val running = AtomicBoolean(false)

    fun start(context: Context) {
        if (!running.compareAndSet(false, true)) return
        val app = context.applicationContext
        Thread({
            var audit: PairingAudit? = null
            try {
                val guard = HarnessGuardrails.init(app)
                val asset = guard.asset
                val hostName = guard.hostName
                audit = PairingAudit(guard.ledger, asset, hostName, guard.campaignId)

                val service = waitForService(SERVICE_WAIT_MS)
                if (service == null) {
                    audit.record(
                        eventType = "pairing_failed",
                        action = "onboarding.service_wait",
                        commandId = UUID.randomUUID().toString(),
                        status = "failed",
                        errorCode = "accessibility_not_connected",
                    )
                    Log.i(TAG, "$MARKER_FAIL step=accessibility_service error=not_connected")
                    return@Thread
                }

                val phrasebook = Phrasebook.load(app)
                val controller = OnboardingController(
                    app = app,
                    ui = AccessibilityUi(service, phrasebook),
                    pb = phrasebook,
                    pairer = SelfPairer(app),
                    audit = audit,
                    overlay = OnboardingOverlay(app),
                    asset = asset,
                    hostName = hostName,
                )
                controller.run()
            } catch (t: Throwable) {
                Log.i(TAG, "$MARKER_FAIL step=uncaught error=${t.javaClass.simpleName}")
                runCatching {
                    audit?.record(
                        eventType = "pairing_failed",
                        action = "onboarding.uncaught",
                        commandId = UUID.randomUUID().toString(),
                        status = "failed",
                        errorCode = t.javaClass.simpleName,
                    )
                }
            } finally {
                running.set(false)
            }
        }, "ldah-onboarding").start()
    }

    private fun waitForService(timeoutMs: Long): HarnessAccessibilityService? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            HarnessAccessibilityService.instance?.let { return it }
            Thread.sleep(200)
        }
        return HarnessAccessibilityService.instance
    }

    private const val SERVICE_WAIT_MS = 10_000L
}
