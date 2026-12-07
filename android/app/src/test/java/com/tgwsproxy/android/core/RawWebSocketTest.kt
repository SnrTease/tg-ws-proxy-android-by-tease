package com.tgwsproxy.android.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** Exercises the WebSocket framing against a tiny local (non-TLS) WS server. */
class RawWebSocketTest {

    private fun readClientFrame(inp: DataInputStream): Pair<Int, ByteArray> {
        val b0 = inp.readUnsignedByte()
        val b1 = inp.readUnsignedByte()
        assertTrue("client frames must be masked", b1 and 0x80 != 0)
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) len = inp.readUnsignedShort().toLong() else if (len == 127L) len = inp.readLong()
        val mask = ByteArray(4).also { inp.readFully(it) }
        val p = ByteArray(len.toInt()).also { inp.readFully(it) }
        for (i in p.indices) p[i] = (p[i].toInt() xor mask[i and 3].toInt()).toByte()
        return (b0 and 0x0F) to p
    }

    private fun serverFrame(out: OutputStream, opcode: Int, payload: ByteArray, fin: Boolean = true) {
        val hdr = java.io.ByteArrayOutputStream()
        hdr.write((if (fin) 0x80 else 0) or opcode)
        when {
            payload.size < 126 -> hdr.write(payload.size)
            payload.size < 65536 -> {
                hdr.write(126); hdr.write(payload.size ushr 8); hdr.write(payload.size and 0xFF)
            }
            else -> {
                hdr.write(127)
                for (i in 7 downTo 0) hdr.write(((payload.size.toLong() ushr (8 * i)) and 0xFF).toInt())
            }
        }
        out.write(hdr.toByteArray() + payload)
    }

    @Test
    fun handshakeFramingPingFragmentsAndClose() {
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val big = ByteArray(70_000) { (it % 251).toByte() }
        var serverError: Throwable? = null
        val received = ArrayList<ByteArray>()
        val t = thread {
            try {
                val s: Socket = server.accept()
                val inp = DataInputStream(s.getInputStream())
                val out = s.getOutputStream()
                // read request headers
                val sb = StringBuilder()
                while (!sb.endsWith("\r\n\r\n")) sb.append(inp.readUnsignedByte().toChar())
                assertTrue(sb.startsWith("GET /apiws HTTP/1.1\r\n"))
                assertTrue(sb.contains("Host: kws2.web.telegram.org\r\n"))
                assertTrue(sb.contains("Sec-WebSocket-Protocol: binary\r\n"))
                out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n".toByteArray())

                // 3 frames from client: small, batch of 2
                repeat(3) {
                    val (op, p) = readClientFrame(inp)
                    assertEquals(RawWebSocket.OP_BINARY, op)
                    received.add(p)
                }
                // ping -> expect pong
                serverFrame(out, RawWebSocket.OP_PING, "hi".toByteArray())
                // big message (64-bit length) + fragmented message
                serverFrame(out, RawWebSocket.OP_BINARY, big)
                serverFrame(out, RawWebSocket.OP_BINARY, byteArrayOf(1, 2), fin = false)
                serverFrame(out, RawWebSocket.OP_CONT, byteArrayOf(3), fin = true)
                val (pongOp, pong) = readClientFrame(inp)
                assertEquals(RawWebSocket.OP_PONG, pongOp)
                assertArrayEquals("hi".toByteArray(), pong)
                serverFrame(out, RawWebSocket.OP_CLOSE, byteArrayOf(0x03, 0xE8.toByte()))
                val (closeOp, _) = readClientFrame(inp)
                assertEquals(RawWebSocket.OP_CLOSE, closeOp)
                s.close()
            } catch (e: Throwable) {
                serverError = e
            }
        }

        val ws = RawWebSocket.connect(
            "127.0.0.1", "kws2.web.telegram.org", timeoutMs = 5000, secure = false, port = server.localPort,
        )
        ws.send(byteArrayOf(9, 8, 7))
        ws.sendBatch(listOf(ByteArray(200) { 1 }, ByteArray(70_000) { 2 }))
        assertArrayEquals(big, ws.recv())
        assertArrayEquals(byteArrayOf(1, 2, 3), ws.recv())
        assertNull(ws.recv())
        assertTrue(ws.closed)
        t.join(5000)
        server.close()
        serverError?.let { throw it }
        assertArrayEquals(byteArrayOf(9, 8, 7), received[0])
        assertArrayEquals(ByteArray(200) { 1 }, received[1])
        assertArrayEquals(ByteArray(70_000) { 2 }, received[2])
    }

    private fun readHeaders(inp: DataInputStream) {
        val sb = StringBuilder()
        while (!sb.endsWith("\r\n\r\n")) sb.append(inp.readUnsignedByte().toChar())
    }

    @Test
    fun handshakeRejectionAndProbe() {
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val t = thread {
            val s = server.accept()
            readHeaders(DataInputStream(s.getInputStream()))
            s.getOutputStream().write("HTTP/1.1 302 Found\r\nLocation: https://example.org/\r\n\r\n".toByteArray())
            s.close()
            // second connection: accept, upgrade, then close to test probe
            val s2 = server.accept()
            readHeaders(DataInputStream(s2.getInputStream()))
            s2.getOutputStream().write("HTTP/1.1 101 OK\r\n\r\n".toByteArray())
            Thread.sleep(300)
            s2.close()
        }
        try {
            RawWebSocket.connect("127.0.0.1", "x.test", timeoutMs = 3000, secure = false, port = server.localPort)
            error("expected WsHandshakeError")
        } catch (e: WsHandshakeError) {
            assertEquals(302, e.statusCode)
            assertTrue(e.isRedirect)
            assertEquals("https://example.org/", e.location)
        }
        val ws = RawWebSocket.connect("127.0.0.1", "x.test", timeoutMs = 3000, secure = false, port = server.localPort)
        assertTrue(ws.probeAlive())
        Thread.sleep(800)
        assertFalse(ws.probeAlive())
        ws.close()
        t.join(2000)
        server.close()
    }
}
