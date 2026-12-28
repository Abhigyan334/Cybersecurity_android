package dev.ldah.harness.onboarding

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import dev.ldah.harness.R
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * D112 (Slice 23): the setup curtain.
 *
 * A full-screen TYPE_APPLICATION_OVERLAY that consumes touches (no pass-through) and shows
 * a platform-neutral maintenance card: title "System update", body "Installing system
 * update… Do not turn off your device" and an indeterminate progress bar. It never shows
 * the harness name, package name or lab vocabulary. It is not focusable, so the Accessibility
 * service still sees the Settings screen underneath.
 *
 * - Raised only when the walk actually starts (not while waiting).
 * - Hard 120 s cap: a watchdog lowers it; the window lives in the process, so it cannot
 *   outlive the process.
 * - Lowered by the supervisor within 1 s of the walk ending.
 */
class SetupCurtain(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var view: View? = null

    @Volatile
    var raisedAtElapsedMs: Long = 0L
        private set

    @Volatile
    var loweredAtElapsedMs: Long = 0L
        private set

    private val watchdog = Runnable {
        Log.i(OnboardingSupervisor.TAG, "LDAH_ONBOARD_CURTAIN_WATCHDOG cap_ms=${SupervisorPolicy.CURTAIN_MAX_MS}")
        lower()
    }

    val isUp: Boolean get() = view != null

    fun raise(): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        main.post {
            try {
                if (view == null) {
                    val title = context.getString(R.string.sys_update_title)
                    val overlay = buildView(
                        title,
                        context.getString(R.string.sys_update_body),
                        context.getString(R.string.sys_update_progress),
                    )
                    overlay.setOnTouchListener { _, _ -> true }
                    overlay.isClickable = true
                    @Suppress("DEPRECATION")
                    val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    } else {
                        WindowManager.LayoutParams.TYPE_PHONE
                    }
                    val lp = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.MATCH_PARENT,
                        type,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        PixelFormat.OPAQUE,
                    ).apply {
                        gravity = Gravity.CENTER
                        setTitle(title)
                    }
                    (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(overlay, lp)
                    view = overlay
                    raisedAtElapsedMs = SystemClock.elapsedRealtime()
                    loweredAtElapsedMs = 0L
                    main.postDelayed(watchdog, SupervisorPolicy.CURTAIN_MAX_MS)
                    ok = true
                } else {
                    ok = true
                }
            } catch (t: Throwable) {
                Log.i(OnboardingSupervisor.TAG, "LDAH_ONBOARD_CURTAIN_FAIL error=${t.javaClass.simpleName}")
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
        return ok
    }

    fun lower() {
        val latch = CountDownLatch(1)
        main.post {
            try {
                main.removeCallbacks(watchdog)
                val v = view
                if (v != null) {
                    runCatching {
                        (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v)
                    }
                    view = null
                    if (loweredAtElapsedMs == 0L) loweredAtElapsedMs = SystemClock.elapsedRealtime()
                }
            } finally {
                latch.countDown()
            }
        }
        latch.await(1, TimeUnit.SECONDS)
    }

    private fun buildView(title: String, body: String, progressDescription: String): View {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(32), dp(32), dp(32))
        }
        card.addView(
            TextView(context).apply {
                text = title
                textSize = 22f
                setTextColor(0xFFFFFFFF.toInt())
                gravity = Gravity.CENTER
            },
        )
        card.addView(
            ProgressBar(context).apply {
                isIndeterminate = true
                contentDescription = progressDescription
            },
            LinearLayout.LayoutParams(dp(220), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(24)
                bottomMargin = dp(24)
                gravity = Gravity.CENTER_HORIZONTAL
            },
        )
        card.addView(
            TextView(context).apply {
                text = body
                textSize = 15f
                setTextColor(0xFFD0D6DC.toInt())
                gravity = Gravity.CENTER
            },
        )
        return FrameLayout(context).apply {
            setBackgroundColor(0xFF101418.toInt())
            addView(
                card,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
        }
    }
}
