package dev.ldah.harness.settings

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import dev.ldah.harness.HarnessGuardrails
import dev.ldah.harness.campaign.ReleaseRuntime
import dev.ldah.harness.campaign.ReleaseVerdict

/**
 * Harness Settings screen (D22: reachable in every state). Shows the current enrollment and
 * campaign state. D68 B: "Enter release code" - a person at the phone types the 6-digit code
 * shown to the approvers; the harness verifies it against the signed release challenge
 * (hash + expiry) and, on success, runs the release effect set.
 */
class SettingsActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var codeInput: EditText
    private lateinit var submit: Button
    private lateinit var result: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // D37: request POST_NOTIFICATIONS at runtime. The FGS notification is the session indicator.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_POST_NOTIFICATIONS)
        }

        val guard = HarnessGuardrails.init(applicationContext)
        val controller = ReleaseRuntime.ensure(applicationContext)
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(20), dp(24), dp(20), dp(20))
        }
        val title = TextView(this).apply {
            text = "LDAH Settings"
            textSize = 20f
        }
        status = TextView(this).apply {
            text = "enrollment: ${guard.deviceClass.name} · campaign: ${controller.phase.wire}"
            textSize = 14f
            setPadding(0, dp(10), 0, dp(14))
        }
        val releaseLabel = TextView(this).apply {
            text = "Enter release code"
            textSize = 16f
            setPadding(0, dp(4), 0, dp(6))
        }
        codeInput = EditText(this).apply {
            hint = "6-digit release code"
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(6))
            contentDescription = "release_code_input"
            textSize = 18f
            isFocusable = true
            isFocusableInTouchMode = true
        }
        submit = Button(this).apply {
            text = "Submit code"
            contentDescription = "release_code_submit"
            textSize = 16f
            setOnClickListener { onSubmit() }
        }
        result = TextView(this).apply {
            text = "RESULT=idle"
            contentDescription = "release_result"
            textSize = 14f
            setPadding(0, dp(12), 0, 0)
        }
        layout.addView(title)
        layout.addView(status)
        layout.addView(releaseLabel)
        layout.addView(
            codeInput,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        layout.addView(submit)
        layout.addView(result)
        setContentView(layout)
        codeInput.requestFocus()
    }

    private fun onSubmit() {
        val digits = codeInput.text.toString().trim()
        submit.isEnabled = false
        Thread({
            val outcome = runCatching {
                ReleaseRuntime.ensure(applicationContext).submitReleaseCode(digits)
            }.getOrNull()
            runOnUiThread {
                submit.isEnabled = true
                val text = when (outcome?.verdict) {
                    ReleaseVerdict.ACCEPTED -> "released"
                    ReleaseVerdict.WRONG_CODE -> "wrong code (attempt ${outcome.attempts}); still enrolled"
                    ReleaseVerdict.INVALID_CODE -> "wrong code: enter 6 digits; still enrolled"
                    ReleaseVerdict.EXPIRED -> "code expired; still enrolled"
                    ReleaseVerdict.NO_CHALLENGE -> "no release challenge"
                    ReleaseVerdict.ALREADY_RELEASED -> "already released"
                    null -> "release failed"
                }
                result.text = "RESULT=$text"
                codeInput.setText("")
                if (outcome?.verdict == ReleaseVerdict.ACCEPTED) {
                    status.text = "enrollment: UNENROLLED · campaign: released"
                }
                Log.i(TAG, "LDAH_SETTINGS_RELEASE_RESULT $text")
            }
        }, "ldah-release-code").start()
    }

    private companion object {
        const val TAG = "LdahRelease"
        const val REQ_POST_NOTIFICATIONS = 1
    }
}
