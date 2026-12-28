package dev.ldah.harness.onboarding

import android.content.Context
import com.flyfishxu.kadb.Kadb
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.commands.ShellResult
import dev.ldah.harness.pairing.SelfPairer
import dev.ldah.harness.transport.ShellTransportRuntime
import dev.ldah.harness.transport.ShellTransportSetting
import java.util.concurrent.atomic.AtomicReference

/** D115 (Slice 23) / D119 (Slice 24): experiment results, the switch proof and the choice. */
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
    // D119 (Slice 24): the real switch and the spare-port proof.
    val alreadyListening5555: Boolean? = null,
    val propBefore: String? = null,
    val propAfterRequest: String? = null,
    val propAfterProof: String? = null,
    val propFinal: String? = null,
    val sparePort: Int? = null,
    val spareVerified: Boolean? = null,
    val backOnFixed: Boolean? = null,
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
        alreadyListening5555?.let { map["already_listening_5555"] = JsonValue.Bool(it) }
        propBefore?.let { map["service_adb_tcp_port_before"] = JsonValue.Str(it.ifEmpty { "empty" }) }
        propAfterRequest?.let { map["service_adb_tcp_port_after"] = JsonValue.Str(it.ifEmpty { "empty" }) }
        propAfterProof?.let { map["service_adb_tcp_port_spare"] = JsonValue.Str(it.ifEmpty { "empty" }) }
        propFinal?.let { map["service_adb_tcp_port_final"] = JsonValue.Str(it.ifEmpty { "empty" }) }
        sparePort?.let { map["spare_port"] = JsonValue.Num(it.toDouble()) }
        spareVerified?.let { map["spare_verified"] = JsonValue.Bool(it) }
        backOnFixed?.let { map["back_on_fixed"] = JsonValue.Bool(it) }
        return map
    }
}

/**
 * D115 (Slice 23) / D119 (Slice 24): the shell-transport experiments, the real TCP switch and
 * one decision.
 *
 * D119: the switch is real. Over the wireless-debugging ADB entry the harness sends the ADB
 * service request `tcpip:5555` (not relying on 5555 already being open); it records whether
 * 5555 was already listening before the request and `service.adb.tcp.port` before and
 * after. It then proves the switch by moving adbd to the spare port 5557, connecting to
 * 127.0.0.1:5557 and verifying uid 2000 with the retained pairing key, then switching back
 * to 5555.
 *
 * B. Fixed port: after the switch verify `id` = uid 2000 on 5555, `svc wifi disable`, verify
 *    again. Fixed 5555 is plaintext and listens on all interfaces.
 * A. Wireless TLS: with Wireless debugging re-armed after the switch (a `tcpip:` restart
 *    stops the TLS server), open a keeper connection on the new TLS port, `svc wifi disable`,
 *    check whether the existing connection and a fresh connect survive.
 *
 * In `auto` the least-exposure surviving transport wins (wireless TLS only when both A
 * checks survive, else fixed).
 */
