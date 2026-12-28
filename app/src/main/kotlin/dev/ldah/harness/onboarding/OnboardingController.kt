package dev.ldah.harness.onboarding

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.pairing.PairingAudit
import dev.ldah.harness.pairing.SelfPairer
import kotlinx.coroutines.runBlocking
import java.util.UUID

/**
 * D49 onboarding state machine. Walks Settings through the Accessibility service,
 * pairs the harness with its own device, connects, and verifies uid 2000.
 *
 * Rules:
 * - D47.3: while the Settings pairing dialog is open the harness NEVER starts an
 *   Activity. Progress UI is an overlay; all interaction is Accessibility node
 *   actions or gestures.
 * - D47b: node lookup follows the phrasebook and exact-text rules in [AccessibilityUi].
 * - D50: steps 1-6 each write one `onboarding_step` row (top-level step, step_name,
 *   result). `pairing_attempted` is kept for the Kadb.pair call only. On success the
 *   ledger reads: 6 onboarding_step rows, then pairing_attempted, pairing_succeeded,
 *   shell_verified. A failed step writes its row and stops.
 * - D113 (Slice 23): the same walk runs as one bounded unit for the unattended supervisor:
 *   the progress overlay is optional (the setup curtain replaces it), [guard] aborts the
 *   walk on the 90 s deadline, a lock or leaving Settings, and [verifiedPort] exposes the
 *   connect port that passed the `id` check for D114/D115.
 */
