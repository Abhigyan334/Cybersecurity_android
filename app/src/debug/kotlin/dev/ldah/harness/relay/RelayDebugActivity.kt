package dev.ldah.harness.relay

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * D55 debug-only entry point for the relay channel. exported=false, not present in release
 * builds. Starts the relay client and stays in the foreground so the process keeps running
 * while the relay channel and tunnel are exercised (CI drives it under `adb root`).
 *
 * D59: also the CI tap target. The screen has one known button (`LDAH_TAP_TARGET`) and a
 * counter label (`TAPS=<n>`); the CI reads the button centre from a uiautomator dump and taps
 * it through the relay input command. The app stays in the foreground, so the relay channel
 * is not backgrounded during the check.
 */
class RelayDebugActivity : Activity() {
    private var taps = 0
    private lateinit var counter: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        RelayRunner.start(applicationContext)

        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val title = TextView(this).apply {
            text = "LDAH relay debug"
            textSize = 20f
        }
        counter = TextView(this).apply {
            text = tapsLabel()
            textSize = 24f
            setPadding(0, dp(16), 0, dp(16))
        }
        val target = Button(this).apply {
            text = TARGET_LABEL
            textSize = 18f
            setOnClickListener {
                taps += 1
                counter.text = tapsLabel()
            }
        }
        layout.addView(title)
        layout.addView(counter)
        layout.addView(target)
        setContentView(layout)
    }

    private fun tapsLabel(): String = "TAPS=$taps"

    companion object {
        const val TARGET_LABEL = "LDAH_TAP_TARGET"
    }
}
