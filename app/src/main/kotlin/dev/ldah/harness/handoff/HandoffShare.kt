package dev.ldah.harness.handoff

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri

/** D122 (Slice 24): the resolved share payload (pure values, unit-testable). */
data class HandoffShareSpec(
    val type: String,
    val text: String,
    val streamUri: String,
    val subject: String,
    val fileName: String,
)

/**
 * D122 (Slice 24): the hand-off share intent.
 *
 * Standard share sheet: ACTION_SEND with type `application/vnd.android.package-archive`, the
 * exported file as EXTRA_STREAM (FileProvider content URI with a read grant), the invite text
 * as EXTRA_TEXT and a subject.
 */
object HandoffShare {
    const val MIME = "application/vnd.android.package-archive"
    const val ACTION = Intent.ACTION_SEND
    const val EXTRA_STREAM_KEY = Intent.EXTRA_STREAM
    const val EXTRA_TEXT_KEY = Intent.EXTRA_TEXT
    const val EXTRA_SUBJECT_KEY = Intent.EXTRA_SUBJECT
    const val SUBJECT = "LDAH installer"

    fun spec(inviteText: String, uri: Uri, fileName: String): HandoffShareSpec = HandoffShareSpec(
        type = MIME,
        text = inviteText,
        streamUri = uri.toString(),
        subject = SUBJECT,
        fileName = fileName,
    )

    /** Builds the ACTION_SEND intent; no context needed (unit test). */
    fun buildSendIntent(inviteText: String, uri: Uri, fileName: String, clip: ClipData? = null): Intent {
        val spec = spec(inviteText, uri, fileName)
        val send = Intent(ACTION).apply {
            type = spec.type
            putExtra(EXTRA_STREAM_KEY, uri)
            putExtra(EXTRA_TEXT_KEY, spec.text)
            putExtra(EXTRA_SUBJECT_KEY, spec.subject)
            if (clip != null) clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return send
    }

    /** Builds the share intent with a ClipData read grant so the receiving app can open the file. */
    fun buildSendIntent(context: Context, export: HandoffExport): Intent {
        val app = context.applicationContext ?: context
        val clip = ClipData.newUri(app.contentResolver, export.fileName, export.uri)
        return buildSendIntent(HandoffExporter.inviteText(app), export.uri, export.fileName, clip)
    }

    /** The standard chooser wrap used by the Settings hand-off card. */
    fun chooser(context: Context, export: HandoffExport): Intent =
        Intent.createChooser(buildSendIntent(context, export), "Hand off LDAH")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}
