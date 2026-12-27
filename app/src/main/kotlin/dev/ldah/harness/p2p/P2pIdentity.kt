package dev.ldah.harness.p2p

import android.content.Context
import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import dev.ldah.harness.relay.RelayBase64
import java.io.File
import java.security.SecureRandom

/**
 * D77/D87: harness identity key (Ed25519 seed, 32 bytes) used to sign the session binding on
 * the data channel. Held app-private in `files/p2p/identity.json`; it is not a seat key and
 * never leaves the device. The controller verifies the binding against the harness public key
 * carried on the offer frame, whose authenticity is proven by [dev.ldah.harness.transport.P2pArmProof]
 * (HMAC keyed by the per-arm code).
 */
object P2pIdentity {
    private const val DIR = "p2p"
    private const val NAME = "identity.json"
    private const val BYTES = 32

    fun file(context: Context): File = File(File(context.filesDir, DIR), NAME)

    @Synchronized
    fun loadOrCreate(context: Context): ByteArray {
        val f = file(context)
        if (f.isFile) {
            val text = runCatching { f.readText() }.getOrNull()
            val obj = text?.let { runCatching { JsonParser.parse(it) as? JsonValue.Obj }.getOrNull() }
            val seed = (obj?.fields?.get("identity_seed") as? JsonValue.Str)?.value?.let { RelayBase64.decode(it) }
            if (seed != null && seed.size == BYTES) return seed
        }
        val seed = ByteArray(BYTES).also { SecureRandom().nextBytes(it) }
        runCatching {
            f.parentFile?.mkdirs()
            f.writeText(
                Rfc8785.canonicalize(
                    JsonValue.Obj(linkedMapOf("identity_seed" to JsonValue.Str(RelayBase64.encode(seed)))),
                ),
            )
        }
        return seed
    }
}
