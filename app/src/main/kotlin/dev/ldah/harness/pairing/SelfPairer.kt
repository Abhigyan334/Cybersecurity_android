package dev.ldah.harness.pairing

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.cert.KadbCert
import com.flyfishxu.kadb.cert.KadbCertPolicy
import dev.ldah.harness.commands.ShellResult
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
     * Connects to the device's own wireless debugging port and runs `id`.
     * D64 b: try 127.0.0.1 first; if the connection is refused, retry against the device's
     * own wlan0 address (hedge for the unshipped proposal that adbd binds only to wlan0).
     */
    fun connect(port: Int): ShellCheck = connectHosts(port, connectHostOrder(wlan0Address())) { host, p ->
        Kadb.create(host, p).use { kadb ->
            val response = kadb.shell("id")
            val output = response.allOutput.trim()
            ShellCheck(output, output.contains(ShellCheck.SHELL_UID))
        }
    }

    /**
     * Connect port (D47.4). PRIMARY: the port read from the "IP address & Port"
     * summary row on the Wireless debugging screen (passed in as [screenPort]).
     * FALLBACK: NsdManager discovery of `_adb-tls-connect._tcp`.
     * `Settings.Global adb_wifi_port` was null on the API 35 emulator and
     * `getprop service.adb.tls.port` is not readable as shell.
     */
    fun connectPort(screenPort: Int? = null, timeoutMs: Long = DISCOVERY_TIMEOUT_MS): Int? {
        if (screenPort != null && screenPort > 0) return screenPort
        return discoverConnectPort(timeoutMs)
    }

    /**
     * D114/D115 (Slice 23): verify a shell endpoint: connect, run `id`, check uid 2000.
     * False on any failure (refused connection, timeout, other uid).
     */
    fun verify(port: Int): Boolean = connect(port).verified

    /**
     * D114/D115 (Slice 23): run one shell command over an ADB port as the shell user.
     * Loopback first, then the wlan0 address (D64 b). Null on any failure.
     */
    fun exec(port: Int, command: String): ShellResult? = runCatching {
        var refused: Throwable? = null
        for (host in connectHostOrder(wlan0Address())) {
            try {
                return@runCatching Kadb.create(host, port).use { kadb ->
                    val response = kadb.shell(command)
                    ShellResult(response.exitCode, response.allOutput)
                }
            } catch (t: Throwable) {
                if (!isConnectionRefused(t)) throw t
                refused = t
            }
        }
        throw refused ?: IllegalStateException("no connect host")
    }.getOrNull()

    /** D115: wireless-debugging connect port discovery (NsdManager fallback path). */
    fun discoverWirelessPort(timeoutMs: Long = DISCOVERY_TIMEOUT_MS): Int? = discoverConnectPort(timeoutMs)

    /**
     * D119 (Slice 24): send one ADB service request (`tcpip:<port>`, `usb:`) over an
     * existing ADB connection to 127.0.0.1:<port> (loopback first, then wlan0). The request
     * restarts adbd, so the connection may drop before the full reply arrives; the reply is
     * best effort and the effect is verified by connecting to the new endpoint.
     */
    fun serviceRequest(port: Int, destination: String): String? {
        var reply: String? = null
        val thread = Thread({
            reply = runCatching {
                var refused: Throwable? = null
                for (host in connectHostOrder(wlan0Address())) {
                    try {
                        val text = Kadb.create(host, port).use { kadb ->
                            kadb.open(destination).use { stream ->
                                runCatching { stream.source.readUtf8() }.getOrDefault("")
                            }
                        }
                        return@runCatching text.trim()
                    } catch (t: Throwable) {
                        if (!isConnectionRefused(t)) throw t
                        refused = t
                    }
                }
                throw refused ?: IllegalStateException("no connect host")
            }.getOrNull()
        }, "ldah-adb-service").apply { isDaemon = true }
        thread.start()
        runCatching { thread.join(SERVICE_TIMEOUT_MS) }
        return reply
    }

    /** D119: the legacy TCP switch request `tcpip:<requestPort>` over the current ADB entry. */
    fun tcpip(port: Int, requestPort: Int): String? = serviceRequest(port, "tcpip:$requestPort")

    /** D119: read one Android property through a shell command on the ADB port. */
    fun prop(port: Int, name: String): String? =
        runCatching { exec(port, "getprop $name")?.output?.trim() }.getOrNull()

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

    private fun wlan0Address(): String? = runCatching {
        java.net.NetworkInterface.getByName("wlan0")?.inetAddresses?.toList()
            ?.firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    }.getOrNull()

    companion object {
        const val SERVICE_TYPE = "_adb-tls-connect._tcp"
        const val DISCOVERY_TIMEOUT_MS = 6_000L
        const val SERVICE_TIMEOUT_MS = 4_000L

        /** D64 b: loopback first, then the wlan0 address (when there is one and it differs). */
        fun connectHostOrder(wlan0: String?): List<String> {
            val hosts = mutableListOf("127.0.0.1")
            val v4 = wlan0?.trim()?.takeIf { it.isNotEmpty() && it != "127.0.0.1" }
            if (v4 != null) hosts.add(v4)
            return hosts
        }

        fun isConnectionRefused(t: Throwable): Boolean {
            var cur: Throwable? = t
            var depth = 0
            while (cur != null && depth < 5) {
                if (cur is java.net.ConnectException) return true
                if (cur.message?.contains("refused", ignoreCase = true) == true) return true
                cur = cur.cause
                depth++
            }
            return false
        }

        /** Tries each host in order; only a refused connection moves on to the next host. */
        fun connectHosts(port: Int, hosts: List<String>, connect: (String, Int) -> ShellCheck): ShellCheck {
            var refused: Throwable? = null
            for (host in hosts) {
                try {
                    return connect(host, port)
                } catch (t: Throwable) {
                    if (!isConnectionRefused(t)) throw t
                    refused = t
                }
            }
            throw refused ?: IllegalStateException("no connect host")
        }
    }
}
