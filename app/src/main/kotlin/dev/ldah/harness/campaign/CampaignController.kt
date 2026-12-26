package dev.ldah.harness.campaign

import android.content.Context
import android.util.Log
import dev.ldah.harness.HarnessGuardrails
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.commands.ShellConnection
import dev.ldah.harness.enrollment.EnrollmentLoad
import dev.ldah.harness.enrollment.EnrollmentStore
import dev.ldah.harness.relay.IsoTime
import dev.ldah.harness.relay.RelayAudit
import dev.ldah.harness.relay.VerifiedCommand
import dev.ldah.harness.scope.ScopeGate
import java.io.File
import java.util.UUID

/** D68 B: outcome of one typed release code attempt (Settings screen). */
data class ReleaseSubmitResult(
    val verdict: ReleaseVerdict,
    val attempts: Int,
    val effects: Map<String, JsonValue> = emptyMap(),
)

/**
 * D68: campaign lifecycle and the D13 release flow on the harness.
 *
 * - `hold_campaign` / `resume_campaign` (operator role): ends active sessions, closes tunnels
 *   and stops tunnel opens while held; the enrollment record stays. Reversible.
 * - `campaign.ended` (relay time `campaign.ends_at`): ends sessions and blocks every family
 *   except enrollment.
 * - `release.challenge`: stores only the code hash, expiry and the two approval refs; the
 *   plaintext code never reaches the device.
 * - The typed digits are verified locally against the hash and expiry. Wrong or expired
 *   codes are audited and counted; no release happens. On success the harness runs the
 *   release effect set, deletes the enrollment record (UNENROLLED) and writes
 *   `release_code_entered`, `session_ended` and `campaign_ended` rows.
 */
