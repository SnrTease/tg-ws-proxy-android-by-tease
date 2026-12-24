package com.tgwsproxy.android.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class WgConfigParserTest {
    private val keyA = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
    private val keyB = Base64.getEncoder().encodeToString(ByteArray(32) { (it + 32).toByte() })

    @Test
    fun parsesAmneziaWgConfigAndProducesUapi() {
        val conf = """
            [Interface]
            PrivateKey = $keyA
            Address = 172.16.0.2/32, 2606:4700:110::2/128
            DNS = 1.1.1.1, 8.8.8.8
            MTU = 1280
            Jc = 4
            Jmin = 40
            Jmax = 70
            S1 = 0
            S2 = 0
            H1 = 1
            H2 = 2
            H3 = 3
            H4 = 4

            [Peer]
            PublicKey = $keyB
            Endpoint = engage.cloudflareclient.com:2408
            AllowedIPs = 0.0.0.0/0, ::/0
            PersistentKeepalive = 25
        """.trimIndent()

        val parsed = WgConfigParser.parse(conf)
        assertEquals(2, parsed.addresses.size)
        assertEquals("172.16.0.2", parsed.addresses[0].address)
        assertEquals(32, parsed.addresses[0].prefixLength)
        assertEquals("engage.cloudflareclient.com", parsed.endpointHost)
        assertEquals(2408, parsed.endpointPort)
        assertEquals(4, parsed.jc)
        assertEquals(40, parsed.jmin)
        assertEquals(70, parsed.jmax)
        assertEquals(1280, parsed.mtu)

        val uapi = parsed.toUapiConfig("162.159.192.1")
        assertTrue(uapi.contains("private_key=${parsed.privateKeyHex}"))
        assertTrue(uapi.contains("public_key=${parsed.peerPublicKeyHex}"))
        assertTrue(uapi.contains("endpoint=162.159.192.1:2408"))
        assertTrue(uapi.contains("jc=4"))
        assertTrue(uapi.contains("allowed_ip=0.0.0.0/0"))
        assertTrue(uapi.contains("allowed_ip=::/0"))
    }

    @Test(expected = WgConfigParser.ParseException::class)
    fun rejectsBadKeyLength() {
        WgConfigParser.base64KeyToHex(Base64.getEncoder().encodeToString(ByteArray(16)))
    }
}
