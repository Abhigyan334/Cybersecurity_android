package dev.ldah.harness.relay

import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import dev.ldah.harness.transport.Transport
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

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
    // D66: requester seat/operator and the D8 approval record ids (>= 2 for a destructive action).
    val operatorId: String? = null,
    val seatId: String? = null,
    val approvalRefs: List<String> = emptyList(),
    // D74: transport that carried the envelope (relay | p2p); copied to audit rows.
    val transport: String = Transport.RELAY,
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
        publicKey: Ed25519PublicKey,
        expectedDeviceId: String,
        nowMs: Long = System.currentTimeMillis(),
        // D74: the envelope must name the transport that carried it.
        expectedTransport: String = Transport.RELAY,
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
        // D66: approval_refs must be an array of non-empty strings (empty allowed on non-destructive commands).
        val approvalRefs: List<String> = when (val refs = envelope.fields["approval_refs"]) {
            null, is JsonValue.Null -> emptyList()
            is JsonValue.Arr -> {
                val out = ArrayList<String>()
                for (item in refs.items) {
                    val value = (item as? JsonValue.Str)?.value
                    if (value.isNullOrEmpty()) return reject("approval_refs must be an array of non-empty strings")
                    out.add(value)
                }
                out
            }
            else -> return reject("approval_refs must be an array of non-empty strings")
        }
        val transport = text("transport") ?: return reject("missing transport")
        if (transport !in Transport.VALUES) return reject("transport must be relay or p2p")
        if (transport != expectedTransport) return reject("transport does not match the $expectedTransport channel")
        val operatorId = text("operator_id")
        val seatId = text("seat_id")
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
                operatorId = operatorId,
                seatId = seatId,
                approvalRefs = approvalRefs,
                transport = transport,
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
