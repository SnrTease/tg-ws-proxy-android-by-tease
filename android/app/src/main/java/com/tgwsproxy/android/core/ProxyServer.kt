package com.tgwsproxy.android.core

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * Local MTProto proxy server: port of proxy/tg_ws_proxy.py (_run / _handle_client)
 * using blocking sockets and a thread per relay direction.
 *
 * Not ported (desktop/server-only features): Fake TLS (ee-secrets), PROXY
 * protocol, HTTP/2 media multiplexing over Cloudflare.
 */
class ProxyServer(
    val config: ProxyConfig,
    val stats: Stats = Stats(),
    /** Called (from a background thread) if the listener dies and cannot be restored. */
    private val onFatalError: ((Throwable) -> Unit)? = null,
) {
    private val rt = ProxyRuntime(config, stats)
    private val wsPool = WsPool(rt)
    private val workerPool = CfWorkerPool(rt)
    private val cfProxyPool = CfProxyPool(rt)
    private val relay = Relay(rt, workerPool, cfProxyPool)
    private val secret = config.secretBytes
    private val clients: MutableSet<Socket> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    val isRunning: Boolean get() = !rt.stopped && serverSocket != null

    val link: String get() = config.telegramLink()

    /** Binds the listening socket synchronously (throws on failure) and starts serving. */
    fun start() {
        serverSocket = bind()

        if (config.cfproxyUserDomains.isNotEmpty()) {
            rt.balancer.updateDomainsList(config.cfproxyUserDomains)
        } else {
            rt.balancer.updateDomainsList(CfDomains.DEFAULT_DOMAINS)
            if (config.fallbackCfproxy) {
                rt.scheduler.scheduleWithFixedDelay(
                    { rt.execute { safe { CfDomains.refresh(rt.balancer) } } },
                    0, 1, TimeUnit.HOURS,
                )
            }
        }

        logBanner()

        acceptThread = Thread({ acceptLoop() }, "tgws-accept").apply {
            isDaemon = true
            start()
        }

        rt.scheduler.scheduleWithFixedDelay(
            { ProxyLog.i("stats: ${stats.summary()}") }, 60, 60, TimeUnit.SECONDS,
        )

        wsPool.start()
        workerPool.start()
        cfProxyPool.start()
        wsPool.warmup()
        workerPool.warmup()
        cfProxyPool.warmup()
    }

    fun stop() {
        if (rt.stopped) return
        rt.stopped = true
        closeServerSocket()
        for (c in clients) closeQuietly(c)
        clients.clear()
        wsPool.close()
        workerPool.close()
        cfProxyPool.close()
        rt.shutdown()
        acceptThread?.join(2000)
        ProxyLog.i("Proxy stopped. Final stats: ${stats.summary()}")
    }

    private fun bind(): ServerSocket {
        val ss = ServerSocket()
        try {
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(config.host, config.port), 128)
            return ss
        } catch (e: Exception) {
            try {
                ss.close()
            } catch (_: Exception) {
            }
            throw e
        }
    }

    private fun closeServerSocket() {
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
    }

    private fun acceptLoop() {
        while (!rt.stopped) {
            val ss = serverSocket ?: break
            try {
                val s = ss.accept()
                if (rt.stopped) {
                    closeQuietly(s)
                    break
                }
                clients.add(s)
                try {
                    rt.executor.execute { handleClient(s) }
                } catch (_: RejectedExecutionException) {
                    clients.remove(s)
                    closeQuietly(s)
                }
            } catch (e: IOException) {
                if (rt.stopped) break
                ProxyLog.w("Listening socket died, restarting server (${e.brief()})")
                closeServerSocket()
                try {
                    Thread.sleep(LISTENER_RESTART_DELAY_MS)
                } catch (_: InterruptedException) {
                    break
                }
                if (rt.stopped) break
                try {
                    serverSocket = bind()
                    ProxyLog.w("Server restored, listening on ${config.host}:${config.port}")
                } catch (e2: Exception) {
                    ProxyLog.e("Failed to restart server: ${e2.brief()}")
                    serverSocket = null
                    onFatalError?.invoke(e2)
                    break
                }
            }
        }
    }

    private fun handleClient(sock: Socket) {
        stats.connectionsTotal.incrementAndGet()
        stats.connectionsActive.incrementAndGet()
        val label = "${sock.inetAddress?.hostAddress ?: "?"}:${sock.port}"
        try {
            NetPlatform.tuneSocket(sock, config.bufferSize)
            sock.soTimeout = HANDSHAKE_TIMEOUT_MS
            val input = DataInputStream(sock.getInputStream())
            val output = sock.getOutputStream()

            val handshake = ByteArray(Mtproto.HANDSHAKE_LEN)
            try {
                input.readFully(handshake)
            } catch (_: EOFException) {
                ProxyLog.d { "[$label] client disconnected before handshake" }
                return
            }

            val result = Obfuscation.tryHandshake(handshake, secret)
            if (result == null) {
                stats.connectionsBad.incrementAndGet()
                ProxyLog.w("[$label] bad handshake (wrong secret or proto)")
                drainBadHandshake(sock, input)
                return
            }

            var dc = result.dc
            val isMedia = result.isMedia
            val isTestDc = config.forceTestDc || dc >= 10000
            if (dc >= 10000) {
                ProxyLog.i("[$label] test DC$dc -> DC${dc - 10000}")
                dc -= 10000
            }
            val dcIdx = if (isMedia) -dc else dc
            ProxyLog.d {
                "[$label] handshake ok: DC$dc${if (isMedia) " media" else ""} proto=0x${"%08X".format(result.protoTag)}"
            }

            val relayInit = Obfuscation.generateRelayInit(result.protoTag, dcIdx)
            val ctx = Obfuscation.buildCryptoCtx(result.decPrekeyAndIv, secret, relayInit)
            sock.soTimeout = 0
            val client = ClientConn(sock, input, output, label)
            val mediaTag = if (isMedia) " media" else ""

            val ws = wsPool.get(dc, isMedia, isTestDc)
            if (ws == null) {
                ProxyLog.i("[$label] DC$dc$mediaTag WS pool unavailable -> fallback")
                val ok = relay.doFallback(client, relayInit, dc, isTestDc, isMedia, ctx, MsgSplitter(result.protoTag))
                if (ok) {
                    ProxyLog.i("[$label] DC$dc$mediaTag fallback closed")
                } else {
                    ProxyLog.w("[$label] DC$dc$mediaTag no fallback available")
                }
                return
            }

            ProxyLog.i("[$label] DC$dc$mediaTag -> WS pool hit")
            stats.connectionsWs.incrementAndGet()
            relay.sendInitAndBridge(client, ws, relayInit, ctx, dc, isMedia, MsgSplitter(result.protoTag))
        } catch (_: SocketTimeoutException) {
            ProxyLog.w("[$label] timeout during handshake")
        } catch (_: EOFException) {
            ProxyLog.d { "[$label] client disconnected" }
        } catch (e: IOException) {
            if (rt.stopped) {
                ProxyLog.d { "[$label] cancelled" }
            } else {
                ProxyLog.d { "[$label] connection error: ${e.brief()}" }
            }
        } catch (e: Exception) {
            ProxyLog.e("[$label] unexpected: ${e.brief()}", e)
        } finally {
            stats.connectionsActive.decrementAndGet()
            clients.remove(sock)
            closeQuietly(sock)
        }
    }

    private fun drainBadHandshake(sock: Socket, input: DataInputStream) {
        val deadline = rt.now() + BAD_HANDSHAKE_DRAIN_TIMEOUT_MS
        var remaining = BAD_HANDSHAKE_DRAIN_LIMIT
        val buf = ByteArray(4096)
        try {
            while (remaining > 0) {
                val left = deadline - rt.now()
                if (left <= 0) break
                sock.soTimeout = left.toInt().coerceAtLeast(1)
                val n = input.read(buf, 0, minOf(buf.size, remaining))
                if (n < 0) break
                remaining -= n
            }
        } catch (_: Exception) {
        }
    }

    private fun logBanner() {
        val line = "=".repeat(60)
        ProxyLog.i(line)
        ProxyLog.i("  Telegram MTProto WS Bridge Proxy (Android)")
        ProxyLog.i("  Listening on   ${config.host}:${config.port}")
        ProxyLog.i("  Secret:        ${config.secret}")
        ProxyLog.i("  Target DC IPs:")
        for (dc in config.dcRedirects.keys.sorted()) ProxyLog.i("    DC$dc: ${config.dcRedirects[dc]}")
        if (config.fallbackCfproxy) {
            val user = if (config.cfproxyUserDomains.isNotEmpty()) config.cfproxyUserDomains.joinToString(", ") else "auto"
            ProxyLog.i("  CF proxy:      enabled ($user)")
        }
        if (config.cfproxyWorkerDomains.isNotEmpty()) {
            ProxyLog.i("  CF worker:     enabled (${config.cfproxyWorkerDomains.joinToString(", ")})")
        }
        if (config.disableSecure) ProxyLog.i("  No secure:     enabled (port 80 for CF proxy/worker)")
        ProxyLog.i(line)
        ProxyLog.i("  Connect:")
        ProxyLog.i("    $link")
        ProxyLog.i(line)
    }

    companion object {
        const val HANDSHAKE_TIMEOUT_MS = 10_000
        const val LISTENER_RESTART_DELAY_MS = 1_000L
        const val BAD_HANDSHAKE_DRAIN_TIMEOUT_MS = 10_000L
        const val BAD_HANDSHAKE_DRAIN_LIMIT = 64 * 1024
    }
}
