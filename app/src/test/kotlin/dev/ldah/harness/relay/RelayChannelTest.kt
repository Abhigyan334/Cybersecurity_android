package dev.ldah.harness.relay

import dev.ldah.harness.audit.AuditLedger
import dev.ldah.harness.audit.InMemoryAuditRowSink
import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.enrollment.DeviceClass
import dev.ldah.harness.scope.ScopeGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** D55: relay command verification, WebSocket frame codec, pinned config, ADB tunnel pipe and rows. */
class RelayChannelTest {

    // Fixture produced by Node (relay/dist/jcs.js canonical JSON + node:crypto Ed25519), same RFC 8785
    // rules as relay/src/protocol.test.ts. Regenerated for contracts draft 14: the envelope carries
    // transport = "relay" (D74).
    private companion object {
        const val PUBKEY_SPKI = "MCowBQYDK2VwAyEAtnmVjBBqTfPjn3Zca9JeBZuZfAj6JTGG4AdrNh21C2Y="
        const val OPTIONS_HASH_5555 = "74b46516b1f90b63a2d8910115547ab166a322c135c86f8393441e24d328c053"
        const val SESSION_ID = "33333333-3333-4333-8333-333333333333"
        const val MESSAGE = "{\"envelope\":{\"approval_refs\":[],\"campaign_id\":\"campaign-ci\",\"command\":\"tunnel.open\",\"command_family\":\"session\",\"command_id\":\"22222222-2222-4222-8222-222222222222\",\"device_id\":\"emulator-5554\",\"envelope_version\":1,\"expires_at\":\"2026-01-01T00:01:00.000Z\",\"issued_at\":\"2026-01-01T00:00:00.000Z\",\"operator_id\":null,\"options_hash\":\"74b46516b1f90b63a2d8910115547ab166a322c135c86f8393441e24d328c053\",\"params\":{\"device_port\":5555},\"seat_id\":null,\"session_id\":\"33333333-3333-4333-8333-333333333333\",\"signing_key_id\":\"relay-ci-1\",\"transport\":\"relay\"},\"signature\":\"ZwHbtkG/vE00yUHA55V7TDdga0NkFH2lvy1bNj6SW1Gtec7d9HFpBf9oHX/G9LuoWO4KI7JZaJXkWDkO1h+uAQ==\",\"type\":\"command\"}"
        const val NOW_IN_WINDOW = "2026-01-01T00:00:30.000Z"
    }

    private fun message(): JsonValue.Obj = JsonParser.parse(MESSAGE) as JsonValue.Obj

    private fun publicKey() = Ed25519Keys.publicKeyFromSpki(PUBKEY_SPKI)

    @Test
    fun tunnelOptionsHashMatchesTheNodeRelay() {
        val audit = RelayAudit(AuditLedger(InMemoryAuditRowSink()), "emulator-5554", "campaign-ci", "ldah-admin@LAB-01")
        assertEquals(OPTIONS_HASH_5555, audit.optionsHash(5555))
        assertEquals(
            "{\"args\":[\"connect\",\"127.0.0.1:5555\"],\"scrcpy_server_version\":\"none\"}",
            dev.ldah.harness.audit.Rfc8785.canonicalize(
                JsonValue.Obj(
                    mapOf(
                        "args" to JsonValue.Arr(listOf(JsonValue.Str("connect"), JsonValue.Str("127.0.0.1:5555"))),
                        "scrcpy_server_version" to JsonValue.Str("none"),
                    ),
                ),
            ),
        )
    }

    @Test
    fun signedCommandFromTheNodeRelayVerifies() {
        val check = CommandEnvelopeVerifier.verify(
            message(),
            publicKey(),
            expectedDeviceId = "emulator-5554",
            nowMs = IsoTime.parseMillis(NOW_IN_WINDOW)!!,
        )
        assertTrue(check is EnvelopeCheck.Valid)
        val command = (check as EnvelopeCheck.Valid).command
        assertEquals("tunnel.open", command.command)
        assertEquals("22222222-2222-4222-8222-222222222222", command.commandId)
        assertEquals(SESSION_ID, command.sessionId)
        assertEquals("relay-ci-1", command.signingKeyId)
        assertEquals(5555.0, (command.params.fields["device_port"] as JsonValue.Num).value, 0.0)
        assertEquals(OPTIONS_HASH_5555, command.optionsHash)
    }

