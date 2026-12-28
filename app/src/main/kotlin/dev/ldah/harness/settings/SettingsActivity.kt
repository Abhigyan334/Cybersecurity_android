package dev.ldah.harness.settings

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.ldah.harness.HarnessGuardrails
import dev.ldah.harness.campaign.ReleaseRuntime
import dev.ldah.harness.campaign.ReleaseVerdict
import dev.ldah.harness.enrollment.EnrollmentLoad
import dev.ldah.harness.handoff.HandoffExporter
import dev.ldah.harness.handoff.HandoffShare
import dev.ldah.harness.p2p.P2pArmResult
import dev.ldah.harness.p2p.P2pRuntime
import dev.ldah.harness.p2p.PresenceRuntime
import dev.ldah.harness.p2p.PresenceService
import dev.ldah.harness.persistence.HarnessAccessibilityService
import dev.ldah.harness.provisioning.ProvisioningLoad
import dev.ldah.harness.provisioning.ProvisioningMode
import dev.ldah.harness.provisioning.ProvisioningStore
import dev.ldah.harness.relay.RelayAudit
import dev.ldah.harness.seats.SeatEnrollment
import dev.ldah.harness.seats.SeatStore
import dev.ldah.harness.transport.ShellTransportSetting

/**
 * Harness Settings screen (D22: reachable in every state). Shows the current enrollment and
 * campaign state.
 *
 * - D68 B: "Enter release code" - a person at the phone types the 6-digit code; the harness
 *   verifies it against the signed release challenge. Stays reachable while a P2P window is
 *   armed (the indicator overlay is not touchable and not focusable, D83).
 * - D86 (Slice 18): P2P signalling URL (operator-editable, validated, no default) and the P2P
 *   armed window (arm / disarm, shows the per-arm code once while ARMED).
 * - D87 (Slice 18): local seat enrollment without a relay. The operator pastes the browser
 *   public key (base32 + checksum); add/remove go through the existing two-approval mechanism
 *   (two distinct approver ids, the requester cannot approve).
 */
class SettingsActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var codeInput: EditText
    private lateinit var submit: Button
    private lateinit var result: TextView

    private lateinit var urlInput: EditText
    private lateinit var urlSave: Button
    private lateinit var urlResult: TextView

    private lateinit var transportInput: EditText
    private lateinit var transportSave: Button
    private lateinit var transportResult: TextView

    private lateinit var armSecondsInput: EditText
    private lateinit var armSeatInput: EditText
    private lateinit var armButton: Button
    private lateinit var disarmButton: Button
    private lateinit var armResult: TextView
    private lateinit var armCodeView: TextView

    private lateinit var seatKeyInput: EditText
    private lateinit var seatAddButton: Button
    private lateinit var seatRemoveInput: EditText
    private lateinit var seatRemoveButton: Button
    private lateinit var approverInput: EditText
    private lateinit var approveButton: Button
    private lateinit var denyButton: Button
    private lateinit var pendingView: TextView
    private lateinit var seatResult: TextView
    private lateinit var seatList: TextView

    // D122 (Slice 24): hand-off card.
    private lateinit var handoffButton: Button
    private lateinit var handoffResult: TextView
    private var lastHandoffFile: String? = null

    // D125 (Slice 24): receiver first-run card state.
    private var showingFirstRun = false
    private var firstRunPoll: Runnable? = null

    private var lastArmView = ""

    private val main = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refreshArmState()
            main.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_POST_NOTIFICATIONS)
        }

        render()
    }

    /**
     * D125 (Slice 24): on a provisioned install (a receiving device, or a unit built with a
     * provisioning file) the app shows a single first-run card while Accessibility is not
     * bound: one paragraph, a button that opens the system Accessibility settings page, and
     * "Waiting for accessibility". The card disappears when the service binds and is
     * replaced by the normal Settings screen. Absent provisioning keeps the old behaviour.
     */
    private fun render() {
        val provLoad = ProvisioningStore.load(applicationContext)
        if (provLoad is ProvisioningLoad.Valid && HarnessAccessibilityService.instance == null) {
            showFirstRun(provLoad)
        } else {
            showSettings(provLoad)
        }
    }

    private fun showFirstRun(provLoad: ProvisioningLoad.Valid) {
        showingFirstRun = true
        Log.i(SETUP_TAG, "LDAH_FIRST_RUN_CARD shown=1 mode=${provLoad.provisioning.mode.wire}")
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(32), dp(28), dp(32))
        }
        val title = TextView(this).apply {
            text = "Finish setup"
            textSize = 22f
        }
        val card = TextView(this).apply {
            contentDescription = "first_run_card"
            text = "Turn on Accessibility for LDAH\n\nLDAH needs the Accessibility service to finish setup on this device. Open Accessibility settings, select LDAH, and turn it on. This screen changes by itself when LDAH is on."
            textSize = 16f
            setPadding(0, dp(16), 0, dp(16))
        }
        val open = Button(this).apply {
            text = "Open Accessibility settings"
            contentDescription = "first_run_open_accessibility"
            textSize = 14f
            setOnClickListener {
                runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            }
        }
        val waiting = TextView(this).apply {
            text = "Waiting for accessibility"
            contentDescription = "first_run_waiting"
            textSize = 14f
            setPadding(0, dp(16), 0, 0)
        }
        layout.addView(title)
        layout.addView(card)
        layout.addView(open)
        layout.addView(waiting)
        setContentView(layout)
        val poll = object : Runnable {
            override fun run() {
                if (!showingFirstRun) return
                if (HarnessAccessibilityService.instance != null) {
                    Log.i(SETUP_TAG, "LDAH_FIRST_RUN_BOUND")
                    showingFirstRun = false
                    firstRunPoll = null
                    render()
                    return
                }
                main.postDelayed(this, 400L)
            }
        }
        firstRunPoll = poll
        main.postDelayed(poll, 400L)
    }

    private fun showSettings(provLoad: ProvisioningLoad) {
        showingFirstRun = false
        firstRunPoll?.let { main.removeCallbacks(it) }
        firstRunPoll = null
        val guard = HarnessGuardrails.init(applicationContext)
        val controller = ReleaseRuntime.ensure(applicationContext)
        // D105/D111 (Slice 23): opening the harness screen on a provisioned unattended unit also
        // starts the presence service and the onboarding supervisor (foreground FGS start).
        runCatching {
            val prov = ProvisioningStore.load(applicationContext)
            if (prov is ProvisioningLoad.Valid && prov.provisioning.mode == ProvisioningMode.UNATTENDED) {
                PresenceService.start(applicationContext)
            }
        }
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(20), dp(24), dp(20), dp(20))
        }
        fun label(text: String, size: Float = 16f): TextView = TextView(this).apply {
            this.text = text
            textSize = size
            setPadding(0, dp(10), 0, dp(4))
        }
        fun field(desc: String, hint: String, inputType: Int = InputType.TYPE_CLASS_TEXT): EditText =
            EditText(this).apply {
                this.hint = hint
                this.inputType = inputType
                contentDescription = desc
                textSize = 15f
                isFocusable = true
                isFocusableInTouchMode = true
            }
        fun button(desc: String, text: String, onClick: () -> Unit): Button = Button(this).apply {
            this.text = text
            contentDescription = desc
            textSize = 14f
            setOnClickListener { onClick() }
        }

        val title = TextView(this).apply {
            text = "LDAH Settings"
            textSize = 20f
        }
        status = TextView(this).apply {
            text = "enrollment: ${guard.deviceClass.name} · campaign: ${controller.phase.wire}"
            textSize = 14f
            setPadding(0, dp(6), 0, dp(8))
        }

        // ---- D68 B: release code (top of the screen, unchanged) ----
        val releaseLabel = label("Enter release code")
        codeInput = field("release_code_input", "6-digit release code", InputType.TYPE_CLASS_NUMBER).apply {
            filters = arrayOf(InputFilter.LengthFilter(6))
            textSize = 18f
        }
        submit = button("release_code_submit", "Submit code") { onSubmit() }
        result = TextView(this).apply {
            text = "RESULT=idle"
            contentDescription = "release_result"
            textSize = 14f
            setPadding(0, dp(6), 0, 0)
        }

        // ---- D86: P2P signalling URL ----
        val p2pLabel = label("P2P signalling (Slice 18)", 18f)
        val urlLabel = label("Signalling URL (wss://host[:port][/path], or ws://127.0.0.1 for local tests)", 13f)
        urlInput = field("p2p_signalling_url_input", "wss://signal.example/signal")
        urlSave = button("p2p_signalling_url_save", "Save signalling URL") { onSaveUrl() }
        urlResult = TextView(this).apply {
            text = "RESULT=idle"
            contentDescription = "p2p_signalling_url_result"
            textSize = 13f
        }
        // ---- D115 (Slice 23): shell transport for operator-absent onboarding ----
        val transportLabel = label("Onboarding shell transport (unattended: auto | wireless | fixed)", 13f)
        transportInput = field("shell_transport_input", "auto | wireless | fixed")
        transportSave = button("shell_transport_save", "Save shell transport") { onSaveTransport() }
        transportResult = TextView(this).apply {
            text = "RESULT=idle"
            contentDescription = "shell_transport_result"
            textSize = 13f
        }

        // ---- D83/D84: armed window ----
        val armLabel = label("P2P armed window (ends with the session; max 5 minutes)", 13f)
        armSecondsInput = field("p2p_arm_seconds_input", "window seconds (default 60)", InputType.TYPE_CLASS_NUMBER).apply {
            filters = arrayOf(InputFilter.LengthFilter(3))
            setText("60")
        }
        armSeatInput = field("p2p_arm_seat_input", "seat id (only when several seats are enrolled)")
        armButton = button("p2p_arm_button", "Arm P2P window") { onArm() }
        disarmButton = button("p2p_disarm_button", "Disarm") { P2pRuntime.disarm(applicationContext); refreshArmState() }
        armResult = TextView(this).apply {
            text = "RESULT=idle"
            contentDescription = "p2p_arm_result"
            textSize = 13f
        }
        armCodeView = TextView(this).apply {
            text = ""
            contentDescription = "arm_code_text"
            textSize = 18f
            setPadding(0, dp(4), 0, 0)
        }

        // ---- D87: local seat enrollment (two approvals) ----
        val seatsLabel = label("Seats (P2P, enrolled locally with two approvals)", 18f)
        val seatKeyLabel = label("Browser seat public key (base32 + 4-character checksum)", 13f)
        seatKeyInput = field("seat_key_input", "52 base32 chars + 4-char checksum")
        seatAddButton = button("seat_add_request", "Request seat enrollment") { onRequestAdd() }
        val seatRemoveLabel = label("Remove a seat (same two approvals)", 13f)
        seatRemoveInput = field("seat_remove_input", "seat id")
        seatRemoveButton = button("seat_remove_request", "Request seat removal") { onRequestRemove() }
        val approverLabel = label("Pending approval: enter an approver id and decide (two distinct approvers)", 13f)
        approverInput = field("approver_id_input", "approver id")
        approveButton = button("seat_approve_button", "Approve") { onDecide(grant = true) }
        denyButton = button("seat_deny_button", "Deny") { onDecide(grant = false) }
        pendingView = TextView(this).apply {
            text = "PENDING=none"
            contentDescription = "seat_pending"
            textSize = 13f
        }
        seatResult = TextView(this).apply {
            text = "RESULT=idle"
            contentDescription = "seat_result"
            textSize = 13f
        }
        seatList = TextView(this).apply {
            text = "SEATS=none"
            contentDescription = "seat_list"
            textSize = 13f
        }

        // ---- D122 (Slice 24): hand-off card (export the installer, share sheet) ----
        val handoffLabel = label("Hand off to another device", 18f)
        val handoffInfo = TextView(this).apply {
            contentDescription = "handoff_info"
            text = "To install LDAH on another device, share this installer with it. The receiving device keeps this unit's provisioning (inventory and mode) and asks only for Accessibility."
            textSize = 13f
        }
        handoffButton = button("handoff_button", "Hand off to another device") { onHandoff() }
        handoffResult = TextView(this).apply {
            text = "RESULT=idle"
            contentDescription = "handoff_result"
            textSize = 13f
        }

        layout.addView(title)
        layout.addView(status)
        layout.addView(releaseLabel)
        layout.addView(codeInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        layout.addView(submit)
        layout.addView(result)
        layout.addView(p2pLabel)
        layout.addView(urlLabel)
        layout.addView(urlInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        layout.addView(urlSave)
        layout.addView(urlResult)
        layout.addView(transportLabel)
        layout.addView(transportInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        layout.addView(transportSave)
        layout.addView(transportResult)
        layout.addView(handoffLabel)
        layout.addView(handoffInfo)
        layout.addView(handoffButton)
        layout.addView(handoffResult)
        layout.addView(armLabel)
        layout.addView(armSecondsInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        layout.addView(armSeatInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        layout.addView(armButton)
        layout.addView(disarmButton)
        layout.addView(armResult)
        layout.addView(armCodeView)
        layout.addView(seatsLabel)
        layout.addView(seatKeyLabel)
        layout.addView(seatKeyInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        layout.addView(seatAddButton)
        layout.addView(seatRemoveLabel)
        layout.addView(seatRemoveInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        layout.addView(seatRemoveButton)
        layout.addView(approverLabel)
        layout.addView(approverInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        layout.addView(approveButton)
        layout.addView(denyButton)
        layout.addView(pendingView)
        layout.addView(seatResult)
        layout.addView(seatList)

        val scroll = ScrollView(this).apply {
            addView(layout)
            isFillViewport = true
        }
        setContentView(scroll)

        // D104 (Slice 22): a present provisioning file is shown read-only here. An invalid
        // file fails closed with a clear message; absent keeps today's editable field.
        when (provLoad) {
            is ProvisioningLoad.Valid -> {
                val prov = provLoad.provisioning
                urlInput.setText(prov.signallingUrl)
                urlInput.isEnabled = false
                urlSave.isEnabled = false
                urlResult.text = "RESULT=provisioned mode=${prov.mode.wire} inventory=${prov.inventoryId} " +
                    "indicator=${if (prov.indicatorOn) "on" else "off"} (read-only)"
            }
            is ProvisioningLoad.Invalid -> {
                urlInput.setText("")
                urlInput.isEnabled = false
                urlSave.isEnabled = false
                urlResult.text = "RESULT=refused:${provLoad.code} ${provLoad.message}"
            }
            ProvisioningLoad.Absent -> {
                urlInput.setText(HarnessSettingsStore.load(applicationContext).signallingUrl.orEmpty())
            }
        }
        val transportSetting = HarnessSettingsStore.load(applicationContext).shellTransport
        transportInput.setText(transportSetting.wire)
        transportResult.text = "RESULT=shell_transport ${transportSetting.wire}"
        refreshSeats()
        val section = intent?.getStringExtra("section")
        if (section == "p2p") {
            scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        } else if (section == "handoff") {
            scroll.post { scroll.scrollTo(0, handoffLabel.top) }
        }
        codeInput.requestFocus()
        // Keep the soft keyboard hidden when the screen opens: it would cover the P2P fields
        // and the first BACK would only close the keyboard. Tapping a field shows it.
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
    }

    override fun onResume() {
        super.onResume()
        if (showingFirstRun) {
            if (HarnessAccessibilityService.instance != null) {
                showingFirstRun = false
                firstRunPoll?.let { main.removeCallbacks(it) }
                firstRunPoll = null
                Log.i(SETUP_TAG, "LDAH_FIRST_RUN_BOUND")
                render()
            }
            return
        }
        if (this::armCodeView.isInitialized) main.post(ticker)
    }

    override fun onPause() {
        main.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onDestroy() {
        firstRunPoll?.let { main.removeCallbacks(it) }
        firstRunPoll = null
        super.onDestroy()
    }

    /** D122 (Slice 24): export the installer, audit `handoff_offered`, open the share sheet. */
    private fun onHandoff() {
        handoffResult.text = "RESULT=exporting"
        Thread({
            val exported = runCatching { HandoffExporter.export(applicationContext) }.getOrNull()
            if (exported == null) {
                Log.i(HANDOFF_TAG, "LDAH_HANDOFF_EXPORT ok=false")
                runOnUiThread { handoffResult.text = "RESULT=refused:export_failed" }
                return@Thread
            }
            runCatching {
                audit().handoffOffered(exported.fileName, exported.label, exported.sha256, exported.bytes)
            }
            Log.i(
                HANDOFF_TAG,
                "LDAH_HANDOFF_OFFERED file=${exported.fileName} bytes=${exported.bytes} sha256=${exported.sha256}",
            )
            runOnUiThread {
                handoffResult.text =
                    "RESULT=offered file=${exported.fileName} bytes=${exported.bytes} sha256=${exported.sha256}"
                lastHandoffFile = exported.fileName
                val chooser = HandoffShare.chooser(this, exported)
                runCatching { startActivityForResult(chooser, REQ_HANDOFF) }.onFailure {
                    runCatching { audit().handoffShared(exported.fileName, "launch_failed") }
                    Log.i(HANDOFF_TAG, "LDAH_HANDOFF_SHARED file=${exported.fileName} result=launch_failed")
                    handoffResult.text = "RESULT=refused:chooser_unavailable"
                }
            }
        }, "ldah-handoff").start()
    }

    /** D122: the share chooser returned; audit `handoff_shared`. */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_HANDOFF) return
        val outcome = if (resultCode == RESULT_OK) "ok" else "cancelled"
        val file = lastHandoffFile
        runCatching { audit().handoffShared(file, outcome) }
        Log.i(HANDOFF_TAG, "LDAH_HANDOFF_SHARED file=${file ?: "none"} result=$outcome code=$resultCode")
        if (this::handoffResult.isInitialized) {
            handoffResult.text = "RESULT=shared_result=$outcome file=${file ?: "none"}"
        }
    }

    private fun audit(): RelayAudit {
        val guard = HarnessGuardrails.init(applicationContext)
        val deviceId = (guard.enrollment as? EnrollmentLoad.Enrolled)?.record?.deviceId
        return RelayAudit(guard.ledger, deviceId, guard.campaignId, guard.hostName)
    }

    private fun refreshArmState() {
        val state = P2pRuntime.state
        val code = P2pRuntime.armCodeDisplay
        val armView = when {
            state == "ARMED" && code != null -> code
            state == "ARMED" -> "UNATTENDED window open: no arm code (presence ${PresenceRuntime.presenceState})"
            state == "ACTIVE" -> "ARMED WINDOW ACTIVE: seat ${P2pRuntime.seatId ?: ""}"
            else -> ""
        }
        if (armView != lastArmView) {
            lastArmView = armView
            armCodeView.text = armView
        }
        if (state == "OFF" && armResult.text.startsWith("RESULT=armed")) {
            armResult.text = "RESULT=window closed"
            refreshSeats()
        }
    }

    private fun refreshSeats() {
        val seats = SeatStore(SeatStore.file(applicationContext)).load()
        seatList.text = if (seats.isEmpty()) "SEATS=none" else
            "SEATS=" + seats.joinToString("; ") { "${it.seatId}:${it.status}:${it.checksum}" }
        val enrollment = SeatEnrollment(
            store = SeatStore(SeatStore.file(applicationContext)),
            pendingFile = SeatStore.pendingFile(applicationContext),
            audit = androidxAudit(),
        )
        val pending = enrollment.loadPending()
        pendingView.text = if (pending == null) "PENDING=none" else
            "PENDING=${pending.action} seat=${pending.seatId} fp=${pending.keyFingerprint ?: ""} " +
                "checksum=${pending.keyChecksum ?: ""} approvals=${pending.approvers.size}/2 id=${pending.approvalId}"
    }

    private fun androidxAudit(): RelayAudit {
        val guard = HarnessGuardrails.init(applicationContext)
        return RelayAudit(guard.ledger, null, guard.campaignId, guard.hostName)
    }

    private fun enrollment(): SeatEnrollment = SeatEnrollment(
        store = SeatStore(SeatStore.file(applicationContext)),
        pendingFile = SeatStore.pendingFile(applicationContext),
        audit = androidxAudit(),
    )

    private fun onSaveUrl() {
        val currentTransport = HarnessSettingsStore.load(applicationContext).shellTransport
        val raw = urlInput.text.toString()
        when (val check = SignallingUrl.validate(raw)) {
            is SignallingUrlCheck.Empty -> {
                HarnessSettingsStore(HarnessSettingsStore.file(applicationContext)).save(HarnessSettings(null, currentTransport))
                urlInput.setText("")
                urlResult.text = "RESULT=cleared"
            }
            is SignallingUrlCheck.Invalid -> {
                urlResult.text = "RESULT=refused:${check.code}"
                Log.i(TAG, "LDAH_P2P_URL_REJECTED reason=${check.code}")
            }
            is SignallingUrlCheck.Valid -> {
                HarnessSettingsStore(HarnessSettingsStore.file(applicationContext)).save(HarnessSettings(check.url, currentTransport))
                urlInput.setText(check.url)
                urlResult.text = "RESULT=saved"
                Log.i(TAG, "LDAH_P2P_URL_SAVED scheme=${check.url.substringBefore("://")}")
            }
        }
    }

    /** D115 (Slice 23): stores `shell_transport = auto | wireless | fixed` (default auto). */
    private fun onSaveTransport() {
        val raw = transportInput.text.toString().trim().lowercase()
        val setting = ShellTransportSetting.fromWire(raw)
        if (setting == null) {
            transportResult.text = "RESULT=refused:shell_transport"
            Log.i(TAG, "LDAH_SHELL_TRANSPORT_SETTING_REJECTED")
            return
        }
        val currentUrl = HarnessSettingsStore.load(applicationContext).signallingUrl
        HarnessSettingsStore(HarnessSettingsStore.file(applicationContext)).save(HarnessSettings(currentUrl, setting))
        transportInput.setText(setting.wire)
        transportResult.text = "RESULT=shell_transport ${setting.wire}"
        Log.i(TAG, "LDAH_SHELL_TRANSPORT_SETTING value=${setting.wire}")
    }

    private fun onArm() {
        val seconds = armSecondsInput.text.toString().trim().toIntOrNull()
        val ms = when {
            seconds == null -> P2pRuntime.DEFAULT_ARM_MS
            seconds < 5 -> 5_000L
            seconds > 300 -> 300_000L
            else -> seconds * 1000L
        }
        val seatId = armSeatInput.text.toString().trim().takeIf { it.isNotEmpty() }
        armResult.text = "RESULT=arming"
        Thread({
            val outcome = runCatching { P2pRuntime.arm(applicationContext, ms, seatId) }.getOrNull()
            runOnUiThread {
                armResult.text = when (outcome) {
                    is P2pArmResult.Armed -> "RESULT=armed seat=${outcome.seatId}"
                    is P2pArmResult.Refused -> "RESULT=refused:${outcome.code} ${outcome.message}"
                    null -> "RESULT=refused:arm_failed"
                }
                refreshArmState()
            }
        }, "ldah-p2p-arm").start()
    }

    private fun onRequestAdd() {
        val key = seatKeyInput.text.toString()
        seatResult.text = "RESULT=pending"
        Thread({
            val outcome = runCatching { enrollment().requestAdd(key) }.getOrNull()
            runOnUiThread {
                seatResult.text = when (outcome) {
                    is SeatEnrollment.RequestResult.Pending ->
                        "RESULT=approval_requested id=${outcome.pending.approvalId} seat=${outcome.pending.seatId} " +
                            "checksum=${outcome.pending.keyChecksum} fp=${outcome.pending.keyFingerprint ?: ""}"
                    is SeatEnrollment.RequestResult.Rejected ->
                        "RESULT=refused:${outcome.code} ${outcome.message}"
                    null -> "RESULT=refused:request_failed"
                }
                // The key is no longer needed in the field once the request is accepted.
                if (outcome is SeatEnrollment.RequestResult.Pending) seatKeyInput.setText("")
                refreshSeats()
            }
        }, "ldah-seat-request").start()
    }

    private fun onRequestRemove() {
        val seatId = seatRemoveInput.text.toString()
        seatResult.text = "RESULT=pending"
        Thread({
            val outcome = runCatching { enrollment().requestRemove(seatId) }.getOrNull()
            runOnUiThread {
                seatResult.text = when (outcome) {
                    is SeatEnrollment.RequestResult.Pending ->
                        "RESULT=approval_requested id=${outcome.pending.approvalId} seat=${outcome.pending.seatId}"
                    is SeatEnrollment.RequestResult.Rejected ->
                        "RESULT=refused:${outcome.code} ${outcome.message}"
                    null -> "RESULT=refused:request_failed"
                }
                if (outcome is SeatEnrollment.RequestResult.Pending) seatRemoveInput.setText("")
                refreshSeats()
            }
        }, "ldah-seat-remove").start()
    }

    private fun onDecide(grant: Boolean) {
        val approver = approverInput.text.toString()
        seatResult.text = "RESULT=pending"
        Thread({
            val outcome = runCatching { enrollment().decide(approver, grant) }.getOrNull()
            runOnUiThread {
                seatResult.text = when (outcome) {
                    is SeatEnrollment.DecideResult.AwaitingSecond -> "RESULT=approved_1_of_2 by=${outcome.approverId}"
                    is SeatEnrollment.DecideResult.Enrolled -> "RESULT=seat_enrolled seat=${outcome.seatId}"
                    is SeatEnrollment.DecideResult.Revoked -> "RESULT=seat_revoked seat=${outcome.seatId}"
                    is SeatEnrollment.DecideResult.Denied -> "RESULT=denied by=${outcome.approverId}"
                    is SeatEnrollment.DecideResult.Rejected -> "RESULT=refused:${outcome.code} ${outcome.message}"
                    null -> "RESULT=refused:decision_failed"
                }
                refreshSeats()
            }
        }, "ldah-seat-decide").start()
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
        const val SETUP_TAG = "LdahSetup"
        const val HANDOFF_TAG = "LdahHandoff"
        const val REQ_POST_NOTIFICATIONS = 1
        const val REQ_HANDOFF = 2
    }
}
