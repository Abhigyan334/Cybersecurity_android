package dev.ldah.harness.persistence

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * Accessibility service (C5 item 4 uninstall-dialog scope, D47b/D49 onboarding).
 *
 * Exposes the bound service instance to the onboarding state machine, which drives
 * Settings node actions and gestures. No Activity is started while the Settings
 * pairing dialog is open (D47.3).
 */
class HarnessAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "LDAH_A11Y_CONNECTED")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        const val TAG = "LdahAccessibility"

        @Volatile
        var instance: HarnessAccessibilityService? = null
            private set
    }
}
