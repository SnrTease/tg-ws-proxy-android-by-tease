package com.tgwsproxy.android.core

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private class NamedThreadFactory(private val prefix: String) : ThreadFactory {
    private val n = AtomicInteger()
    override fun newThread(r: Runnable) = Thread(r, "$prefix-${n.incrementAndGet()}").apply { isDaemon = true }
}

/** Shared state of one proxy run: config, counters, threads. */
class ProxyRuntime(val config: ProxyConfig, val stats: Stats) {
    val executor: ExecutorService = Executors.newCachedThreadPool(NamedThreadFactory("tgws-io"))
    val scheduler: ScheduledExecutorService = Executors.newScheduledThreadPool(2, NamedThreadFactory("tgws-sched"))
    val balancer = Balancer()

    @Volatile
    var stopped = false

    @Volatile
    var preferInsecure = config.disableSecure

    fun now(): Long = System.nanoTime() / 1_000_000

    fun execute(r: () -> Unit) {
        if (stopped) return
        try {
            executor.execute(r)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    fun shutdown() {
        stopped = true
        scheduler.shutdownNow()
        executor.shutdownNow()
    }
}

private class PooledWs(val ws: RawWebSocket, val created: Long, val tag: String = "") {
    /** Set (under the pool lock) once a client took this socket. */
    @Volatile
    var taken = false

    @Volatile
    var lastPinged = created
}

private fun backoffDelay(failures: Int): Long =
    minOf(1000L * (1L shl minOf(failures - 1, 12)), 3_600_000L)

/**
 * Port of pool._WsPool: keeps ready WebSocket connections to
 * kwsN.web.telegram.org (via the configured DC IP) for every DC.
 */
class WsPool(private val rt: ProxyRuntime) {
    data class Key(val dc: Int, val isMedia: Boolean, val isTestDc: Boolean)

    private val lock = Any()
    private val idle = HashMap<Key, ArrayDeque<PooledWs>>()
    private val refilling = HashSet<Key>()
    private val failures = HashMap<Key, Int>()
    private val refillAfter = HashMap<Key, Long>()

    @Volatile
    private var tryFrontingFirst = true

    private val config get() = rt.config

    fun start() {
        rt.scheduler.scheduleWithFixedDelay({ safe { maintain() } }, CHECK_INTERVAL_MS, CHECK_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    /** Returns a ready socket or null (pool miss; caller then uses fallbacks). */
    fun get(dc: Int, isMedia: Boolean, isTestDc: Boolean): RawWebSocket? {
        if (config.dcRedirects[dc] == null || config.poolSize <= 0) return null
        val key = Key(dc, isMedia, isTestDc)
        while (true) {
            val entry = synchronized(lock) {
                idle[key]?.removeFirstOrNull()?.also { it.taken = true }
            } ?: break
            val age = rt.now() - entry.created
            val alive = age < MAX_AGE_MS && synchronized(entry) { entry.ws.probeAlive() }
            if (!alive) {
                rt.execute { entry.ws.close() }
                continue
            }
            rt.stats.poolHits.incrementAndGet()
            ProxyLog.d {
                "WS pool hit DC$dc${if (isTestDc) "t" else ""}${if (isMedia) "m" else ""} " +
                    "(age=${"%.1f".format(java.util.Locale.US, age / 1000.0)}s, left=${synchronized(lock) { idle[key]?.size ?: 0 }})"
            }
            scheduleRefill(key)
            return entry.ws
        }
        rt.stats.poolMisses.incrementAndGet()
        scheduleRefill(key)
        return null
    }

    fun warmup() {
        for (dc in config.dcRedirects.keys) {
            for (isMedia in listOf(false, true)) scheduleRefill(Key(dc, isMedia, config.forceTestDc))
        }
        ProxyLog.i("WS pool warmup started for ${config.dcRedirects.size} DC(s)")
    }

    private fun scheduleRefill(key: Key) {
        if (config.poolSize <= 0 || rt.stopped) return
        val needed: Int
        synchronized(lock) {
            val bucket = idle.getOrPut(key) { ArrayDeque() }
            if (key in refilling || rt.now() < (refillAfter[key] ?: 0L)) return
            needed = config.poolSize - bucket.size
            if (needed <= 0) return
            refilling.add(key)
        }
        val target = config.dcRedirects[key.dc] ?: run {
            synchronized(lock) { refilling.remove(key) }
            return
        }
        val domains = TgDc.wsDomains(key.dc, key.isMedia)
        val path = if (key.isTestDc) TgDc.WS_PATH_TEST else TgDc.WS_PATH
        val remaining = AtomicInteger(needed)
        val connected = AtomicInteger(0)
        repeat(needed) { idx ->
            rt.execute {
                if (idx > 0) {
                    try {
                        Thread.sleep(60L * idx)
                    } catch (_: InterruptedException) {
                        return@execute
                    }
                }
                if (rt.stopped) {
                    if (remaining.decrementAndGet() == 0) finishRefill(key, connected.get())
                    return@execute
                }
                var ws: RawWebSocket? = null
                try {
                    ws = connectOne(target, domains, path)
                } catch (e: Exception) {
                    ProxyLog.d { "WS pool connect failed: ${e.brief()}" }
                }
                if (ws != null) {
                    val adopted = synchronized(lock) {
                        if (rt.stopped) false else {
                            idle.getOrPut(key) { ArrayDeque() }.addLast(PooledWs(ws, rt.now()))
                            true
                        }
                    }
                    if (adopted) connected.incrementAndGet() else ws.close()
                }
                if (remaining.decrementAndGet() == 0) finishRefill(key, connected.get())
            }
        }
    }

    private fun finishRefill(key: Key, connected: Int) {
        val tag = "DC${key.dc}${if (key.isTestDc) "t" else ""}${if (key.isMedia) "m" else ""}"
        synchronized(lock) {
            refilling.remove(key)
            if (connected > 0) {
                failures.remove(key)
                refillAfter.remove(key)
            } else {
                val f = (failures[key] ?: 0) + 1
                failures[key] = f
                val delay = backoffDelay(f)
                refillAfter[key] = rt.now() + delay
                ProxyLog.i("WS pool refill failed for $tag, retry in ${delay / 1000}s")
            }
        }
        ProxyLog.d { "WS pool refilled $tag: ${synchronized(lock) { idle[key]?.size ?: 0 }} ready" }
    }

    private fun connectOne(targetIp: String, domains: List<String>, path: String): RawWebSocket? {
        for (domain in domains) {
            val modes = if (tryFrontingFirst) listOf(true, false) else listOf(false, true)
            for (fronted in modes) {
                if (rt.stopped) return null
                val ws = try {
                    RawWebSocket.connect(
                        targetIp, domain,
                        timeoutMs = 3_500,
                        path = path,
                        sni = if (fronted) TgDc.FRONTING_SNI else null,
                        bufferSize = config.bufferSize,
                    )
                } catch (e: Exception) {
                    rt.stats.wsErrors.incrementAndGet()
                    ProxyLog.d { "WS pool connect $domain$path via $targetIp (fronting=$fronted): ${e.brief()}" }
                    continue
                }
                tryFrontingFirst = fronted
                if (fronted) rt.stats.connectionsFronting.incrementAndGet()
                ProxyLog.d { "WS pool connected $domain$path via $targetIp (fronting=$fronted)" }
                return ws
            }
        }
        return null
    }

    /** Port of _rotate(): drop stale sockets and top the buckets up. */
    private fun maintain() {
        val snapshot = synchronized(lock) { idle.mapValues { it.value.toList() } }
        val now = rt.now()
        for ((key, entries) in snapshot) {
            var expired = 0
            for (e in entries) {
                val dead = now - e.created >= MAX_AGE_MS || synchronized(e) { !e.taken && !e.ws.probeAlive() }
                if (!dead) continue
                val removed = synchronized(lock) { !e.taken && idle[key]?.remove(e) == true }
                if (removed) {
                    expired++
                    rt.execute { e.ws.close() }
                }
            }
            if (expired > 0) {
                ProxyLog.d {
                    "WS pool rotated DC${key.dc}${if (key.isTestDc) "t" else ""}${if (key.isMedia) "m" else ""}: " +
                        "$expired stale, ${synchronized(lock) { idle[key]?.size ?: 0 }} ready"
                }
            }
            scheduleRefill(key)
        }
    }

    fun close() {
        val all = synchronized(lock) {
            val l = idle.values.flatten()
            idle.clear()
            refilling.clear()
            failures.clear()
            refillAfter.clear()
            l
        }
        for (e in all) e.ws.abort()
    }

    companion object {
        const val MAX_AGE_MS = 35_000L
        const val CHECK_INTERVAL_MS = 5_000L
    }
}

/** Port of pool._CfWorkerPool: one ready WS per DC through a Cloudflare Worker. */
class CfWorkerPool(private val rt: ProxyRuntime) {
    private class Target(val fallbackDst: String, val domains: List<String>)

    private val lock = Any()
    private val idle = HashMap<Int, ArrayDeque<PooledWs>>()
    private val targets = HashMap<Int, Target>()
    private val refilling = HashSet<Int>()
    private val failures = HashMap<Int, Int>()
    private val refillAfter = HashMap<Int, Long>()

    private val config get() = rt.config
    private val targetSize get() = minOf(config.poolSize, PER_DC_LIMIT)

    fun start() {
        rt.scheduler.scheduleWithFixedDelay({ safe { maintain() } }, CHECK_INTERVAL_MS, CHECK_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    /** Returns (ws, workerDomain) or null. */
    fun get(dc: Int, fallbackDst: String, workerDomains: List<String>): Pair<RawWebSocket, String>? {
        if (config.poolSize <= 0 || workerDomains.isEmpty()) return null
        synchronized(lock) { targets[dc] = Target(fallbackDst, workerDomains.toList()) }
        while (true) {
            val entry = synchronized(lock) { idle[dc]?.removeFirstOrNull()?.also { it.taken = true } } ?: break
            val age = rt.now() - entry.created
            val alive = age < MAX_AGE_MS && synchronized(entry) { entry.ws.probeAlive() }
            if (!alive) {
                rt.execute { entry.ws.close() }
                continue
            }
            rt.stats.cfPoolHits.incrementAndGet()
            ProxyLog.d { "CF worker pool hit DC$dc via ${entry.tag} (age=${"%.1f".format(java.util.Locale.US, age / 1000.0)}s)" }
            scheduleRefill(dc)
            return entry.ws to entry.tag
        }
        rt.stats.cfPoolMisses.incrementAndGet()
        scheduleRefill(dc)
        return null
    }

    fun warmup() {
        val fallbacks = TgDc.DEFAULT_IPS.filterKeys { it !in config.dcRedirects }
        if (config.poolSize <= 0 || fallbacks.isEmpty() || config.cfproxyWorkerDomains.isEmpty()) return
        synchronized(lock) {
            for ((dc, ip) in fallbacks) targets[dc] = Target(ip, config.cfproxyWorkerDomains)
        }
        for (dc in fallbacks.keys) scheduleRefill(dc)
        ProxyLog.i("CF worker pool warmup started for ${fallbacks.size} DC(s)")
    }

    private fun scheduleRefill(dc: Int) {
        if (config.poolSize <= 0 || rt.stopped) return
        val target: Target
        val needed: Int
        synchronized(lock) {
            target = targets[dc] ?: return
            if (target.domains.isEmpty()) return
            if (dc in refilling || rt.now() < (refillAfter[dc] ?: 0L)) return
            needed = targetSize - (idle[dc]?.size ?: 0)
            if (needed <= 0) return
            refilling.add(dc)
        }
        rt.execute {
            var connected = 0
            try {
                repeat(needed) {
                    val result = connectOne(target.domains, target.fallbackDst, dc) ?: return@repeat
                    val adopted = synchronized(lock) {
                        if (rt.stopped) false else {
                            idle.getOrPut(dc) { ArrayDeque() }.addLast(PooledWs(result.first, rt.now(), result.second))
                            true
                        }
                    }
                    if (adopted) connected++ else result.first.close()
                }
            } finally {
                synchronized(lock) {
                    refilling.remove(dc)
                    if (connected > 0) {
                        failures.remove(dc)
                        refillAfter.remove(dc)
                    } else {
                        val f = (failures[dc] ?: 0) + 1
                        failures[dc] = f
                        val delay = backoffDelay(f)
                        refillAfter[dc] = rt.now() + delay
                        ProxyLog.i("CF worker pool refill failed for DC$dc, retry in ${delay / 1000}s")
                    }
                }
            }
        }
    }

    fun availableDomains(workerDomains: List<String>): List<String> = workerDomains.distinct().shuffled()

    private fun connectOne(workerDomains: List<String>, fallbackDst: String, dc: Int): Pair<RawWebSocket, String>? {
        val path = workerPath(fallbackDst, dc)
        val modes = if (config.disableSecure) listOf(false) else listOf(true, false)
        for (secure in modes) {
            for (domain in availableDomains(workerDomains)) {
                if (rt.stopped) return null
                try {
                    val ws = RawWebSocket.connect(
                        domain, domain, timeoutMs = if (secure) 4_000 else 6_000, path = path,
                        secure = secure, bufferSize = config.bufferSize,
                    )
                    return ws to domain
                } catch (e: Exception) {
                    ProxyLog.d { "CF worker pool connect DC$dc via $domain (port ${if (secure) 443 else 80}) for $fallbackDst failed: ${e.brief()}" }
                }
            }
        }
        return null
    }

    private fun maintain() {
        val snapshot = synchronized(lock) { idle.mapValues { it.value.toList() } }
        val keys = synchronized(lock) { targets.keys.toList() }
        val now = rt.now()
        for ((dc, entries) in snapshot) {
            for (e in entries) {
                val dead = now - e.created >= MAX_AGE_MS || synchronized(e) { !e.taken && !e.ws.probeAlive() }
                if (!dead) continue
                val removed = synchronized(lock) { !e.taken && idle[dc]?.remove(e) == true }
                if (removed) rt.execute { e.ws.close() }
            }
        }
        for (dc in keys) scheduleRefill(dc)
    }

    fun close() {
        val all = synchronized(lock) {
            val l = idle.values.flatten()
            idle.clear()
            targets.clear()
            refilling.clear()
            failures.clear()
            refillAfter.clear()
            l
        }
        for (e in all) e.ws.abort()
    }

    companion object {
        const val MAX_AGE_MS = 45_000L
        const val CHECK_INTERVAL_MS = 5_000L
        const val PER_DC_LIMIT = 1

        fun workerPath(fallbackDst: String, dc: Int): String =
            "/apiws?dst=${java.net.URLEncoder.encode(fallbackDst, "UTF-8")}&dc=$dc"
    }
}

/** Keeps ready WebSocket connections to Cloudflare proxy domains per DC. */
class CfProxyPool(private val rt: ProxyRuntime) {
    private val lock = Any()
    private val idle = HashMap<Int, ArrayDeque<PooledWs>>()
    private val trackedDcs = HashSet<Int>()
    private val refilling = HashSet<Int>()
    private val failures = HashMap<Int, Int>()
    private val refillAfter = HashMap<Int, Long>()

    private val config get() = rt.config

    fun start() {
        if (!config.fallbackCfproxy || config.forceTestDc) return
        rt.scheduler.scheduleWithFixedDelay({ safe { maintain() } }, CHECK_INTERVAL_MS, CHECK_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    private fun targetLimit(dc: Int): Int = when (dc) {
        2, 4 -> 3
        1, 5 -> 2
        else -> 1
    }

    fun warmup() {
        if (!config.fallbackCfproxy || config.forceTestDc) return
        // Warm primary chat and sticker/media DCs (1, 2, 4, 5) unless handled directly by WsPool.
        val dcs = listOf(2, 4, 1, 5).filter { it !in config.dcRedirects || config.poolSize <= 0 }
        if (dcs.isEmpty()) return
        synchronized(lock) { trackedDcs.addAll(dcs) }
        for ((idx, dc) in dcs.withIndex()) {
            if (idx == 0) scheduleRefill(dc) else rt.execute {
                try {
                    Thread.sleep(100L * idx)
                } catch (_: InterruptedException) {
                    return@execute
                }
                scheduleRefill(dc)
            }
        }
        ProxyLog.i("CF proxy pool warmup started for ${dcs.joinToString(", ") { "DC$it" }}")
    }

    /** Returns (ws, baseDomain) or null on pool miss (caller falls back to ConnectRace). */
    fun get(dc: Int): Pair<RawWebSocket, String>? {
        if (!config.fallbackCfproxy || config.forceTestDc) return null
        synchronized(lock) { trackedDcs.add(dc) }
        while (true) {
            val entry = synchronized(lock) { idle[dc]?.removeFirstOrNull()?.also { it.taken = true } } ?: break
            val age = rt.now() - entry.created
            val alive = age < MAX_AGE_MS && synchronized(entry) { entry.ws.probeAlive() }
            if (!alive) {
                rt.execute { entry.ws.close() }
                continue
            }
            rt.stats.poolHits.incrementAndGet()
            ProxyLog.d { "CF proxy pool hit DC$dc via ${entry.tag} (age=${"%.1f".format(java.util.Locale.US, age / 1000.0)}s)" }
            scheduleRefill(dc)
            return entry.ws to entry.tag
        }
        rt.stats.poolMisses.incrementAndGet()
        scheduleRefill(dc)
        return null
    }

    fun scheduleRefill(dc: Int) {
        if (!config.fallbackCfproxy || config.forceTestDc || rt.stopped) return
        val needed: Int
        synchronized(lock) {
            if (dc in refilling || rt.now() < (refillAfter[dc] ?: 0L)) return
            needed = targetLimit(dc) - (idle[dc]?.size ?: 0)
            if (needed <= 0) return
            refilling.add(dc)
        }
        rt.execute {
            var connected = 0
            try {
                repeat(needed) { idx ->
                    if (rt.stopped) return@repeat
                    if (idx > 0) {
                        try {
                            Thread.sleep(60L * idx)
                        } catch (_: InterruptedException) {
                            return@repeat
                        }
                    }
                    val res = connectOne(dc, spread = idx > 0) ?: return@repeat
                    val adopted = synchronized(lock) {
                        if (rt.stopped) false else {
                            idle.getOrPut(dc) { ArrayDeque() }.addLast(PooledWs(res.first, rt.now(), res.second))
                            true
                        }
                    }
                    if (adopted) connected++ else res.first.close()
                }
            } finally {
                synchronized(lock) {
                    refilling.remove(dc)
                    if (connected > 0) {
                        failures.remove(dc)
                        refillAfter.remove(dc)
                    } else {
                        val f = (failures[dc] ?: 0) + 1
                        failures[dc] = f
                        val delay = backoffDelay(f)
                        refillAfter[dc] = rt.now() + delay
                    }
                }
            }
        }
    }

    private fun connectOne(dc: Int, spread: Boolean = false): Pair<RawWebSocket, String>? {
        val started = rt.now()
        val domains = if (spread) rt.balancer.domainsForMedia(dc) else rt.balancer.domainsForDc(dc)
        val candidates = if (config.disableSecure || rt.preferInsecure) {
            domains.map { CfCandidate(it, secure = false) }
        } else {
            domains.flatMap { listOf(CfCandidate(it, secure = true), CfCandidate(it, secure = false)) }
        }
        val won = ConnectRace<RawWebSocket>(rt.executor, maxParallel = 4, staggerMs = 150, discard = { it.close() }).run(
            candidates,
            onFail = { cand, _ ->
                if (cand.secure) rt.preferInsecure = true
                if (!cand.secure) rt.balancer.markFailed(cand.baseDomain)
            },
            onLateFail = { cand, _ ->
                if (cand.secure) rt.preferInsecure = true
                if (!cand.secure) rt.balancer.markFailed(cand.baseDomain)
            },
        ) { cand ->
            val domain = "kws$dc.${cand.baseDomain}"
            RawWebSocket.connect(
                domain, domain, timeoutMs = 2_000,
                secure = cand.secure, bufferSize = config.bufferSize,
            )
        } ?: return null
        val (ws, chosen) = won
        rt.balancer.markOk(chosen.baseDomain, (rt.now() - started).coerceAtLeast(1L))
        if (!spread) rt.balancer.updateDomainForDc(dc, chosen.baseDomain)
        return ws to chosen.baseDomain
    }

    private fun maintain() {
        val snapshot = synchronized(lock) { idle.mapValues { it.value.toList() } }
        val keys = synchronized(lock) { trackedDcs.toList() }
        val now = rt.now()
        for ((dc, entries) in snapshot) {
            for (e in entries) {
                val dead = now - e.created >= MAX_AGE_MS || synchronized(e) { !e.taken && !e.ws.probeAlive() }
                if (!dead) continue
                val removed = synchronized(lock) { !e.taken && idle[dc]?.remove(e) == true }
                if (removed) rt.execute { e.ws.close() }
            }
        }
        for (dc in keys) scheduleRefill(dc)
    }

    fun close() {
        val all = synchronized(lock) {
            val l = idle.values.flatten()
            idle.clear()
            trackedDcs.clear()
            refilling.clear()
            failures.clear()
            refillAfter.clear()
            l
        }
        for (e in all) e.ws.abort()
    }

    companion object {
        const val MAX_AGE_MS = 35_000L
        const val CHECK_INTERVAL_MS = 5_000L
        const val PER_DC_LIMIT = 2
    }
}

internal inline fun safe(block: () -> Unit) {
    try {
        block()
    } catch (t: Throwable) {
        ProxyLog.e("internal error: $t")
    }
}
