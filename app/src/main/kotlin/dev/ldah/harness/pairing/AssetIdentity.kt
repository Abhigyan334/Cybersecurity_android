package dev.ldah.harness.pairing

import android.content.Context
import android.os.Build
import android.provider.Settings

/**
 * Host identity for the Kadb ADB key (D46).
 *
 * The paired-device name is `ldah-admin@<asset>`. The enrollment slice will supply the
 * inventory asset tag; until then the asset value is the device's stable Android ID,
 * with the model name as the fallback.
 */
object AssetIdentity {
    private val NOT_ALLOWED = Regex("[^A-Za-z0-9._-]")

    fun assetTag(context: Context): String {
        val raw = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: Build.MODEL.orEmpty()
        return sanitize(raw)
    }

    fun sanitize(raw: String): String =
        NOT_ALLOWED.replace(raw.trim(), "-").trim('-').ifEmpty { "unknown" }

    fun hostName(asset: String): String = "ldah-admin@$asset"

    fun hostName(context: Context): String = hostName(assetTag(context))
}
