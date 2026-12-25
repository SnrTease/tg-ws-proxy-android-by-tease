package com.tgwsproxy.android.core

import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class CfCandidate(val baseDomain: String, val secure: Boolean)

class ClientConn(
    val socket: Socket,
    val input: InputStream,
    val output: OutputStream,
    val label: String,
)

/** Port of proxy/bridge.py: fallbacks and bidirectional re-encrypting relays. */
class Relay(
    private val rt: ProxyRuntime,
    private val workerPool: CfWorkerPool,
    private val cfProxyPool: CfProxyPool? = null,
) {
    private val config get() = rt.config
    private val stats get() = rt.stats

    private val tcpLock = Any()
    private val tcpFailures = HashMap<String, Int>()
    private val tcpRetryAfter = HashMap<String, Long>()
    private val tcpConnecting = HashSet<String>()

    fun doFallback(
        c: ClientConn, relayInit: ByteArray, dc: Int, isTestDc: Boolean, isMedia: Boolean,
        ctx: CryptoCtx, splitter: MsgSplitter?,
    ): Boolean {
        val fallbackDst = (if (isTestDc) TgDc.TEST_IPS else TgDc.DEFAULT_IPS)[dc]
        val useCf = config.fallbackCfproxy && !isTestDc
        val workerDomains = config.cfproxyWorkerDomains

        if (workerDomains.isNotEmpty() && fallbackDst != null) {
            if (cfWorkerFallback(c, relayInit, ctx, dc, isTestDc, isMedia, fallbackDst)) return true
        }
        if (useCf) {
            if (cfProxyFallback(c, relayInit, ctx, dc, isMedia, splitter)) return true
        }
        if (fallbackDst != null) {
            if (tcpFallback(c, fallbackDst, 443, relayInit, ctx)) return true
        }
        return false
    }

    private fun cfWorkerFallback(
        c: ClientConn, relayInit: ByteArray, ctx: CryptoCtx,
        dc: Int, isTestDc: Boolean, isMedia: Boolean, fallbackDst: String,
    ): Boolean {
        val mediaTag = if (isMedia) " media" else ""
        val domains = config.cfproxyWorkerDomains
        if (domains.isEmpty()) return false

        val pooled = if (isTestDc) null else workerPool.get(dc, fallbackDst, domains)
        val ws: RawWebSocket
        if (pooled != null) {
            ws = pooled.first
            ProxyLog.i("[${c.label}] DC$dc$mediaTag -> CF worker pool hit via ${pooled.second} for $fallbackDst")
        } else {
            val path = CfWorkerPool.workerPath(fallbackDst, dc)
            ProxyLog.i("[${c.label}] DC$dc$mediaTag -> trying CF worker for $fallbackDst")
            val available = workerPool.availableDomains(domains)
            val candidates = if (config.disableSecure || rt.preferInsecure) {
                available.map { CfCandidate(it, secure = false) }
            } else {
                available.flatMap { listOf(CfCandidate(it, secure = true), CfCandidate(it, secure = false)) }
            }
            val won = ConnectRace<RawWebSocket>(rt.executor, maxParallel = 8, staggerMs = 150, discard = { it.close() }).run(
                candidates,
                onFail = { cand, e ->
                    if (cand.secure) rt.preferInsecure = true
                    ProxyLog.w("[${c.label}] DC$dc$mediaTag CF worker ${cand.baseDomain} (port ${if (cand.secure) 443 else 80}) failed: ${e.brief()}")
                },
                onLateFail = { cand, _ ->
                    if (cand.secure) rt.preferInsecure = true
                },
            ) { cand ->
                RawWebSocket.connect(
                    cand.baseDomain, cand.baseDomain, timeoutMs = CF_CONNECT_TIMEOUT_MS, path = path,
                    secure = cand.secure, bufferSize = config.bufferSize,
                )
            } ?: return false
            ws = won.first
            val cand = won.second
            ProxyLog.i("[${c.label}] DC$dc$mediaTag CF worker ${cand.baseDomain} (port ${if (cand.secure) 443 else 80}) connected")
        }
        stats.connectionsCfproxy.incrementAndGet()
        sendInitAndBridge(c, ws, relayInit, ctx, dc, isMedia, null)
        return true
    }

    private fun cfProxyFallback(
        c: ClientConn, relayInit: ByteArray, ctx: CryptoCtx,
        dc: Int, isMedia: Boolean, splitter: MsgSplitter?,
    ): Boolean {
        val mediaTag = if (isMedia) " media" else ""
        val pooled = cfProxyPool?.get(dc)
        val ws: RawWebSocket
        val cfDomain: String
        if (pooled != null) {
            ws = pooled.first
            cfDomain = pooled.second
            ProxyLog.i("[${c.label}] DC$dc$mediaTag -> CF proxy pool hit via $cfDomain")
        } else {
            ProxyLog.i("[${c.label}] DC$dc$mediaTag -> trying CF proxy")
            val started = rt.now()
            val domains = if (isMedia) rt.balancer.domainsForMedia(dc) else rt.balancer.domainsForDc(dc)
            val candidates = if (config.disableSecure || rt.preferInsecure) {
                domains.map { CfCandidate(it, secure = false) }
            } else {
                domains.flatMap { listOf(CfCandidate(it, secure = true), CfCandidate(it, secure = false)) }
            }
            val won = ConnectRace<RawWebSocket>(rt.executor, maxParallel = 6, staggerMs = 120, discard = { it.close() }).run(
                candidates,
                onFail = { cand, e ->
                    if (cand.secure) rt.preferInsecure = true
                    if (!cand.secure) rt.balancer.markFailed(cand.baseDomain)
                    ProxyLog.w("[${c.label}] DC$dc$mediaTag CF proxy ${cand.baseDomain} (port ${if (cand.secure) 443 else 80}) failed: ${e.brief()}")
                },
                onLateFail = { cand, _ ->
                    if (cand.secure) rt.preferInsecure = true
                    if (!cand.secure) rt.balancer.markFailed(cand.baseDomain)
                },
            ) { cand ->
                val domain = "kws$dc.${cand.baseDomain}"
                RawWebSocket.connect(
                    domain, domain, timeoutMs = CF_CONNECT_TIMEOUT_MS,
                    secure = cand.secure, bufferSize = config.bufferSize,
                )
            } ?: return false
            ws = won.first
            val chosen = won.second
            cfDomain = chosen.baseDomain
            val rtt = (rt.now() - started).coerceAtLeast(1L)
            rt.balancer.markOk(cfDomain, rtt)
            ProxyLog.i("[${c.label}] DC$dc$mediaTag CF proxy connected via $cfDomain (port ${if (chosen.secure) 443 else 80}) in $rtt ms")
            if (!isMedia && rt.balancer.updateDomainForDc(dc, cfDomain)) {
                ProxyLog.i("[${c.label}] Switched active CF domain")
            }
        }
        stats.connectionsCfproxy.incrementAndGet()
        sendInitAndBridge(c, ws, relayInit, ctx, dc, isMedia, splitter, cfDomain)
        return true
    }

    private fun tcpFallback(c: ClientConn, dst: String, port: Int, relayInit: ByteArray, ctx: CryptoCtx): Boolean {
        val key = "$dst:$port"
        synchronized(tcpLock) {
            if (key in tcpConnecting || rt.now() < (tcpRetryAfter[key] ?: 0L)) {
                ProxyLog.d { "[${c.label}] TCP fallback to $key skipped (backoff or connecting)" }
                return false
            }
            tcpConnecting.add(key)
        }
        val remote: Socket
        try {
            ProxyLog.i("[${c.label}] TCP fallback to $key")
            remote = NetPlatform.connect(dst, port, 10_000, config.bufferSize, tls = false, sni = dst, verifyHost = false)
            remote.soTimeout = 0
            remote.getOutputStream().write(relayInit)
        } catch (e: Exception) {
            synchronized(tcpLock) {
                val f = (tcpFailures[key] ?: 0) + 1
                tcpFailures[key] = f
                val delay = minOf(30_000L * (1L shl minOf(f - 1, 7)), 3_600_000L)
                tcpRetryAfter[key] = rt.now() + delay
                tcpConnecting.remove(key)
                ProxyLog.w("[${c.label}] TCP fallback to $key failed: ${e.brief()}; retry in ${delay / 1000}s")
            }
            return false
        }
        synchronized(tcpLock) {
            tcpConnecting.remove(key)
            tcpFailures.remove(key)
            tcpRetryAfter.remove(key)
        }
        stats.connectionsTcpFallback.incrementAndGet()
        try {
            bridgeTcp(c, remote, ctx)
        } finally {
            closeQuietly(remote)
        }
        return true
    }

    fun sendInitAndBridge(
        c: ClientConn, ws: RawWebSocket, relayInit: ByteArray, ctx: CryptoCtx,
        dc: Int?, isMedia: Boolean, splitter: MsgSplitter?, cfDomain: String? = null,
    ) {
        try {
            ws.send(relayInit)
        } catch (e: IOException) {
            ws.abort()
            throw e
        }
        bridgeWs(c, ws, ctx, dc, isMedia, splitter, cfDomain)
    }

    /**
     * Bidirectional TCP(client) <-> WS(telegram) with re-encryption:
     * client ciphertext -> decrypt(clt) -> encrypt(tg) -> WS, and back.
     */
    fun bridgeWs(
        c: ClientConn, ws: RawWebSocket, ctx: CryptoCtx,
        dc: Int?, isMedia: Boolean, splitter: MsgSplitter?, cfDomain: String? = null,
    ) {
        val dcTag = if (dc != null) "DC$dc${if (isMedia) "m" else ""}" else "DC?"
        val started = rt.now()
        val upBytes = AtomicLong()
        val upPkts = AtomicLong()
        var downBytes = 0L
        var downPkts = 0L
        val finished = AtomicBoolean(false)
        val reason = AtomicReference("normal")

        fun finish(r: String?) {
            if (finished.compareAndSet(false, true)) {
                if (r != null) reason.set(r)
                ws.close()
                closeQuietly(c.socket)
            }
        }

        val up: Future<*>? = try {
            rt.executor.submit {
                val buf = ByteArray(65536)
                try {
                    while (true) {
                        val n = c.input.read(buf)
                        if (n < 0) {
                            splitter?.flush()?.firstOrNull()?.let { ws.send(it) }
                            break
                        }
                        if (n == 0) continue
                        stats.bytesUp.addAndGet(n.toLong())
                        upBytes.addAndGet(n.toLong())
                        upPkts.incrementAndGet()
                        val plain = ctx.cltDec.update(buf, 0, n)
                        val enc = ctx.tgEnc.update(plain)
                        if (splitter != null) {
                            val parts = splitter.split(enc, plain)
                            when {
                                parts.isEmpty() -> continue
                                parts.size > 1 -> ws.sendBatch(parts)
                                else -> ws.send(parts[0])
                            }
                        } else {
                            ws.send(enc)
                        }
                    }
                    finish(null)
                } catch (e: IOException) {
                    finish("client: ${e.javaClass.simpleName}")
                } catch (e: Exception) {
                    ProxyLog.d { "[${c.label}] tcp->ws ended: ${e.brief()}" }
                    finish("client: ${e.brief()}")
                }
            }
        } catch (_: RejectedExecutionException) {
            finish("stopped")
            null
        }

        val bout = BufferedOutputStream(c.output, 256 * 1024)
        try {
            while (up != null) {
                val data = ws.recv()
                if (data == null) {
                    finish("upstream: ws_close")
                    break
                }
                val n = data.size
                stats.bytesDown.addAndGet(n.toLong())
                downBytes += n
                downPkts++
                ctx.tgDec.updateInPlace(data)
                ctx.cltEnc.updateInPlace(data)
                bout.write(data)
                if (!ws.hasBufferedData()) {
                    bout.flush()
                }
            }
            try {
                bout.flush()
            } catch (_: IOException) {
            }
        } catch (_: EOFException) {
            finish("upstream: tcp_reset")
        } catch (e: IOException) {
            finish("upstream: ${e.javaClass.simpleName}")
        } catch (e: Exception) {
            ProxyLog.d { "[${c.label}] ws->tcp ended: ${e.brief()}" }
            finish("upstream: ${e.brief()}")
        } finally {
            finish(null)
            try {
                up?.get()
            } catch (_: Exception) {
            }
        }
        val elapsedMs = (rt.now() - started).coerceAtLeast(1L)
        if (cfDomain != null) {
            rt.balancer.recordThroughput(cfDomain, downBytes, elapsedMs)
        }
        val elapsed = elapsedMs / 1000.0
        ProxyLog.i(
            "[${c.label}] $dcTag WS session closed (${reason.get()}): " +
                "^${humanBytes(upBytes.get())} (${upPkts.get()} pkts) " +
                "v${humanBytes(downBytes)} ($downPkts pkts) in ${"%.1f".format(java.util.Locale.US, elapsed)}s"
        )
    }

    /** Bidirectional TCP <-> TCP with re-encryption. */
    private fun bridgeTcp(c: ClientConn, remote: Socket, ctx: CryptoCtx) {
        val rin = remote.getInputStream()
        val rout = remote.getOutputStream()
        val finished = AtomicBoolean(false)
        fun finish() {
            if (finished.compareAndSet(false, true)) {
                closeQuietly(remote)
                closeQuietly(c.socket)
            }
        }

        fun forward(src: InputStream, dst: OutputStream, isUp: Boolean) {
            val buf = ByteArray(65536)
            try {
                while (true) {
                    val n = src.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    val out = if (isUp) {
                        stats.bytesUp.addAndGet(n.toLong())
                        ctx.tgEnc.update(ctx.cltDec.update(buf, 0, n))
                    } else {
                        stats.bytesDown.addAndGet(n.toLong())
                        ctx.cltEnc.update(ctx.tgDec.update(buf, 0, n))
                    }
                    dst.write(out)
                }
            } catch (e: Exception) {
                ProxyLog.d { "[${c.label}] forward ended: ${e.brief()}" }
            } finally {
                finish()
            }
        }

        val up = try {
            rt.executor.submit { forward(c.input, rout, true) }
        } catch (_: RejectedExecutionException) {
            finish()
            return
        }
        forward(rin, c.output, false)
        try {
            up.get()
        } catch (_: Exception) {
        }
    }
}

private const val CF_CONNECT_TIMEOUT_MS = 2_000

internal fun closeQuietly(s: Socket?) {
    try {
        s?.close()
    } catch (_: Exception) {
    }
}
