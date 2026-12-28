package dev.ldah.harness.onboarding

import dev.ldah.harness.settings.HarnessSettings
import dev.ldah.harness.settings.HarnessSettingsStore
import dev.ldah.harness.transport.ShellTransportRuntime
import dev.ldah.harness.transport.ShellTransportSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** D115 (Slice 23): shell transport setting, switch request list and settings store round trip. */
class ShellTransportTest {
    @Test
    fun settingParsesTheThreeValues() {
        assertEquals(ShellTransportSetting.AUTO, ShellTransportSetting.fromWire("auto"))
        assertEquals(ShellTransportSetting.WIRELESS, ShellTransportSetting.fromWire("wireless"))
        assertEquals(ShellTransportSetting.FIXED, ShellTransportSetting.fromWire("fixed"))
        assertEquals(ShellTransportSetting.FIXED, ShellTransportSetting.fromWire(" FIXED "))
        assertNull(ShellTransportSetting.fromWire("tcp"))
        assertNull(ShellTransportSetting.fromWire(null))
        assertEquals(listOf("auto", "wireless", "fixed"), ShellTransportSetting.entries.map { it.wire })
    }

    @Test
    fun fixedPortIs5555AndSwitchRequestsAreBounded() {
        assertEquals(5555, ShellTransportRuntime.FIXED_PORT)
        assertTrue(ShellTransportRuntime.SWITCH_REQUESTS.size >= 2)
        assertTrue(ShellTransportRuntime.SWITCH_REQUESTS.all { it.isNotEmpty() })
        assertTrue(
            ShellTransportRuntime.SWITCH_REQUESTS.first().contains("setprop service.adb.tcp.port 5555"),
        )
        assertNotNull(ShellTransportRuntime.SWITCH_REQUESTS.firstOrNull { req -> req.any { it.startsWith("stop adbd") } })
        assertTrue(ShellTransportRuntime.REVERT_REQUESTS.all { it.isNotEmpty() })
    }

    @Test
    fun settingsDefaultToAutoAndRoundTripFixed() {
        val dir = File.createTempFile("ldah-settings", "").let { file ->
            file.delete()
            file.mkdirs()
            file
        }
        val file = File(dir, "settings.json")
        val store = HarnessSettingsStore(file)
        assertEquals(ShellTransportSetting.AUTO, store.load().shellTransport)

        store.save(HarnessSettings(signallingUrl = "wss://signal.example/signal", shellTransport = ShellTransportSetting.FIXED))
        val loaded = store.load()
        assertEquals("wss://signal.example/signal", loaded.signallingUrl)
        assertEquals(ShellTransportSetting.FIXED, loaded.shellTransport)
        assertTrue(file.readText().contains("\"shell_transport\":\"fixed\""))

        store.save(HarnessSettings(signallingUrl = null, shellTransport = ShellTransportSetting.WIRELESS))
        assertEquals(ShellTransportSetting.WIRELESS, store.load().shellTransport)
        assertNull(store.load().signallingUrl)

        file.writeText("""{"shell_transport":"bogus"}""")
        assertEquals(ShellTransportSetting.AUTO, store.load().shellTransport)
        assertFalse(file.readText().contains("fixed"))
        dir.deleteRecursively()
    }
}
