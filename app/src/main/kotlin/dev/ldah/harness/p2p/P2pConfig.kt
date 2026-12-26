package dev.ldah.harness.p2p

import android.content.Context
import android.content.pm.ApplicationInfo
import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.relay.RelayBase64
import java.io.File

/** D81: one ICE server entry from runtime config (no URL is ever hard-coded in the app). */
data class P2pIceServer(
    val urls: List<String>,
    val username: String? = null,
    val credential: String? = null,
)

/**
 * D76 / D75: runtime P2P configuration. Nothing in this class or the APK names a signalling
 * provider, endpoint, key or token: every value comes from the app-private debug file
 * `files/p2p/config.json` (CI writes it with `run-as`), and release builds never load it, so
 * the P2P transport is off by default and fail-closed.
 */
data class P2pConfig(
    /** Signalling WebSocket base URL, for example `ws://10.0.2.2:8787/signal`. */
    val signallingUrl: String,
    /** Optional bearer token for the signalling socket (sent in the Authorization header). */
    val signallingToken: String? = null,
    val seatId: String,
    /** 32-byte seat secret; only base32(HKDF(secret, "ldah/p2p/room/v1")) leaves the device. */
    val seatSecret: ByteArray,
    /** Enrolled Ed25519 public key of the seat (the controller): verifies knock and answer. */
    val seatPublicKey: ByteArray,
    /** Harness Ed25519 identity seed (32 bytes) for the D77 session binding signature. */
    val harnessIdentitySeed: ByteArray,
    /** Harness Ed25519 public key (32 bytes); the controller verifies the harness binding with it. */
    val harnessPublicKey: ByteArray,
    /** ICE servers arrive at runtime. Empty list in CI (`iceServers: []`). */
    val iceServers: List<P2pIceServer> = emptyList(),
    val deviceId: String,
    val campaignId: String,
    /** Requested armed window length; ArmedWindow clamps it to 5 minutes (D80). */
    val armWindowMs: Long = 30_000L,
) {
    fun isProvisioned(): Boolean =
        (signallingUrl.startsWith("ws://") || signallingUrl.startsWith("wss://")) &&
            signallingUrl.length > 6 &&
            seatId.isNotEmpty() &&
            seatSecret.size == SECRET_BYTES &&
            seatPublicKey.size == KEY_BYTES &&
            harnessIdentitySeed.size == KEY_BYTES &&
            harnessPublicKey.size == KEY_BYTES &&
            deviceId.isNotEmpty() &&
            campaignId.isNotEmpty()

    companion object {
        const val SECRET_BYTES = 32
        const val KEY_BYTES = 32
    }
}

object P2pConfigStore {
    private const val DIR = "p2p"
    private const val NAME = "config.json"

    fun file(context: Context): File = File(File(context.filesDir, DIR), NAME)

    fun isDebuggable(context: Context): Boolean =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    /**
     * D76: off by default. Release builds always return null (the P2P transport is not
     * provisioned in release in this slice). Debug builds read `files/p2p/config.json`;
     * missing, unreadable or invalid config returns null and the transport never starts.
     */
    fun load(context: Context): P2pConfig? {
        if (!isDebuggable(context)) return null
        val file = file(context)
        if (!file.isFile) return null
        return runCatching { fromJson(file.readText()) }.getOrNull()?.takeIf { it.isProvisioned() }
    }

    fun fromJson(text: String): P2pConfig? {
        val obj = runCatching { JsonParser.parse(text) as? JsonValue.Obj }.getOrNull() ?: return null
        val f = obj.fields
        fun str(key: String): String? = (f[key] as? JsonValue.Str)?.value
        fun bytes(key: String): ByteArray? = str(key)?.let { RelayBase64.decode(it) }
        val ice = ArrayList<P2pIceServer>()
        (f["ice_servers"] as? JsonValue.Arr)?.items?.forEach { item ->
            val o = item as? JsonValue.Obj ?: return@forEach
            val urls = (o.fields["urls"] as? JsonValue.Arr)?.items?.mapNotNull { (it as? JsonValue.Str)?.value }
                ?: listOfNotNull((o.fields["urls"] as? JsonValue.Str)?.value)
            val user = (o.fields["username"] as? JsonValue.Str)?.value
            val cred = (o.fields["credential"] as? JsonValue.Str)?.value
            if (urls.isNotEmpty()) ice.add(P2pIceServer(urls, user, cred))
        }
        val armMs = (f["arm_window_ms"] as? JsonValue.Num)?.value?.toLong() ?: 30_000L
        return P2pConfig(
            signallingUrl = str("signalling_url") ?: return null,
            signallingToken = str("signalling_token"),
            seatId = str("seat_id") ?: return null,
            seatSecret = bytes("seat_secret") ?: return null,
            seatPublicKey = bytes("seat_public_key") ?: return null,
            harnessIdentitySeed = bytes("harness_identity_seed") ?: return null,
            harnessPublicKey = bytes("harness_public_key") ?: return null,
            iceServers = ice,
            deviceId = str("device_id") ?: return null,
            campaignId = str("campaign_id") ?: return null,
            armWindowMs = armMs,
        )
    }
}
