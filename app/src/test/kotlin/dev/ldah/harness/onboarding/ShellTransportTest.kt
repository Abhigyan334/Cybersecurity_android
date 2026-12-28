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
        assertEquals(5557, ShellTransportRuntime.SPARE_PROOF_PORT)
        assertTrue(ShellTransportRuntime.SWITCH_REQUESTS.size >= 2)
        assertTrue(ShellTransportRuntime.SWITCH_REQUESTS.all { it.isNotEmpty() })
        assertTrue(
            ShellTransportRuntime.SWITCH_REQUESTS.first().contains("setprop service.adb.tcp.port 5555"),
        )
        assertNotNull(ShellTransportRuntime.SWITCH_REQUESTS.firstOrNull { req -> req.any { it.startsWith("stop adbd") } })
        assertTrue(ShellTransportRuntime.REVERT_REQUESTS.all { it.isNotEmpty() })
    }

    @Test
    fun transportReportCarriesTheSwitchProof() {
        val report = TransportReport(
            setting = "auto",
            chosen = "fixed",
            port = 5555,
            aExisting = false,
            aFresh = false,
            bFixedWorks = true,
            bRequest = "tcpip:5555",
            bWifiOff = true,
            wifiRestoreOk = true,
            fixedReverted = null,
            alreadyListening5555 = true,
            propBefore = "",
            propAfterRequest = "5555",
            propAfterProof = "5557",
            propFinal = "5555",
            sparePort = 5557,
            spareVerified = true,
            backOnFixed = true,
        )
        val map = report.toAuditMap()
        assertEquals("tcpip:5555", (map["transport_request"] as dev.ldah.harness.audit.JsonValue.Str).value)
        assertEquals(true, (map["already_listening_5555"] as dev.ldah.harness.audit.JsonValue.Bool).value)
        assertEquals("empty", (map["service_adb_tcp_port_before"] as dev.ldah.harness.audit.JsonValue.Str).value)
        assertEquals("5555", (map["service_adb_tcp_port_after"] as dev.ldah.harness.audit.JsonValue.Str).value)
        assertEquals(5557, (map["spare_port"] as dev.ldah.harness.audit.JsonValue.Num).value.toInt())
        assertEquals(true, (map["spare_verified"] as dev.ldah.harness.audit.JsonValue.Bool).value)
        assertEquals(true, (map["back_on_fixed"] as dev.ldah.harness.audit.JsonValue.Bool).value)
        assertEquals("5557", (map["service_adb_tcp_port_spare"] as dev.ldah.harness.audit.JsonValue.Str).value)
    }

    @Test
    fun stateStoreRoundTripsRestorePending() {
        val dir = File.createTempFile("ldah-state", "").let { file ->
            file.delete()
            file.mkdirs()
            file
        }
        val file = File(dir, "state.json")
        val store = SupervisorStore(file)
        assertFalse(store.load().restorePending)
        store.save(
            SupervisorRecord(
                state = SupervisorState.DONE,
                transport = "fixed",
                transportPort = 5555,
                transportDecided = true,
                restorePending = true,
            ),
        )
        val loaded = store.load()
        assertEquals(SupervisorState.DONE, loaded.state)
        assertEquals(5555, loaded.transportPort)
        assertTrue(loaded.restorePending)
        assertTrue(file.readText().contains("\"restore_pending\":true"))
        store.save(loaded.copy(restorePending = false))
        assertFalse(store.load().restorePending)
        dir.deleteRecursively()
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
