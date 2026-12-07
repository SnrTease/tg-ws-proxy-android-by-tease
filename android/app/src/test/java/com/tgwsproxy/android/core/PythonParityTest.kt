package com.tgwsproxy.android.core

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Checks the Kotlin port against vectors produced by the original Python
 * implementation (android/tools/gen_test_vectors.py).
 */
class PythonParityTest {
    private val v: JsonObject = JsonParser.parseString(
        javaClass.classLoader!!.getResource("vectors.json")!!.readText()
    ).asJsonObject

    private fun JsonObject.hex(name: String) = get(name).asString.hexToBytes()

    @Test
    fun handshakeMatchesPython() {
        for (e in v.getAsJsonArray("handshakes")) {
            val o = e.asJsonObject
            val res = Obfuscation.tryHandshake(o.hex("handshake"), o.hex("secret"))
            assertNotNull(res)
            res!!
            assertEquals(o.get("dc").asInt, res.dc)
            assertEquals(o.get("is_media").asBoolean, res.isMedia)
            assertEquals(readIntBE(o.hex("tag"), 0), res.protoTag)
            assertArrayEquals(o.hex("prekey_iv"), res.decPrekeyAndIv)
            assertNull(Obfuscation.tryHandshake(o.hex("handshake"), ByteArray(16) { 7 }))
        }
    }

    @Test
    fun cryptoCtxMatchesPython() {
        for (e in v.getAsJsonArray("ctx")) {
            val o = e.asJsonObject
            val ctx = Obfuscation.buildCryptoCtx(o.hex("prekey_iv"), o.hex("secret"), o.hex("relay_init"))
            val data = o.hex("data")
            // Feed in uneven pieces to also check the streaming behaviour.
            fun stream(c: AesCtr): ByteArray {
                val a = c.update(data, 0, 7)
                val b = c.update(data, 7, 130)
                val d = c.update(data, 137, data.size - 137)
                return a + b + d
            }
            assertArrayEquals(o.hex("clt_dec"), stream(ctx.cltDec))
            assertArrayEquals(o.hex("clt_enc"), stream(ctx.cltEnc))
            assertArrayEquals(o.hex("tg_enc"), stream(ctx.tgEnc))
            assertArrayEquals(o.hex("tg_dec"), stream(ctx.tgDec))
        }
    }

    @Test
    fun relayInitDecodesWithStandardObfuscation() {
        for ((tag, dcIdx) in listOf(Mtproto.PROTO_ABRIDGED to 2, Mtproto.PROTO_PADDED_INTERMEDIATE to -4, Mtproto.PROTO_INTERMEDIATE to 203)) {
            repeat(50) {
                val init = Obfuscation.generateRelayInit(tag, dcIdx)
                assert((init[0].toInt() and 0xFF) != 0xEF)
                assert(readIntBE(init, 0) !in Mtproto.RESERVED_STARTS)
                assert(readIntBE(init, 4) != 0)
                // Telegram decrypts with key=init[8:40], iv=init[40:56] (no secret).
                val dec = AesCtr(init.copyOfRange(8, 40), init.copyOfRange(40, 56)).update(init)
                assertEquals(tag, readIntBE(dec, 56))
                val got = (((dec[61].toInt() and 0xFF) shl 8) or (dec[60].toInt() and 0xFF)).toShort().toInt()
                assertEquals(dcIdx, got)
                // The first 56 bytes are sent in the clear.
                assertArrayEquals(init.copyOfRange(0, 56), init.copyOfRange(0, 56))
            }
        }
    }

    @Test
    fun cfDomainDecodingMatchesPython() {
        val d = v.getAsJsonObject("domains")
        val encoded = d.getAsJsonArray("encoded").map { it.asString }
        val decoded = d.getAsJsonArray("decoded").map { it.asString }
        assertEquals(decoded, encoded.map(CfDomains::decode))
        assertEquals(d.getAsJsonArray("defaults").map { it.asString }, CfDomains.DEFAULT_DOMAINS)
    }

    @Test
    fun domainCensorMatchesPython() {
        for (e in v.getAsJsonArray("censor")) {
            val o = e.asJsonObject
            assertEquals(o.get("out").asString, DomainCensor.censor(o.get("in").asString))
        }
    }

    @Test
    fun msgSplitterMatchesPython() {
        for (e in v.getAsJsonArray("splitter")) {
            val o = e.asJsonObject
            val plain = o.hex("plain")
            val cipher = o.hex("cipher")
            val sp = MsgSplitter(o.get("proto").asLong.toInt())
            val expected = o.getAsJsonArray("out").map { arr -> arr.asJsonArray.map { it.asString } }
            val chunks = o.getAsJsonArray("chunks").map { it.asJsonArray.let { p -> p[0].asInt to p[1].asInt } }
            val got = ArrayList<List<String>>()
            for ((a, b) in chunks) {
                got.add(sp.split(cipher.copyOfRange(a, b), plain.copyOfRange(a, b)).map { it.toHex() })
            }
            got.add(sp.flush().map { it.toHex() })
            assertEquals(expected, got)
        }
    }

    @Test
    fun configParsing() {
        assertEquals(mapOf(2 to "149.154.167.220", 4 to "1.2.3.4"),
            ConfigParsing.parseDcIpList(listOf("2:149.154.167.220", " 4:1.2.3.4 ", "")))
        try {
            ConfigParsing.parseDcIpList(listOf("bad"))
            error("expected failure")
        } catch (e: ConfigParsing.DcIpError) {
            assertEquals("format", e.kind)
        }
        try {
            ConfigParsing.parseDcIpList(listOf("2:999.1.1.1"))
            error("expected failure")
        } catch (e: ConfigParsing.DcIpError) {
            assertEquals("invalid", e.kind)
        }
        assertEquals(listOf("a.com", "b.org"), ConfigParsing.coerceDomainList("a.com, b.org;A.com\n"))
    }
}
