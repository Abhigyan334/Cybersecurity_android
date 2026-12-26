package dev.ldah.harness.relay

import android.content.Context
import android.content.pm.ApplicationInfo
import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import java.io.File

/**
 * D55 B: relay endpoint and pinned material.
 *
 * - [endpoint] is `wss://<host>:<port>`.
 * - [spkiSha256] pins SHA-256 of the relay TLS certificate's SubjectPublicKeyInfo (lowercase hex).
 * - [relayPublicKeySpki] is the pinned relay Ed25519 public key (Base64 SPKI DER).
 * - [devicePort] is the device loopback ADB port the harness dials on tunnel open (5555, D21).
 *
 * Release builds use the hard-coded constants below. Debug builds may override the config with
 * the app-private file `files/relay/config.json` so CI can use a per-run certificate and key.
 */
data class RelayConfig(
    val endpoint: String,
    val spkiSha256: String,
    val relayPublicKeySpki: String,
    val devicePort: Int = 5555,
    val heartbeatMs: Long = 5000,
    val signingKeyId: String = "relay-1",
) {
    fun isProvisioned(): Boolean =
        endpoint.startsWith("wss://") &&
            HEX_64.matches(spkiSha256) &&
            relayPublicKeySpki.isNotEmpty() &&
            spkiSha256 != RelayConfigStore.PLACEHOLDER_PIN

    fun host(): String = parseEndpoint(endpoint).first

    fun port(): Int = parseEndpoint(endpoint).second

    fun path(): String = parseEndpoint(endpoint).third

    companion object {
        private val HEX_64 = Regex("^[0-9a-f]{64}$")

        /** Returns host, port and path of a `wss://host[:port][/path]` endpoint. */
        fun parseEndpoint(endpoint: String): Triple<String, Int, String> {
            require(endpoint.startsWith("wss://")) { "relay endpoint must be wss://" }
            val rest = endpoint.removePrefix("wss://")
            val slash = rest.indexOf('/')
            val authority = if (slash >= 0) rest.substring(0, slash) else rest
            val path = if (slash >= 0) rest.substring(slash) else "/"
            require(authority.isNotEmpty()) { "relay endpoint has no host" }
            val colon = authority.lastIndexOf(':')
            return if (colon >= 0) {
                val host = authority.substring(0, colon)
                val port = authority.substring(colon + 1).toIntOrNull()
                    ?: error("relay endpoint port is not a number")
                Triple(host, port, path)
            } else {
                Triple(authority, 443, path)
            }
        }
    }
}

object RelayConfigStore {
    private const val DIR = "relay"
    private const val NAME = "config.json"

    // Hard-coded release values (D55 B). The placeholder pin is never provisioned, so a release
    // build without a real relay key fails closed and does not connect.
    const val RELEASE_ENDPOINT = "wss://relay.ldah.internal:8443"
    const val PLACEHOLDER_PIN = "0000000000000000000000000000000000000000000000000000000000000000"
    const val RELEASE_SPKI_SHA256 = PLACEHOLDER_PIN
    const val RELEASE_PUBLIC_KEY_SPKI = ""
    const val RELEASE_SIGNING_KEY_ID = "relay-prod-1"

    val RELEASE = RelayConfig(
        endpoint = RELEASE_ENDPOINT,
        spkiSha256 = RELEASE_SPKI_SHA256,
        relayPublicKeySpki = RELEASE_PUBLIC_KEY_SPKI,
        devicePort = 5555,
        heartbeatMs = 5000,
        signingKeyId = RELEASE_SIGNING_KEY_ID,
    )

    fun file(context: Context): File = File(File(context.filesDir, DIR), NAME)

    fun isDebuggable(context: Context): Boolean =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    /** Release: hard-coded constants. Debug: `files/relay/config.json` when present, else release. */
    fun load(context: Context): RelayConfig {
        if (!isDebuggable(context)) return RELEASE
        val file = file(context)
        if (!file.isFile) return RELEASE
        return runCatching { fromJson(file.readText()) }.getOrElse { RELEASE }
    }

    fun fromJson(text: String): RelayConfig {
        val obj = JsonParser.parse(text) as? JsonValue.Obj ?: error("relay config is not a JSON object")
        fun str(key: String): String =
            (obj.fields[key] as? JsonValue.Str)?.value ?: error("relay config missing $key")
        fun int(key: String, default: Int): Int =
            (obj.fields[key] as? JsonValue.Num)?.value?.toInt() ?: default
        return RelayConfig(
            endpoint = str("endpoint"),
            spkiSha256 = str("spki_sha256").lowercase(),
            relayPublicKeySpki = str("relay_public_key"),
            devicePort = int("device_port", 5555),
            heartbeatMs = int("heartbeat_ms", 5000).toLong(),
            signingKeyId = (obj.fields["signing_key_id"] as? JsonValue.Str)?.value ?: "relay-1",
        )
    }
}
