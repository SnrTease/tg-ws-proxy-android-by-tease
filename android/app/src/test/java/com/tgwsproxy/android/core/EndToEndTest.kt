package com.tgwsproxy.android.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest

/**
 * Talks to real Telegram servers through the proxy, exactly like a Telegram
 * client would: obfuscated2 handshake with a dd-secret, then an unencrypted
 * req_pq_multi, expecting resPQ back. Opt-in: ./gradlew test -Pe2e
 */
class EndToEndTest {

    private fun sha256(a: ByteArray, b: ByteArray) =
        MessageDigest.getInstance("SHA-256").apply { update(a); update(b) }.digest()

    /** Minimal MTProto client over the intermediate transport. Returns the resPQ nonce check result. */
    private fun reqPq(port: Int, secret: ByteArray, dcIdx: Int): Boolean {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", port), 5000)
            s.soTimeout = 30_000
            val init: ByteArray
            while (true) {
                val r = Obfuscation.randomBytes(64)
                if ((r[0].toInt() and 0xFF) == 0xEF) continue
                if (readIntBE(r, 0) in Mtproto.RESERVED_STARTS || readIntBE(r, 4) == 0) continue
                init = r
                break
            }
            writeIntBE(init, 56, Mtproto.PROTO_INTERMEDIATE)
            init[60] = dcIdx.toByte()
            init[61] = (dcIdx shr 8).toByte()
            val enc = AesCtr(sha256(init.copyOfRange(8, 40), secret), init.copyOfRange(40, 56))
            val encInit = enc.update(init)
            val rev = init.copyOfRange(8, 56).reversedArray()
            val dec = AesCtr(sha256(rev.copyOfRange(0, 32), secret), rev.copyOfRange(32, 48))
            val out = s.getOutputStream()
            out.write(init.copyOfRange(0, 56) + encInit.copyOfRange(56, 64))

            // unencrypted message: auth_key_id=0, msg_id, len, req_pq_multi#be7e8ef1 nonce:int128
            val nonce = Obfuscation.randomBytes(16)
            val msg = java.nio.ByteBuffer.allocate(40).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            msg.putLong(0)
            msg.putLong((System.currentTimeMillis() / 1000) shl 32)
            msg.putInt(20)
            msg.putInt(0xbe7e8ef1.toInt())
            msg.put(nonce)
            val packet = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            packet.putInt(40).put(msg.array())
            out.write(enc.update(packet.array()))

            val inp = DataInputStream(s.getInputStream())
            val lenBytes = ByteArray(4).also { inp.readFully(it) }
            val len = readIntLE(dec.update(lenBytes), 0)
            val body = ByteArray(len).also { inp.readFully(it) }
            val plain = dec.update(body)
            val ctor = readIntLE(plain, 20)
            assertEquals("resPQ constructor", 0x05162463, ctor)
            assertArrayEquals("nonce echoed", nonce, plain.copyOfRange(24, 40))
            return true
        }
    }

    @Test
    fun reqPqThroughProxy() {
        assumeTrue("set -Pe2e to run against real Telegram servers", System.getProperty("tgws.e2e") == "true")
        ProxyLog.verbose = true
        ProxyLog.censorDomains = false
        ProxyLog.addSink { println(it.format()) }

        val port = ServerSocket(0).use { it.localPort }
        val secret = Obfuscation.randomBytes(16)
        val server = ProxyServer(ProxyConfig(port = port, secret = secret.toHex()))
        server.start()
        try {
            // Immediately: pool is still warming up -> fallback path (CF proxy / TCP).
            assertEquals(true, reqPq(port, secret, 2))
            val afterFirst = server.stats.snapshot()
            println("after first request: ${server.stats.summary()}")

            // Give the WS pool time to warm up, then expect direct WS pool hits.
            Thread.sleep(8000)
            assertEquals(true, reqPq(port, secret, 2))
            assertEquals(true, reqPq(port, secret, -4)) // media DC4
            assertEquals(true, reqPq(port, secret, 1))  // DC1: not in dc_redirects -> fallback
            println("final: ${server.stats.summary()}")
            println("ws pool hits since first: ${server.stats.poolHits.get() - afterFirst.poolHits}")
        } finally {
            server.stop()
        }
    }
}
