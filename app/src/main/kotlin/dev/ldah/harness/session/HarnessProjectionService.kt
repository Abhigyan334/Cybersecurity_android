package dev.ldah.harness.session

import android.app.Service
import android.content.Intent
import android.os.IBinder

// Skeleton stub. Projection fallback service (D12, D34).
// Start ONLY after a granted createScreenCaptureIntent() consent. No logic yet.
class HarnessProjectionService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
}
