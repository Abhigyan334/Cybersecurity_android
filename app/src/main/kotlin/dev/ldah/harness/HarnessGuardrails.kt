package dev.ldah.harness

import android.content.Context
import android.util.Log
import dev.ldah.harness.audit.AuditLedger
import dev.ldah.harness.audit.LedgerLoad
import dev.ldah.harness.audit.LocalAuditLog
import dev.ldah.harness.campaign.CampaignPhase
import dev.ldah.harness.campaign.CampaignStore
import dev.ldah.harness.commands.CommandDispatcher
import dev.ldah.harness.enrollment.DeviceClass
import dev.ldah.harness.enrollment.EnrollmentLoad
import dev.ldah.harness.enrollment.EnrollmentStore
import dev.ldah.harness.pairing.AssetIdentity
import dev.ldah.harness.pairing.PairingAudit
import dev.ldah.harness.scope.ScopeGate

/** D52 Slice 7 startup state: enrollment load and ledger verification. */
class GuardrailState(
    val enrollment: EnrollmentLoad,
    val deviceClass: DeviceClass,
    val campaignId: String,
    val asset: String,
    val hostName: String,
    val ledgerLoad: LedgerLoad,
    val campaignPhase: CampaignPhase = CampaignPhase.ACTIVE,
) {
    val ledger: AuditLedger get() = ledgerLoad.ledger
    val ledgerHealthy: Boolean get() = ledgerLoad.healthy
    val scopeGate: ScopeGate = ScopeGate(deviceClass, ledgerHealthy).also { it.campaignPhase = campaignPhase }
    val dispatcher: CommandDispatcher = CommandDispatcher(
        ledger = ledger,
        gate = scopeGate,
        deviceId = (enrollment as? EnrollmentLoad.Enrolled)?.record?.deviceId,
        campaignId = campaignId,
        actorId = hostName,
    )
}

/**
 * D52 A/B: on startup load and validate the enrollment record against
 * enrollment.schema.json, then load and verify the persistent audit ledger.
 *
 * - Missing or invalid enrollment: device class UNENROLLED. No capture families are
 *   allowed; every step is still audited.
 * - Broken ledger chain: an `audit_chain_broken` row is appended and the scope gate
 *   refuses to arm any capture family until the chain is repaired.
 *
 * The enrollment record contains no secrets.
 */
object HarnessGuardrails {
    private const val TAG = "LdahGuardrails"

    @Volatile
    private var state: GuardrailState? = null

    @Synchronized
    fun init(context: Context): GuardrailState {
        state?.let { return it }
        val app = context.applicationContext ?: context
        val enrollment = EnrollmentStore.load(app)
        val record = (enrollment as? EnrollmentLoad.Enrolled)?.record
        val deviceClass = record?.deviceClass ?: DeviceClass.UNENROLLED
        val campaignId = record?.campaignId ?: PairingAudit.SPIKE_CAMPAIGN_ID
        val asset = record?.assetTag ?: AssetIdentity.unenrolledAssetTag(app)
        val hostName = AssetIdentity.hostName(asset)
        val load = LocalAuditLog.openAndVerify(
            context = app,
            deviceId = record?.deviceId,
            campaignId = campaignId,
            actorId = hostName,
        )
        // D68 A: the campaign phase persists across restarts (hold / released / campaign_ended).
        val campaignPhase = CampaignStore(CampaignStore.file(app)).load()
        val newState = GuardrailState(enrollment, deviceClass, campaignId, asset, hostName, load, campaignPhase)
        state = newState
        val safeReason = (enrollment as? EnrollmentLoad.SafeDefault)?.reason?.let { " enrollment=$it" } ?: ""
        Log.i(
            TAG,
            "LDAH_GUARDRAILS device_class=${deviceClass.name} campaign=$campaignId asset=$asset " +
                "ledger_healthy=${load.healthy}$safeReason",
        )
        return newState
    }
}
