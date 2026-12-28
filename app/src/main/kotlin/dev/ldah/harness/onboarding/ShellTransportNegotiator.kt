package dev.ldah.harness.onboarding

import android.content.Context
import com.flyfishxu.kadb.Kadb
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.commands.ShellResult
import dev.ldah.harness.pairing.SelfPairer
import dev.ldah.harness.transport.ShellTransportRuntime
import dev.ldah.harness.transport.ShellTransportSetting
import java.util.concurrent.atomic.AtomicReference

/** D115 (Slice 23): both experiments' results and the chosen durable shell transport. */
data class TransportReport(
    val setting: String,
    val chosen: String,
    val port: Int,
    val aExisting: Boolean?,
    val aFresh: Boolean?,
    val bFixedWorks: Boolean?,
    val bRequest: String?,
    val bWifiOff: Boolean?,
    val wifiRestoreOk: Boolean?,
    val fixedReverted: Boolean?,
) {
    fun toAuditMap(): Map<String, JsonValue> {
        val map = LinkedHashMap<String, JsonValue>()
        map["transport_setting"] = JsonValue.Str(setting)
        map["transport_request"] = JsonValue.Str(bRequest ?: "none")
        aExisting?.let { map["a_existing"] = JsonValue.Bool(it) }
        aFresh?.let { map["a_fresh"] = JsonValue.Bool(it) }
        bFixedWorks?.let { map["b_fixed"] = JsonValue.Bool(it) }
        bWifiOff?.let { map["b_wifi_off"] = JsonValue.Bool(it) }
        wifiRestoreOk?.let { map["wifi_restore_ok"] = JsonValue.Bool(it) }
        fixedReverted?.let { map["fixed_reverted"] = JsonValue.Bool(it) }
        return map
    }
}

/**
 * D115 (Slice 23): the two shell-transport experiments, one decision.
 *
 * B. Switch adbd to the fixed port 5555 through the wireless-debugging ADB entry we already
 *    hold (report the exact request that works), reconnect to 127.0.0.1:5555, verify
 *    `id` = uid 2000, then `svc wifi disable` and re-verify. Fixed 5555 is plaintext and
 *    listens on all interfaces.
 * A. Keep the TLS wireless-debugging transport, `svc wifi disable`: does the existing
 *    loopback connection survive, and does a fresh connect to the same port work?
 *
 * The fixed port is also the restore channel for the Wi-Fi-off part, so the experiments run
 * only after 5555 answers. In `auto` the transport that survives with the least exposure
 * wins (wireless TLS when A survives on both checks, else fixed).
 */