    @Test
    fun unsignedCommandIsRejected() {
        val unsigned = JsonValue.Obj(message().fields.filterKeys { it != "signature" })
        val check = CommandEnvelopeVerifier.verify(
            unsigned, publicKey(), "emulator-5554", IsoTime.parseMillis(NOW_IN_WINDOW)!!,
        )
        assertTrue(check is EnvelopeCheck.Rejected)
        assertEquals(CommandEnvelopeVerifier.ERR_UNSIGNED, (check as EnvelopeCheck.Rejected).errorCode)
    }

    @Test
    fun tamperedCommandIsRejected() {
        val envelope = message().fields["envelope"] as JsonValue.Obj
        val fields = LinkedHashMap(envelope.fields)
        fields["campaign_id"] = JsonValue.Str("other-campaign")
        val tampered = JsonValue.Obj(
            linkedMapOf("envelope" to JsonValue.Obj(fields), "signature" to message().fields["signature"]!!),
        )
        val check = CommandEnvelopeVerifier.verify(
            tampered, publicKey(), "emulator-5554", IsoTime.parseMillis(NOW_IN_WINDOW)!!,
        )
        assertTrue(check is EnvelopeCheck.Rejected)
        assertEquals(CommandEnvelopeVerifier.ERR_SIGNATURE_INVALID, (check as EnvelopeCheck.Rejected).errorCode)
    }

    @Test
    fun commandSignedByAnotherKeyIsRejected() {
        // A different (valid) Ed25519 public key: the base point x/y compressed form of another key.
        val other = Ed25519PublicKey(
            RelayBase64.decode("11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo=")!!,
        )
        val check = CommandEnvelopeVerifier.verify(
            message(), other, "emulator-5554", IsoTime.parseMillis(NOW_IN_WINDOW)!!,
        )
        assertTrue(check is EnvelopeCheck.Rejected)
        assertEquals(CommandEnvelopeVerifier.ERR_SIGNATURE_INVALID, (check as EnvelopeCheck.Rejected).errorCode)
    }

    @Test
    fun pureEd25519MatchesRfc8032TestVector1() {
        // RFC 8032 section 7.1 test vector 1 (empty message).
        val pub = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
        val sig = hex(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
        )
        assertTrue(Ed25519Pure.verify(pub, ByteArray(0), sig))
        assertFalse(Ed25519Pure.verify(pub, byteArrayOf(1), sig))
        val badSig = sig.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertFalse(Ed25519Pure.verify(pub, ByteArray(0), badSig))
    }

