package dev.ldah.harness.p2p

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import dev.ldah.harness.devoptions.DeveloperOptions

/**
 * D80/D86 (Slice 17/18): debug-only entry for the P2P armed window. exported=false, not
 * present in release builds. Demoted in Slice 18 to the developer-options gate: it arms only
 * when `files/devoptions/options.json` contains `{"enabled": true}` (debug builds only) and a
 * debug `files/p2p/config.json` exists. The normal path is the harness Settings screen, the
 * real session foreground service and the system-overlay indicator.
 */
class P2pDebugActivity : Activity() {
    private lateinit var indicator: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val armMs = intent?.getLongExtra("arm_ms", 0L) ?: 0L
        val enabled = DeveloperOptions.isEnabled(applicationContext)
        val result = if (enabled) P2pRuntime.armDebug(applicationContext, armMs) else null

        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val title = TextView(this).apply {
            text = "LDAH P2P debug (developer options)"
            textSize = 18f
        }
        indicator = TextView(this).apply {
            text = when (result) {
                is P2pArmResult.Armed -> "LDAH_P2P_INDICATOR state=ARMED bound_to=controller"
                is P2pArmResult.Refused -> "LDAH_P2P_INDICATOR state=OFF reason=${result.code}"
                null -> "LDAH_P2P_INDICATOR state=OFF reason=developer_options_off"
            }
            contentDescription = "p2p_indicator"
            textSize = 16f
            setPadding(0, dp(16), 0, dp(16))
        }
        layout.addView(title)
        layout.addView(indicator)
        setContentView(layout)
    }
}
