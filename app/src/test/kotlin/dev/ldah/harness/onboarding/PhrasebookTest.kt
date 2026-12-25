package dev.ldah.harness.onboarding

import dev.ldah.harness.pairing.AssetIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** D47b: the AOSP ids and labels live in the phrasebook, not hard-coded in Kotlin. */
class PhrasebookTest {

    private fun phrasebook(): Phrasebook {
        val candidates = listOf(
            File("src/main/res/raw/phrasebook_aosp_wireless_debugging.json"),
            File("app/src/main/res/raw/phrasebook_aosp_wireless_debugging.json"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("phrasebook file not found; looked at ${candidates.map { it.absolutePath }}")
        return Phrasebook.parse(file.readText())
    }

    @Test
    fun phrasebookCarriesBothStringsAndSettingsPackage() {
        val pb = phrasebook()
        assertEquals("com.android.settings", pb.settingsPackage)
        assertEquals("Wireless debugging", pb.screenTitle)
        assertEquals("Wireless debugging", pb.screenContentDesc)
        assertEquals("Use wireless debugging", pb.switchLabel)
        assertEquals("Wireless debugging", pb.label(Phrasebook.LABEL_WIRELESS_DEBUGGING))
        assertEquals("Use wireless debugging", pb.label(Phrasebook.LABEL_USE_WIRELESS_DEBUGGING))
        assertEquals("Pair device with pairing code", pb.label(Phrasebook.LABEL_PAIR_WITH_CODE))
        assertEquals("Pair device with QR code", pb.label(Phrasebook.LABEL_PAIR_WITH_QR))
        assertTrue(
            pb.label(Phrasebook.LABEL_PAIR_WITH_CODE) != pb.label(Phrasebook.LABEL_PAIR_WITH_QR),
        )
        assertEquals("IP address & Port", pb.label(Phrasebook.LABEL_IP_ADDRESS_AND_PORT))
        assertEquals("Settings", pb.label(Phrasebook.LABEL_SETTINGS_GEAR))
        assertEquals("Developer options", pb.label(Phrasebook.LABEL_DEVELOPER_OPTIONS))
        assertEquals("Use developer options", pb.label(Phrasebook.LABEL_USE_DEVELOPER_OPTIONS))
        assertEquals("USB debugging", pb.label(Phrasebook.LABEL_USB_DEBUGGING))
    }

    @Test
    fun phrasebookCarriesAospIdsAsFirstEntry() {
        val pb = phrasebook()
        assertEquals("android:id/title", pb.viewId(Phrasebook.ID_TITLE))
        assertEquals("android:id/summary", pb.viewId(Phrasebook.ID_SUMMARY))
        assertEquals("com.android.settings:id/switch_bar", pb.viewId(Phrasebook.ID_SWITCH_BAR))
        assertEquals("com.android.settings:id/switch_text", pb.viewId(Phrasebook.ID_SWITCH_TEXT))
        assertEquals("android:id/switch_widget", pb.viewId(Phrasebook.ID_SWITCH_WIDGET))
        assertEquals("com.android.settings:id/recycler_view", pb.viewId(Phrasebook.ID_RECYCLER_VIEW))
        assertEquals("com.android.settings:id/pairing_code", pb.viewId(Phrasebook.ID_PAIRING_CODE))
        assertEquals("com.android.settings:id/ip_addr", pb.viewId(Phrasebook.ID_IP_ADDR))
    }

    @Test
    fun regexesMatchDialogValues() {
        val pb = phrasebook()
        val code = pb.regex(Phrasebook.REGEX_PAIRING_CODE)
        assertTrue(code.matches("969901"))
        assertFalse(code.matches("96990"))
        assertFalse(code.matches("96990a"))
        assertFalse(code.matches("9699012"))

        val hostPort = pb.regex(Phrasebook.REGEX_HOST_PORT)
        val m = hostPort.matchEntire("10.0.2.16:37489")
        assertEquals("10.0.2.16", m?.groupValues?.get(1))
        assertEquals("37489", m?.groupValues?.get(2))
        assertFalse(hostPort.matches("10.0.2.16"))
        assertFalse(hostPort.matches("37489"))
        assertFalse(hostPort.matches("10.0.2.16:0"))
    }

    @Test
    fun pairedNameUsesAssetTagForm() {
        assertEquals("ldah-admin@LAB-01", AssetIdentity.hostName("LAB-01"))
        assertEquals("LAB-01", AssetIdentity.sanitize(" LAB-01 "))
        assertEquals("a-b-c", AssetIdentity.sanitize("a b/c"))
    }
}