class ShellTransportNegotiator(
    private val app: Context,
    asset: String,
    private val log: (String) -> Unit,
) {
    private val pairer = SelfPairer(app).also { runCatching { it.configureIdentity(asset) } }

    fun negotiate(setting: ShellTransportSetting, wirelessPort: Int): TransportReport {
        val fixed = ShellTransportRuntime.FIXED_PORT
        if (wirelessPort <= 0) {
            return TransportReport(setting.wire, "none", 0, null, null, null, null, null, null, null)
        }
        if (setting == ShellTransportSetting.WIRELESS) {
            val ok = verify(wirelessPort)
            return TransportReport(
                setting = setting.wire,
                chosen = if (ok) "wireless" else "none",
                port = if (ok) wirelessPort else 0,
                aExisting = null,
                aFresh = null,
                bFixedWorks = null,
                bRequest = null,
                bWifiOff = null,
                wifiRestoreOk = null,
                fixedReverted = null,
            )
        }
        // B setup: make adbd listen on the fixed port (plain TCP). Verify before trying.
        var bRequest = "already_listening"
        var bFixed = verify(fixed)
        if (!bFixed) {
            for (request in ShellTransportRuntime.SWITCH_REQUESTS) {
                for (cmd in request) {
                    val res = exec(wirelessPort, cmd)
                    log("LDAH_TRANSPORT_SWITCH cmd=\"$cmd\" exit=${res?.exitCode ?: -1} out=${firstLine(res?.output)}")
                }
                sleep(800)
                if (verify(fixed)) {
                    bFixed = true
                    bRequest = request.joinToString(" ; ")
                    break
                }
            }
        } else {
            // Already listening (the emulator image does this): keep the persistent property
            // where the shell user may set it, so the port returns after a reboot.
            val res = exec(wirelessPort, "setprop persist.adb.tcp.port $fixed")
            log("LDAH_TRANSPORT_PERSIST exit=${res?.exitCode ?: -1} out=${firstLine(res?.output)}")
        }
        if (!bFixed) {
            if (setting == ShellTransportSetting.FIXED) {
                log("LDAH_TRANSPORT_FALLBACK reason=fixed_failed chosen=wireless")
            }
            val ok = verify(wirelessPort)
            return TransportReport(
                setting = setting.wire,
                chosen = if (ok) "wireless" else "none",
                port = if (ok) wirelessPort else 0,
                aExisting = null,
                aFresh = null,
                bFixedWorks = false,
                bRequest = bRequest,
                bWifiOff = null,
                wifiRestoreOk = null,
                fixedReverted = null,
            )
        }
        var aExisting: Boolean? = null
        var aFresh: Boolean? = null
        var bWifiOff: Boolean? = null
        var wifiRestoreOk: Boolean? = null
        var fixedReverted: Boolean? = null
        var keeper: Kadb? = null
        if (setting == ShellTransportSetting.AUTO) {
            keeper = runCatching { Kadb.create("127.0.0.1", wirelessPort) }.getOrNull()
            val open = keeper != null && within(4000) {
                runCatching { keeper!!.shell("id").allOutput.contains(SHELL_UID) }.getOrDefault(false)
            }
            log("LDAH_TRANSPORT_EXPERIMENT A_keeper_open=$open port=$wirelessPort")
        }
        // Wi-Fi off through the fixed port (the restore channel).
        val off = exec(fixed, "svc wifi disable")
        log("LDAH_TRANSPORT_EXPERIMENT wifi_disable exit=${off?.exitCode ?: -1} out=${firstLine(off?.output)}")
        sleep(2500)
        bWifiOff = within(8000) { verify(fixed) }
        log("LDAH_TRANSPORT_EXPERIMENT B_fixed_after_wifi_off=$bWifiOff")
        if (setting == ShellTransportSetting.AUTO) {
            val k = keeper
            aExisting = if (k == null) {
                false
            } else {
                within(4000) { runCatching { k.shell("id").allOutput.contains(SHELL_UID) }.getOrDefault(false) }
            }
            aFresh = within(6000) { verify(wirelessPort) }
            log("LDAH_TRANSPORT_EXPERIMENT A_existing=$aExisting A_fresh=$aFresh")
            runCatching { k?.close() }
        }
        // Restore Wi-Fi through the fixed port.
        var restored = false
        for (attempt in 1..3) {
            exec(fixed, "svc wifi enable")
            if (waitWifi(8000)) {
                restored = true
                break
            }
        }
        wifiRestoreOk = restored
        log("LDAH_TRANSPORT_EXPERIMENT wifi_restore_ok=$restored")
        if (setting == ShellTransportSetting.AUTO && aExisting == true && aFresh == true) {
            // The wireless-debugging TLS path survived: least exposure wins, revert the fixed port.
            fixedReverted = revertFixed(wirelessPort)
            val wirelessOk = within(6000) { verify(wirelessPort) }
            val fixedOk = verify(fixed)
            if (wirelessOk) {
                return TransportReport(
                    setting.wire, "wireless", wirelessPort, aExisting, aFresh, true, bRequest,
                    bWifiOff, restored, !fixedOk,
                )
            }
            if (fixedOk) {
                log("LDAH_TRANSPORT_FALLBACK reason=revert_removed_wireless chosen=fixed")
                return TransportReport(
                    setting.wire, "fixed", fixed, aExisting, aFresh, true, bRequest,
                    bWifiOff, restored, fixedReverted,
                )
            }
            return TransportReport(
                setting.wire, "none", 0, aExisting, aFresh, true, bRequest, bWifiOff, restored, fixedReverted,
            )
        }
        return TransportReport(
            setting.wire, "fixed", fixed, aExisting, aFresh, true, bRequest, bWifiOff, restored, fixedReverted,
        )
    }

    private fun revertFixed(wirelessPort: Int): Boolean {
        for (request in ShellTransportRuntime.REVERT_REQUESTS) {
            for (cmd in request) {
                val res = exec(wirelessPort, cmd)
                log("LDAH_TRANSPORT_REVERT cmd=\"$cmd\" exit=${res?.exitCode ?: -1} out=${firstLine(res?.output)}")
            }
            sleep(800)
            if (!verify(ShellTransportRuntime.FIXED_PORT)) return true
        }
        return !verify(ShellTransportRuntime.FIXED_PORT)
    }

    private fun exec(port: Int, command: String): ShellResult? = runCatching { pairer.exec(port, command) }.getOrNull()

    private fun verify(port: Int): Boolean = runCatching { pairer.verify(port) }.getOrDefault(false)

    private fun waitWifi(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (OnboardingPreconditions.wifiConnected(app)) return true
            sleep(500)
        }
        return OnboardingPreconditions.wifiConnected(app)
    }

    private fun sleep(ms: Long) {
        runCatching { Thread.sleep(ms) }
    }

    private fun firstLine(output: String?): String =
        output?.trim()?.lines()?.firstOrNull()?.take(120) ?: "none"

    /** Runs one blocking check on a daemon thread so a dead socket cannot stall the attempt. */
    private fun within(timeoutMs: Long, block: () -> Boolean): Boolean {
        val result = AtomicReference<Boolean?>(null)
        val thread = Thread({ result.set(runCatching(block).getOrDefault(false)) }, "ldah-transport-check")
        thread.isDaemon = true
        thread.start()
        runCatching { thread.join(timeoutMs) }
        return result.get() == true
    }

    private companion object {
        const val SHELL_UID = "uid=2000(shell)"
    }
}
