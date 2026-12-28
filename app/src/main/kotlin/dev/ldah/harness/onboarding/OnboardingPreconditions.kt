package dev.ldah.harness.onboarding

import android.app.KeyguardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import dev.ldah.harness.p2p.P2pRuntime
import dev.ldah.harness.persistence.AccessibilitySelfHeal
import dev.ldah.harness.persistence.HarnessAccessibilityService
import dev.ldah.harness.provisioning.ProvisioningLoad
import dev.ldah.harness.provisioning.ProvisioningMode
import dev.ldah.harness.provisioning.ProvisioningStore

/**
 * D111 (Slice 23): reads the precondition environment from the Android services.
 * The device is never woken here: a locked device only fails the `unlocked` precondition.
 */
object OnboardingPreconditions {
    fun probe(context: Context, running: Boolean): OnboardingEnv {
        val app = context.applicationContext ?: context
        val load = ProvisioningStore.load(app)
        val prov = (load as? ProvisioningLoad.Valid)?.provisioning
        val unlocked = runCatching {
            val km = app.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            km != null && !km.isKeyguardLocked
        }.getOrDefault(false)
        val screenOn = runCatching {
            val pm = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isInteractive == true
        }.getOrDefault(false)
        val accessibility = HarnessAccessibilityService.instance != null && AccessibilitySelfHeal.isEnabled(app)
        return OnboardingEnv(
            provisioned = prov != null,
            unattended = prov?.mode == ProvisioningMode.UNATTENDED,
            accessibilityBound = accessibility,
            sessionActive = P2pRuntime.state != "OFF",
            onboardingRunning = running,
            wifiConnected = wifiConnected(app),
            unlocked = unlocked,
            screenOn = screenOn,
        )
    }

    /** True when the active network is a connected Wi-Fi network. */
    fun wifiConnected(context: Context): Boolean = runCatching {
        val app = context.applicationContext ?: context
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@runCatching false
        val net = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(net) ?: return@runCatching false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }.getOrDefault(false)
}
