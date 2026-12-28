package dev.ldah.harness.transport

import android.content.Context
import android.util.Log
import dev.ldah.harness.HarnessGuardrails
import dev.ldah.harness.onboarding.SupervisorStore
import dev.ldah.harness.pairing.SelfPairer
import dev.ldah.harness.provisioning.ProvisioningLoad
import dev.ldah.harness.provisioning.ProvisioningMode
import dev.ldah.harness.provisioning.ProvisioningStore

/**
 * D115 (Slice 23): shell transport setting `shell_transport = auto | wireless | fixed`,
 * default `auto` in unattended mode.
 *
 * - `auto`: the onboarding supervisor runs both experiments (wireless-debugging TLS vs fixed
 *   port 5555), picks the one that survives a Wi-Fi change with the least exposure and
 *   records it.
 * - `wireless`: always use the ephemeral wireless-debugging TLS port.
 * - `fixed`: switch adbd to port 5555 (plain TCP, all interfaces) and use it; falls back to
 *   the wireless-debugging port only if the switch fails.
 */
enum class ShellTransportSetting(val wire: String) {
    AUTO("auto"),
    WIRELESS("wireless"),
    FIXED("fixed"),
    ;

    companion object {
        fun fromWire(value: String?): ShellTransportSetting? =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase() }
    }
}

/**
 * D115 (Slice 23): durable shell endpoint choice and the on-boot probe.
 *
 * The chosen endpoint lives in the onboarding state store (`files/onboarding/state.json`,
 * `transport`, `transport_port`, `transport_decided`). On boot / network change the probe
 * tries the durable transport first and falls back to the wireless-debugging path only if
 * it fails.
 */
object ShellTransportRuntime {
    const val TAG = "LdahOnboard"

    /** The fixed adbd port (plain TCP; listens on all interfaces). */
    const val FIXED_PORT = 5555

    /**
     * Requests tried in order through the wireless-debugging ADB entry to make adbd listen on
     * the fixed port. The exact request that works is logged (`LDAH_TRANSPORT_SWITCH`) and
     * recorded in the `onboard_attempt` row.
     */
    val SWITCH_REQUESTS: List<List<String>> = listOf(
        listOf(
            "setprop service.adb.tcp.port $FIXED_PORT",
            "setprop persist.adb.tcp.port $FIXED_PORT",
            "setprop ctl.restart adbd",
        ),
        listOf(
            "setprop service.adb.tcp.port $FIXED_PORT",
            "setprop persist.adb.tcp.port $FIXED_PORT",
            "stop adbd",
            "start adbd",
        ),
        listOf(
            "setprop service.adb.tcp.port $FIXED_PORT",
            "setprop persist.adb.tcp.port $FIXED_PORT",
        ),
    )

    /** Requests tried to remove the fixed port again when the wireless transport wins. */
    val REVERT_REQUESTS: List<List<String>> = listOf(
        listOf("setprop service.adb.tcp.port \"\"", "setprop ctl.restart adbd"),
        listOf("setprop service.adb.tcp.port \"\"", "stop adbd", "start adbd"),
    )

    /**
     * D115: port for the unattended P2P shell: the chosen durable endpoint; 5555 otherwise
     * (attended mode is unchanged).
     */
    fun activePort(context: Context): Int {
        val app = context.applicationContext ?: context
        val load = ProvisioningStore.load(app) as? ProvisioningLoad.Valid ?: return FIXED_PORT
        if (load.provisioning.mode != ProvisioningMode.UNATTENDED) return FIXED_PORT
        val record = SupervisorStore(SupervisorStore.file(app)).load()
        return if (record.transportDecided && record.transportPort > 0) record.transportPort else FIXED_PORT
    }

    /**
     * D115: on boot (or a network change) try the durable transport first; fall back to the
     * wireless-debugging path only if it fails. Logs one `LDAH_SHELL_TRANSPORT` line.
     */
    fun probe(context: Context): Boolean {
        val app = context.applicationContext ?: context
        val load = ProvisioningStore.load(app) as? ProvisioningLoad.Valid ?: return false
        if (load.provisioning.mode != ProvisioningMode.UNATTENDED) return false
        val record = SupervisorStore(SupervisorStore.file(app)).load()
        if (!record.transportDecided || record.transportPort <= 0) return false
        val guard = HarnessGuardrails.init(app)
        val pairer = SelfPairer(app)
        runCatching { pairer.configureIdentity(guard.asset) }
        val durableMode = record.transport ?: "fixed"
        val durablePort = record.transportPort
        var mode = durableMode
        var port = durablePort
        var ok = runCatching { pairer.verify(durablePort) }.getOrDefault(false)
        var fallback = "none"
        if (!ok) {
            val wireless = runCatching { pairer.discoverWirelessPort() }.getOrNull()
            if (wireless != null && wireless > 0 && wireless != durablePort) {
                if (runCatching { pairer.verify(wireless) }.getOrDefault(false)) {
                    mode = "wireless"
                    port = wireless
                    ok = true
                    fallback = "wireless"
                }
            }
        }
        Log.i(
            TAG,
            "LDAH_SHELL_TRANSPORT mode=$mode port=$port ok=$ok durable=$durableMode " +
                "durable_port=$durablePort fallback=$fallback",
        )
        return ok
    }
}
