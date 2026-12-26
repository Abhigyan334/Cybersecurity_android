package dev.ldah.harness.campaign

import dev.ldah.harness.audit.AuditLedger
import dev.ldah.harness.audit.InMemoryAuditRowSink
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.commands.ShellConnection
import dev.ldah.harness.commands.ShellResult
import dev.ldah.harness.enrollment.EnrollmentStore
import dev.ldah.harness.relay.RelayAudit
import dev.ldah.harness.relay.VerifiedCommand
import dev.ldah.harness.scope.CommandFamily
import dev.ldah.harness.scope.ScopeGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** D68: campaign lifecycle and the D13 release flow through CampaignController (Robolectric). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CampaignControllerTest {

    private val app get() = RuntimeEnvironment.getApplication()

    private val enrollmentJson =
        """{"enrollment_id":"11111111-1111-4111-8111-111111111111","device_id":"LAB-DEV-01",""" +
            """"device_class":"LAB_INFRA","campaign_id":"campaign-1","lab_networks":[],"enrolled_at":"2026-12-26T00:00:00Z"}"""

    private fun command(
        command: String,
        params: Map<String, JsonValue> = emptyMap(),
        approvalRefs: List<String> = emptyList(),
        operatorId: String? = "op-a",
        commandId: String = java.util.UUID.randomUUID().toString(),
    ): VerifiedCommand = VerifiedCommand(
        commandId = commandId,
        command = command,
        commandFamily = "campaign",
        deviceId = "LAB-DEV-01",
        campaignId = "campaign-1",
        sessionId = "session-1",
        params = JsonValue.Obj(params),
        optionsHash = "a".repeat(64),
        issuedAt = "2026-12-26T09:00:00.000Z",
        expiresAt = "2026-12-26T09:01:00.000Z",
        signingKeyId = "relay-1",
        operatorId = operatorId,
        seatId = "seat-a",
        approvalRefs = approvalRefs,
    )

    private class Fixture {
        val ledger = AuditLedger(InMemoryAuditRowSink())
        val gate = ScopeGate(dev.ldah.harness.enrollment.DeviceClass.LAB_INFRA)
        val audit = RelayAudit(ledger, "LAB-DEV-01", "campaign-1", "ldah-admin@LAB-01")
        val shellCommands = ArrayList<String>()
        val shell = ShellConnection { cmd ->
            shellCommands.add(cmd)
            ShellResult(0, "ok")
        }
        val closedTunnels = ArrayList<String>()
        val endedSessions = ArrayList<String>()
    }

    private fun controller(fx: Fixture, challengeStore: ReleaseChallengeStore): CampaignController {
        val dir = java.io.File(app.filesDir, "campaign").apply { mkdirs() }
        return CampaignController(
            context = app,
            audit = fx.audit,
            gate = fx.gate,
            store = CampaignStore(java.io.File(dir, "state.json")),
            challengeStore = challengeStore,
            shell = fx.shell,
            deviceId = "LAB-DEV-01",
            closeTunnel = { reason -> fx.closedTunnels.add(reason) },
            endSessions = { reason -> fx.endedSessions.add(reason) },
        )
    }

    private fun events(fx: Fixture): List<String> =
        fx.ledger.rows().map { (it.fields["event_type"] as JsonValue.Str).value }

    private fun writeEnrollment() {
        val file = EnrollmentStore.file(app)
        file.parentFile?.mkdirs()
        file.writeText(enrollmentJson)
    }

    @Test
    fun holdAndResumeEndSessionsCloseTunnelsAndKeepEnrollment() {
        writeEnrollment()
        val fx = Fixture()
        val store = ReleaseChallengeStore(java.io.File(app.filesDir, "campaign/challenge.json"))
        val c = controller(fx, store)

        assertNull(c.hold(command("campaign.hold", operatorId = "op-a")))
        assertEquals(CampaignPhase.HOLD, c.phase)
        assertEquals(ScopeGate.DENY_CAMPAIGN_HELD, fx.gate.relayTunnelDenial())
        assertEquals(listOf("campaign_held"), fx.endedSessions)
        assertEquals(listOf("campaign_held"), fx.closedTunnels)
        assertTrue(EnrollmentStore.file(app).isFile)
        val holdRow = fx.ledger.rows().last()
        assertEquals("hold_campaign", (holdRow.fields["event_type"] as JsonValue.Str).value)
        assertEquals("operator", (holdRow.fields["actor_type"] as JsonValue.Str).value)
        assertEquals("op-a", (holdRow.fields["operator_id"] as JsonValue.Str).value)
        assertEquals("campaign", (holdRow.fields["command_family"] as JsonValue.Str).value)

        // Hold is idempotent (no second row).
        assertNull(c.hold(command("campaign.hold")))
        assertEquals(1, events(fx).count { it == "hold_campaign" })

        assertNull(c.resume(command("campaign.resume", operatorId = "op-a")))
        assertEquals(CampaignPhase.ACTIVE, c.phase)
        assertNull(fx.gate.relayTunnelDenial())
        assertEquals("resume_campaign", events(fx).last())
    }

    @Test
    fun releaseChallengeWrongCodeAuditedThenCorrectCodeReleases() {
        writeEnrollment()
        val fx = Fixture()
        val challengeStore = ReleaseChallengeStore(java.io.File(app.filesDir, "campaign/challenge.json"))
        val c = controller(fx, challengeStore)
        val now = System.currentTimeMillis()
        val expires = java.util.Date(now + 600_000).toInstant().toString()
        val challengeId = "challenge-1"
        val refs = listOf("approval-record-1", "approval-record-2")

        // Fewer than two approval refs is rejected; no challenge is stored.
        assertEquals(
            "approval_required",
            c.releaseChallenge(
                command(
                    "release.challenge",
                    mapOf(
                        "challenge_id" to JsonValue.Str(challengeId),
                        "code_hash" to JsonValue.Str(ReleaseCodes.hash(challengeId, "123456")),
                        "expires_at" to JsonValue.Str(expires),
                    ),
                    approvalRefs = listOf("only-one"),
                ),
            ),
        )
        assertNull(challengeStore.load())

        assertNull(
            c.releaseChallenge(
                command(
                    "release.challenge",
                    mapOf(
                        "challenge_id" to JsonValue.Str(challengeId),
                        "code_hash" to JsonValue.Str(ReleaseCodes.hash(challengeId, "123456")),
                        "expires_at" to JsonValue.Str(expires),
                    ),
                    approvalRefs = refs,
                ),
            ),
        )
        val stored = challengeStore.load()
        assertTrue(stored != null)
        assertEquals(ReleaseCodes.hash("challenge-1", "123456"), stored!!.codeHash)
        assertEquals(refs, stored.approvalRefs)
        val reqRow = fx.ledger.rows().last()
        assertEquals("release_requested", (reqRow.fields["event_type"] as JsonValue.Str).value)
        assertEquals(2, (reqRow.fields["approval_refs"] as JsonValue.Arr).items.size)

        // Wrong code: audited, counted, no release, enrollment still present.
        val wrong = c.submitReleaseCode("654321", now)
        assertEquals(ReleaseVerdict.WRONG_CODE, wrong.verdict)
        assertEquals(1, wrong.attempts)
        assertEquals(CampaignPhase.ACTIVE, c.phase)
        assertNull(fx.gate.relayTunnelDenial())
        assertTrue(EnrollmentStore.file(app).isFile)
        val wrongRow = fx.ledger.rows().last()
        assertEquals("release_code_entered", (wrongRow.fields["event_type"] as JsonValue.Str).value)
        assertEquals("failed", ((wrongRow.fields["result"] as JsonValue.Obj).fields["status"] as JsonValue.Str).value)
        assertEquals(
            "wrong_code",
            ((wrongRow.fields["result"] as JsonValue.Obj).fields["error_code"] as JsonValue.Str).value,
        )
        assertEquals(
            1.0,
            ((wrongRow.fields["after_state"] as JsonValue.Obj).fields["attempts"] as JsonValue.Num).value,
            0.0,
        )

        // Correct code: release effect set, enrollment gone, rows written.
        val ok = c.submitReleaseCode("123456", now + 1000)
        assertEquals(ReleaseVerdict.ACCEPTED, ok.verdict)
        assertEquals(CampaignPhase.RELEASED, c.phase)
        assertFalse(EnrollmentStore.file(app).exists())
        assertEquals(ScopeGate.DENY_CAMPAIGN_RELEASED, fx.gate.relayTunnelDenial())
        assertEquals(ScopeGate.DENY_CAMPAIGN_RELEASED, fx.gate.denialReason(CommandFamily.APP_MANAGEMENT))
        assertNull(fx.gate.denialReason(CommandFamily.ENROLLMENT))
        assertEquals("ok", (ok.effects["enrollment_removed"] as JsonValue.Bool).value.let { if (it) "ok" else "no" })
        assertEquals(true, (ok.effects["enrollment_removed"] as JsonValue.Bool).value)
        val shellLog = fx.shellCommands.joinToString(" ; ")
        val pkg = app.packageName
        assertTrue(shellLog, fx.shellCommands.any { it.startsWith("pm revoke $pkg android.permission.WRITE_SECURE_SETTINGS") })
        assertTrue(shellLog, fx.shellCommands.any { it.startsWith("dpm remove-active-admin $pkg/.persistence.HarnessDeviceAdminReceiver") })
        assertTrue(shellLog, fx.shellCommands.any { it.contains("enabled_accessibility_services") })
        assertTrue(fx.endedSessions.contains("released"))
        assertTrue(fx.closedTunnels.contains("released"))
        val list = fx.ledger.rows()
        val seqSuccess = list.indexOfFirst {
            (it.fields["event_type"] as JsonValue.Str).value == "release_code_entered" &&
                ((it.fields["result"] as JsonValue.Obj).fields["status"] as JsonValue.Str).value == "success"
        }
        val seqEnded = list.indexOfFirst { (it.fields["event_type"] as JsonValue.Str).value == "campaign_ended" }
        assertTrue("release_code_entered success row missing", seqSuccess >= 0)
        assertTrue("campaign_ended row must come after the successful code entry", seqEnded > seqSuccess)
        val endedAfter = list[seqEnded].fields["after_state"] as JsonValue.Obj
        assertEquals("release", (endedAfter.fields["reason"] as JsonValue.Str).value)
        assertEquals(true, (endedAfter.fields["enrollment_removed"] as JsonValue.Bool).value)
        assertEquals(2, (list[seqSuccess].fields["approval_refs"] as JsonValue.Arr).items.size)

        // A second attempt after release does nothing.
        assertEquals(ReleaseVerdict.ALREADY_RELEASED, c.submitReleaseCode("123456", now + 2000).verdict)
        // ends_at after release moves released -> campaign_ended.
        assertNull(c.ended(command("campaign.ended"), "campaign_ends_at"))
        assertEquals(CampaignPhase.ENDED, c.phase)
        assertEquals("campaign_ended", events(fx).last())
    }

    @Test
    fun expiredCodeIsAuditedAndDoesNotRelease() {
        writeEnrollment()
        val fx = Fixture()
        val challengeStore = ReleaseChallengeStore(java.io.File(app.filesDir, "campaign/challenge.json"))
        val c = controller(fx, challengeStore)
        val now = System.currentTimeMillis()
        val expired = java.util.Date(now - 1000).toInstant().toString()
        assertNull(
            c.releaseChallenge(
                command(
                    "release.challenge",
                    mapOf(
                        "challenge_id" to JsonValue.Str("challenge-exp"),
                        "code_hash" to JsonValue.Str(ReleaseCodes.hash("challenge-exp", "123456")),
                        "expires_at" to JsonValue.Str(expired),
                    ),
                    approvalRefs = listOf("r1", "r2"),
                ),
            ),
        )
        val result = c.submitReleaseCode("123456", now)
        assertEquals(ReleaseVerdict.EXPIRED, result.verdict)
        assertEquals(CampaignPhase.ACTIVE, c.phase)
        assertTrue(EnrollmentStore.file(app).isFile)
        val row = fx.ledger.rows().last()
        assertEquals("release_code_entered", (row.fields["event_type"] as JsonValue.Str).value)
        assertEquals(
            "code_expired",
            ((row.fields["result"] as JsonValue.Obj).fields["error_code"] as JsonValue.Str).value,
        )
    }

    @Test
    fun endsAtEndsSessionsAndBlocksFamiliesExceptEnrollment() {
        writeEnrollment()
        val fx = Fixture()
        val c = controller(fx, ReleaseChallengeStore(java.io.File(app.filesDir, "campaign/challenge.json")))
        assertNull(c.ended(command("campaign.ended", mapOf("reason" to JsonValue.Str("campaign_ends_at"))), "campaign_ends_at"))
        assertEquals(CampaignPhase.ENDED, c.phase)
        assertEquals(listOf("campaign_ended"), fx.endedSessions)
        assertEquals(listOf("campaign_ended"), fx.closedTunnels)
        assertEquals(ScopeGate.DENY_CAMPAIGN_ENDED, fx.gate.relayTunnelDenial())
        assertEquals(ScopeGate.DENY_CAMPAIGN_ENDED, fx.gate.denialReason(CommandFamily.INPUT_AUTOMATION))
        assertNull(fx.gate.denialReason(CommandFamily.ENROLLMENT))
        assertEquals("campaign_ended", events(fx).last())
        // Hold and resume after the end are refused.
        assertEquals("campaign_ended", c.hold(command("campaign.hold")))
        assertEquals("campaign_ended", c.resume(command("campaign.resume")))
    }
}
