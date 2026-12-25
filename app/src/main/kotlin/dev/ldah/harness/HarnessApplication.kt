package dev.ldah.harness

import android.app.Application

/** D52: loads the enrollment record and verifies the audit ledger on process startup. */
class HarnessApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        HarnessGuardrails.init(this)
    }
}
