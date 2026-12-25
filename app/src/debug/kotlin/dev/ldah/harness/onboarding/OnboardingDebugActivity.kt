package dev.ldah.harness.onboarding

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper

/**
 * D49 debug-only entry point. exported=false, not present in release builds.
 *
 * Starts onboarding on a worker thread. The activity stays in the foreground for a
 * few seconds so step 1 (opening the Settings developer options Intent) is a
 * foreground activity start, then finishes well before the pairing dialog opens
 * (D47.3: no Activity is started while that dialog is open).
 */
class OnboardingDebugActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        OnboardingLauncher.start(applicationContext)
        Handler(Looper.getMainLooper()).postDelayed({ finish() }, STAY_MS)
    }

    private companion object {
        const val STAY_MS = 3_000L
    }
}
