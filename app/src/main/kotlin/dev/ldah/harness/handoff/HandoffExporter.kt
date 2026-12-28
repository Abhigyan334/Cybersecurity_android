package dev.ldah.harness.handoff

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import dev.ldah.harness.provisioning.ProvisioningLoad
import dev.ldah.harness.provisioning.ProvisioningStore
import java.io.File
import java.security.MessageDigest

/** D121 (Slice 24): the exported installer file, its content URI and checksum. */
data class HandoffExport(
    val file: File,
    val uri: Uri,
    val label: String,
    val fileName: String,
    val sha256: String,
    val bytes: Long,
)

/**
 * D121 (Slice 24): self-export.
 *
 * Copies the running base APK (`getPackageCodePath()`) to the app's files directory
 * (`files/handoff/<handoff_label>.apk`) and exposes it through the FileProvider content URI
 * (authority `<package>.handoff`, no permission needed). The exported file is the exact
 * provisioned installer, so a device that installs it inherits the same inventory_id and
 * mode - nothing to configure on the receiving side.
 */
object HandoffExporter {
    const val DIR = "handoff"
    const val AUTHORITY_SUFFIX = ".handoff"

    fun authority(context: Context): String = context.packageName + AUTHORITY_SUFFIX

    fun dir(context: Context): File = File(context.filesDir, DIR)

    /** D124: `handoff_label` from provisioning, default the package name. */
    fun label(context: Context): String =
        (ProvisioningStore.load(context) as? ProvisioningLoad.Valid)?.provisioning?.handoffLabel
            ?: ProvisioningStore.DEFAULT_HANDOFF_LABEL

    fun fileName(label: String): String =
        if (label.endsWith(".apk", ignoreCase = true)) label else "$label.apk"

    fun inviteText(context: Context): String =
        (ProvisioningStore.load(context) as? ProvisioningLoad.Valid)?.provisioning?.inviteText
            ?: ProvisioningStore.DEFAULT_INVITE_TEXT

    /** Copies the running base APK to files/handoff and returns the export, or null on failure. */
    fun export(context: Context): HandoffExport? = runCatching {
        val app = context.applicationContext ?: context
        val source = File(app.packageCodePath)
        if (!source.isFile) return null
        val label = label(app)
        val name = fileName(label)
        val dir = dir(app)
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val dest = File(dir, name)
        val tmp = File(dir, "$name.tmp")
        source.inputStream().use { input ->
            tmp.outputStream().use { output -> input.copyTo(output) }
        }
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) {
            tmp.delete()
            return null
        }
        val sha = sha256(dest)
        val uri = FileProvider.getUriForFile(app, authority(app), dest)
        HandoffExport(file = dest, uri = uri, label = label, fileName = name, sha256 = sha, bytes = dest.length())
    }.getOrNull()

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
