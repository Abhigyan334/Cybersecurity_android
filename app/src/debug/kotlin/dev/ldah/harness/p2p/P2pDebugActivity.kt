package dev.ldah.harness.p2p

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import dev.ldah.harness.transport.P2pRuntime

/**
 * D80 (Slice 17): debug-only entry for the P2P armed window. exported=false, not present in
 * release builds. Started by the CI `p2p-control` job under `adb root`:
 *
 *     am start -n dev.ldah.harness/.p2p.P2pDebugActivity --el arm_ms 15000
 *
 * The screen is the on-device indicator for the armed window: it stays in the foreground and
 * shows that the window is up and bound to the initiator (the controller). The transport is
 * debug-only and reads `files/p2p/config.json`; without that file nothing starts.
 */
class P2pDebugActivity : Activity() {
    private lateinit var indicator: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val armMs = intent?.getLongExtra("arm_ms", 0L) ?: 0L
        val armed = P2pRuntime.arm(applicationContext, armMs)

        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val title = TextView(this).apply {
            text = "LDAH P2P debug"
            textSize = 20f
        }
        indicator = TextView(this).apply {
            text = if (armed) "LDAH_P2P_INDICATOR state=ARMED bound_to=controller" else "LDAH_P2P_INDICATOR state=OFF"
            contentDescription = "p2p_indicator"
            textSize = 18f
            setPadding(0, dp(16), 0, dp(16))
        }
        layout.addView(title)
        layout.addView(indicator)
        setContentView(layout)
    }
}
