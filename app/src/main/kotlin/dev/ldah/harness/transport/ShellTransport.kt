package dev.ldah.harness.transport

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import dev.ldah.harness.HarnessGuardrails
import dev.ldah.harness.enrollment.EnrollmentLoad
import dev.ldah.harness.onboarding.OnboardingPreconditions
import dev.ldah.harness.onboarding.SupervisorState
import dev.ldah.harness.onboarding.SupervisorStore
import dev.ldah.harness.pairing.SelfPairer
import dev.ldah.harness.provisioning.ProvisioningLoad
import dev.ldah.harness.provisioning.ProvisioningMode
import dev.ldah.harness.provisioning.ProvisioningStore
import dev.ldah.harness.relay.RelayAudit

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
 * D115 (Slice 23) / D118-D120 (Slice 24): durable shell endpoint choice and the honest
 * post-reboot path.
 *
 * The chosen endpoint lives in the onboarding state store (`files/onboarding/state.json`,
 * `transport`, `transport_port`, `transport_decided`, `restore_pending`).
 *
 * Slice 24 facts:
 * - `tcpip:5555` (sent over the wireless-debugging ADB entry) restarts adbd with the fixed
 *   port. `service.adb.tcp.port` is not persistent, so on a real device the fixed listener
 *   is gone after a reboot.
 * - `Settings.Global.ADB_ENABLED = 1` keeps adbd alive when Wireless debugging is switched
 *   off by the system (D118).
 * - After a reboot the durable port is probed; if it is gone and Wi-Fi is up, the harness
 *   turns Wireless debugging on, discovers the TLS port, connects with the retained pairing
 *   key (no pairing UI, no curtain) and sends `tcpip:5555` again (D120). Without Wi-Fi the
 *   harness audits `shell_unavailable reason=reboot_no_wifi` and does not claim a shell.
 */
object ShellTransportRuntime {
    const val TAG = "LdahOnboard"

    /** The fixed adbd port (plain TCP; listens on all interfaces). */
    const val FIXED_PORT = 5555

    /** D119: spare port used to prove the TCP switch without touching the CI link on 5555. */
    const val SPARE_PROOF_PORT = 5557

    /** D118/D120: Settings.Global key for Android's Wireless debugging toggle. */
    const val ADB_WIFI_ENABLED_KEY = "adb_wifi_enabled"

    /**
     * Property requests kept as a fallback for images where the `tcpip:<port>` service
     * request does not work. D119: the primary switch is `SelfPairer.tcpip` (service request
     * `tcpip:5555` over the wireless-debugging ADB entry).
     */
    val SWITCH_REQUESTS: List<List<String>> = listOf(
        listOf(
            "setprop service.adb.tcp.port $FIXED_PORT",
            "setprop ctl.restart adbd",
        ),
        listOf(
            "setprop service.adb.tcp.port $FIXED_PORT",
            "stop adbd",
            "start adbd",
        ),
    )

    /** Requests tried to remove the fixed port again if the wireless transport wins. */
    val REVERT_REQUESTS: List<List<String>> = listOf(
        listOf("setprop service.adb.tcp.port \"\"", "setprop ctl.restart adbd"),
        listOf("setprop service.adb.tcp.port \"\"", "stop adbd", "start adbd"),
    )

    private val bootLock = Any()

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