class ShellTransportNegotiator(
    private val app: Context,
    asset: String,
    private val log: (String) -> Unit,
) {
    private val pairer = SelfPairer(app).also { runCatching { it.configureIdentity(asset) } }

    fun negotiate(setting: ShellTransportSetting, wirelessPort: Int): TransportReport {
        val fixed = ShellTransportRuntime.FIXED_PORT
        val spare = ShellTransportRuntime.SPARE_PROOF_PORT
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
        // ---- D119: the switch is real: record before, send tcpip:5555 over wireless ADB ----
        val alreadyListening = verify(fixed)
        val propBefore = prop(wirelessPort, "service.adb.tcp.port")
        log(
            "LDAH_TRANSPORT_BEFORE already_listening_5555=$alreadyListening " +
                "service_adb_tcp_port=${propBefore.ifEmpty { "empty" }}",
        )
        val switchReply = serviceRequest(wirelessPort, "tcpip:$fixed")
        log("LDAH_TRANSPORT_SWITCH request=tcpip:$fixed reply=${firstLine(switchReply)}")
        var bFixed = waitVerify(fixed, 6_000L)
        var bRequest = "tcpip:$fixed"
        if (!bFixed) {
            // Fallback for images where the service request does not restart adbd on the port.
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
            if (bFixed) {
                // Record the property where the shell user may set it, as before (D115).
                val present = exec(wirelessPort, "setprop service.adb.tcp.port $fixed")
                log("LDAH_TRANSPORT_PROP exit=${present?.exitCode ?: -1} out=${firstLine(present?.output)}")
            }
        }
        var propAfter = if (bFixed) prop(fixed, "service.adb.tcp.port") else prop(wirelessPort, "service.adb.tcp.port")
        log(
            "LDAH_TRANSPORT_AFTER request_ok=$bFixed already_listening_5555=$alreadyListening " +
                "service_adb_tcp_port=${propAfter.ifEmpty { "empty" }}",
        )

        // ---- D119: spare-port proof: tcpip:5557 -> verify uid 2000 -> tcpip:5555 ----
        var spareVerified: Boolean? = null
        var propProof: String? = null
        var propFinal: String? = null
        var backOnFixed: Boolean? = null
        if (bFixed) {
            val toSpare = serviceRequest(fixed, "tcpip:$spare")
            log("LDAH_TRANSPORT_PROOF switch=to_spare port=$spare reply=${firstLine(toSpare)}")
            val spareOk = waitVerify(spare, 6_000L)
            spareVerified = spareOk
            if (spareOk) propProof = prop(spare, "service.adb.tcp.port")
            val backReply = if (spareOk) serviceRequest(spare, "tcpip:$fixed") else serviceRequest(fixed, "tcpip:$fixed")
            log("LDAH_TRANSPORT_PROOF switch=back_to_fixed port=$fixed reply=${firstLine(backReply)}")
            backOnFixed = waitVerify(fixed, 6_000L)
            if (backOnFixed) propFinal = prop(fixed, "service.adb.tcp.port")
            log(
                "LDAH_TRANSPORT_PROOF spare_port=$spare spare_verified=$spareOk back_on_fixed=$backOnFixed " +
                    "service_adb_tcp_port_spare=${propProof?.ifEmpty { "empty" } ?: "none"} " +
                    "service_adb_tcp_port_final=${propFinal?.ifEmpty { "empty" } ?: "none"}",
            )
            if (!backOnFixed) bFixed = false
        }
        if (!bFixed) {
            val ok = verify(wirelessPort)
            if (setting == ShellTransportSetting.FIXED) {
                log("LDAH_TRANSPORT_FALLBACK reason=fixed_failed chosen=wireless")
            }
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
                alreadyListening5555 = alreadyListening,
                propBefore = propBefore,
                propAfterRequest = propAfter,
                propAfterProof = propProof,
                propFinal = propFinal,
                sparePort = spare,
                spareVerified = spareVerified,
                backOnFixed = backOnFixed,
            )
        }

        // ---- D115 experiments, now on the real fixed port ----
        var aExisting: Boolean? = null
        var aFresh: Boolean? = null
        var bWifiOff: Boolean? = null
        var wifiRestoreOk: Boolean? = null
        var fixedReverted: Boolean? = null
        var keeper: Kadb? = null
        var wirelessNow = 0
        if (setting == ShellTransportSetting.AUTO) {
            // A `tcpip:` restart stops the TLS wireless-debugging server; re-arm it so
            // experiment A measures the real wireless path (and so the wireless fallback
            // still exists if the fixed port fails later).
            wirelessNow = ensureWirelessPort()
            log("LDAH_TRANSPORT_EXPERIMENT A_wireless_port=$wirelessNow")
            if (wirelessNow > 0) {
                keeper = runCatching { Kadb.create("127.0.0.1", wirelessNow) }.getOrNull()
                val open = keeper != null && within(4000) {
                    runCatching { keeper!!.shell("id").allOutput.contains(SHELL_UID) }.getOrDefault(false)
                }
                log("LDAH_TRANSPORT_EXPERIMENT A_keeper_open=$open port=$wirelessNow")
            }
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
            aFresh = wirelessNow > 0 && within(6000) { verify(wirelessNow) }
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
            fixedReverted = revertFixed()
            val wirelessOk = ensureWirelessPort() > 0
            val fixedOk = verify(fixed)
            if (wirelessOk) {
                return TransportReport(
                    setting.wire, "wireless", wirelessNow, aExisting, aFresh, true, bRequest,
                    bWifiOff, restored, !fixedOk, alreadyListening, propBefore, propAfter,
                    propProof, propFinal, spare, spareVerified, backOnFixed,
                )
            }
            if (fixedOk) {
                log("LDAH_TRANSPORT_FALLBACK reason=revert_removed_wireless chosen=fixed")
                return TransportReport(
                    setting.wire, "fixed", fixed, aExisting, aFresh, true, bRequest,
                    bWifiOff, restored, fixedReverted, alreadyListening, propBefore, propAfter,
                    propProof, propFinal, spare, spareVerified, backOnFixed,
                )
            }
            return TransportReport(
                setting.wire, "none", 0, aExisting, aFresh, true, bRequest, bWifiOff, restored,
                fixedReverted, alreadyListening, propBefore, propAfter, propProof, propFinal,
                spare, spareVerified, backOnFixed,
            )
        }
        return TransportReport(
            setting.wire, "fixed", fixed, aExisting, aFresh, true, bRequest, bWifiOff, restored,
            fixedReverted, alreadyListening, propBefore, propAfter, propProof, propFinal,
            spare, spareVerified, backOnFixed,
        )
    }

    /** D120: arm Wireless debugging and wait for a TLS port that answers `id` as uid 2000. */
    private fun ensureWirelessPort(): Int {
        ShellTransportRuntime.forceAdbWifiEnabled(app)
        val deadline = System.currentTimeMillis() + 20_000L
        while (System.currentTimeMillis() < deadline) {
            val p = runCatching { pairer.discoverWirelessPort(4_000L) }.getOrNull() ?: 0
            if (p > 0 && verify(p)) return p
            sleep(600)
        }
        return 0
    }

    private fun revertFixed(): Boolean {
        val reply = serviceRequest(ShellTransportRuntime.FIXED_PORT, "usb:")
        log("LDAH_TRANSPORT_REVERT request=usb: reply=${firstLine(reply)}")
        sleep(1500)
        if (!verify(ShellTransportRuntime.FIXED_PORT)) return true
        for (request in ShellTransportRuntime.REVERT_REQUESTS) {
            for (cmd in request) {
                val res = exec(ShellTransportRuntime.FIXED_PORT, cmd)
                log("LDAH_TRANSPORT_REVERT cmd=\"$cmd\" exit=${res?.exitCode ?: -1} out=${firstLine(res?.output)}")
            }
            sleep(800)
            if (!verify(ShellTransportRuntime.FIXED_PORT)) return true
        }
        return !verify(ShellTransportRuntime.FIXED_PORT)
    }

    private fun serviceRequest(port: Int, destination: String): String? =
        runCatching { pairer.serviceRequest(port, destination) }.getOrNull()

    private fun prop(port: Int, name: String): String =
        runCatching { pairer.prop(port, name) }.getOrNull()?.trim().orEmpty()

    private fun exec(port: Int, command: String): ShellResult? = runCatching { pairer.exec(port, command) }.getOrNull()

    private fun verify(port: Int): Boolean = runCatching { pairer.verify(port) }.getOrDefault(false)

    private fun waitVerify(port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (verify(port)) return true
            sleep(400)
        }
        return verify(port)
    }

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
