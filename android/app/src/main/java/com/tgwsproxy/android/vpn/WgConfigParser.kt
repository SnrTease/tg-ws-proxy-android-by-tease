package com.tgwsproxy.android.vpn

import java.util.Base64

data class WgCidr(val address: String, val prefixLength: Int)

data class WgParsedConfig(
    val privateKeyBase64: String,
    val privateKeyHex: String,
    val addresses: List<WgCidr>,
    val dnsServers: List<String>,
    val mtu: Int,
    val peerPublicKeyBase64: String,
    val peerPublicKeyHex: String,
    val presharedKeyHex: String?,
    val endpointHost: String,
    val endpointPort: Int,
    val allowedIps: List<WgCidr>,
    val persistentKeepalive: Int,
    // Optional AmneziaWG obfuscation parameters
    val jc: Int? = null,
    val jmin: Int? = null,
    val jmax: Int? = null,
    val s1: Int? = null,
    val s2: Int? = null,
    val h1: Long? = null,
    val h2: Long? = null,
    val h3: Long? = null,
    val h4: Long? = null,
) {
    /**
     * Converts this config to the WireGuard / AmneziaWG UAPI key=value format
     * expected by `device.IpcSet()`. Pass [resolvedEndpointIp] when the
     * endpoint host was a domain name resolved via DNS/DoH.
     */
    fun toUapiConfig(resolvedEndpointIp: String = endpointHost): String {
        val sb = StringBuilder()
        sb.append("private_key=").append(privateKeyHex).append('\n')
        jc?.let { sb.append("jc=").append(it).append('\n') }
        jmin?.let { sb.append("jmin=").append(it).append('\n') }
        jmax?.let { sb.append("jmax=").append(it).append('\n') }
        s1?.let { sb.append("s1=").append(it).append('\n') }
        s2?.let { sb.append("s2=").append(it).append('\n') }
        h1?.let { sb.append("h1=").append(it).append('\n') }
        h2?.let { sb.append("h2=").append(it).append('\n') }
        h3?.let { sb.append("h3=").append(it).append('\n') }
        h4?.let { sb.append("h4=").append(it).append('\n') }
        sb.append("replace_peers=true\n")
        sb.append("public_key=").append(peerPublicKeyHex).append('\n')
        if (!presharedKeyHex.isNullOrEmpty()) {
            sb.append("preshared_key=").append(presharedKeyHex).append('\n')
        }
        val formattedHost = if (':' in resolvedEndpointIp && !resolvedEndpointIp.startsWith('[')) {
            "[$resolvedEndpointIp]"
        } else {
            resolvedEndpointIp
        }
        sb.append("endpoint=").append(formattedHost).append(':').append(endpointPort).append('\n')
        sb.append("persistent_keepalive_interval=").append(persistentKeepalive.coerceAtLeast(0)).append('\n')
        for (ip in allowedIps) {
            sb.append("allowed_ip=").append(ip.address).append('/').append(ip.prefixLength).append('\n')
        }
        return sb.toString()
    }
}

object WgConfigParser {
    class ParseException(message: String) : IllegalArgumentException(message)

