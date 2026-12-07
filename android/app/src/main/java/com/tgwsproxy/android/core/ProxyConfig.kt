package com.tgwsproxy.android.core

import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress

/** Port of proxy/config.py ProxyConfig. Immutable; one instance per server run. */
data class ProxyConfig(
    val port: Int = 1443,
    val host: String = "127.0.0.1",
    val secret: String,
    val dcRedirects: Map<Int, String> = TgDc.DEFAULT_DC_REDIRECTS,
    val bufferSize: Int = 256 * 1024,
    val poolSize: Int = 4,
    val fallbackCfproxy: Boolean = true,
    val cfproxyUserDomains: List<String> = emptyList(),
    val cfproxyWorkerDomains: List<String> = emptyList(),
    val disableSecure: Boolean = false,
    val forceTestDc: Boolean = false,
) {
    val secretBytes: ByteArray get() = secret.hexToBytes()

    /** tg://proxy link for Telegram clients (dd = padded intermediate / random padding). */
    fun telegramLink(linkHost: String = linkHost(host)): String =
        "tg://proxy?server=$linkHost&port=$port&secret=dd$secret"

    companion object {
        fun linkHost(host: String): String {
            if (host != "0.0.0.0") return host
            return try {
                DatagramSocket().use { s ->
                    s.connect(InetSocketAddress("8.8.8.8", 80))
                    s.localAddress?.hostAddress?.takeIf { it != "0.0.0.0" } ?: "127.0.0.1"
                }
            } catch (_: Exception) {
                "127.0.0.1"
            }
        }
    }
}

object ConfigParsing {
    class DcIpError(val entry: String, val kind: String) : IllegalArgumentException(
        if (kind == "format") "Invalid DC:IP format '$entry', expected DC:IP" else "Invalid DC:IP '$entry'"
    )

    /** Port of parse_dc_ip_list. Throws [DcIpError]. */
    fun parseDcIpList(entries: List<String>): Map<Int, String> {
        val out = LinkedHashMap<Int, String>()
        for (raw in entries) {
            val entry = raw.trim()
            if (entry.isEmpty()) continue
            val idx = entry.indexOf(':')
            if (idx < 0) throw DcIpError(entry, "format")
            val dc = entry.substring(0, idx).trim().toIntOrNull()
            val ip = entry.substring(idx + 1).trim()
            if (dc == null || !isIpv4Literal(ip)) throw DcIpError(entry, "invalid")
            out[dc] = ip
        }
        return out
    }

    /** Port of coerce_domain_list: split on comma/semicolon/whitespace, dedupe case-insensitively. */
    fun coerceDomainList(value: String): List<String> {
        val seen = HashSet<String>()
        val out = ArrayList<String>()
        for (item in value.split(',', ';', ' ', '\n', '\t', '\r')) {
            val t = item.trim()
            if (t.isEmpty()) continue
            if (seen.add(t.lowercase())) out.add(t)
        }
        return out
    }

    fun isIpv4Literal(s: String): Boolean {
        val parts = s.split('.')
        if (parts.size != 4) return false
        for (p in parts) {
            if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return false
            if (p.toInt() > 255) return false
        }
        return true
    }

    fun isValidListenHost(s: String): Boolean {
        if (isIpv4Literal(s)) return true
        // Allow IPv6 literals too (e.g. "::" or "::1"); never resolve hostnames here.
        if (!s.contains(':')) return false
        return try {
            InetAddress.getByName(s) !is Inet4Address
        } catch (_: Exception) {
            false
        }
    }

    fun isValidSecret(s: String): Boolean =
        s.length == 32 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
}
