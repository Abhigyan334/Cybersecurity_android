package dev.ldah.harness.pairing

import android.content.Context
import android.os.Build
import android.provider.Settings
import dev.ldah.harness.enrollment.EnrollmentLoad
import dev.ldah.harness.enrollment.EnrollmentStore

/**
 * Host identity for the Kadb ADB key (D46, D47c, D52 A).
 *
 * The paired-device name is `ldah-admin@<asset>`. The product path takes the asset
 * tag from a VALID enrollment record (D47c, D52 A). Without a valid enrollment
 * record the asset value falls back to the device's stable Android ID, then the
 * model name. The hash form is the unenrolled fallback only.
 */
object AssetIdentity {
    private val NOT_ALLOWED = Regex("[^A-Za-z0-9._-]")

    fun assetTag(context: Context): String {
        val enrolled = readEnrolledAssetTag(context)
        if (enrolled != null) return sanitize(enrolled)
        return unenrolledAssetTag(context)
    }

    /** Unenrolled fallback: Android ID (hash form), then the model name. */
    fun unenrolledAssetTag(context: Context): String {
        val raw = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: Build.MODEL.orEmpty()
        return sanitize(raw)
    }

    /** True when the asset tag comes from a valid enrollment record, false for the unenrolled fallback. */
    fun isEnrolled(context: Context): Boolean = readEnrolledAssetTag(context) != null

    /**
     * Reads `asset_tag` (D47c) from the app-private enrollment record
     * `files/enrollment/record.json` only when the record passes validation (D52 A).
     */
    private fun readEnrolledAssetTag(context: Context): String? =
        (EnrollmentStore.load(context) as? EnrollmentLoad.Enrolled)?.record?.assetTag?.takeIf { it.isNotBlank() }

    fun sanitize(raw: String): String =
        NOT_ALLOWED.replace(raw.trim(), "-").trim('-').ifEmpty { "unknown" }

    fun hostName(asset: String): String = "ldah-admin@$asset"

    fun hostName(context: Context): String = hostName(assetTag(context))
}
