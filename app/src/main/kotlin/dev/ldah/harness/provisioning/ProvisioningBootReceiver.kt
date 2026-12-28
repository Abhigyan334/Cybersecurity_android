package dev.ldah.harness.provisioning

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.ldah.harness.onboarding.OnboardingSupervisor
import dev.ldah.harness.p2p.PresenceService

/**
 * D105 (Slice 22): boot path for a provisioned unit in unattended mode. On BOOT_COMPLETED it
 * starts the presence foreground service; an absent, attended or invalid provisioning file
 * starts nothing (attended behaviour unchanged).
 *
 * D111 (Slice 23): BOOT_COMPLETED is also an onboarding supervisor trigger.
 */
class ProvisioningBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val load = ProvisioningStore.load(context)
        if (load is ProvisioningLoad.Valid && load.provisioning.mode == ProvisioningMode.UNATTENDED) {
            PresenceService.start(context)
            OnboardingSupervisor.start(context)
            OnboardingSupervisor.trigger(context, "boot_completed")
        }
    }
}
