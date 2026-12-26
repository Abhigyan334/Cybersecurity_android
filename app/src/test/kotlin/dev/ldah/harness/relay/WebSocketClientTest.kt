package dev.ldah.harness.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * D56 B: tests for the minimal RFC 6455 client (it carries the ADB tunnel and later video).
 * The peer side is a byte stream of server frames fed as the client input; client replies
 * are captured in a byte stream and decoded.
 */
class WebSocketClientTest {

    private fun frame(opcode: Int, payload: ByteArray, fin: Boolean = true): ByteArray =
        WsFrames.encode(opcode, payload, mask = null, fin = fin)

    private fun frames(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (part in parts) out.write(part)
        return out.toByteArray()
    }

    private fun clientFor(serverBytes: ByteArray, out: ByteArrayOutputStream): WebSocketClient =
        WebSocketClient(ByteArrayInputStream(serverBytes), out)

    private fun clientFrames(out: ByteArrayOutputStream): List<WsFrames.Frame> {
        val bytes = out.toByteArray()
        val list = ArrayList<WsFrames.Frame>()
        var offset = 0
        while (offset < bytes.size) {
            val decoded = WsFrames.decode(bytes.copyOfRange(offset, bytes.size))
            assertTrue("client frame must decode", decoded is WsFrames.Decoded.Complete)
            val complete = decoded as WsFrames.Decoded.Complete
            list.add(complete.frame)
            offset += complete.consumed
        }
        return list
    }

    @Test
    fun messageSplitAcrossMultipleFramesIsReassembled() {
        val out = ByteArrayOutputStream()
        val client = clientFor(
            frames(
                frame(WsFrames.OPCODE_TEXT, "hel".toByteArray(), fin = false),
                frame(WsFrames.OPCODE_CONTINUATION, "lo ".toByteArray(), fin = false),
                frame(WsFrames.OPCODE_CONTINUATION, "world".toByteArray(), fin = true),
            ),
            out,
        )
        val message = client.readMessage()
        assertTrue(message is WebSocketClient.Message.Text)
        assertEquals("hello world", (message as WebSocketClient.Message.Text).text)
    }

    @Test
    fun pingInterleavedWithFragmentsIsAnsweredWithPong() {
        val out = ByteArrayOutputStream()
        val client = clientFor(
            frames(
                frame(WsFrames.OPCODE_TEXT, "{\"type\":".toByteArray(), fin = false),
                frame(WsFrames.OPCODE_PING, "keepalive".toByteArray()),
                frame(WsFrames.OPCODE_CONTINUATION, "\"x\"}".toByteArray(), fin = true),
            ),
            out,
        )
        val message = client.readMessage()
        assertTrue(message is WebSocketClient.Message.Text)
        assertEquals("{\"type\":\"x\"}", (message as WebSocketClient.Message.Text).text)
        val sent = clientFrames(out)
        assertEquals("only the pong is sent", 1, sent.size)
        assertEquals(WsFrames.OPCODE_PONG, sent[0].opcode)
        assertEquals("keepalive", String(sent[0].payload))
    }

    @Test
    fun closeHandshakeRepliesWithCloseAndEndsTheReadLoop() {
        val out = ByteArrayOutputStream()
        val closePayload = byteArrayOf(0x03, 0xe8.toByte()) // 1000 normal closure
        val client = clientFor(frames(frame(WsFrames.OPCODE_CLOSE, closePayload)), out)
        assertEquals(WebSocketClient.Message.Closed, client.readMessage())
        val sent = clientFrames(out)
        assertEquals("the client answers the close frame", 1, sent.size)
        assertEquals(WsFrames.OPCODE_CLOSE, sent[0].opcode)
    }

    @Test
    fun binaryFrameLargerThan64KIsReadWhole() {
        val payload = ByteArray(70_000) { (it * 31 + 7).toByte() }
        val out = ByteArrayOutputStream()
        val client = clientFor(frame(WsFrames.OPCODE_BINARY, payload), out)
        val message = client.readMessage()
        assertTrue(message is WebSocketClient.Message.Binary)
        assertTrue(payload.contentEquals((message as WebSocketClient.Message.Binary).data))
        assertEquals("no reply frames expected", 0, out.size())
    }
}