    fun base64KeyToHex(keyBase64: String): String {
        val raw = try {
            Base64.getDecoder().decode(keyBase64.trim())
        } catch (e: Exception) {
            throw ParseException("Invalid base64 key: ${e.message}")
        }
        if (raw.size != 32) {
            throw ParseException("Key must be 32 bytes (got ${raw.size})")
        }
        val sb = StringBuilder(64)
        for (b in raw) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0xF])
        }
        return sb.toString()
    }

    fun parseCidr(raw: String): WgCidr {
        val s = raw.trim()
        val slash = s.indexOf('/')
        if (slash < 0) {
            val addr = s
            val defaultPrefix = if (':' in addr) 128 else 32
            return WgCidr(addr, defaultPrefix)
        }
        val addr = s.substring(0, slash).trim()
        val prefix = s.substring(slash + 1).trim().toIntOrNull()
            ?: throw ParseException("Invalid CIDR prefix in '$s'")
        val maxPrefix = if (':' in addr) 128 else 32
        if (addr.isEmpty() || prefix !in 0..maxPrefix) {
            throw ParseException("Invalid CIDR '$s'")
        }
        return WgCidr(addr, prefix)
    }

    fun parseEndpoint(raw: String): Pair<String, Int> {
        val s = raw.trim()
        val host: String
        val portStr: String
        if (s.startsWith('[')) {
            val close = s.indexOf("]:")
            if (close < 0) throw ParseException("Invalid IPv6 endpoint '$s'")
            host = s.substring(1, close).trim()
            portStr = s.substring(close + 2).trim()
        } else {
            val colon = s.lastIndexOf(':')
            if (colon <= 0) throw ParseException("Invalid endpoint '$s', expected host:port")
            host = s.substring(0, colon).trim()
            portStr = s.substring(colon + 1).trim()
        }
        val port = portStr.toIntOrNull()
        if (host.isEmpty() || port == null || port !in 1..65535) {
            throw ParseException("Invalid endpoint '$s'")
        }
        return host to port
    }

    fun parse(text: String): WgParsedConfig {
        var section = ""
        val iface = HashMap<String, String>()
        val peer = HashMap<String, String>()

        for (origLine in text.lines()) {
            val line = origLine.substringBefore('#').substringBefore(';').trim()
            if (line.isEmpty()) continue
            if (line.startsWith('[') && line.endsWith(']')) {
                section = line.substring(1, line.length - 1).trim().lowercase()
                continue
            }
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val k = line.substring(0, eq).trim().lowercase()
            val v = line.substring(eq + 1).trim()
            when (section) {
                "interface" -> iface[k] = v
                "peer" -> peer[k] = v
            }
        }

        val privB64 = iface["privatekey"] ?: throw ParseException("Missing [Interface] PrivateKey")
        val privHex = base64KeyToHex(privB64)

        val addresses = iface["address"]
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.map(::parseCidr)
            .orEmpty()
        if (addresses.isEmpty()) throw ParseException("Missing [Interface] Address")

        val dnsServers = iface["dns"]
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.takeIf { it.isNotEmpty() }
            ?: listOf("1.1.1.1", "8.8.8.8")

        val mtu = iface["mtu"]?.toIntOrNull()?.coerceIn(576, 1500) ?: 1280

        val pubB64 = peer["publickey"] ?: throw ParseException("Missing [Peer] PublicKey")
        val pubHex = base64KeyToHex(pubB64)

        val pskHex = peer["presharedkey"]?.takeIf { it.isNotEmpty() }?.let(::base64KeyToHex)

        val endpointRaw = peer["endpoint"] ?: throw ParseException("Missing [Peer] Endpoint")
        val (epHost, epPort) = parseEndpoint(endpointRaw)

        val allowedIps = peer["allowedips"]
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.map(::parseCidr)
            ?.takeIf { it.isNotEmpty() }
            ?: listOf(WgCidr("0.0.0.0", 0), WgCidr("::", 0))

        val keepalive = peer["persistentkeepalive"]?.toIntOrNull()?.coerceAtLeast(0) ?: 25

        return WgParsedConfig(
            privateKeyBase64 = privB64,
            privateKeyHex = privHex,
            addresses = addresses,
            dnsServers = dnsServers,
            mtu = mtu,
            peerPublicKeyBase64 = pubB64,
            peerPublicKeyHex = pubHex,
            presharedKeyHex = pskHex,
            endpointHost = epHost,
            endpointPort = epPort,
            allowedIps = allowedIps,
            persistentKeepalive = keepalive,
            jc = iface["jc"]?.toIntOrNull(),
            jmin = iface["jmin"]?.toIntOrNull(),
            jmax = iface["jmax"]?.toIntOrNull(),
            s1 = iface["s1"]?.toIntOrNull(),
            s2 = iface["s2"]?.toIntOrNull(),
            h1 = iface["h1"]?.toLongOrNull(),
            h2 = iface["h2"]?.toLongOrNull(),
            h3 = iface["h3"]?.toLongOrNull(),
            h4 = iface["h4"]?.toLongOrNull(),
        )
    }

    /** Builds a WARP AmneziaWG config using junk-packet obfuscation compatible with Cloudflare WARP. */
    fun buildWarpConfig(
        privateKeyBase64: String,
        peerPublicKeyBase64: String,
        addressV4: String,
        addressV6: String?,
        endpointHost: String,
        endpointPort: Int,
        jc: Int = 4,
        jmin: Int = 40,
        jmax: Int = 70,
    ): WgParsedConfig {
        val addrs = buildList {
            add(parseCidr(if ('/' in addressV4) addressV4 else "$addressV4/32"))
            if (!addressV6.isNullOrBlank()) {
                add(parseCidr(if ('/' in addressV6) addressV6 else "$addressV6/128"))
            }
        }
        return WgParsedConfig(
            privateKeyBase64 = privateKeyBase64,
            privateKeyHex = base64KeyToHex(privateKeyBase64),
            addresses = addrs,
            dnsServers = listOf("1.1.1.1", "8.8.8.8"),
            mtu = 1280,
            peerPublicKeyBase64 = peerPublicKeyBase64,
            peerPublicKeyHex = base64KeyToHex(peerPublicKeyBase64),
            presharedKeyHex = null,
            endpointHost = endpointHost,
            endpointPort = endpointPort,
            allowedIps = listOf(WgCidr("0.0.0.0", 0), WgCidr("::", 0)),
            persistentKeepalive = 25,
            jc = jc,
            jmin = jmin,
            jmax = jmax,
            s1 = 0,
            s2 = 0,
            h1 = 1,
            h2 = 2,
            h3 = 3,
            h4 = 4,
        )
    }
}
