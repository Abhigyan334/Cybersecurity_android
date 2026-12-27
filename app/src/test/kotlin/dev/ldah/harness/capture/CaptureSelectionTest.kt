package dev.ldah.harness.capture

import dev.ldah.harness.p2p.P2pConfig
import dev.ldah.harness.p2p.P2pConfigStore
import dev.ldah.harness.relay.RelayBase64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** D100 (Slice 20): the dormant capture source cannot be selected by accident. */
class CaptureSelectionTest {
    @Test
    fun defaultSelectionIsScrcpy() {
        assertEquals("scrcpy", CaptureSelection.SELECTED)
        assertEquals(CaptureSelection.SCRCPY, CaptureSelection.SELECTED)
        assertEquals(ScrcpyVideoSource::class.java.name, CaptureSelection.selectedSourceClass())
    }

    @Test
    fun mediaProjectionIsDormantAndNotTheDefault() {
        assertEquals("media_projection", CaptureSelection.MEDIA_PROJECTION)
        assertFalse(
            "MediaProjection must not be the selected source",
            CaptureSelection.selectedSourceClass() == MediaProjectionVideoSource::class.java.name,
        )
    }

    @Test
    fun debugConfigCannotSelectMediaProjection() {
        val key = RelayBase64.encode(ByteArray(32) { 1 })
        val json = """
            {
              "signalling_url": "ws://127.0.0.1:8787/signal",
              "seat_id": "seat-0000000000000000",
              "seat_public_key": "$key",
              "harness_identity_seed": "$key",
              "harness_public_key": "$key",
              "device_id": "emulator-5554",
              "campaign_id": "campaign-ci",
              "capture_source": "media_projection",
              "video_source": "media_projection"
            }
        """.trimIndent()
        val config = P2pConfigStore.fromJson(json)
        assertNotNull("the debug config still parses (unknown keys are ignored)", config)
        assertEquals("scrcpy", CaptureSelection.SELECTED)
        assertEquals(ScrcpyVideoSource::class.java.name, CaptureSelection.selectedSourceClass())
    }

    @Test
    fun noConfigFieldNamesACaptureSource() {
        val fields = P2pConfig::class.java.declaredFields.map { it.name } +
            P2pConfigStore::class.java.declaredFields.map { it.name }
        val forbidden = fields.filter { name ->
            val lower = name.lowercase()
            lower.contains("capture") || lower.contains("video") || lower.contains("projection")
        }
        assertTrue("no config field may select a capture source: $forbidden", forbidden.isEmpty())
    }
}