class CampaignController(
    private val context: Context?,
    private val audit: RelayAudit,
    private val gate: ScopeGate,
    private val store: CampaignStore,
    private val challengeStore: ReleaseChallengeStore?,
    private val shell: ShellConnection?,
    private val deviceId: String?,
    private val closeTunnel: (String) -> Unit = {},
    private val endSessions: (String) -> Unit = {},
    // D71 F: release and campaign end also disarm (guards, self-heal, keep-alive FGS, watchdog).
    private val disarmPersistence: (String) -> Unit = {},
    private val log: (String) -> Unit = {},
) {
    private val lock = Any()

    @Volatile
    var phase: CampaignPhase = store.load()
        private set

    private var deadlineScheduled = false

    init {
        gate.campaignPhase = phase
        if (phase != CampaignPhase.ACTIVE) log("LDAH_CAMPAIGN_STATE phase=${phase.wire} source=store")
    }

    private fun setPhase(next: CampaignPhase) {
        phase = next
        gate.campaignPhase = next
        store.save(next)
    }

    /** D68 A: hold_campaign (operator role, no approvals). Ends sessions, closes tunnels. */
    fun hold(command: VerifiedCommand): String? = synchronized(lock) {
        when (phase) {
            CampaignPhase.RELEASED, CampaignPhase.ENDED -> return "campaign_ended"
            CampaignPhase.HOLD -> return null
            CampaignPhase.ACTIVE -> Unit
        }
        setPhase(CampaignPhase.HOLD)
        audit.holdCampaign(command)
        endSessions("campaign_held")
        closeTunnel("campaign_held")
        log("LDAH_CAMPAIGN_HELD operator=${command.operatorId ?: ""} session=${command.sessionId}")
        null
    }

    /** D68 A: resume_campaign (operator role, no approvals). Reversible from hold only. */
    fun resume(command: VerifiedCommand): String? = synchronized(lock) {
        when (phase) {
            CampaignPhase.RELEASED, CampaignPhase.ENDED -> return "campaign_ended"
            CampaignPhase.ACTIVE -> return null
            CampaignPhase.HOLD -> Unit
        }
        setPhase(CampaignPhase.ACTIVE)
        audit.resumeCampaign(command)
        log("LDAH_CAMPAIGN_RESUMED operator=${command.operatorId ?: ""} session=${command.sessionId}")
        null
    }

    /**
     * D68 A: campaign.ends_at reached (relay time). Ends sessions, closes tunnels, writes
     * `campaign_ended` and blocks every family except enrollment.
     */
    fun ended(command: VerifiedCommand? = null, reason: String = "campaign_ends_at"): String? = synchronized(lock) {
        when (phase) {
            CampaignPhase.ENDED -> return null
            CampaignPhase.RELEASED -> {
                setPhase(CampaignPhase.ENDED)
                audit.campaignEnded(
                    reason = reason,
                    commandId = command?.commandId,
                    signingKeyId = command?.signingKeyId,
                    after = linkedMapOf(
                        "reason" to JsonValue.Str(reason),
                        "state" to JsonValue.Str(CampaignPhase.ENDED.wire),
                    ),
                )
                log("LDAH_CAMPAIGN_ENDED reason=$reason state=from_released")
                disarmPersistence(reason)
                return null
            }
            CampaignPhase.ACTIVE, CampaignPhase.HOLD -> Unit
        }
        setPhase(CampaignPhase.ENDED)
        audit.campaignEnded(
            reason = reason,
            commandId = command?.commandId,
            signingKeyId = command?.signingKeyId,
            after = linkedMapOf(
                "reason" to JsonValue.Str(reason),
                "state" to JsonValue.Str(CampaignPhase.ENDED.wire),
            ),
        )
        endSessions("campaign_ended")
        closeTunnel("campaign_ended")
        disarmPersistence(reason)
        log("LDAH_CAMPAIGN_ENDED reason=$reason")
        null
    }

    /** D68 A: local timer for the relay-sent `campaign_ends_at` (defense in depth). */
    fun scheduleEndsAt(endsAtMs: Long) {
        synchronized(lock) {
            if (deadlineScheduled) return
            deadlineScheduled = true
        }
        val delay = endsAtMs - System.currentTimeMillis()
        Thread({
            try {
                if (delay > 0) Thread.sleep(delay)
            } catch (e: InterruptedException) {
                return@Thread
            }
            val result = ended(null, "campaign_ends_at")
            log("LDAH_CAMPAIGN_DEADLINE task ends_at_ms=$endsAtMs outcome=${result ?: "ok"}")
        }, "ldah-campaign-deadline").apply { isDaemon = true }.start()
    }

    /** D68 B: signed release.challenge from the relay: hash + expiry only, never the code. */
    fun releaseChallenge(command: VerifiedCommand): String? = synchronized(lock) {
        if (phase == CampaignPhase.RELEASED || phase == CampaignPhase.ENDED) return "campaign_ended"
        val fields = command.params.fields
        val challengeId = (fields["challenge_id"] as? JsonValue.Str)?.value?.takeIf { it.isNotEmpty() }
            ?: return "invalid_challenge"
        val codeHash = (fields["code_hash"] as? JsonValue.Str)?.value?.takeIf { HEX_64.matches(it) }
            ?: return "invalid_challenge"
        val expiresAt = (fields["expires_at"] as? JsonValue.Str)?.value ?: return "invalid_challenge"
        val expiresAtMs = IsoTime.parseMillis(expiresAt) ?: return "invalid_challenge"
        val refs = command.approvalRefs.filter { it.isNotEmpty() }.distinct()
        if (refs.size < REQUIRED_APPROVAL_REFS) return "approval_required"
        val storeX = challengeStore ?: return "invalid_challenge"
        storeX.save(
            ReleaseChallenge(
                challengeId = challengeId,
                codeHash = codeHash,
                expiresAt = expiresAt,
                expiresAtMs = expiresAtMs,
                approvalRefs = refs,
                commandId = command.commandId,
                signingKeyId = command.signingKeyId,
            ),
        )
        audit.releaseRequested(command)
        log("LDAH_RELEASE_CHALLENGE challenge_id=$challengeId expires_at=$expiresAt approval_refs=${refs.size}")
        null
    }

    /** D68 B: the digits typed on the harness Settings screen. */
    fun submitReleaseCode(rawDigits: String, nowMs: Long = System.currentTimeMillis()): ReleaseSubmitResult =
        synchronized(lock) {
            val code = rawDigits.trim()
            if (phase == CampaignPhase.RELEASED || phase == CampaignPhase.ENDED) {
                return ReleaseSubmitResult(ReleaseVerdict.ALREADY_RELEASED, 0)
            }
            val challenge = challengeStore?.load()
                ?: return ReleaseSubmitResult(ReleaseVerdict.NO_CHALLENGE, 0)
            val evaluation = ReleaseEvaluator.evaluate(challenge, code, nowMs)
            when (evaluation.verdict) {
                ReleaseVerdict.ACCEPTED -> {
                    // D71 F: release disarms persistence before the release effect set turns
                    // accessibility off, so self-heal cannot re-enable it.
                    disarmPersistence("release")
                    val effects = applyReleaseEffects()
                    challengeStore.clear()
                    setPhase(CampaignPhase.RELEASED)
                    audit.releaseCodeEntered(
                        challenge = challenge,
                        accepted = true,
                        errorCode = null,
                        attempts = evaluation.attempts,
                    )
                    val after = LinkedHashMap<String, JsonValue>(effects)
                    after["reason"] = JsonValue.Str("release")
                    audit.campaignEnded(
                        reason = "release",
                        approvalRefs = challenge.approvalRefs,
                        commandId = UUID.randomUUID().toString(),
                        signingKeyId = challenge.signingKeyId,
                        after = after,
                    )
                    // D13: end active sessions and close tunnels after the release rows,
                    // so the ledger reads release_code_entered -> campaign_ended -> session_ended.
                    endSessions("released")
                    closeTunnel("released")
                    log(
                        "LDAH_RELEASE_COMPLETED challenge_id=${challenge.challengeId} " +
                            "attempts=${evaluation.attempts} effects=${effects.keys.sorted().joinToString(",")}",
                    )
                    ReleaseSubmitResult(ReleaseVerdict.ACCEPTED, evaluation.attempts, effects)
                }
                ReleaseVerdict.WRONG_CODE, ReleaseVerdict.INVALID_CODE, ReleaseVerdict.EXPIRED -> {
                    challengeStore.save(challenge.copy(attempts = evaluation.attempts))
                    val errorCode =
                        if (evaluation.verdict == ReleaseVerdict.EXPIRED) "code_expired" else "wrong_code"
                    audit.releaseCodeEntered(
                        challenge = challenge,
                        accepted = false,
                        errorCode = errorCode,
                        attempts = evaluation.attempts,
                    )
                    log(
                        "LDAH_RELEASE_CODE_REJECTED reason=$errorCode attempts=${evaluation.attempts} " +
                            "challenge_id=${challenge.challengeId}",
                    )
                    ReleaseSubmitResult(evaluation.verdict, evaluation.attempts)
                }
                ReleaseVerdict.NO_CHALLENGE -> ReleaseSubmitResult(ReleaseVerdict.NO_CHALLENGE, 0)
                ReleaseVerdict.ALREADY_RELEASED -> ReleaseSubmitResult(ReleaseVerdict.ALREADY_RELEASED, 0)
            }
        }

    /**
     * D68 B: release effect set. Each step is recorded in the ledger row `after_state`:
     * revoke WRITE_SECURE_SETTINGS, remove the device admin, disable the accessibility
     * service, destroy the credential vault (when it exists) and delete the enrollment record.
     */
    private fun applyReleaseEffects(): Map<String, JsonValue> {
        val effects = LinkedHashMap<String, JsonValue>()
        val app = context
        val pkg = app?.packageName?.takeIf { it.isNotBlank() } ?: "dev.ldah.harness"
        fun shellStep(name: String, command: String) {
            val connection = shell
            if (connection == null) {
                effects[name] = JsonValue.Str("shell_unavailable")
                log("LDAH_RELEASE_EFFECT $name=shell_unavailable")
                return
            }
            val result = runCatching { connection.exec(command) }.getOrNull()
            val value = when {
                result == null -> "shell_unavailable"
                result.exitCode == 0 -> "ok"
                else -> "exit_${result.exitCode}"
            }
            effects[name] = JsonValue.Str(value)
            log("LDAH_RELEASE_EFFECT $name=$value")
        }
        shellStep("revoke_write_secure_settings", "pm revoke $pkg android.permission.WRITE_SECURE_SETTINGS")
        shellStep("remove_device_admin", "dpm remove-active-admin $pkg/.persistence.HarnessDeviceAdminReceiver")
        shellStep("disable_accessibility", "settings delete secure enabled_accessibility_services")
        shellStep("accessibility_off", "settings put secure accessibility_enabled 0")

        var vaultPresent = false
        var vaultDestroyed = true
        if (app != null) {
            val vaultFile = File(File(app.filesDir, "vault"), "credentials.json")
            vaultPresent = vaultFile.isFile
            if (vaultPresent) vaultDestroyed = vaultFile.delete()
        }
        effects["credential_vault_present"] = JsonValue.Bool(vaultPresent)
        effects["credential_vault_destroyed"] = JsonValue.Bool(vaultDestroyed)

        var enrollmentRemoved = false
        if (app != null) {
            val file = EnrollmentStore.file(app)
            if (file.exists()) file.delete()
            enrollmentRemoved = !file.exists()
        }
        effects["enrollment_removed"] = JsonValue.Bool(enrollmentRemoved)
        log("LDAH_RELEASE_EFFECTS pkg=$pkg enrollment_removed=$enrollmentRemoved")
        return effects
    }

    companion object {
        private val HEX_64 = Regex("^[0-9a-f]{64}$")
        private const val REQUIRED_APPROVAL_REFS = 2
    }
}

/**
 * D68 B: bridge between the Settings screen and the running relay/campaign controller.
 * RelayRunner attaches its controller (with the shell connection and tunnel/session hooks);
 * `ensure` builds a minimal fallback from the guardrails when called on its own.
 */
object ReleaseRuntime {
    @Volatile
    private var controller: CampaignController? = null

    fun attach(c: CampaignController) {
        controller = c
    }

    fun current(): CampaignController? = controller

    fun ensure(context: Context): CampaignController {
        controller?.let { return it }
        synchronized(this) {
            controller?.let { return it }
            val app = context.applicationContext ?: context
            val guard = HarnessGuardrails.init(app)
            val record = (guard.enrollment as? EnrollmentLoad.Enrolled)?.record
            val audit = RelayAudit(guard.ledger, record?.deviceId, guard.campaignId, guard.hostName)
            val created = CampaignController(
                context = app,
                audit = audit,
                gate = guard.scopeGate,
                store = CampaignStore(CampaignStore.file(app)),
                challengeStore = ReleaseChallengeStore(ReleaseChallengeStore.file(app)),
                shell = null,
                deviceId = record?.deviceId,
                log = { line -> Log.i("LdahRelay", line) },
            )
            controller = created
            return created
        }
    }
}
