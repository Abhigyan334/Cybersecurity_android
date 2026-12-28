package dev.ldah.harness

import android.app.Application
import dev.ldah.harness.commands.PendingInstallStore
import dev.ldah.harness.onboarding.OnboardingSupervisor
import dev.ldah.harness.p2p.PresenceService
import dev.ldah.harness.provisioning.ProvisioningLoad
import dev.ldah.harness.provisioning.ProvisioningMode
import dev.ldah.harness.provisioning.ProvisioningStore
import dev.ldah.harness.relay.RelayRunner

/** D52: loads the enrollment record and verifies the audit ledger on process startup. */
class HarnessApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        HarnessGuardrails.init(this)
        // D70 A / D24: a self-update (pm install -r of the harness package) kills the process
        // before the command result is returned. When a pending install marker exists, start
        // the relay channel so the result is reconciled and reported after the update.
        runCatching {
            if (PendingInstallStore(PendingInstallStore.file(this)).exists()) {
                RelayRunner.start(this)
            }
        }
        // D105 (Slice 22): a provisioned unattended unit starts its presence socket at process
        // start. Absent, attended or invalid provisioning files do nothing here.
        runCatching {
            val load = ProvisioningStore.load(this)
            if (load is ProvisioningLoad.Valid && load.provisioning.mode == ProvisioningMode.UNATTENDED) {
                PresenceService.start(this)
                // D110/D111 (Slice 23): process-start trigger for the onboarding supervisor.
                OnboardingSupervisor.start(this)
            }
        }
    }
}
