package dev.ldah.harness.handoff

import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * D122/D123 (Slice 24): the share intent carries the right type and extras, and the
 * hand-off invitation policy is one per 7 days, at most 3 times total, dismissible.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HandoffIntentTest {
    @Test
    fun shareIntentHasPackageArchiveTypeAndExtras() {
        val uri = Uri.parse("content://dev.ldah.harness.handoff/handoff/lab-phone-01.apk")
        val intent = HandoffShare.buildSendIntent("Install this on the new phone.", uri, "lab-phone-01.apk")
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("application/vnd.android.package-archive", intent.type)
        assertEquals("application/vnd.android.package-archive", HandoffShare.MIME)
        assertEquals(uri, intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        assertEquals("Install this on the new phone.", intent.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals(HandoffShare.SUBJECT, intent.getStringExtra(Intent.EXTRA_SUBJECT))
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        val spec = HandoffShare.spec("hello", uri, "lab-phone-01.apk")
        assertEquals(HandoffShare.MIME, spec.type)
        assertEquals("hello", spec.text)
        assertEquals(uri.toString(), spec.streamUri)
    }

    @Test
    fun fileNameUsesLabelOrKeepsApkSuffix() {
        assertEquals("dev.ldah.harness.apk", HandoffExporter.fileName("dev.ldah.harness"))
        assertEquals("lab-phone-01.apk", HandoffExporter.fileName("lab-phone-01"))
        assertEquals("custom.apk", HandoffExporter.fileName("custom.apk"))
    }
}

class HandoffPromptPolicyTest {
    private val now = 1_800_000_000_000L
    private val day = 24L * 60 * 60 * 1000

    @Test
    fun firstSessionShowsOnceThenWaitsSevenDays() {
        val first = HandoffPromptRecord()
        assertTrue(HandoffPromptPolicy.canShow(now, first))
        val shown = HandoffPromptPolicy.afterShow(now, first)
        assertEquals(1, shown.shownCount)
        assertEquals(now, shown.lastShownMs)
        assertFalse(HandoffPromptPolicy.canShow(now + 6 * day, shown))
        assertFalse(HandoffPromptPolicy.canShow(now + HandoffPromptPolicy.WINDOW_MS - 1, shown))
        assertTrue(HandoffPromptPolicy.canShow(now + HandoffPromptPolicy.WINDOW_MS, shown))
    }

    @Test
    fun dismissalDoesNotReappearBeforeTheNextWindow() {
        val shown = HandoffPromptPolicy.afterShow(now, HandoffPromptRecord())
        val dismissed = HandoffPromptPolicy.afterDismiss(shown)
        assertTrue(dismissed.dismissed)
        assertFalse(HandoffPromptPolicy.canShow(now + day, dismissed))
        assertTrue(HandoffPromptPolicy.canShow(now + 7 * day, dismissed))
    }

    @Test
    fun neverMoreThanThreeTimesTotal() {
        var record = HandoffPromptRecord()
        var at = now
        repeat(3) {
            assertTrue(HandoffPromptPolicy.canShow(at, record))
            record = HandoffPromptPolicy.afterShow(at, record)
            at += 8 * day
        }
        assertEquals(3, record.shownCount)
        assertFalse(HandoffPromptPolicy.canShow(at + 30 * day, record))
        assertFalse(HandoffPromptPolicy.canShow(Long.MAX_VALUE - 1, record))
    }
}
