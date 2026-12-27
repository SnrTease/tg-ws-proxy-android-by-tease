package com.tgwsproxy.android.core

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Platform hooks (Android installs its default hostname verifier here). */
object NetPlatform {
    private class DnsEntry(val addrs: List<InetAddress>, val expiresAt: Long)
    private class DohEndpoint(val ip: String, val host: String, val pathPrefix: String)

    private const val DNS_TTL_MS = 5 * 60_000L
    private const val SYSTEM_DNS_TIMEOUT_MS = 500L
    private const val SYSTEM_DNS_COOLDOWN_MS = 5 * 60_000L
    private const val BAD_IP_COOLDOWN_MS = 5 * 60_000L

    private val DOH_ENDPOINTS = listOf(
        DohEndpoint("8.8.8.8", "dns.google", "/resolve"),
        DohEndpoint("1.1.1.1", "cloudflare-dns.com", "/dns-query"),
        DohEndpoint("8.8.4.4", "dns.google", "/resolve"),
        DohEndpoint("1.0.0.1", "cloudflare-dns.com", "/dns-query"),
    )

    private val JSON_OBJ_RE = Regex("""\{[^{}]*\}""")
    private val TYPE_A_RE = Regex(""""type"\s*:\s*1\b""")
    private val DATA_IP_RE = Regex(""""data"\s*:\s*"(\d{1,3}(?:\.\d{1,3}){3})"""")

    private val dnsCache = ConcurrentHashMap<String, DnsEntry>()
    private val inFlightDns = ConcurrentHashMap<String, CompletableFuture<List<InetAddress>>>()
    private val badEndpoints = ConcurrentHashMap<String, Long>()
    private val endpointLatencyMs = ConcurrentHashMap<String, Long>()

    @Volatile
    private var systemDnsBrokenUntil = 0L

    private val ipRaceExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "tgws-ip-race").apply { isDaemon = true }
    }
    private val dnsExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "tgws-dns").apply { isDaemon = true }
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000

    /**
     * Extra hostname check run after the TLS handshake for non-fronted
     * connections. On the JVM the SSLParameters endpoint identification
     * already does this; Android additionally plugs in its HostnameVerifier.
     */
    @Volatile
    var hostnameVerifier: ((String, SSLSession) -> Boolean)? = null

    /**
     * Optional hook to bind outgoing sockets to a physical non-VPN network
     * when an external VPN with allowBypass=true is active. Returns true if bound.
     */
    @Volatile
    var socketBinder: ((Socket) -> Boolean)? = null

    val sslFactory: SSLSocketFactory by lazy { SSLSocketFactory.getDefault() as SSLSocketFactory }

    fun tuneSocket(s: Socket, bufferSize: Int) {
        try {
            s.tcpNoDelay = true
        } catch (_: Exception) {
        }
        try {
            s.keepAlive = true
        } catch (_: Exception) {
        }
        try {
            s.receiveBufferSize = maxOf(bufferSize, 512 * 1024)
            s.sendBufferSize = maxOf(bufferSize, 512 * 1024)
        } catch (_: Exception) {
        }
    }

    private fun isUsableAddress(addr: InetAddress): Boolean =
        !addr.isAnyLocalAddress && !addr.isLoopbackAddress && !addr.isMulticastAddress

    private fun resolveSystemWithTimeout(host: String): List<InetAddress> {
        val f = try {
            dnsExecutor.submit(Callable {
                InetAddress.getAllByName(host).filter(::isUsableAddress)
            })
        } catch (_: Exception) {
            return emptyList()
        }
        return try {
            f.get(SYSTEM_DNS_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            f.cancel(true)
            emptyList()
        }
    }

    private fun resolveViaDoh(host: String): List<InetAddress> {
        val qName = URLEncoder.encode(host, "UTF-8")
        for (ep in DOH_ENDPOINTS) {
            try {
                val addr = InetAddress.getByName(ep.ip)
                val sock = connectSingle(
                    addr = addr,
                    host = ep.ip,
                    port = 443,
                    timeoutMs = 2_000,
                    bufferSize = 16 * 1024,
                    tls = true,
                    sni = ep.host,
                    verifyHost = true,
                )
                sock.use { s ->
                    s.soTimeout = 2_000
                    val req = "GET ${ep.pathPrefix}?name=$qName&type=A HTTP/1.0\r\n" +
                        "Host: ${ep.host}\r\n" +
                        "Accept: application/dns-json\r\n" +
                        "Connection: close\r\n\r\n"
                    val out = s.getOutputStream()
                    out.write(req.toByteArray(Charsets.US_ASCII))
                    out.flush()
                    val buf = ByteArrayOutputStream()
                    val inp = s.getInputStream()
                    val tmp = ByteArray(4096)
                    while (true) {
                        val n = inp.read(tmp)
                        if (n < 0) break
                        buf.write(tmp, 0, n)
                        if (buf.size() > 64 * 1024) break
                    }
                    val text = buf.toString("UTF-8")
                    val body = text.substringAfter("\r\n\r\n", "")
                    if (body.isEmpty()) continue
                    val ips = ArrayList<InetAddress>()
                    for (obj in JSON_OBJ_RE.findAll(body)) {
                        val block = obj.value
                        if (!TYPE_A_RE.containsMatchIn(block)) continue
                        val ip = DATA_IP_RE.find(block)?.groupValues?.getOrNull(1) ?: continue
                        if (!ConfigParsing.isIpv4Literal(ip)) continue
                        val parsed = InetAddress.getByName(ip)
                        if (isUsableAddress(parsed)) ips.add(parsed)
                    }
                    if (ips.isNotEmpty()) return ips
                }
            } catch (_: Exception) {
            }
        }
        return emptyList()
    }

    private fun resolveHostUncached(host: String): List<InetAddress> {
        val now = nowMs()
        if (now >= systemDnsBrokenUntil) {
            val sys = resolveSystemWithTimeout(host)
            if (sys.isNotEmpty()) return sys
            val doh = resolveViaDoh(host)
            if (doh.isNotEmpty()) {
                systemDnsBrokenUntil = nowMs() + SYSTEM_DNS_COOLDOWN_MS
                ProxyLog.w("System DNS failed/timed out for $host; switched to DoH bypass for 5m")
                return doh
            }
            return emptyList()
        }
        val doh = resolveViaDoh(host)
        if (doh.isNotEmpty()) return doh
        return resolveSystemWithTimeout(host)
    }

    /** Public wrapper over the DoH-enabled DNS cache for other components (e.g. WARP/VPN). */
    fun resolveHost(host: String, port: Int = 443): List<InetAddress> = resolveTargets(host, port)

    private fun resolveTargets(host: String, port: Int): List<InetAddress> {
        if (ConfigParsing.isIpv4Literal(host) || ':' in host || host.equals("localhost", ignoreCase = true)) {
            return try {
                listOf(InetAddress.getByName(host))
            } catch (_: Exception) {
                emptyList()
            }
        }
        val now = nowMs()
        val rawAddrs = dnsCache[host]?.takeIf { now < it.expiresAt }?.addrs ?: run {
            val existing = inFlightDns[host]
            if (existing != null) {
                try {
                    existing.get(5_000, TimeUnit.MILLISECONDS)
                } catch (_: Exception) {
                    emptyList()
                }
            } else {
                val created = CompletableFuture<List<InetAddress>>()
                val prev = inFlightDns.putIfAbsent(host, created)
                if (prev != null) {
                    try {
                        prev.get(5_000, TimeUnit.MILLISECONDS)
                    } catch (_: Exception) {
                        emptyList()
                    }
                } else {
                    try {
                        val resolved = resolveHostUncached(host)
                        if (resolved.isNotEmpty()) {
                            dnsCache[host] = DnsEntry(resolved, nowMs() + DNS_TTL_MS)
                        }
                        created.complete(resolved)
                        resolved
                    } catch (t: Throwable) {
                        created.complete(emptyList())
                        emptyList()
                    } finally {
                        inFlightDns.remove(host, created)
                    }
                }
            }
        }
        if (rawAddrs.isEmpty()) return emptyList()

        return rawAddrs.sortedWith(
            compareBy<InetAddress>(
                { addr ->
                    val badAt = badEndpoints["${addr.hostAddress}:$port"]
                    if (badAt != null && now - badAt < BAD_IP_COOLDOWN_MS) 1 else 0
                },
                // Prefer IPv4 over IPv6: mobile carriers in Russia often have stalled IPv6 routes to CF.
                { addr -> if (addr is Inet4Address) 0 else 1 },
                { addr -> endpointLatencyMs["${addr.hostAddress}:$port"] ?: 10_000L },
            ),
        )
    }

    /**
     * Open a TCP (optionally TLS) connection. When [verifyHost] is false the
     * certificate chain is still validated but the hostname is not (used for
     * domain fronting, like check_hostname=False in the Python version).
     */
    fun connect(
        host: String,
        port: Int,
        timeoutMs: Int,
        bufferSize: Int,
        tls: Boolean,
        sni: String,
        verifyHost: Boolean,
    ): Socket {
        val targets = resolveTargets(host, port)
        if (targets.isEmpty()) throw UnknownHostException(host)
        if (targets.size == 1) {
            return connectSingle(targets[0], host, port, timeoutMs, bufferSize, tls, sni, verifyHost)
        }
        var lastException: Throwable? = null
        val won = ConnectRace<Socket>(
            executor = ipRaceExecutor,
            maxParallel = minOf(targets.size, 3),
            staggerMs = 120,
            discard = { closeQuietly(it) },
        ).run(
            targets,
            onFail = { _, e -> lastException = e },
        ) { addr ->
            connectSingle(addr, host, port, timeoutMs, bufferSize, tls, sni, verifyHost)
        }
        if (won != null) return won.first
        throw lastException ?: IOException("Failed to connect to $host:$port")
    }

    private fun connectSingle(
        addr: InetAddress?,
        host: String,
        port: Int,
        timeoutMs: Int,
        bufferSize: Int,
        tls: Boolean,
        sni: String,
        verifyHost: Boolean,
        allowBind: Boolean = true,
    ): Socket {
        val raw = Socket()
        val t0 = nowMs()
        val epKey = addr?.hostAddress?.let { "$it:$port" }
        var wasBound = false
        try {
            if (allowBind) {
                wasBound = try {
                    socketBinder?.invoke(raw) == true
                } catch (_: Throwable) {
                    false
                }
            }
            tuneSocket(raw, bufferSize)
            if (addr != null) {
                raw.connect(InetSocketAddress(addr, port), timeoutMs)
            } else {
                raw.connect(InetSocketAddress(host, port), timeoutMs)
            }
            raw.soTimeout = timeoutMs
            val result: Socket = if (!tls) {
                raw
            } else {
                val ssl = sslFactory.createSocket(raw, sni, port, true) as SSLSocket
                val params = ssl.sslParameters
                try {
                    params.serverNames = listOf(SNIHostName(sni))
                } catch (_: Exception) {
                }
                if (verifyHost) params.endpointIdentificationAlgorithm = "HTTPS"
                ssl.sslParameters = params
                ssl.startHandshake()
                if (verifyHost) {
                    val v = hostnameVerifier
                    if (v != null && !v(sni, ssl.session)) {
                        ssl.close()
                        throw javax.net.ssl.SSLPeerUnverifiedException("Hostname $sni not verified")
                    }
                }
                ssl
            }
            if (epKey != null) {
                badEndpoints.remove(epKey)
                val rtt = (nowMs() - t0).coerceAtLeast(1L)
                val prev = endpointLatencyMs[epKey]
                endpointLatencyMs[epKey] = if (prev == null) rtt else (prev * 3 + rtt) / 4
            }
            return result
        } catch (e: Throwable) {
            try {
                raw.close()
            } catch (_: Exception) {
            }
            // If bypassing an external VPN failed (e.g. VPN enforces strict routing or ISP blocked
            // direct access), transparently fall back once to the default system route.
            if (wasBound) {
                return connectSingle(addr, host, port, timeoutMs, bufferSize, tls, sni, verifyHost, allowBind = false)
            }
            if (epKey != null) badEndpoints[epKey] = nowMs()
            throw e
        }
    }
}

