package dev.ldah.harness.relay

import android.app.Activity
import android.os.Bundle

/**
 * D55 debug-only entry point for the relay channel. exported=false, not present in release
 * builds. Starts the relay client and stays in the foreground so the process keeps running
 * while the relay channel and tunnel are exercised (CI drives it under `adb root`).
 */
class RelayDebugActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RelayRunner.start(applicationContext)
    }
}
