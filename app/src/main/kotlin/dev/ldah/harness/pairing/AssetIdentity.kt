package dev.ldah.harness.pairing

import android.content.Context
import android.os.Build
import android.provider.Settings
import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import java.io.File

/**
 * Host identity for the Kadb ADB key (D46, D47c).
 *
 * The paired-device name is `ldah-admin@<asset>`. The product path takes the asset
 * tag from the enrollment record (D47c). Until an enrollment record exists, the
 * asset value falls back to the device's stable Android ID, then the model name.
 * The hash form is the unenrolled fallback only.
 */
object AssetIdentity {
    private val NOT_ALLOWED = Regex("[^A-Za-z0-9._-]")

    fun assetTag(context: Context): String {
        val enrolled = readEnrolledAssetTag(context)
        if (enrolled != null) return sanitize(enrolled)
        val raw = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: Build.MODEL.orEmpty()
        return sanitize(raw)
    }

    /** True when the asset tag comes from the enrollment record, false for the unenrolled fallback. */
    fun isEnrolled(context: Context): Boolean = readEnrolledAssetTag(context) != null

    /** Reads `asset_tag` from the app-private enrollment record `files/enrollment/record.json`. */
    private fun readEnrolledAssetTag(context: Context): String? {
        val file = File(File(context.filesDir, "enrollment"), "record.json")
        if (!file.isFile) return null
        return runCatching {
            val obj = JsonParser.parse(file.readText()) as? JsonValue.Obj ?: return@runCatching null
            (obj.fields["asset_tag"] as? JsonValue.Str)?.value
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    fun sanitize(raw: String): String =
        NOT_ALLOWED.replace(raw.trim(), "-").trim('-').ifEmpty { "unknown" }

    fun hostName(asset: String): String = "ldah-admin@$asset"

    fun hostName(context: Context): String = hostName(assetTag(context))
}