    private fun hex(text: String): ByteArray =
        ByteArray(text.length / 2) { i -> text.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    @Test
    fun expiredCommandIsRejected() {
        val check = CommandEnvelopeVerifier.verify(
            message(), publicKey(), "emulator-5554", IsoTime.parseMillis("2026-01-01T00:02:00.000Z")!!,
        )
        assertTrue(check is EnvelopeCheck.Rejected)
        assertEquals(CommandEnvelopeVerifier.ERR_ENVELOPE_EXPIRED, (check as EnvelopeCheck.Rejected).errorCode)
    }

    @Test
    fun commandForAnotherDeviceIsRejected() {
        val check = CommandEnvelopeVerifier.verify(
            message(), publicKey(), "LAB-OTHER", IsoTime.parseMillis(NOW_IN_WINDOW)!!,
        )
        assertTrue(check is EnvelopeCheck.Rejected)
        assertEquals(CommandEnvelopeVerifier.ERR_ENVELOPE_INVALID, (check as EnvelopeCheck.Rejected).errorCode)
    }

    @Test
    fun base64RoundTripsAndRejectsGarbage() {
        val bytes = ByteArray(37) { (it * 7 + 3).toByte() }
        assertEquals(RelayBase64.encode(bytes), RelayBase64.encode(bytes))
        assertTrue(bytes.contentEquals(RelayBase64.decode(RelayBase64.encode(bytes))))
        assertEquals("aGVsbG8=", RelayBase64.encode("hello".toByteArray()))
        assertEquals(null, RelayBase64.decode("not base64!"))
    }

    @Test
    fun websocketFramesRoundTripWithMaskAndReportIncompleteBuffers() {
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", WsFrames.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="))
        val mask = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val payload = ByteArray(200) { it.toByte() }
        val frame = WsFrames.encode(WsFrames.OPCODE_BINARY, payload, mask)
        val decoded = WsFrames.decode(frame)
        assertTrue(decoded is WsFrames.Decoded.Complete)
        val complete = decoded as WsFrames.Decoded.Complete
        assertEquals(frame.size, complete.consumed)
        assertTrue(complete.frame.fin)
        assertEquals(WsFrames.OPCODE_BINARY, complete.frame.opcode)
        assertTrue(payload.contentEquals(complete.frame.payload))
        assertEquals(WsFrames.Decoded.Incomplete, WsFrames.decode(frame, frame.size - 1))
        // The client frame must be masked on the wire.
        assertEquals(0x80, frame[1].toInt() and 0x80)
    }

    @Test
    fun relayConfigParsesDebugConfigAndFailsClosedOnPlaceholderPin() {
        val pin = "a".repeat(64)
        val config = RelayConfigStore.fromJson(
            "{\"endpoint\":\"wss://10.0.2.2:8443\",\"spki_sha256\":\"$pin\"," +
                "\"relay_public_key\":\"$PUBKEY_SPKI\",\"device_port\":5555,\"heartbeat_ms\":3000," +
                "\"signing_key_id\":\"relay-ci-1\"}",
        )
        assertEquals("wss://10.0.2.2:8443", config.endpoint)
        assertEquals("10.0.2.2", config.host())
        assertEquals(8443, config.port())
        assertEquals(3000L, config.heartbeatMs)
        assertTrue(config.isProvisioned())
        assertFalse(RelayConfigStore.RELEASE.isProvisioned())
    }

    @Test
    fun relayTunnelDenialFollowsDeviceClassAndLedgerHealth() {
        assertEquals(ScopeGate.DENY_SCOPE, ScopeGate(DeviceClass.UNENROLLED, true).relayTunnelDenial())
        assertEquals(null, ScopeGate(DeviceClass.LAB_INFRA, true).relayTunnelDenial())
        assertEquals(null, ScopeGate(DeviceClass.TEST_TARGET, true).relayTunnelDenial())
        assertEquals(ScopeGate.DENY_LEDGER_CHAIN_BROKEN, ScopeGate(DeviceClass.TEST_TARGET, false).relayTunnelDenial())
    }

    private fun verifiedTunnelCommand(sessionId: String, port: Int, command: String = "tunnel.open"): VerifiedCommand =
        VerifiedCommand(
            commandId = "cmd-$sessionId",
            command = command,
            commandFamily = "session",
            deviceId = "emulator-5554",
            campaignId = "campaign-ci",
            sessionId = sessionId,
            params = JsonValue.Obj(mapOf("device_port" to JsonValue.Num(port.toDouble()))),
            optionsHash = RelayAudit(AuditLedger(InMemoryAuditRowSink()), null, "c", "a").optionsHash(port),
            issuedAt = "2026-01-01T00:00:00.000Z",
            expiresAt = "2026-01-01T00:01:00.000Z",
            signingKeyId = "relay-ci-1",
        )

    @Test
    fun tunnelOpensPipesBytesBothWaysAndWritesOpenedAndClosedRows() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port = server.localPort
        val receivedByDevice = CountDownLatch(1)
        val deviceReceived = ByteArrayOutputStream()
        val serverThread = Thread {
            server.accept().use { socket ->
                socket.getOutputStream().write("banner".toByteArray())
                socket.getOutputStream().flush()
                val buf = ByteArray(64)
                while (true) {
                    val n = socket.getInputStream().read(buf)
                    if (n < 0) break
                    deviceReceived.write(buf, 0, n)
                    if (n > 0) receivedByDevice.countDown()
                }
            }
        }.apply { isDaemon = true; start() }

        val ledger = AuditLedger(InMemoryAuditRowSink())
        val audit = RelayAudit(ledger, "emulator-5554", "campaign-ci", "ldah-admin@LAB-01")
        val sentBinary = CopyOnWriteArrayList<ByteArray>()
        val sentText = CopyOnWriteArrayList<String>()
        val logs = CopyOnWriteArrayList<String>()
        val tunnel = RelayTunnel(
            audit = audit,
            gate = ScopeGate(DeviceClass.TEST_TARGET, ledgerHealthy = true),
            devicePort = port,
            sendBinary = { sentBinary.add(it) },
            sendText = { sentText.add(it) },
            log = { logs.add(it) },
        )
        val command = verifiedTunnelCommand(SESSION_ID, port)
        val result = tunnel.open(command)
        assertTrue(result is RelayTunnel.OpenResult.Opened)

        // Device -> relay pump: the device banner arrives as a binary frame.
        waitUntil { sentBinary.isNotEmpty() }
        assertEquals("banner", String(sentBinary.first()))

        // Relay -> device: bytes from the channel reach the device-side socket.
        tunnel.onRelayBinary("getprop ro.build.version.sdk\n".toByteArray())
        assertTrue(receivedByDevice.await(3, TimeUnit.SECONDS))
        waitUntil {
            synchronized(deviceReceived) { deviceReceived.toString().contains("getprop ro.build.version.sdk") }
        }

        // Close from the relay side (adb disconnect): socket closes, closed row and tunnel_closed message.
        tunnel.closeFromRelay(verifiedTunnelCommand(SESSION_ID, port, command = "tunnel.close"))
        waitUntil { ledger.size >= 2 }
        assertFalse(tunnel.isOpen())
        assertTrue(logs.any { it.startsWith("LDAH_TUNNEL_OPENED session=$SESSION_ID") })
        assertTrue(logs.any { it.startsWith("LDAH_TUNNEL_CLOSED session=$SESSION_ID reason=relay_close") })
        assertTrue(sentText.any { it.contains("\"tunnel_closed\"") && it.contains(SESSION_ID) })

        val opened = ledger.rows()[0]
        assertEquals("adb_tunnel_opened", (opened.fields["event_type"] as JsonValue.Str).value)
        assertEquals(SESSION_ID, (opened.fields["session_id"] as JsonValue.Str).value)
        assertEquals(audit.optionsHash(port), (opened.fields["options_hash"] as JsonValue.Str).value)
        assertEquals("relay-ci-1", (opened.fields["signing_key_id"] as JsonValue.Str).value)
        assertEquals("controller", (opened.fields["initiator"] as JsonValue.Str).value)
        assertEquals("controller", (opened.fields["indicator_location"] as JsonValue.Str).value)
        assertEquals("success", ((opened.fields["result"] as JsonValue.Obj).fields["status"] as JsonValue.Str).value)

        val closed = ledger.rows()[1]
        assertEquals("adb_tunnel_closed", (closed.fields["event_type"] as JsonValue.Str).value)
        assertEquals(SESSION_ID, (closed.fields["session_id"] as JsonValue.Str).value)
        assertEquals(audit.optionsHash(port), (closed.fields["options_hash"] as JsonValue.Str).value)
        assertEquals("relay_close", (closed.fields["reason"] as JsonValue.Str).value)
        val closedAfter = closed.fields["after_state"] as JsonValue.Obj
        assertNotNull(closedAfter.fields["bytes_to_relay"])
        assertTrue((closedAfter.fields["bytes_to_relay"] as JsonValue.Num).value >= 6.0)
        server.close()
        serverThread.interrupt()
    }

    @Test
    fun secondTunnelIsRefusedWithTunnelAlreadyOpen() {
        // D56 D: one concurrent tunnel per device; the second is refused without a row.
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port = server.localPort
        val serverThread = Thread {
            server.accept().use { socket ->
                socket.getInputStream().read()
            }
        }.apply { isDaemon = true; start() }
        val ledger = AuditLedger(InMemoryAuditRowSink())
        val audit = RelayAudit(ledger, "emulator-5554", "campaign-ci", "ldah-admin@LAB-01")
        val tunnel = RelayTunnel(audit, ScopeGate(DeviceClass.TEST_TARGET, ledgerHealthy = true), port, {}, {}, {})
        val first = tunnel.open(verifiedTunnelCommand(SESSION_ID, port))
        assertTrue(first is RelayTunnel.OpenResult.Opened)
        val second = tunnel.open(verifiedTunnelCommand("44444444-4444-4444-8444-444444444444", port))
        assertTrue(second is RelayTunnel.OpenResult.Denied)
        assertEquals("tunnel_already_open", (second as RelayTunnel.OpenResult.Denied).errorCode)
        assertEquals(
            1,
            ledger.rows().count { (it.fields["event_type"] as JsonValue.Str).value == "adb_tunnel_opened" },
        )
        tunnel.closeAll("test_done")
        waitUntil { ledger.size >= 2 }
        server.close()
        serverThread.interrupt()
    }

    @Test
    fun tunnelIsDeniedWithoutAnEnrolledHealthyDevice() {
        val ledger = AuditLedger(InMemoryAuditRowSink())
        val audit = RelayAudit(ledger, "emulator-5554", "campaign-ci", "ldah-admin@LAB-01")
        val unenrolled = RelayTunnel(audit, ScopeGate(DeviceClass.UNENROLLED, true), 5555, {}, {}, {})
        val denied = unenrolled.open(verifiedTunnelCommand(SESSION_ID, 5555))
        assertTrue(denied is RelayTunnel.OpenResult.Denied)
        assertEquals("scope_denied", (denied as RelayTunnel.OpenResult.Denied).errorCode)

        val broken = RelayTunnel(audit, ScopeGate(DeviceClass.TEST_TARGET, ledgerHealthy = false), 5555, {}, {}, {})
        val deniedBroken = broken.open(verifiedTunnelCommand(SESSION_ID, 5555))
        assertTrue(deniedBroken is RelayTunnel.OpenResult.Denied)
        assertEquals("ledger_chain_broken", (deniedBroken as RelayTunnel.OpenResult.Denied).errorCode)
        assertEquals(0, ledger.size)
    }

    @Test
    fun d62LocalSessionEndRowKeepsControllerInitiatorAndRelayKey() {
        val ledger = AuditLedger(InMemoryAuditRowSink())
        val audit = RelayAudit(ledger, "emulator-5554", "campaign-ci", "ldah-admin@LAB-01")
        val start = VerifiedCommand(
            commandId = "cmd-start",
            command = "session.start",
            commandFamily = "session",
            deviceId = "emulator-5554",
            campaignId = "campaign-ci",
            sessionId = SESSION_ID,
            params = JsonValue.Obj(emptyMap()),
            optionsHash = "44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a",
            issuedAt = "2026-01-01T00:00:00.000Z",
            expiresAt = "2026-01-01T00:01:00.000Z",
            signingKeyId = "relay-ci-1",
        )
        audit.sessionStarted(start)
        val ended = audit.sessionEndedLocal(start, "device_disconnected")
        assertEquals("session_ended", (ended.fields["event_type"] as JsonValue.Str).value)
        assertEquals("device_disconnected", (ended.fields["reason"] as JsonValue.Str).value)
        assertEquals("session", (ended.fields["command_family"] as JsonValue.Str).value)
        assertEquals(SESSION_ID, (ended.fields["session_id"] as JsonValue.Str).value)
        assertEquals("controller", (ended.fields["initiator"] as JsonValue.Str).value)
        assertEquals("controller", (ended.fields["indicator_location"] as JsonValue.Str).value)
        assertEquals("relay-ci-1", (ended.fields["signing_key_id"] as JsonValue.Str).value)
        assertEquals("success", ((ended.fields["result"] as JsonValue.Obj).fields["status"] as JsonValue.Str).value)
        val after = ended.fields["after_state"] as JsonValue.Obj
        assertEquals("harness", (after.fields["closed_by"] as JsonValue.Str).value)
        val hash = (ended.fields["options_hash"] as JsonValue.Str).value
        assertEquals(64, hash.length)
        assertEquals(2, ledger.size)
    }

    private fun relayCommand(
        command: String,
        family: String,
        commandId: String,
        params: Map<String, JsonValue>,
        approvalRefs: List<String> = emptyList(),
    ): VerifiedCommand = VerifiedCommand(
        commandId = commandId,
        command = command,
        commandFamily = family,
        deviceId = "emulator-5554",
        campaignId = "campaign-ci",
        sessionId = SESSION_ID,
        params = JsonValue.Obj(params),
        optionsHash = "4f53cda18c2baa0c0354bb5f9a3ecbe5ed12ab4d8e11ba873c2f11161202b945",
        issuedAt = "2026-01-01T00:00:00.000Z",
        expiresAt = "2026-01-01T00:01:00.000Z",
        signingKeyId = "relay-ci-1",
        operatorId = "op-a",
        seatId = "seat-a",
        approvalRefs = approvalRefs,
    )

    @Test
    fun d66ApprovalRowsCarryOperatorApproverActorsAndTheRequestId() {
        val ledger = AuditLedger(InMemoryAuditRowSink())
        val audit = RelayAudit(ledger, "emulator-5554", "campaign-ci", "ldah-admin@LAB-01")
        val request = relayCommand(
            "approval.requested",
            "approval",
            "cmd-approval-requested",
            mapOf(
                "approval_id" to JsonValue.Str("approval-request-1"),
                "action" to JsonValue.Str("uninstall_enrolled_app"),
                "requested_by" to JsonValue.Str("op-a"),
            ),
        )
        val requested = audit.approvalRequested(request)
        assertEquals("approval_requested", (requested.fields["event_type"] as JsonValue.Str).value)
        assertEquals("approval", (requested.fields["command_family"] as JsonValue.Str).value)
        assertEquals("operator", (requested.fields["actor_type"] as JsonValue.Str).value)
        assertEquals("op-a", (requested.fields["operator_id"] as JsonValue.Str).value)
        assertEquals("uninstall_enrolled_app", (requested.fields["action"] as JsonValue.Str).value)
        assertEquals(
            listOf("approval-request-1"),
            (requested.fields["approval_refs"] as JsonValue.Arr).items.map { (it as JsonValue.Str).value },
        )

        val granted = audit.approvalDecided(
            relayCommand(
                "approval.granted",
                "approval",
                "cmd-approval-granted",
                mapOf(
                    "approval_id" to JsonValue.Str("approval-request-1"),
                    "approver_id" to JsonValue.Str("op-b"),
                    "action" to JsonValue.Str("uninstall_enrolled_app"),
                    "approval_record_id" to JsonValue.Str("approval-record-1"),
                ),
            ),
            denied = false,
        )
        assertEquals("approval_granted", (granted.fields["event_type"] as JsonValue.Str).value)
        assertEquals("approver", (granted.fields["actor_type"] as JsonValue.Str).value)
        assertEquals("op-b", (granted.fields["operator_id"] as JsonValue.Str).value)
        assertEquals("approval", (granted.fields["command_family"] as JsonValue.Str).value)
        assertEquals(
            listOf("approval-request-1"),
            (granted.fields["approval_refs"] as JsonValue.Arr).items.map { (it as JsonValue.Str).value },
        )

        val denied = audit.approvalDecided(
            relayCommand(
                "approval.denied",
                "approval",
                "cmd-approval-denied",
                mapOf(
                    "approval_id" to JsonValue.Str("approval-request-2"),
                    "approver_id" to JsonValue.Str("op-c"),
                    "action" to JsonValue.Str("uninstall_enrolled_app"),
                ),
            ),
            denied = true,
        )
        assertEquals("approval_denied", (denied.fields["event_type"] as JsonValue.Str).value)
        assertEquals("approver", (denied.fields["actor_type"] as JsonValue.Str).value)
        assertEquals("op-c", (denied.fields["operator_id"] as JsonValue.Str).value)
        // The row itself was recorded successfully; the decision is in after_state.
        assertEquals("success", ((denied.fields["result"] as JsonValue.Obj).fields["status"] as JsonValue.Str).value)
        val deniedAfter = denied.fields["after_state"] as JsonValue.Obj
        assertEquals("denied", (deniedAfter.fields["decision"] as JsonValue.Str).value)
        assertEquals(3, ledger.size)
    }

    @Test
    fun d66RejectedDestructiveCommandRowKeepsDestructiveActionNull() {
        val ledger = AuditLedger(InMemoryAuditRowSink())
        val audit = RelayAudit(ledger, "emulator-5554", "campaign-ci", "ldah-admin@LAB-01")
        val row = audit.commandRejected(
            commandId = "cmd-uninstall",
            command = "app.uninstall",
            errorCode = "approval_required",
            reason = "destructive action app.uninstall requires two distinct approval_refs",
            signingKeyId = "relay-ci-1",
            action = "app.uninstall",
            commandFamily = "app_management",
            optionsHash = "4f53cda18c2baa0c0354bb5f9a3ecbe5ed12ab4d8e11ba873c2f11161202b945",
            sessionId = SESSION_ID,
            approvalRefs = emptyList(),
        )
        assertEquals("command_rejected", (row.fields["event_type"] as JsonValue.Str).value)
        assertEquals("app.uninstall", (row.fields["action"] as JsonValue.Str).value)
        assertEquals("app_management", (row.fields["command_family"] as JsonValue.Str).value)
        assertEquals("approval_required", ((row.fields["result"] as JsonValue.Obj).fields["error_code"] as JsonValue.Str).value)
        assertEquals(JsonValue.Null, row.fields["destructive_action"])
        assertEquals(SESSION_ID, (row.fields["session_id"] as JsonValue.Str).value)
        assertEquals("controller", (row.fields["initiator"] as JsonValue.Str).value)
        assertEquals("controller", (row.fields["indicator_location"] as JsonValue.Str).value)
        assertEquals(64, (row.fields["options_hash"] as JsonValue.Str).value.length)
        assertEquals(0, (row.fields["approval_refs"] as JsonValue.Arr).items.size)
    }

    @Test
    fun d66VerifiedCommandParsesApprovalRefsOperatorAndSeat() {
        val envelope = message().fields["envelope"] as JsonValue.Obj
        val fields = LinkedHashMap(envelope.fields)
        fields["approval_refs"] = JsonValue.Arr(listOf(JsonValue.Str("approval-record-1"), JsonValue.Str("approval-record-2")))
        fields["operator_id"] = JsonValue.Str("op-a")
        fields["seat_id"] = JsonValue.Str("seat-a")
        val signed = JsonValue.Obj(linkedMapOf("envelope" to JsonValue.Obj(fields), "signature" to message().fields["signature"]!!))
        // The envelope bytes changed, so the old signature must fail.
        val tampered = CommandEnvelopeVerifier.verify(signed, publicKey(), "emulator-5554", IsoTime.parseMillis(NOW_IN_WINDOW)!!)
        assertTrue(tampered is EnvelopeCheck.Rejected)
        assertEquals(CommandEnvelopeVerifier.ERR_SIGNATURE_INVALID, (tampered as EnvelopeCheck.Rejected).errorCode)
        // The fixture envelope has empty approval_refs and null operator/seat, parsed as defaults.
        val unmodified = CommandEnvelopeVerifier.verify(message(), publicKey(), "emulator-5554", IsoTime.parseMillis(NOW_IN_WINDOW)!!)
        assertTrue(unmodified is EnvelopeCheck.Valid)
        val command = (unmodified as EnvelopeCheck.Valid).command
        assertEquals(emptyList<String>(), command.approvalRefs)
        assertEquals(null, command.operatorId)
        assertEquals(null, command.seatId)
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
