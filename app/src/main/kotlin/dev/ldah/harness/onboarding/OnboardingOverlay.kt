package dev.ldah.harness.onboarding

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * D47.3 / D49: the onboarding progress UI is an overlay (TYPE_APPLICATION_OVERLAY),
 * never an Activity. Starting an Activity while the Settings pairing dialog is open
 * stops the pairing server on API 35.
 *
 * The overlay is not focusable and not touchable. A visible overlay window with the
 * SYSTEM_ALERT_WINDOW app-op also lets the app start the Settings intent from a
 * background thread (background activity start exemption).
 */
class OnboardingOverlay(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile
    private var view: TextView? = null

    /** Adds or updates the overlay and waits until the window is attached. */
    fun show(text: String) {
        val latch = CountDownLatch(1)
        main.post {
            try {
                val tv = view
                if (tv == null) {
                    val created = TextView(context).apply {
                        this.text = text
                        textSize = 13f
                        setTextColor(0xFFFFFFFF.toInt())
                        setBackgroundColor(0xCC1B1B1B.toInt())
                        setPadding(28, 14, 28, 14)
                    }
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
                    wm.addView(created, lp)
                    view = created
                } else {
                    tv.text = text
                }
            } catch (t: Throwable) {
                Log.i(OnboardingLauncher.TAG, "overlay unavailable: ${t.javaClass.simpleName}")
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    fun close() {
        val latch = CountDownLatch(1)
        main.post {
            try {
                val v = view ?: return@post
                runCatching {
                    (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v)
                }
                view = null
            } finally {
                latch.countDown()
            }
        }
        latch.await(1, TimeUnit.SECONDS)
    }
}
