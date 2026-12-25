package dev.ldah.harness.onboarding

import android.app.Activity
import android.os.Bundle

/**
 * D49 debug-only entry point. exported=false, not present in release builds.
 *
 * Starts onboarding on a worker thread and finishes at once, so the harness never
 * has an Activity in the foreground while the Settings pairing dialog is open (D47.3).
 */
class OnboardingDebugActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        OnboardingLauncher.start(applicationContext)
        finish()
    }
}
