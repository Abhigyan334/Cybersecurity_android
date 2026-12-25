package dev.ldah.harness.pairing

import android.app.Activity
import android.os.Bundle
import android.util.Log

/**
 * D46 debug-only hook. Not exported and not present in release builds.
 * Extras: pair_port (int), pair_code (String). Writes audit rows like any other attempt.
 */
class PairingSpikeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val port = intent.getIntExtra(EXTRA_PORT, -1)
        val code = intent.getStringExtra(EXTRA_CODE).orEmpty()
        Thread({
            try {
                if (port <= 0 || code.isEmpty()) {
                    Log.i(PairingSpike.TAG, "${PairingSpike.MARKER_FAIL} step=extras error=missing_extras")
                } else {
                    PairingSpike.run(applicationContext, port, code)
                }
            } catch (t: Throwable) {
                Log.i(PairingSpike.TAG, "${PairingSpike.MARKER_FAIL} step=uncaught error=${t.javaClass.simpleName}")
            } finally {
                runOnUiThread { finish() }
            }
        }, "ldah-pairing-spike").start()
    }

    private companion object {
        const val EXTRA_PORT = "pair_port"
        const val EXTRA_CODE = "pair_code"
    }
}
