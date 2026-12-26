package dev.ldah.harness.campaign

import dev.ldah.harness.audit.AuditLedger
import dev.ldah.harness.audit.InMemoryAuditRowSink
import dev.ldah.harness.commands.CommandDispatcher
import dev.ldah.harness.enrollment.DeviceClass
import dev.ldah.harness.relay.IsoTime
import dev.ldah.harness.scope.CommandFamily
import dev.ldah.harness.scope.ScopeGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** D68: campaign state machine and D13 release code verification (pure logic + scope gate). */
class CampaignTest {

    private val challenge = ReleaseChallenge(
        challengeId = "challenge-1",
        // Same fixture vector as relay/src/release.test.ts: SHA-256("challenge-1:123456").
        codeHash = "26851bdaf41ccae474086a957122c1e607704115749c090808fbd194bcdf821d",
        expiresAt = "2026-12-26T10:10:00.000Z",
        expiresAtMs = IsoTime.parseMillis("2026-12-26T10:10:00.000Z")!!,
        approvalRefs = listOf("approval-record-1", "approval-record-2"),
        commandId = "11111111-1111-4111-8111-111111111111",
        signingKeyId = "relay-ci-1",
    )

    @Test
    fun releaseCodeHashMatchesTheRelayFixture() {
        assertEquals(challenge.codeHash, ReleaseCodes.hash("challenge-1", "123456"))
        assertTrue(ReleaseCodes.isSixDigits("123456"))
        assertFalse(ReleaseCodes.isSixDigits("12345"))
        assertFalse(ReleaseCodes.isSixDigits("12a456"))
        assertFalse(ReleaseCodes.isSixDigits("1234567"))
    }

    @Test
    fun evaluatorAcceptsOnlyTheMatchingSixDigitsBeforeExpiry() {
        val ok = IsoTime.parseMillis("2026-12-26T10:05:00.000Z")!!
        val accepted = ReleaseEvaluator.evaluate(challenge, "123456", ok)
        assertEquals(ReleaseVerdict.ACCEPTED, accepted.verdict)
        assertEquals(0, accepted.attempts)

        val wrong = ReleaseEvaluator.evaluate(challenge, "654321", ok)
        assertEquals(ReleaseVerdict.WRONG_CODE, wrong.verdict)
        assertEquals(1, wrong.attempts)

        val invalid = ReleaseEvaluator.evaluate(challenge, "12ab", ok)
        assertEquals(ReleaseVerdict.INVALID_CODE, invalid.verdict)
        assertEquals(1, invalid.attempts)

        val expired = ReleaseEvaluator.evaluate(challenge, "123456", IsoTime.parseMillis("2026-12-26T10:10:00.001Z")!!)
        assertEquals(ReleaseVerdict.EXPIRED, expired.verdict)
        assertEquals(1, expired.attempts)

        assertEquals(ReleaseVerdict.NO_CHALLENGE, ReleaseEvaluator.evaluate(null, "123456", ok).verdict)
        // Attempts accumulate across wrong entries.
        val second = ReleaseEvaluator.evaluate(challenge.copy(attempts = 1), "000000", ok)
        assertEquals(ReleaseVerdict.WRONG_CODE, second.verdict)
        assertEquals(2, second.attempts)
    }

    @Test
    fun campaignStoreAndChallengeStoreRoundTripOnDisk() {
        val dir = File.createTempFile("ldah-campaign", "").also { it.delete(); it.mkdirs() }
        try {
            val store = CampaignStore(File(dir, "state.json"))
            assertEquals(CampaignPhase.ACTIVE, store.load())
            for (phase in CampaignPhase.entries) {
                store.save(phase)
                assertEquals(phase, store.load())
            }
            val challengeStore = ReleaseChallengeStore(File(dir, "challenge.json"))
            assertNull(challengeStore.load())
            challengeStore.save(challenge.copy(attempts = 2))
            val loaded = challengeStore.load()
            assertNotNull(loaded)
            assertEquals(challenge.challengeId, loaded!!.challengeId)
            assertEquals(challenge.codeHash, loaded.codeHash)
            assertEquals(challenge.expiresAtMs, loaded.expiresAtMs)
            assertEquals(listOf("approval-record-1", "approval-record-2"), loaded.approvalRefs)
            assertEquals(2, loaded.attempts)
            challengeStore.clear()
            assertNull(challengeStore.load())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun holdBlocksSessionsAndTunnelsButKeepsOtherFamilies() {
        val gate = ScopeGate(DeviceClass.LAB_INFRA)
        gate.campaignPhase = CampaignPhase.HOLD
        assertEquals(ScopeGate.DENY_CAMPAIGN_HELD, gate.relayTunnelDenial())
        assertEquals(ScopeGate.DENY_CAMPAIGN_HELD, gate.denialReason(CommandFamily.SESSION))
        assertEquals(ScopeGate.DENY_CAMPAIGN_HELD, gate.denialReason(CommandFamily.SCREEN))
        assertNull(gate.denialReason(CommandFamily.APP_MANAGEMENT))
        assertNull(gate.denialReason(CommandFamily.ENROLLMENT))
        // Resume is reversible (the class matrix applies again).
        gate.campaignPhase = CampaignPhase.ACTIVE
        assertNull(gate.relayTunnelDenial())
        assertNull(gate.denialReason(CommandFamily.SCREEN))
        assertEquals(ScopeGate.DENY_SCOPE, gate.denialReason(CommandFamily.SESSION))
    }

    @Test
    fun releasedAndEndedBlockEveryFamilyExceptEnrollment() {
        val released = ScopeGate(DeviceClass.LAB_INFRA).also { it.campaignPhase = CampaignPhase.RELEASED }
        val ended = ScopeGate(DeviceClass.LAB_INFRA).also { it.campaignPhase = CampaignPhase.ENDED }
        assertEquals(ScopeGate.DENY_CAMPAIGN_RELEASED, released.relayTunnelDenial())
        assertEquals(ScopeGate.DENY_CAMPAIGN_ENDED, ended.relayTunnelDenial())
        for (family in CommandFamily.entries) {
            if (family == CommandFamily.ENROLLMENT) {
                assertNull(released.denialReason(family))
                assertNull(ended.denialReason(family))
            } else {
                assertEquals(
                    "RELEASED x ${family.wire}",
                    ScopeGate.DENY_CAMPAIGN_RELEASED,
                    released.denialReason(family),
                )
                assertEquals("ENDED x ${family.wire}", ScopeGate.DENY_CAMPAIGN_ENDED, ended.denialReason(family))
            }
        }
    }

    @Test
    fun dispatcherRejectsCommandsAfterReleaseWithCampaignReleased() {
        val ledger = AuditLedger(InMemoryAuditRowSink())
        val gate = ScopeGate(DeviceClass.LAB_INFRA).also { it.campaignPhase = CampaignPhase.RELEASED }
        val dispatcher = CommandDispatcher(ledger, gate, "LAB-DEV-01", "campaign-1", "ldah-admin@LAB-01")
        val denied = dispatcher.dispatch(CommandFamily.APP_MANAGEMENT, "state.get")
        assertFalse(denied.allowed)
        assertEquals(ScopeGate.DENY_CAMPAIGN_RELEASED, denied.errorCode)
        val row = ledger.rows().single()
        assertEquals("command_rejected", (row.fields["event_type"] as dev.ldah.harness.audit.JsonValue.Str).value)
        val allowed = dispatcher.dispatch(CommandFamily.ENROLLMENT, "enrollment.status")
        assertTrue(allowed.allowed)
    }
}