    /** D118: `Settings.Global.ADB_ENABLED = 1`, read back in-app, audited `adb_enabled`. */
    fun ensureAdbEnabled(context: Context, source: String): Boolean {
        val app = context.applicationContext ?: context
        val ok = runCatching {
            Settings.Global.putInt(app.contentResolver, Settings.Global.ADB_ENABLED, 1)
            Settings.Global.getInt(app.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
        }.getOrDefault(false)
        Log.i(TAG, "LDAH_ADB_ENABLED adb_enabled=$ok source=$source")
        if (provisionedUnattended(app)) runCatching { audit(app).adbEnabled(ok, source) }
        return ok
    }

    /** D120: Wireless debugging on/off through Settings.Global (WRITE_SECURE_SETTINGS). */
    fun setAdbWifiEnabled(context: Context, enabled: Boolean): Boolean {
        val app = context.applicationContext ?: context
        val want = if (enabled) 1 else 0
        val ok = runCatching {
            Settings.Global.putInt(app.contentResolver, ADB_WIFI_ENABLED_KEY, want)
            Settings.Global.getInt(app.contentResolver, ADB_WIFI_ENABLED_KEY, -1) == want
        }.getOrDefault(false)
        Log.i(TAG, "LDAH_ADB_WIFI_ENABLED adb_wifi_enabled=$want ok=$ok")
        return ok
    }

    /** D120: re-arm Wireless debugging even if the setting already reads 1 (restarts the TLS server). */
    fun forceAdbWifiEnabled(context: Context): Boolean {
        setAdbWifiEnabled(context, false)
        runCatching { Thread.sleep(350L) }
        return setAdbWifiEnabled(context, true)
    }

    /**
     * D115: on a network change try the durable transport first; fall back to the
     * wireless-debugging path only if it fails. Logs one `LDAH_SHELL_TRANSPORT` line.
     */
    fun probe(context: Context): Boolean {
        val app = context.applicationContext ?: context
        val load = ProvisioningStore.load(app) as? ProvisioningLoad.Valid ?: return false
        if (load.provisioning.mode != ProvisioningMode.UNATTENDED) return false
        val record = SupervisorStore(SupervisorStore.file(app)).load()
        if (!record.transportDecided || record.transportPort <= 0) return false
        val guard = HarnessGuardrails.init(app)
        val pairer = configuredPairer(app, guard.asset)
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

    /**
     * D120: BOOT_COMPLETED path (unattended, provisioned, state DONE).
     *
     * 1. ensure `ADB_ENABLED = 1` (D118);
     * 2. probe the persisted durable endpoint;
     * 3. if it is gone and Wi-Fi is up: restore via the wireless-debugging TLS path
     *    (`adb_wifi_enabled=1`, discover the TLS port, connect with the retained pairing key,
     *    send `tcpip:5555`), record the time from boot to shell;
     * 4. if it is gone and there is no Wi-Fi: audit `shell_unavailable` with
     *    `reason=reboot_no_wifi` and wait for the next Wi-Fi (no false shell claim).
     */
    fun onBoot(context: Context) {
        val app = context.applicationContext ?: context
        synchronized(bootLock) {
            val load = ProvisioningStore.load(app) as? ProvisioningLoad.Valid ?: return
            if (load.provisioning.mode != ProvisioningMode.UNATTENDED) return
            ensureAdbEnabled(app, "boot")
            val store = SupervisorStore(SupervisorStore.file(app))
            val record = store.load()
            if (!record.transportDecided || record.transportPort <= 0) return
            val guard = HarnessGuardrails.init(app)
            val pairer = configuredPairer(app, guard.asset)
            val anchor = bootAnchorMs()
            val durablePort = record.transportPort
            val durableOk = runCatching { pairer.verify(durablePort) }.getOrDefault(false)
            Log.i(
                TAG,
                "LDAH_BOOT_SHELL mode=durable ok=$durableOk port=$durablePort " +
                    "ms_since_boot=${System.currentTimeMillis() - anchor} " +
                    "transport=${record.transport ?: "none"}",
            )
            if (durableOk) {
                if (record.restorePending) store.save(record.copy(restorePending = false))
                return
            }
            if (!OnboardingPreconditions.wifiConnected(app)) {
                if (!record.restorePending) {
                    runCatching { audit(app).shellUnavailable(REASON_REBOOT_NO_WIFI) }
                    Log.i(TAG, "LDAH_SHELL_UNAVAILABLE reason=$REASON_REBOOT_NO_WIFI")
                }
                store.save(record.copy(restorePending = true))
                return
            }
            restoreViaWifi(app, "boot", anchor)
        }
    }

    /** D120: on a later trigger (for example the first Wi-Fi after boot) finish a pending restore. */
    fun maybeRestoreAfterBoot(context: Context, trigger: String) {
        val app = context.applicationContext ?: context
        synchronized(bootLock) {
            val load = ProvisioningStore.load(app) as? ProvisioningLoad.Valid ?: return
            if (load.provisioning.mode != ProvisioningMode.UNATTENDED) return
            val record = SupervisorStore(SupervisorStore.file(app)).load()
            if (record.state != SupervisorState.DONE || !record.restorePending) return
            if (!OnboardingPreconditions.wifiConnected(app)) return
            restoreViaWifi(app, trigger, bootAnchorMs())
        }
    }

    /**
     * D120: bring the fixed port back without the pairing UI and without the curtain:
     * Wireless debugging on -> TLS port from mDNS -> connect with the retained pairing key ->
     * `tcpip:5555` -> verify uid 2000.
     */
    private fun restoreViaWifi(app: Context, trigger: String, anchor: Long) {
        val store = SupervisorStore(SupervisorStore.file(app))
        val record = store.load()
        val guard = HarnessGuardrails.init(app)
        val pairer = configuredPairer(app, guard.asset)
        forceAdbWifiEnabled(app)
        var wirelessPort = 0
        val discoverDeadline = System.currentTimeMillis() + 25_000L
        while (System.currentTimeMillis() < discoverDeadline) {
            val p = runCatching { pairer.discoverWirelessPort(4_000L) }.getOrNull() ?: 0
            if (p > 0 && runCatching { pairer.verify(p) }.getOrDefault(false)) {
                wirelessPort = p
                break
            }
            runCatching { Thread.sleep(700L) }
        }
        if (wirelessPort <= 0) {
            runCatching { audit(app).shellUnavailable(REASON_RESTORE_FAILED) }
            store.save(record.copy(restorePending = true))
            Log.i(
                TAG,
                "LDAH_BOOT_SHELL mode=wifi ok=false restore_ms=${System.currentTimeMillis() - anchor} " +
                    "reason=no_wireless_port trigger=$trigger",
            )
            Log.i(TAG, "LDAH_SHELL_UNAVAILABLE reason=$REASON_RESTORE_FAILED")
            return
        }
        val reply = pairer.tcpip(wirelessPort, FIXED_PORT)
        Log.i(
            TAG,
            "LDAH_BOOT_SHELL_SWITCH request=tcpip:$FIXED_PORT wireless_port=$wirelessPort " +
                "reply=${reply?.lineSequence()?.firstOrNull()?.take(80) ?: "none"}",
        )
        var ok = false
        val verifyDeadline = System.currentTimeMillis() + 8_000L
        while (System.currentTimeMillis() < verifyDeadline) {
            if (runCatching { pairer.verify(FIXED_PORT) }.getOrDefault(false)) {
                ok = true
                break
            }
            runCatching { Thread.sleep(500L) }
        }
        if (!ok) {
            runCatching { audit(app).shellUnavailable(REASON_RESTORE_FAILED) }
            store.save(record.copy(restorePending = true))
            Log.i(
                TAG,
                "LDAH_BOOT_SHELL mode=wifi ok=false restore_ms=${System.currentTimeMillis() - anchor} " +
                    "reason=switch_failed trigger=$trigger",
            )
            Log.i(TAG, "LDAH_SHELL_UNAVAILABLE reason=$REASON_RESTORE_FAILED")
            return
        }
        store.save(
            record.copy(
                state = SupervisorState.DONE,
                transport = "fixed",
                transportPort = FIXED_PORT,
                transportDecided = true,
                restorePending = false,
            ),
        )
        Log.i(
            TAG,
            "LDAH_BOOT_SHELL mode=wifi ok=true port=$FIXED_PORT trigger=$trigger " +
                "restore_ms=${System.currentTimeMillis() - anchor}",
        )
    }

    /** Wall clock at boot (ms since boot = now - anchor). */
    private fun bootAnchorMs(): Long = System.currentTimeMillis() - SystemClock.elapsedRealtime()

    private fun configuredPairer(app: Context, asset: String): SelfPairer {
        val pairer = SelfPairer(app)
        runCatching { pairer.configureIdentity(asset) }
        return pairer
    }

    private fun audit(app: Context): RelayAudit {
        val guard = HarnessGuardrails.init(app)
        val record = (guard.enrollment as? EnrollmentLoad.Enrolled)?.record
        return RelayAudit(guard.ledger, record?.deviceId ?: guard.asset, guard.campaignId, guard.hostName)
    }

    private fun provisionedUnattended(app: Context): Boolean {
        val load = ProvisioningStore.load(app)
        return load is ProvisioningLoad.Valid && load.provisioning.mode == ProvisioningMode.UNATTENDED
    }

    const val REASON_REBOOT_NO_WIFI = "reboot_no_wifi"
    const val REASON_RESTORE_FAILED = "reboot_restore_failed"
}
