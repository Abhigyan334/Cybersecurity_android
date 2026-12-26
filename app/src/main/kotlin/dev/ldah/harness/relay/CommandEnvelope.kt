package dev.ldah.harness.relay

import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.SignatureException
import java.security.Security
import java.security.spec.X509EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * D55 B: Ed25519 verification of relay-signed commands.
 *
 * The pinned relay public key arrives as Base64 SPKI DER. Platform "Ed25519" is used when
 * present (API 33+); otherwise Conscrypt (already shipped for pairing) provides it.
 */
object Ed25519Keys {
    fun publicKeyFromSpki(spkiBase64: String): PublicKey {
        val spec = X509EncodedKeySpec(RelayBase64.decode(spkiBase64) ?: error("relay public key is not base64"))
        return try {
            KeyFactory.getInstance("Ed25519").generatePublic(spec)
        } catch (t: Throwable) {
            ensureConscrypt()
            KeyFactory.getInstance("Ed25519", "Conscrypt").generatePublic(spec)
        }
    }

    fun verify(publicKey: PublicKey, message: ByteArray, signature: ByteArray): Boolean {
        val sig = try {
            Signature.getInstance("Ed25519")
        } catch (t: Throwable) {
            ensureConscrypt()
            Signature.getInstance("Ed25519", "Conscrypt")
        }
        sig.initVerify(publicKey)
        sig.update(message)
        return try {
            sig.verify(signature)
        } catch (t: SignatureException) {
            false
        }
    }

    private fun ensureConscrypt() {
        if (Security.getProvider("Conscrypt") == null) {
            Security.addProvider(org.conscrypt.Conscrypt.newProvider())
        }
    }
}

/** A command envelope that passed signature and field checks. */
data class VerifiedCommand(
    val commandId: String,
    val command: String,
    val commandFamily: String,
    val deviceId: String,
    val campaignId: String,
    val sessionId: String,
    val params: JsonValue.Obj,
    val optionsHash: String,
    val issuedAt: String,
    val expiresAt: String,
    val signingKeyId: String,
)

/** Result of verifying one relay `command` message. */
sealed interface EnvelopeCheck {
    data class Valid(val command: VerifiedCommand) : EnvelopeCheck

    data class Rejected(
        val errorCode: String,
        val reason: String,
        val command: String?,
        val commandId: String?,
        val signingKeyId: String?,
    ) : EnvelopeCheck
}

/**
 * Verifies the wire message `{"type":"command","envelope":{...},"signature":"<base64>"}`.
 * The signature is Ed25519 over the RFC 8785 canonical JSON of `envelope`, UTF-8, no whitespace.
 * Anything unsigned or wrongly signed is rejected; the caller writes `command_rejected`.
 */
object CommandEnvelopeVerifier {
    const val ERR_UNSIGNED = "unsigned"
    const val ERR_SIGNATURE_INVALID = "signature_invalid"
    const val ERR_ENVELOPE_INVALID = "envelope_invalid"
    const val ERR_ENVELOPE_EXPIRED = "envelope_expired"

    private val HEX_64 = Regex("^[0-9a-f]{64}$")

    fun verify(
        message: JsonValue.Obj,
        publicKey: PublicKey,
        expectedDeviceId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): EnvelopeCheck {
        val envelope = message.fields["envelope"] as? JsonValue.Obj
            ?: return EnvelopeCheck.Rejected(ERR_ENVELOPE_INVALID, "command message has no envelope object", null, null, null)
        val command = (envelope.fields["command"] as? JsonValue.Str)?.value
        val commandId = (envelope.fields["command_id"] as? JsonValue.Str)?.value
        val signingKeyId = (envelope.fields["signing_key_id"] as? JsonValue.Str)?.value
        val signatureValue = message.fields["signature"]
        val signatureText = (signatureValue as? JsonValue.Str)?.value
        if (signatureText.isNullOrEmpty()) {
            return EnvelopeCheck.Rejected(ERR_UNSIGNED, "command message has no signature", command, commandId, signingKeyId)
        }
        val signature = RelayBase64.decode(signatureText)
            ?: return EnvelopeCheck.Rejected(ERR_SIGNATURE_INVALID, "signature is not base64", command, commandId, signingKeyId)
        val signedBytes = Rfc8785.canonicalize(envelope).toByteArray(Charsets.UTF_8)
        val verified = runCatching { Ed25519Keys.verify(publicKey, signedBytes, signature) }.getOrDefault(false)
        if (!verified) {
            return EnvelopeCheck.Rejected(
                ERR_SIGNATURE_INVALID,
                "signature does not verify against the pinned relay public key",
                command,
                commandId,
                signingKeyId,
            )
        }

        fun text(key: String): String? = (envelope.fields[key] as? JsonValue.Str)?.value?.takeIf { it.isNotEmpty() }

        fun reject(reason: String): EnvelopeCheck.Rejected =
            EnvelopeCheck.Rejected(ERR_ENVELOPE_INVALID, reason, command, commandId, signingKeyId)

        val version = (envelope.fields["envelope_version"] as? JsonValue.Num)?.value
        if (version != 1.0) return reject("unsupported envelope_version")
        val commandName = text("command") ?: return reject("missing command")
        val commandIdentifier = text("command_id") ?: return reject("missing command_id")
        val keyId = text("signing_key_id") ?: return reject("missing signing_key_id")
        val family = text("command_family") ?: return reject("missing command_family")
        val deviceId = text("device_id") ?: return reject("missing device_id")
        val campaignId = text("campaign_id") ?: return reject("missing campaign_id")
        val sessionId = text("session_id") ?: return reject("missing session_id")
        val optionsHash = text("options_hash") ?: return reject("missing options_hash")
        val issuedAt = text("issued_at") ?: return reject("missing issued_at")
        val expiresAt = text("expires_at") ?: return reject("missing expires_at")
        val params = envelope.fields["params"] as? JsonValue.Obj ?: return reject("missing params object")
        if (deviceId != expectedDeviceId) return reject("device_id does not match this device")
        if (!HEX_64.matches(optionsHash)) return reject("options_hash is not 64 lowercase hex characters")
        val expiresMillis = IsoTime.parseMillis(expiresAt) ?: return reject("expires_at is not a date-time")
        if (IsoTime.parseMillis(issuedAt) == null) return reject("issued_at is not a date-time")
        if (nowMs > expiresMillis) {
            return EnvelopeCheck.Rejected(ERR_ENVELOPE_EXPIRED, "command envelope has expired", commandName, commandIdentifier, keyId)
        }
        return EnvelopeCheck.Valid(
            VerifiedCommand(
                commandId = commandIdentifier,
                command = commandName,
                commandFamily = family,
                deviceId = deviceId,
                campaignId = campaignId,
                sessionId = sessionId,
                params = params,
                optionsHash = optionsHash,
                issuedAt = issuedAt,
                expiresAt = expiresAt,
                signingKeyId = keyId,
            ),
        )
    }
}

/** ISO-8601 UTC timestamps with or without milliseconds, as produced by the relay (JavaScript toISOString). */
object IsoTime {
    private val FORMATS = listOf("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'")

    fun parseMillis(text: String): Long? {
        for (pattern in FORMATS) {
            val format = SimpleDateFormat(pattern, Locale.US)
            format.timeZone = TimeZone.getTimeZone("UTC")
            format.isLenient = false
            try {
                return format.parse(text)?.time
            } catch (t: Throwable) {
                // try next format
            }
        }
        return null
    }
}
