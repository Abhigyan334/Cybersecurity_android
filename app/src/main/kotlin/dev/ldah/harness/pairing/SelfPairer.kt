package dev.ldah.harness.pairing

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.provider.Settings
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.cert.KadbCert
import com.flyfishxu.kadb.cert.KadbCertPolicy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Result of the `id` shell check on the self-connection. */
data class ShellCheck(val output: String, val verified: Boolean) {
    val uidLine: String
        get() = output.lineSequence().firstOrNull { it.contains(SHELL_UID) }.orEmpty()

    companion object {
        const val SHELL_UID = "uid=2000(shell)"
    }
}

/**
 * Self-pairing spike (D46). Pairs the harness with the device it runs on, then connects
 * back over loopback and checks the shell identity.
 */
class SelfPairer(private val context: Context) {

    /**
     * Configures the Kadb host identity. The paired-device name and the host
     * certificate CN are both `ldah-admin@<asset>`. The key is generated once by Kadb
     * and kept sealed by [SealedKeyStore].
     */
    fun configureIdentity(asset: String): String {
        val name = AssetIdentity.hostName(asset)
        KadbCert.configure(
            store = SealedKeyStore(context),
            policy = KadbCertPolicy(subject = KadbCertPolicy.Subject(cn = name)),
        )
        return name
    }

    suspend fun pair(host: String, pairingPort: Int, code: String, asset: String) {
        configureIdentity(asset)
        Kadb.pair(host, pairingPort, code, AssetIdentity.hostName(asset))
    }

    /**
     * The device's own WLAN IPv4 address, the address shown in the pairing dialog.
     * The pairing server may be bound to the Wi-Fi interface only, so the self-pair
     * uses this address. Returns null when no non-loopback IPv4 address exists.
     */
    fun localWlanIpv4(): String? {
        return runCatching {
            val candidates = java.net.NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { iface ->
                    iface.inetAddresses.toList()
                        .filterIsInstance<java.net.Inet4Address>()
                        .filter { !it.isLoopbackAddress && it.isSiteLocalAddress }
                        .map { iface.name to it.hostAddress }
                }
            // Prefer the Wi-Fi interface (wlan0, swlan0, ...); other interfaces such as
            // the emulator's cellular interface can hold a different private address.
            candidates.firstOrNull { it.first.startsWith("wlan") || it.first.startsWith("swlan") }?.second
                ?: candidates.firstOrNull()?.second
        }.getOrNull()
    }

    /** Connects to the device's own wireless debugging port and runs `id`. */
    fun connect(port: Int): ShellCheck {
        Kadb.create("127.0.0.1", port).use { kadb ->
            val response = kadb.shell("id")
            val output = response.allOutput.trim()
            return ShellCheck(output, output.contains(ShellCheck.SHELL_UID))
        }
    }

    /**
     * Connect port: Settings.Global `adb_wifi_port` first (D46, R1). Falls back to
     * NsdManager discovery of `_adb-tls-connect._tcp` only when the setting is absent.
     */
    fun connectPort(timeoutMs: Long = DISCOVERY_TIMEOUT_MS): Int? {
        val fromSettings = runCatching {
            Settings.Global.getInt(context.contentResolver, SETTING_ADB_WIFI_PORT, 0)
        }.getOrDefault(0)
        if (fromSettings > 0) return fromSettings
        return discoverConnectPort(timeoutMs)
    }

    private fun discoverConnectPort(timeoutMs: Long): Int? {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return null
        val latch = CountDownLatch(1)
        val found = AtomicInteger(0)
        val directExecutor = Executor { it.run() }

        fun finish(port: Int) {
            if (found.compareAndSet(0, port)) latch.countDown()
        }

        val discovery = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceLost(service: NsdServiceInfo) = Unit

            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType?.startsWith(SERVICE_TYPE) != true) return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val callback = object : NsdManager.ServiceInfoCallback {
                        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = Unit
                        override fun onServiceLost() = Unit
                        override fun onServiceInfoCallbackUnregistered() = Unit
                        override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                            val port = serviceInfo.port
                            if (port > 0) {
                                runCatching { nsd.unregisterServiceInfoCallback(this) }
                                finish(port)
                            }
                        }
                    }
                    runCatching { nsd.registerServiceInfoCallback(service, directExecutor, callback) }
                } else {
                    @Suppress("DEPRECATION")
                    val resolveListener = object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
                        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                            if (serviceInfo.port > 0) finish(serviceInfo.port)
                        }
                    }
                    @Suppress("DEPRECATION")
                    runCatching { nsd.resolveService(service, resolveListener) }
                }
            }
        }

        runCatching { nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery) }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        runCatching { nsd.stopServiceDiscovery(discovery) }
        return found.get().takeIf { it > 0 }
    }

    companion object {
        const val SETTING_ADB_WIFI_PORT = "adb_wifi_port"
        const val SERVICE_TYPE = "_adb-tls-connect._tcp"
        const val DISCOVERY_TIMEOUT_MS = 10_000L
    }
}