class WsHandshakeError(
    val statusCode: Int,
    val statusLine: String,
    val headers: Map<String, String> = emptyMap(),
) : IOException("HTTP $statusCode: $statusLine") {
    val location: String? get() = headers["location"]
    val isRedirect: Boolean get() = statusCode in setOf(301, 302, 303, 307, 308)
}

/**
 * Port of proxy/raw_websocket.py using blocking sockets. Reading happens on
 * one thread and writing on another; writes are serialized by a lock.
 */
class RawWebSocket private constructor(
    private val socket: Socket,
    private val bin: BufferedInputStream,
) {
    private val input = DataInputStream(bin)
    private val output: OutputStream = socket.getOutputStream()
    private val writeLock = Any()
    private val frag = ByteBuf(0)
    private var fragLen = 0

    @Volatile
    var closed = false
        private set

    fun send(data: ByteArray) {
        if (closed) throw IOException("WebSocket closed")
        val frame = buildFrame(OP_BINARY, data)
        synchronized(writeLock) {
            output.write(frame)
            output.flush()
        }
    }

    fun ping() {
        if (closed) return
        val frame = buildFrame(OP_PING, ByteArray(0))
        synchronized(writeLock) {
            try {
                output.write(frame)
                output.flush()
            } catch (_: Exception) {
            }
        }
    }

    fun sendBatch(parts: List<ByteArray>) {
        if (closed) throw IOException("WebSocket closed")
        var total = 0
        val frames = parts.map { buildFrame(OP_BINARY, it).also { f -> total += f.size } }
        val all = ByteArray(total)
        var off = 0
        for (f in frames) {
            System.arraycopy(f, 0, all, off, f.size)
            off += f.size
        }
        synchronized(writeLock) {
            output.write(all)
            output.flush()
        }
    }

    /** Returns the next binary message, or null when the peer closed the WebSocket. */
    fun recv(): ByteArray? {
        while (!closed) {
            val hdr0 = input.readUnsignedByte()
            val hdr1 = input.readUnsignedByte()
            val fin = (hdr0 and 0x80) != 0
            val opcode = hdr0 and 0x0F
            var length = (hdr1 and 0x7F).toLong()
            if (length == 126L) {
                length = input.readUnsignedShort().toLong()
            } else if (length == 127L) {
                length = input.readLong()
            }
            if (length < 0 || length > MAX_MESSAGE_LEN) throw IOException("WS frame too large: $length bytes")
            val masked = (hdr1 and 0x80) != 0
            val maskKey = if (masked) ByteArray(4).also { input.readFully(it) } else null
            val payload = ByteArray(length.toInt())
            input.readFully(payload)
            if (maskKey != null) xorMask(payload, maskKey)

            when (opcode) {
                OP_CLOSE -> {
                    closed = true
                    ProxyLog.d { "WS OP_CLOSE from upstream: ${parseClose(payload)}" }
                    try {
                        val reply = buildFrame(OP_CLOSE, if (payload.size >= 2) payload.copyOf(2) else ByteArray(0))
                        synchronized(writeLock) { output.write(reply) }
                    } catch (_: Exception) {
                    }
                    return null
                }
                OP_PING -> {
                    try {
                        val pong = buildFrame(OP_PONG, payload)
                        synchronized(writeLock) {
                            output.write(pong)
                            output.flush()
                        }
                    } catch (_: Exception) {
                    }
                }
                OP_PONG -> Unit
                OP_CONT, OP_TEXT, OP_BINARY -> {
                    if (fin && fragLen == 0) return payload
                    frag.append(payload)
                    fragLen += payload.size
                    if (fragLen > MAX_MESSAGE_LEN) throw IOException("WS message too large: $fragLen bytes")
                    if (!fin) continue
                    val message = frag.slice(0, fragLen)
                    frag.clear()
                    fragLen = 0
                    return message
                }
                else -> Unit
            }
        }
        return null
    }

    /** True when additional bytes are already buffered inside this WebSocket stream. */
    fun hasBufferedData(): Boolean = try {
        !closed && bin.available() > 0
    } catch (_: IOException) {
        false
    }

    /**
     * Non-destructive liveness probe for idle pooled sockets (replacement for
     * asyncio's at_eof()/is_closing() checks): a 1 ms read that either times
     * out (alive), hits EOF/error (dead) or sees pending data (kept for recv()).
     */
    fun probeAlive(): Boolean {
        if (closed || socket.isClosed) return false
        return try {
            socket.soTimeout = 1
            bin.mark(1)
            val b = bin.read()
            if (b < 0) {
                false
            } else {
                bin.reset()
                true
            }
        } catch (_: SocketTimeoutException) {
            true
        } catch (_: IOException) {
            false
        } finally {
            try {
                socket.soTimeout = 0
            } catch (_: Exception) {
            }
        }
    }

    fun close() {
        if (!closed) {
            closed = true
            try {
                val frame = buildFrame(OP_CLOSE, ByteArray(0))
                synchronized(writeLock) { output.write(frame) }
            } catch (_: Exception) {
            }
        }
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    /** Close without sending a close frame (unblocks readers immediately). */
    fun abort() {
        closed = true
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        const val OP_CONT = 0x0
        const val OP_TEXT = 0x1
        const val OP_BINARY = 0x2
        const val OP_CLOSE = 0x8
        const val OP_PING = 0x9
        const val OP_PONG = 0xA
        const val MAX_MESSAGE_LEN = 16 * 1024 * 1024

        private val CLOSE_REASONS = mapOf(
            1000 to "normal", 1001 to "going_away", 1002 to "protocol_error",
            1003 to "unsupported_data", 1006 to "abnormal", 1007 to "bad_data",
            1008 to "policy_violation", 1009 to "too_big", 1010 to "missing_extension",
            1011 to "internal_error",
        )

        /**
         * Port of RawWebSocket.connect. [host] is what we TCP-connect to (an IP
         * or hostname), [domain] goes into the Host header. When [sni] is given
         * the TLS SNI is replaced (domain fronting) and hostname checks are off.
         */
        fun connect(
            host: String,
            domain: String,
            timeoutMs: Int = 10_000,
            path: String = TgDc.WS_PATH,
            sni: String? = null,
            secure: Boolean = true,
            bufferSize: Int = 256 * 1024,
            port: Int = if (secure) 443 else 80,
        ): RawWebSocket {
            val sock = NetPlatform.connect(
                host = host,
                port = port,
                timeoutMs = minOf(timeoutMs, 10_000),
                bufferSize = bufferSize,
                tls = secure,
                sni = sni ?: domain,
                verifyHost = sni == null,
            )
            try {
                sock.soTimeout = timeoutMs
                val key = Base64.getEncoder().encodeToString(Obfuscation.randomBytes(16))
                val req = "GET $path HTTP/1.1\r\n" +
                    "Host: $domain\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: $key\r\n" +
                    "Sec-WebSocket-Version: 13\r\n" +
                    "Sec-WebSocket-Protocol: binary\r\n" +
                    "\r\n"
                val out = sock.getOutputStream()
                out.write(req.toByteArray(Charsets.US_ASCII))
                out.flush()

                val bin = BufferedInputStream(sock.getInputStream(), 256 * 1024)
                val lines = ArrayList<String>()
                while (true) {
                    val line = readLine(bin) ?: break
                    if (line.isEmpty()) break
                    lines.add(line)
                    if (lines.size > 100) throw IOException("too many response headers")
                }
                if (lines.isEmpty()) throw WsHandshakeError(0, "empty response")

                val first = lines[0]
                val parts = first.split(' ', limit = 3)
                val status = parts.getOrNull(1)?.toIntOrNull() ?: 0
                if (status == 101) {
                    sock.soTimeout = 0
                    return RawWebSocket(sock, bin)
                }
                val headers = HashMap<String, String>()
                for (hl in lines.drop(1)) {
                    val i = hl.indexOf(':')
                    if (i > 0) headers[hl.substring(0, i).trim().lowercase()] = hl.substring(i + 1).trim()
                }
                throw WsHandshakeError(status, first, headers)
            } catch (e: Throwable) {
                try {
                    sock.close()
                } catch (_: Exception) {
                }
                throw e
            }
        }

        private fun readLine(bin: BufferedInputStream): String? {
            val sb = StringBuilder()
            var any = false
            while (true) {
                val b = bin.read()
                if (b < 0) return if (any) sb.toString().trim() else null
                any = true
                if (b == '\n'.code) return sb.toString().trim()
                if (sb.length > 8192) throw IOException("response header line too long")
                sb.append(b.toChar())
            }
        }

        private fun xorMask(data: ByteArray, mask: ByteArray) {
            xorMaskRange(data, 0, data.size, mask)
        }

        private fun xorMaskRange(buf: ByteArray, base: Int, len: Int, mask: ByteArray) {
            val m0 = mask[0].toInt() and 0xFF
            val m1 = mask[1].toInt() and 0xFF
            val m2 = mask[2].toInt() and 0xFF
            val m3 = mask[3].toInt() and 0xFF
            var i = 0
            val bulkEnd = len - (len and 3)
            while (i < bulkEnd) {
                val p = base + i
                buf[p] = (buf[p].toInt() xor m0).toByte()
                buf[p + 1] = (buf[p + 1].toInt() xor m1).toByte()
                buf[p + 2] = (buf[p + 2].toInt() xor m2).toByte()
                buf[p + 3] = (buf[p + 3].toInt() xor m3).toByte()
                i += 4
            }
            while (i < len) {
                buf[base + i] = (buf[base + i].toInt() xor (mask[i and 3].toInt() and 0xFF)).toByte()
                i++
            }
        }

        /** Client frames are always masked (RFC 6455). */
        internal fun buildFrame(opcode: Int, data: ByteArray): ByteArray {
            val len = data.size
            val headerLen = when {
                len < 126 -> 2
                len < 65536 -> 4
                else -> 10
            }
            val frame = ByteArray(headerLen + 4 + len)
            frame[0] = (0x80 or opcode).toByte()
            when (headerLen) {
                2 -> frame[1] = (0x80 or len).toByte()
                4 -> {
                    frame[1] = (0x80 or 126).toByte()
                    frame[2] = (len ushr 8).toByte()
                    frame[3] = len.toByte()
                }
                else -> {
                    frame[1] = (0x80 or 127).toByte()
                    val l = len.toLong()
                    for (i in 0 until 8) frame[2 + i] = (l ushr (56 - 8 * i)).toByte()
                }
            }
            val mask = ThreadLocalRandom.current().nextInt()
            val m0 = (mask ushr 24).toByte()
            val m1 = (mask ushr 16).toByte()
            val m2 = (mask ushr 8).toByte()
            val m3 = mask.toByte()
            frame[headerLen] = m0
            frame[headerLen + 1] = m1
            frame[headerLen + 2] = m2
            frame[headerLen + 3] = m3
            val base = headerLen + 4
            System.arraycopy(data, 0, frame, base, len)
            xorMaskRange(frame, base, len, byteArrayOf(m0, m1, m2, m3))
            return frame
        }

        private fun parseClose(payload: ByteArray): String {
            if (payload.size < 2) return "code=None"
            val code = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
            val text = String(payload, 2, payload.size - 2, Charsets.UTF_8)
            val name = CLOSE_REASONS[code]
            return "code=$code reason=${if (name != null) "$text ($name)" else text}"
        }
    }
}
