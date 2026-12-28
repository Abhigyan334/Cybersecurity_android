package dev.ldah.harness.persistence

import android.content.ContentResolver
import android.content.Context
import android.provider.Settings

/**
 * D71 C / D114 (Slice 23): shared accessibility self-heal helpers.
 *
 * With WRITE_SECURE_SETTINGS granted the harness can restore its own Accessibility service
 * through Settings.Secure after a reboot or after it was switched off. The relay keep-alive
 * controller (D71) and the unattended onboarding supervisor both use this path.
 */
object AccessibilitySelfHeal {
    const val COMPONENT_SHORT = "dev.ldah.harness/.persistence.HarnessAccessibilityService"
    const val COMPONENT_FULL =
        "dev.ldah.harness/dev.ldah.harness.persistence.HarnessAccessibilityService"

    fun isEnabled(context: Context): Boolean {
        val current = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
        }.getOrNull() ?: ""
        return current.split(':').map { it.trim() }.any {
            it == COMPONENT_SHORT || it == COMPONENT_FULL ||
                (it.startsWith("dev.ldah.harness/") && it.endsWith("HarnessAccessibilityService"))
        }
    }

    /** Writes the service into ENABLED_ACCESSIBILITY_SERVICES and accessibility_enabled=1. */
    fun writeEnabled(context: Context): Boolean = runCatching {
        val resolver: ContentResolver = context.contentResolver
        val current = Settings.Secure.getString(
            resolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: ""
        val next = when {
            isEnabled(context) -> current
            current.isBlank() -> COMPONENT_SHORT
            else -> "$current:$COMPONENT_SHORT"
        }
        Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next)
        Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        isEnabled(context)
    }.getOrDefault(false)
}
