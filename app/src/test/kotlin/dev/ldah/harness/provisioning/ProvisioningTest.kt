package dev.ldah.harness.provisioning

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** D104 (Slice 22): build-time provisioning file: absent, valid, malformed and invalid cases. */
class ProvisioningTest {
    private val good =
        """{"inventory_id":"aaaqeayeaudaocajbifqydiob4","mode":"unattended","signalling_url":"ws://127.0.0.1:8787/signal","indicator":"off"}"""

    @Test
    fun parsesValidUnattendedProvisioning() {
        val load = ProvisioningStore.parse(good)
        assertTrue(load is ProvisioningLoad.Valid)
        val prov = (load as ProvisioningLoad.Valid).provisioning
        assertEquals("ws://127.0.0.1:8787/signal", prov.signallingUrl)
        assertEquals("aaaqeayeaudaocajbifqydiob4", prov.inventoryId)
        assertEquals(16, prov.inventoryIdBytes.size)
        assertEquals(ProvisioningMode.UNATTENDED, prov.mode)
        assertFalse(prov.indicatorOn)
    }

    @Test
    fun attendedWithIndicatorOnAndWssUrl() {
        val text =
            """{"inventory_id":"aaaqeayeaudaocajbifqydiob4","mode":"attended","signalling_url":"wss://signal.example/signal","indicator":"on"}"""
        val prov = (ProvisioningStore.parse(text) as ProvisioningLoad.Valid).provisioning
        assertEquals(ProvisioningMode.ATTENDED, prov.mode)
        assertTrue(prov.indicatorOn)
        assertEquals("wss://signal.example/signal", prov.signallingUrl)
    }

    @Test
    fun indicatorDefaultsOff() {
        val text =
            """{"inventory_id":"aaaqeayeaudaocajbifqydiob4","mode":"unattended","signalling_url":"ws://127.0.0.1:8787/signal"}"""
        val prov = (ProvisioningStore.parse(text) as ProvisioningLoad.Valid).provisioning
        assertFalse(prov.indicatorOn)
    }

    @Test
    fun handoffFieldsDefaultWhenAbsent() {
        val prov = (ProvisioningStore.parse(good) as ProvisioningLoad.Valid).provisioning
        assertEquals("dev.ldah.harness", prov.handoffLabel)
        assertEquals(ProvisioningStore.DEFAULT_HANDOFF_LABEL, prov.handoffLabel)
        assertEquals(ProvisioningStore.DEFAULT_INVITE_TEXT, prov.inviteText)
        assertTrue(prov.inviteText.isNotBlank())
    }

    @Test
    fun handoffFieldsParseWhenValid() {
        val text =
            """{"inventory_id":"aaaqeayeaudaocajbifqydiob4","mode":"unattended","signalling_url":"ws://127.0.0.1:8787/signal","handoff_label":"lab-phone-01","invite_text":"Install this on the new phone."}"""
        val prov = (ProvisioningStore.parse(text) as ProvisioningLoad.Valid).provisioning
        assertEquals("lab-phone-01", prov.handoffLabel)
        assertEquals("Install this on the new phone.", prov.inviteText)
        assertEquals("lab-phone-01.apk", dev.ldah.harness.handoff.HandoffExporter.fileName(prov.handoffLabel))
    }

    @Test
    fun invalidHandoffFieldsFailClosed() {
        val base =
            "\"inventory_id\":\"aaaqeayeaudaocajbifqydiob4\",\"mode\":\"unattended\",\"signalling_url\":\"ws://127.0.0.1:8787/signal\""
        val cases = listOf(
            """{$base,"handoff_label":"../evil"}""" to "handoff_label_invalid",
            """{$base,"handoff_label":".hidden"}""" to "handoff_label_invalid",
            """{$base,"handoff_label":""}""" to "handoff_label_invalid",
            """{$base,"handoff_label":"a${"b".repeat(64)}"}""" to "handoff_label_invalid",
            """{$base,"handoff_label":7}""" to "handoff_label_invalid",
            """{$base,"invite_text":""}""" to "invite_text_invalid",
            """{$base,"invite_text":"   "}""" to "invite_text_invalid",
            """{$base,"invite_text":"bad\u0007text"}""" to "invite_text_invalid",
            """{$base,"invite_text":"${"x".repeat(501)}"}""" to "invite_text_invalid",
            """{$base,"invite_text":42}""" to "invite_text_invalid",
        )
        for ((text, code) in cases) {
            val load = ProvisioningStore.parse(text)
            assertTrue("expected Invalid for $text, got $load", load is ProvisioningLoad.Invalid)
            assertEquals("code for $text", code, (load as ProvisioningLoad.Invalid).code)
        }
    }

    @Test
    fun invalidFilesFailClosedWithACode() {
        val cases = listOf(
            "not json" to "malformed",
            """{"mode":"unattended"}""" to "url_missing",
            """{"signalling_url":"http://127.0.0.1:8787/signal","inventory_id":"aaaqeayeaudaocajbifqydiob4","mode":"unattended"}""" to "url_invalid",
            """{"signalling_url":"ws://10.0.0.5:8787/signal","inventory_id":"aaaqeayeaudaocajbifqydiob4","mode":"unattended"}""" to "url_invalid",
            """{"signalling_url":"ws://127.0.0.1:8787/signal","mode":"unattended"}""" to "inventory_missing",
            """{"signalling_url":"ws://127.0.0.1:8787/signal","inventory_id":"SHORT","mode":"unattended"}""" to "inventory_format",
            """{"signalling_url":"ws://127.0.0.1:8787/signal","inventory_id":"aaaqeayeaudaocajbifqydiob5","mode":"unattended"}""" to "inventory_format",
            """{"signalling_url":"ws://127.0.0.1:8787/signal","inventory_id":"aaaqeayeaudaocajbifqydiob4","mode":"stealth"}""" to "mode_invalid",
            """{"signalling_url":"ws://127.0.0.1:8787/signal","inventory_id":"aaaqeayeaudaocajbifqydiob4","mode":"unattended","indicator":"maybe"}""" to "indicator_invalid",
        )
        for ((text, code) in cases) {
            val load = ProvisioningStore.parse(text)
            assertTrue("expected Invalid for $text, got $load", load is ProvisioningLoad.Invalid)
            assertEquals("code for $text", code, (load as ProvisioningLoad.Invalid).code)
        }
    }
}
