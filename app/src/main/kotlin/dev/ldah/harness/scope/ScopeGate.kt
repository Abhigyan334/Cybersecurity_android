package dev.ldah.harness.scope

import dev.ldah.harness.campaign.CampaignPhase
import dev.ldah.harness.enrollment.DeviceClass

/** Command families from contracts/schemas/audit.schema.json (D52 C). */
enum class CommandFamily(val wire: String) {
    ENROLLMENT("enrollment"),
    SEAT_REGISTRY("seat_registry"),
    CAMPAIGN("campaign"),
    SESSION("session"),
    STATE_INVENTORY("state_inventory"),
    APP_MANAGEMENT("app_management"),
    INPUT_AUTOMATION("input_automation"),
    SCREEN("screen"),
    SENSOR_PROBES("sensor_probes"),
    TEXT_NOTIFICATION_CAPTURE("text_notification_capture"),
    CREDENTIAL_VAULT("credential_vault"),
    NOTIFICATION_LAUNCH_FIXTURES("notification_launch_fixtures"),
    MEDIA_BROWSER("media_browser"),
    PERSISTENCE("persistence"),
    RECOVERY("recovery"),
    APPROVAL("approval"),
    VALIDATION("validation"),
    HELPER("helper"),
    ;

    companion object {
        fun fromWire(value: String): CommandFamily? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * D52 C: ONE choke point. [allows] is the only decision on whether a command family
 * may run, driven by the device class from the enrollment record.
 *
 * - LAB_INFRA: state, app management, input, screen mirror/screenshot/fixtures,
 *   notification/launch fixtures.
 * - TEST_TARGET: everything LAB_INFRA gets, plus sensors, text/notification capture,
 *   credential vault and media browser.
 * - UNENROLLED: nothing except enrollment and audit.
 *
 * A broken ledger chain (D52 B) refuses to arm any capture family until repaired:
 * only enrollment stays allowed.
 */
class ScopeGate(
    val deviceClass: DeviceClass,
    val ledgerHealthy: Boolean = true,
) {
    /** D68 A: campaign phase; hold blocks sessions and tunnels, release/end block all but enrollment. */
    @Volatile
    var campaignPhase: CampaignPhase = CampaignPhase.ACTIVE

    fun allows(family: CommandFamily): Boolean = denialReason(family) == null

    /** Null when allowed; otherwise the denial error code to write in the ledger row. */
    fun denialReason(family: CommandFamily): String? = when {
        // D68 A/B: after release or campaign end every family except enrollment is denied.
        campaignPhase == CampaignPhase.RELEASED && family != CommandFamily.ENROLLMENT -> DENY_CAMPAIGN_RELEASED
        campaignPhase == CampaignPhase.ENDED && family != CommandFamily.ENROLLMENT -> DENY_CAMPAIGN_ENDED
        campaignPhase == CampaignPhase.HOLD &&
            (family == CommandFamily.SESSION || family == CommandFamily.SCREEN) -> DENY_CAMPAIGN_HELD
        !ledgerHealthy && family != CommandFamily.ENROLLMENT -> DENY_LEDGER_CHAIN_BROKEN
        !allowedByClass(deviceClass, family) -> DENY_SCOPE
        else -> null
    }

    /**
     * D55: the relay ADB tunnel is a session (D21). It is allowed only on an enrolled
     * device (LAB_INFRA or TEST_TARGET) with a healthy ledger. UNENROLLED and a broken
     * chain are denied with the same error codes as [denialReason].
     * D68 A: hold stops tunnel opens (`campaign_held`); release/end deny (`campaign_released` /
     * `campaign_ended`).
     */
    fun relayTunnelDenial(): String? = when {
        campaignPhase == CampaignPhase.RELEASED -> DENY_CAMPAIGN_RELEASED
        campaignPhase == CampaignPhase.ENDED -> DENY_CAMPAIGN_ENDED
        campaignPhase == CampaignPhase.HOLD -> DENY_CAMPAIGN_HELD
        !ledgerHealthy -> DENY_LEDGER_CHAIN_BROKEN
        deviceClass == DeviceClass.UNENROLLED -> DENY_SCOPE
        else -> null
    }

    companion object {
        const val DENY_SCOPE = "scope_denied"
        const val DENY_LEDGER_CHAIN_BROKEN = "ledger_chain_broken"
        const val DENY_CAMPAIGN_HELD = "campaign_held"
        const val DENY_CAMPAIGN_RELEASED = "campaign_released"
        const val DENY_CAMPAIGN_ENDED = "campaign_ended"

        /** LAB_INFRA families. Enrollment is always allowed; audit rows are not a command family. */
        val LAB_INFRA_FAMILIES: Set<CommandFamily> = setOf(
            CommandFamily.ENROLLMENT,
            CommandFamily.STATE_INVENTORY,
            CommandFamily.APP_MANAGEMENT,
            CommandFamily.INPUT_AUTOMATION,
            CommandFamily.SCREEN,
            CommandFamily.NOTIFICATION_LAUNCH_FIXTURES,
            // D71 (Slice 16): the persistence layer runs on enrolled lab devices.
            CommandFamily.PERSISTENCE,
        )

        /** TEST_TARGET add-ons on top of [LAB_INFRA_FAMILIES]. */
        val TEST_TARGET_ONLY_FAMILIES: Set<CommandFamily> = setOf(
            CommandFamily.SENSOR_PROBES,
            CommandFamily.TEXT_NOTIFICATION_CAPTURE,
            CommandFamily.CREDENTIAL_VAULT,
            CommandFamily.MEDIA_BROWSER,
        )

        val TEST_TARGET_FAMILIES: Set<CommandFamily> = LAB_INFRA_FAMILIES + TEST_TARGET_ONLY_FAMILIES

        fun allowedByClass(deviceClass: DeviceClass, family: CommandFamily): Boolean = when (deviceClass) {
            DeviceClass.UNENROLLED -> family == CommandFamily.ENROLLMENT
            DeviceClass.LAB_INFRA -> family in LAB_INFRA_FAMILIES
            DeviceClass.TEST_TARGET -> family in TEST_TARGET_FAMILIES
        }
    }
}
