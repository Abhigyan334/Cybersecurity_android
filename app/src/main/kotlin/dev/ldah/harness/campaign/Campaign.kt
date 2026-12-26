package dev.ldah.harness.campaign

import dev.ldah.harness.audit.AuditRows
import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import dev.ldah.harness.relay.IsoTime
import java.io.File
import java.security.MessageDigest

/**
 * D68 A: campaign state machine.
 *
 *   active -> hold -> active -> released -> (ends_at) -> campaign_ended
 *
 * `hold` ends active sessions and stops tunnel opens; the enrollment stays (reversible).
 * `released` is the D13 release (enrollment deleted, every family except enrollment denied).
 * `campaign_ended` is the relay-time deadline `campaign.ends_at` or the end of a release.
 */
enum class CampaignPhase(val wire: String) {
    ACTIVE("active"),
    HOLD("hold"),
    RELEASED("released"),
    ENDED("campaign_ended"),
    ;

    companion object {
        fun fromWire(value: String?): CampaignPhase = entries.firstOrNull { it.wire == value } ?: ACTIVE
    }
}

/** D68 A: persists the campaign phase in `files/campaign/state.json` across restarts. */
class CampaignStore(private val file: File) {
    fun load(): CampaignPhase {
        if (!file.isFile) return CampaignPhase.ACTIVE
        val text = runCatching { file.readText() }.getOrNull() ?: return CampaignPhase.ACTIVE
        val parsed = runCatching { JsonParser.parse(text) as? JsonValue.Obj }.getOrNull() ?: return CampaignPhase.ACTIVE
        return CampaignPhase.fromWire((parsed.fields["state"] as? JsonValue.Str)?.value)
    }

    fun save(phase: CampaignPhase) {
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(
                Rfc8785.canonicalize(
                    JsonValue.Obj(
                        linkedMapOf(
                            "state" to JsonValue.Str(phase.wire),
                            "updated_at" to JsonValue.Str(AuditRows.nowIso()),
                        ),
                    ),
                ),
            )
        }
    }

    companion object {
        fun file(context: android.content.Context): File =
            File(File(context.filesDir, "campaign"), "state.json")
    }
}

/** D68 B: the signed release challenge the relay sends; contains the hash of the code, never the code. */
data class ReleaseChallenge(
    val challengeId: String,
    val codeHash: String,
    val expiresAt: String,
    val expiresAtMs: Long,
    val approvalRefs: List<String>,
    val commandId: String,
    val signingKeyId: String?,
    val attempts: Int = 0,
)

/** Persists the current release challenge in `files/campaign/challenge.json`. */
class ReleaseChallengeStore(private val file: File) {
    fun load(): ReleaseChallenge? {
        if (!file.isFile) return null
        val text = runCatching { file.readText() }.getOrNull() ?: return null
        val obj = runCatching { JsonParser.parse(text) as? JsonValue.Obj }.getOrNull() ?: return null
        val fields = obj.fields
        val challengeId = (fields["challenge_id"] as? JsonValue.Str)?.value ?: return null
        val codeHash = (fields["code_hash"] as? JsonValue.Str)?.value ?: return null
        val expiresAt = (fields["expires_at"] as? JsonValue.Str)?.value ?: return null
        val expiresAtMs = IsoTime.parseMillis(expiresAt) ?: return null
        val commandId = (fields["command_id"] as? JsonValue.Str)?.value ?: return null
        val signingKeyId = (fields["signing_key_id"] as? JsonValue.Str)?.value
        val refs = (fields["approval_refs"] as? JsonValue.Arr)?.items
            ?.mapNotNull { (it as? JsonValue.Str)?.value }
            ?: emptyList()
        val attempts = (fields["attempts"] as? JsonValue.Num)?.value?.toInt() ?: 0
        return ReleaseChallenge(challengeId, codeHash, expiresAt, expiresAtMs, refs, commandId, signingKeyId, attempts)
    }

    fun save(challenge: ReleaseChallenge) {
        runCatching {
            file.parentFile?.mkdirs()
            val fields = linkedMapOf<String, JsonValue>(
                "challenge_id" to JsonValue.Str(challenge.challengeId),
                "code_hash" to JsonValue.Str(challenge.codeHash),
                "expires_at" to JsonValue.Str(challenge.expiresAt),
                "approval_refs" to JsonValue.Arr(challenge.approvalRefs.map { JsonValue.Str(it) }),
                "command_id" to JsonValue.Str(challenge.commandId),
                "attempts" to JsonValue.Num(challenge.attempts.toDouble()),
            )
            challenge.signingKeyId?.let { fields["signing_key_id"] = JsonValue.Str(it) }
            file.writeText(Rfc8785.canonicalize(JsonValue.Obj(fields)))
        }
    }

    fun clear() {
        runCatching { file.delete() }
    }

    companion object {
        fun file(context: android.content.Context): File =
            File(File(context.filesDir, "campaign"), "challenge.json")
    }
}

/** D68 B: release code hash rule (same as relay/src/release.ts): SHA-256 of `<challenge_id>:<code>`. */
object ReleaseCodes {
    private val SIX_DIGITS = Regex("^[0-9]{6}$")

    fun isSixDigits(code: String): Boolean = SIX_DIGITS.matches(code)

    fun hash(challengeId: String, code: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$challengeId:$code".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

enum class ReleaseVerdict {
    ACCEPTED,
    WRONG_CODE,
    EXPIRED,
    INVALID_CODE,
    NO_CHALLENGE,
    ALREADY_RELEASED,
}

data class ReleaseEvaluation(val verdict: ReleaseVerdict, val attempts: Int)

/** D68 B: verifies typed digits against the stored challenge hash and expiry. Pure logic. */
object ReleaseEvaluator {
    fun evaluate(challenge: ReleaseChallenge?, code: String, nowMs: Long): ReleaseEvaluation {
        if (challenge == null) return ReleaseEvaluation(ReleaseVerdict.NO_CHALLENGE, 0)
        val attempts = challenge.attempts + 1
        if (nowMs > challenge.expiresAtMs) return ReleaseEvaluation(ReleaseVerdict.EXPIRED, attempts)
        if (!ReleaseCodes.isSixDigits(code)) return ReleaseEvaluation(ReleaseVerdict.INVALID_CODE, attempts)
        val expected = ReleaseCodes.hash(challenge.challengeId, code)
        if (expected != challenge.codeHash) return ReleaseEvaluation(ReleaseVerdict.WRONG_CODE, attempts)
        return ReleaseEvaluation(ReleaseVerdict.ACCEPTED, challenge.attempts)
    }
}
