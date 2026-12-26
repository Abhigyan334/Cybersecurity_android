package dev.ldah.harness.persistence

/** D71 D (D22 §0): what the accessibility guard may do on one screen signal. */
enum class GuardAction { NONE, BLOCK_UNINSTALL, INTERCEPT_ADMIN_BACK }

/** One foreground screen observation: package, activity class and visible texts. */
data class ScreenSignal(
    val packageName: String?,
    val className: String?,
    val texts: List<String> = emptyList(),
)

/**
 * D71 D: the D22 §0 blocking boundary, in one pure decision.
 *
 * The guard may act ONLY on:
 * - the OS uninstall dialog for OUR package (installer package, and the dialog text shows our
 *   label or package name); and
 * - the device-admin screen for OUR admin component (`DeviceAdminAdd` in Settings showing our
 *   package, receiver or label) for back interception.
 *
 * It MUST NEVER intercept: Settings navigation, the dialer and emergency dialer, reboot, safe
 * mode, the harness Settings screen, or release-code entry (both live in the harness Settings
 * activity). Everything else is [GuardAction.NONE].
 */
object GuardPolicy {
    const val OUR_PACKAGE = "dev.ldah.harness"
    const val OUR_LABEL = "LDAH"
    const val OUR_SETTINGS_ACTIVITY = "dev.ldah.harness.settings.SettingsActivity"
    const val OUR_ADMIN_RECEIVER = "dev.ldah.harness.persistence.HarnessDeviceAdminReceiver"

    /** OS uninstall dialog packages (AOSP and Google package installer). */
    val UNINSTALL_DIALOG_PACKAGES = setOf("com.android.packageinstaller", "com.google.android.packageinstaller")

    /** Dialer and emergency dialer packages (never intercept). */
    val DIALER_PACKAGES = setOf(
        "com.android.dialer",
        "com.google.android.dialer",
        "com.android.server.telecom",
        "com.android.phone",
        "com.android.emergency",
    )

    /** Reboot and safe mode live in the power menu (system UI / android package). */
    val POWER_MENU_PACKAGES = setOf("android", "com.android.systemui")

    /** The harness Settings screen and release-code entry are never intercepted. */
    fun isOurSettingsScreen(signal: ScreenSignal): Boolean =
        signal.packageName == OUR_PACKAGE ||
            signal.className?.let { it == OUR_SETTINGS_ACTIVITY || it.endsWith("settings.SettingsActivity") } == true

    private fun isOurAdminScreen(signal: ScreenSignal): Boolean {
        if (signal.packageName != "com.android.settings") return false
        val cls = signal.className ?: return false
        if (!cls.contains("DeviceAdminAdd")) return false
        return signal.texts.any {
            it.contains(OUR_PACKAGE) || it.contains("HarnessDeviceAdminReceiver") || it.equals(OUR_LABEL, ignoreCase = true)
        }
    }

    /** D22 §0 never list: Settings navigation, dialer/emergency, reboot/safe mode, Settings screen. */
    fun isNeverTarget(signal: ScreenSignal): Boolean {
        val pkg = signal.packageName ?: return true
        if (isOurSettingsScreen(signal)) return true
        if (pkg in DIALER_PACKAGES) return true
        if (pkg in POWER_MENU_PACKAGES) return true
        if (pkg == "com.android.settings") return !isOurAdminScreen(signal)
        return false
    }

    fun decide(
        signal: ScreenSignal,
        disarmed: Boolean,
        ourPackage: String = OUR_PACKAGE,
        ourLabel: String = OUR_LABEL,
    ): GuardAction {
        if (disarmed) return GuardAction.NONE
        val pkg = signal.packageName ?: return GuardAction.NONE
        val cls = signal.className
        // The harness Settings screen and release-code entry are never intercepted.
        if (pkg == ourPackage || isOurSettingsScreen(signal)) return GuardAction.NONE
        // The OS uninstall dialog, ONLY for our package (dialog label or package name matches).
        if (pkg in UNINSTALL_DIALOG_PACKAGES) {
            val ours = signal.texts.any {
                it.equals(ourLabel, ignoreCase = true) || it.contains(ourPackage) || it.contains(ourLabel, ignoreCase = true)
            }
            return if (ours) GuardAction.BLOCK_UNINSTALL else GuardAction.NONE
        }
        // Device-admin screen: OUR admin component's screen only.
        if (pkg == "com.android.settings" && cls != null && cls.contains("DeviceAdminAdd")) {
            return if (isOurAdminScreen(signal)) GuardAction.INTERCEPT_ADMIN_BACK else GuardAction.NONE
        }
        return GuardAction.NONE
    }
}
