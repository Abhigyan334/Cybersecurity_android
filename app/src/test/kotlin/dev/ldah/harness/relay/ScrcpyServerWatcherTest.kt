package dev.ldah.harness.relay

import dev.ldah.harness.audit.AuditLedger
import dev.ldah.harness.audit.InMemoryAuditRowSink
import dev.ldah.harness.audit.JsonValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** D58: polling for scrcpy-server while a tunnel is open, one started row and one stopped row. */
class ScrcpyServerWatcherTest {

    // Node-computed cross-language check: SHA-256 of RFC 8785 {"args":["max_size=992","max_fps=15","audio=false","scid=abc"],"scrcpy_server_version":"5.0"}.
    private val expectedScrcpyHash = "7bfb2820799f4794bc61c06b6a960bf0d0344b644f1f30b47ecf1b67797298f1"

    private val psOutput =
        "USER PID NAME ARGS\n" +
            "shell 5449 sh sh -c CLASSPATH=/data/local/tmp/scrcpy-server.jar app_process / com.genymobile.scrcpy.Server 5.0 max_size=992 max_fps=15 audio=false scid=abc\n" +
            "root 1 init /system/bin/init second_stage\n"

    private val sessionId = "55555555-5555-4555-8555-555555555555"

    private fun command(): VerifiedCommand = VerifiedCommand(
        commandId = "cmd-$sessionId",
        command = "tunnel.open",
        commandFamily = "session",
        deviceId = "emulator-5554",
        campaignId = "campaign-ci",
        sessionId = sessionId,
        params = JsonValue.Obj(mapOf("device_port" to JsonValue.Num(5555.0))),
        optionsHash = RelayAudit(AuditLedger(InMemoryAuditRowSink()), null, "c", "a").optionsHash(5555),
        issuedAt = "2026-01-01T00:00:00.000Z",
        expiresAt = "2026-01-01T00:01:00.000Z",
        signingKeyId = "relay-ci-1",
    )

    private fun eventType(row: JsonValue.Obj): String = (row.fields["event_type"] as JsonValue.Str).value

    @Test
    fun parseMatchesMarkerInArgvNotCommName() {
        val obs = ScrcpyServerWatcher.parse(psOutput)
        assertNotNull(obs)
        obs!!
        assertEquals("shell", obs.user)
        assertEquals("5449", obs.pid)
        assertEquals("sh", obs.comm)
        assertEquals("5.0", obs.version)
        assertEquals(listOf("max_size=992", "max_fps=15", "audio=false", "scid=abc"), obs.args)
        assertEquals(null, ScrcpyServerWatcher.parse("USER PID NAME ARGS\nroot 1 init /system/bin/init\n"))
    }

    @Test
    fun startedRowOnAppearanceAndStoppedRowOnTunnelClose() {
        val ledger = AuditLedger(InMemoryAuditRowSink())
        val audit = RelayAudit(ledger, "emulator-5554", "campaign-ci", "ldah-admin@LAB-01")
        val logs = ArrayList<String>()
        val watcher = ScrcpyServerWatcher(
            audit = audit,
            pollIntervalMs = 20,
            probe = { psOutput },
            log = { synchronized(logs) { logs.add(it) } },
        )
        watcher.onTunnelOpened(command())
        waitUntil { ledger.size >= 1 }
        assertEquals("scrcpy_server_started", eventType(ledger.rows()[0]))
        watcher.onTunnelClosed(command(), "relay_close")
        waitUntil { ledger.size >= 2 }
        assertEquals(2, ledger.size)
        assertEquals("scrcpy_server_stopped", eventType(ledger.rows()[1]))

        val started = ledger.rows()[0]
        assertEquals(sessionId, (started.fields["session_id"] as JsonValue.Str).value)
        assertEquals(expectedScrcpyHash, (started.fields["options_hash"] as JsonValue.Str).value)
        assertEquals("relay-ci-1", (started.fields["signing_key_id"] as JsonValue.Str).value)
        assertEquals("controller", (started.fields["initiator"] as JsonValue.Str).value)
        assertEquals("controller", (started.fields["indicator_location"] as JsonValue.Str).value)
        assertEquals("screen", (started.fields["command_family"] as JsonValue.Str).value)
        val after = started.fields["after_state"] as JsonValue.Obj
        assertEquals("shell", (after.fields["user"] as JsonValue.Str).value)
        assertEquals("5.0", (after.fields["scrcpy_server_version"] as JsonValue.Str).value)
        assertEquals(5449.0, (after.fields["pid"] as JsonValue.Num).value, 0.0)

        val stopped = ledger.rows()[1]
        assertEquals(expectedScrcpyHash, (stopped.fields["options_hash"] as JsonValue.Str).value)
        assertEquals(sessionId, (stopped.fields["session_id"] as JsonValue.Str).value)
        assertEquals("relay_close", (stopped.fields["reason"] as JsonValue.Str).value)
        assertTrue(synchronized(logs) { logs.any { it.startsWith("LDAH_SCRCPY_POLL session=$sessionId") } })
        assertTrue(synchronized(logs) { logs.any { it.startsWith("LDAH_SCRCPY_SERVER_STARTED session=$sessionId") } })
    }

    @Test
    fun stoppedRowWhenProcessDisappearsWhileTunnelStaysOpen() {
        val ledger = AuditLedger(InMemoryAuditRowSink())
        val audit = RelayAudit(ledger, "emulator-5554", "campaign-ci", "ldah-admin@LAB-01")
        val polls = AtomicInteger(0)
        val watcher = ScrcpyServerWatcher(
            audit = audit,
            pollIntervalMs = 20,
            probe = { if (polls.getAndIncrement() < 3) psOutput else "USER PID NAME ARGS\n" },
            log = {},
        )
        watcher.onTunnelOpened(command())
        waitUntil { ledger.size >= 2 }
        assertEquals("scrcpy_server_started", eventType(ledger.rows()[0]))
        assertEquals("scrcpy_server_stopped", eventType(ledger.rows()[1]))
        assertEquals("process_gone", (ledger.rows()[1].fields["reason"] as JsonValue.Str).value)
        watcher.onTunnelClosed(command(), "relay_close")
        Thread.sleep(80)
        assertEquals(2, ledger.size)
    }

    @Test
    fun noRowsWhenPollNeverSeesScrcpyServer() {
        val ledger = AuditLedger(InMemoryAuditRowSink())
        val audit = RelayAudit(ledger, "emulator-5554", "campaign-ci", "ldah-admin@LAB-01")
        val logs = ArrayList<String>()
        val watcher = ScrcpyServerWatcher(
            audit = audit,
            pollIntervalMs = 20,
            probe = { "USER PID NAME ARGS\nu0_a123 4321 com.ldah.harness dev.ldah.harness\n" },
            log = { synchronized(logs) { logs.add(it) } },
        )
        watcher.onTunnelOpened(command())
        Thread.sleep(80)
        watcher.onTunnelClosed(command(), "relay_close")
        assertEquals(0, ledger.size)
        assertTrue(synchronized(logs) { logs.any { it.contains("scrcpy=none") } })
    }

    private fun waitUntil(timeoutMs: Long = 3000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }
}