class OnboardingController(
    private val app: Context,
    private val ui: AccessibilityUi,
    private val pb: Phrasebook,
    private val pairer: SelfPairer,
    private val audit: PairingAudit,
    private val overlay: OnboardingOverlay?,
    private val asset: String,
    private val hostName: String,
    private val commandId: String = UUID.randomUUID().toString(),
    private val guard: WalkGuard = WalkGuard.NEVER,
) {
    /** D113: connect port that passed the `id` check in step 6 (0 until then). */
    @Volatile
    var verifiedPort: Int = 0
        private set
    private data class Outcome(
        val ok: Boolean,
        val error: String? = null,
        val detail: String? = null,
        val extras: Map<String, JsonValue> = emptyMap(),
    ) {
        companion object {
            fun ok(detail: String? = null, extras: Map<String, JsonValue> = emptyMap()): Outcome =
                Outcome(ok = true, detail = detail, extras = extras)

            fun fail(error: String, detail: String? = null): Outcome =
                Outcome(ok = false, error = error, detail = detail)
        }
    }

    fun run(): Boolean {
        try {
            if (!step(1, "open_developer_options") { openDeveloperOptions() }) return false
            if (!step(2, "open_wireless_debugging") { openWirelessDebugging() }) return false
            if (!step(3, "enable_wireless_debugging") { enableWirelessDebugging() }) return false
            if (!step(4, "open_pairing_dialog") { openPairingDialog() }) return false
            if (!step(5, "read_pairing_dialog_and_pair") { readAndPair() }) return false
            if (!step(6, "connect_and_verify_shell") { connectAndVerify() }) return false
            if (guard.abortReason() != null) return false
            finalizeSuccess()
            return true
        } catch (t: Throwable) {
            Log.i(TAG, "${OnboardingLauncher.MARKER_FAIL} step=uncaught error=${t.javaClass.simpleName}")
            return false
        } finally {
            overlay?.close()
        }
    }

    /** D113: abort-aware wait: the condition is polled until it holds, the timeout, or an abort. */
    private fun waitFor(timeoutMs: Long, intervalMs: Long, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (guard.abortReason() != null) return false
            if (cond()) return true
            Thread.sleep(intervalMs)
        }
        return guard.abortReason() == null && cond()
    }

    private fun step(n: Int, name: String, block: () -> Outcome): Boolean {
        overlay?.show("LDAH setup: $n/7")
        Log.i(TAG, "LDAH_ONBOARD_STEP n=$n name=$name")
        val preAbort = guard.abortReason()
        val raw = if (preAbort != null) {
            Outcome.fail(preAbort)
        } else {
            try {
                block()
            } catch (t: Throwable) {
                Outcome.fail(t.javaClass.simpleName)
            }
        }
        val postAbort = if (raw.ok) guard.abortReason() else null
        val outcome = if (postAbort != null) Outcome.fail(postAbort) else raw
        val after = LinkedHashMap<String, JsonValue>()
        outcome.detail?.takeIf { it.isNotBlank() }?.let { after["detail"] = JsonValue.Str(it) }
        after.putAll(outcome.extras)
        audit.record(
            eventType = "onboarding_step",
            action = "onboarding.step$n.$name",
            commandId = commandId,
            status = if (outcome.ok) "success" else "failed",
            errorCode = if (outcome.ok) null else outcome.error,
            after = after,
            extraFields = mapOf(
                "step" to JsonValue.Num(n.toDouble()),
                "step_name" to JsonValue.Str(name),
            ),
        )
        if (!outcome.ok) {
            val detail = outcome.detail?.takeIf { it.isNotBlank() }?.let { " detail=$it" } ?: ""
            Log.i(TAG, "${OnboardingLauncher.MARKER_FAIL} step=$n.$name error=${outcome.error}$detail")
        }
        return outcome.ok
    }

    /**
     * Step 1: open Settings developer options via Intent.
     * The overlay window is attached first, so the app has a visible window with the
     * SYSTEM_ALERT_WINDOW app-op and the background launch of Settings is allowed.
     * CLEAR_TASK removes a leftover Settings screen (for example the Wireless debugging
     * screen left open by the probe) so Developer options is the visible screen.
     */
    private fun openDeveloperOptions(): Outcome {
        overlay?.show("LDAH setup: 1/7")
        val base = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            .setPackage(pb.settingsPackage)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val launched = runCatching { app.startActivity(base) }
        if (launched.isFailure && launched.exceptionOrNull() !is android.content.ActivityNotFoundException) {
            runCatching {
                app.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
        val shown = waitFor(20_000, 400) { ui.isDeveloperOptionsScreen() }
        if (!shown) {
            val root = ui.root()
            val preview = root?.let { ui.allTexts(it).take(4).joinToString("|") } ?: ""
            return Outcome.fail(
                "developer_options_not_shown",
                "package=${ui.activePackage()} texts=$preview",
            )
        }
        return Outcome.ok()
    }

    /** Step 2: click "Wireless debugging" (exact text) through its first clickable ancestor. */
    private fun openWirelessDebugging(): Outcome {
        repeat(3) {
            if (guard.abortReason() != null) return Outcome.fail(guard.abortReason() ?: "aborted")
            ui.scrollToTop()
            val node = ui.findExactWithScroll(pb.label(Phrasebook.LABEL_WIRELESS_DEBUGGING), scrolls = 4)
            if (node != null) {
                ui.click(node)
                if (waitFor(6_000, 400) { ui.isWirelessDebuggingScreen() }) return Outcome.ok()
            }
            Thread.sleep(800)
        }
        return Outcome.fail("wireless_debugging_screen_not_shown", "package=${ui.activePackage()}")
    }

    /**
     * Step 3: if the Use-wireless-debugging switch is not checked, click switch_bar and
     * accept the "Allow wireless debugging on this network?" dialog: tick "Always allow
     * on this network", then Allow.
     */
    private fun enableWirelessDebugging(): Outcome {
        if (!waitFor(10_000, 400) { ui.isWirelessDebuggingScreen() }) {
            return Outcome.fail("wireless_debugging_screen_missing")
        }
        if (ui.isWirelessSwitchChecked()) return Outcome.ok(detail = "already_enabled")
        if (!ui.clickSwitchBar()) return Outcome.fail("switch_click_refused")

        val dialog = waitFor(8_000, 350) {
            val root = ui.root()
            root != null && ui.findExact(root, pb.label(Phrasebook.LABEL_ALLOW_DIALOG_TITLE)) != null
        }
        if (dialog) {
            val root = ui.root()
            val always = root?.let { ui.findExact(it, pb.label(Phrasebook.LABEL_ALWAYS_ALLOW)) }
                ?: return Outcome.fail("always_allow_checkbox_missing")
            if (!ui.click(always)) return Outcome.fail("always_allow_click_refused")
            Thread.sleep(500)
            val allowRoot = ui.root()
            val allow = allowRoot?.let { ui.findExact(it, pb.label(Phrasebook.LABEL_ALLOW), includeDesc = false) }
                ?: return Outcome.fail("allow_button_missing")
            if (!ui.click(allow)) return Outcome.fail("allow_click_refused")
        }

        val enabled = waitFor(20_000, 500) {
            val root = ui.root()
            root != null &&
                ui.findExact(root, pb.label(Phrasebook.LABEL_ALLOW_DIALOG_TITLE)) == null &&
                ui.isWirelessDebuggingScreen() &&
                ui.isWirelessSwitchChecked()
        }
        if (!enabled) return Outcome.fail("wireless_switch_not_enabled", "dialog=$dialog")
        return Outcome.ok(detail = if (dialog) "allow_dialog_accepted" else "no_dialog")
    }

    /** Step 4: click "Pair device with pairing code" (exact text; never the QR row). */
    private fun openPairingDialog(): Outcome {
        if (!waitFor(8_000, 400) { ui.isWirelessDebuggingScreen() }) {
            return Outcome.fail("wireless_debugging_screen_missing")
        }
        repeat(3) {
            if (guard.abortReason() != null) return Outcome.fail(guard.abortReason() ?: "aborted")
            val row = ui.findExactWithScroll(pb.label(Phrasebook.LABEL_PAIR_WITH_CODE), scrolls = 4)
            if (row != null) {
                ui.click(row)
                if (waitFor(8_000, 400) { ui.isPairingDialogOpen() }) return Outcome.ok()
            }
            Thread.sleep(600)
        }
        return Outcome.fail("pairing_dialog_not_shown")
    }

    /**
     * Step 5: read the code (id pairing_code, else exact 6-digit regex) and the address
     * (id ip_addr) from the dialog, then hand both to SelfPairer. The pairing host is
     * the address the dialog displays (D47.2), never derived from device interfaces.
     */
    private fun readAndPair(): Outcome {
        var dialog: PairingDialogValues? = null
        val deadline = System.currentTimeMillis() + 12_000
        while (System.currentTimeMillis() < deadline && guard.abortReason() == null) {
            dialog = ui.readPairingDialog()
            if (dialog != null) break
            Thread.sleep(400)
        }
        guard.abortReason()?.let { return Outcome.fail(it) }
        val v = dialog ?: return Outcome.fail("pairing_dialog_values_missing")
        Log.i(TAG, "LDAH_ONBOARD_PAIRING host=${v.host} pairing_port=${v.pairingPort}")
        return try {
            runBlocking { pairer.pair(v.host, v.pairingPort, v.code, asset) }
            Log.i(TAG, "LDAH_ONBOARD_PAIRED name=$hostName")
            Outcome.ok(detail = "host=${v.host} pairing_port=${v.pairingPort}")
        } catch (t: Throwable) {
            val err = t.javaClass.simpleName
            // D50: pairing_attempted is for the Kadb.pair call only.
            audit.record("pairing_attempted", "pairing.pair", commandId, "failed", errorCode = err)
            audit.record("pairing_failed", "pairing.pair", commandId, "failed", errorCode = err)
            Log.i(TAG, "${OnboardingLauncher.MARKER_FAIL} step=pair error=$err")
            Outcome.fail("pair_failed", err)
        }
    }

    /**
     * Step 6: read the connect host:port from the "IP address & Port" summary row on the
     * Wireless debugging screen (PRIMARY), fall back to NsdManager (FALLBACK), connect,
     * and verify the shell is uid 2000.
     */
    private fun connectAndVerify(): Outcome {
        var screenPort: HostPort? = null
        val screenDeadline = System.currentTimeMillis() + 25_000
        while (System.currentTimeMillis() < screenDeadline && screenPort == null && guard.abortReason() == null) {
            if (ui.isWirelessDebuggingScreen()) {
                screenPort = ui.findHostPortOnWirelessScreen()
                if (screenPort == null) ui.scrollForward()
            }
            if (screenPort == null) Thread.sleep(700)
        }

        var port: Int? = screenPort?.port
        var source = if (screenPort != null) "summary_row" else "nsd"
        var lastError = "no_connect_port"
        var uidOk = false
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline && !uidOk && guard.abortReason() == null) {
            if (port == null || port <= 0) {
                port = pairer.connectPort(screenPort?.port)
                source = if (screenPort != null) "summary_row" else "nsd"
            }
            if (port == null || port <= 0) {
                lastError = "no_connect_port"
                Thread.sleep(1000)
                continue
            }
            try {
                val check = pairer.connect(port)
                if (check.verified) {
                    uidOk = true
                    break
                }
                lastError = "unexpected_uid"
                Log.i(TAG, "LDAH_ONBOARD_TRY step=verify error=unexpected_uid")
            } catch (t: Throwable) {
                lastError = t.javaClass.simpleName
                Log.i(TAG, "LDAH_ONBOARD_TRY step=connect error=$lastError")
                // The port can change when the wireless debugging server restarts; re-read the row.
                val fresh = if (ui.isWirelessDebuggingScreen()) ui.findHostPortOnWirelessScreen() else null
                if (fresh != null && fresh.port != port) {
                    port = fresh.port
                    screenPort = fresh
                    source = "summary_row"
                } else if (fresh == null && screenPort == null) {
                    port = null // try NsdManager again on the next pass
                }
            }
            Thread.sleep(1000)
        }

        guard.abortReason()?.let {
            audit.record("shell_verified", "pairing.shell_verify", commandId, "failed", errorCode = it)
            return Outcome.fail(it, "connect_port_source=$source")
        }
        if (!uidOk) {
            audit.record("shell_verified", "pairing.shell_verify", commandId, "failed", errorCode = lastError)
            return Outcome.fail(lastError, "connect_port_source=$source")
        }
        val verifiedPort = port ?: 0
        this.verifiedPort = verifiedPort
        return Outcome.ok(
            detail = "connect_port=$verifiedPort connect_port_source=$source",
            extras = mapOf(
                "uid" to JsonValue.Num(2000.0),
                "connect_port" to JsonValue.Num(verifiedPort.toDouble()),
                "connect_port_source" to JsonValue.Str(source),
            ),
        )
    }

    /**
     * Step 7: write pairing_attempted (the Kadb.pair call from step 5),
     * pairing_succeeded and shell_verified, then log LDAH_ONBOARD_OK.
     *
     * D50: these rows follow the 6 onboarding_step rows so the ledger reads:
     * 6 onboarding_step rows, then pairing_attempted, pairing_succeeded, shell_verified.
     */
    private fun finalizeSuccess() {
        overlay?.show("LDAH setup complete")
        audit.record(
            eventType = "pairing_attempted",
            action = "pairing.pair",
            commandId = commandId,
            status = "success",
        )
        audit.record(
            eventType = "pairing_succeeded",
            action = "pairing.pair",
            commandId = commandId,
            status = "success",
            after = mapOf(
                "host_name" to JsonValue.Str(hostName),
                "paired_device_name" to JsonValue.Str(hostName),
            ),
        )
        audit.record(
            eventType = "shell_verified",
            action = "pairing.shell_verify",
            commandId = commandId,
            status = "success",
            after = mapOf("uid" to JsonValue.Num(2000.0)),
        )
        Log.i(TAG, "${OnboardingLauncher.MARKER_OK} name=$hostName uid=2000")
    }

    private companion object {
        const val TAG = "LdahOnboarding"
    }
}
