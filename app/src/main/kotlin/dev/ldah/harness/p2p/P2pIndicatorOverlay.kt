package dev.ldah.harness.p2p

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * D83/D86 (Slice 18): the real system-overlay indicator for the P2P armed window
 * (TYPE_APPLICATION_OVERLAY, not focusable, not touchable, so the harness Settings screen and
 * the release-code field stay reachable throughout the window).
 *
 * States: ARMED (no controller; shows the per-arm code once, bound to the initiator) and
 * ACTIVE (a controller seat is connected; shows the seat fingerprint and hides the code).
 * The overlay is removed when the window closes.
 */
class P2pIndicatorOverlay(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var container: LinearLayout? = null

    @Volatile
    private var title: TextView? = null

    @Volatile
    private var codeView: TextView? = null

    @Volatile
    var lastState: String = "OFF"
        private set

    /** Shows or updates the overlay. Returns false when the overlay window could not be added. */
    fun update(state: String, seatText: String, armCode: String?): Boolean {
        val latch = CountDownLatch(1)
        var ok = true
        main.post {
            try {
                val existing = container
                if (existing == null) {
                    val root = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setBackgroundColor(0xDD1B1B1B.toInt())
                        setPadding(28, 14, 28, 14)
                    }
                    val head = TextView(context).apply {
                        setTextColor(0xFFFFFFFF.toInt())
                        textSize = 13f
                    }
                    val code = TextView(context).apply {
                        setTextColor(0xFFFFD54F.toInt())
                        textSize = 18f
                        setPadding(0, 8, 0, 0)
                    }
                    root.addView(head)
                    root.addView(code)
                    @Suppress("DEPRECATION")
                    val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    } else {
                        WindowManager.LayoutParams.TYPE_PHONE
                    }
                    val lp = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        type,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT,
                    ).apply {
                        gravity = Gravity.TOP or Gravity.START
                        x = 16
                        y = 96
                    }
                    val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                    wm.addView(root, lp)
                    container = root
                    title = head
                    codeView = code
                }
                lastState = state
                title?.text = when (state) {
                    "ARMED" -> "LDAH P2P ARMED · bound_to=controller · $seatText"
                    "ACTIVE" -> "LDAH P2P ACTIVE · bound_to=controller · $seatText"
                    else -> "LDAH P2P OFF"
                }
                if (armCode != null && state == "ARMED") {
                    codeView?.text = "ARM CODE $armCode"
                    codeView?.contentDescription = "p2p_arm_code"
                    codeView?.visibility = TextView.VISIBLE
                } else {
                    codeView?.text = ""
                    codeView?.contentDescription = null
                    codeView?.visibility = TextView.GONE
                }
            } catch (t: Throwable) {
                ok = false
                Log.i(P2pRuntime.TAG, "LDAH_INDICATOR_UNAVAILABLE reason=${t.javaClass.simpleName}")
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
        return ok
    }

    fun close() {
        val latch = CountDownLatch(1)
        main.post {
            try {
                val root = container ?: return@post
                runCatching {
                    (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(root)
                }
                container = null
                title = null
                codeView = null
                lastState = "OFF"
            } finally {
                latch.countDown()
            }
        }
        latch.await(1, TimeUnit.SECONDS)
    }
}
