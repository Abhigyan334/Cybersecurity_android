package dev.ldah.harness.relay

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** D71: UTC ISO-8601 timestamp formatting for the D22 audit rows (block_expires_at). */
object IsoTimeLocal {
    fun format(ms: Long): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date(ms))
    }
}
