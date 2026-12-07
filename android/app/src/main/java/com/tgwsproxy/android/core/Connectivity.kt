package com.tgwsproxy.android.core

import java.net.SocketTimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** Per-DC result: null = OK (HTTP 101), otherwise a short error description. */
typealias ConnectivityResults = Map<Int, String?>

/** Port of ui/connectivity.py: checks that CF proxy / CF worker domains answer WS upgrades. */
object Connectivity {
    val TEST_DCS = listOf(1, 2, 3, 4, 5, 203)

    private class Case(val dc: Int, val connectHost: String, val sni: String, val reqHost: String, val path: String)

    private fun runCases(cases: List<Case>, secure: Boolean): ConnectivityResults {
        val pool = Executors.newFixedThreadPool(cases.size.coerceIn(1, 6))
        try {
            val futures = cases.map { c -> c.dc to pool.submit(Callable { runOne(c, secure) }) }
            return futures.associate { (dc, f) -> dc to f.get() }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun runOne(c: Case, secure: Boolean): String? = try {
        val ws = RawWebSocket.connect(
            c.connectHost, c.reqHost, timeoutMs = 5_000, path = c.path,
            sni = if (c.sni != c.reqHost) c.sni else null, secure = secure, bufferSize = 64 * 1024,
        )
        ws.close()
        null
    } catch (e: WsHandshakeError) {
        e.statusLine.ifEmpty { "no response" }
    } catch (_: SocketTimeoutException) {
        "timeout"
    } catch (e: Exception) {
        val msg = e.message ?: e.javaClass.simpleName
        if (msg.length > 60) msg.take(60) else msg
    }

    fun testCfProxy(domain: String, secure: Boolean = true): ConnectivityResults {
        val res = runCases(TEST_DCS.map { dc -> "kws$dc.$domain".let { Case(dc, it, it, it, TgDc.WS_PATH) } }, secure)
        if (secure && res.values.all { it != null }) {
            val fallbackRes = runCases(TEST_DCS.map { dc -> "kws$dc.$domain".let { Case(dc, it, it, it, TgDc.WS_PATH) } }, false)
            if (fallbackRes.values.any { it == null }) return fallbackRes
        }
        return res
    }

    fun testCfWorker(domain: String, secure: Boolean = true): ConnectivityResults {
        val res = runCases(
            TEST_DCS.map { dc ->
                val dst = TgDc.DEFAULT_IPS.getValue(dc)
                Case(dc, domain, domain, domain, "/apiws?dst=$dst&dc=$dc&media=0")
            },
            secure,
        )
        if (secure && res.values.all { it != null }) {
            val fallbackRes = runCases(
                TEST_DCS.map { dc ->
                    val dst = TgDc.DEFAULT_IPS.getValue(dc)
                    Case(dc, domain, domain, domain, "/apiws?dst=$dst&dc=$dc&media=0")
                },
                false,
            )
            if (fallbackRes.values.any { it == null }) return fallbackRes
        }
        return res
    }

    /** Port of run_cfproxy_auto_test: returns (first fully working domain or best partial, merged results). */
    fun testCfProxyAuto(domains: List<String>, secure: Boolean = true): Pair<String?, ConnectivityResults> {
        val merged = LinkedHashMap<Int, String?>()
        var best: String? = null
        val modes = if (secure) listOf(true, false) else listOf(false)
        for (sec in modes) {
            for (domain in domains.asReversed()) {
                val res = runCases(TEST_DCS.map { dc -> "kws$dc.$domain".let { Case(dc, it, it, it, TgDc.WS_PATH) } }, sec)
                if (res.values.all { it == null }) return domain to res
                for ((dc, v) in res) {
                    if (v == null) {
                        merged[dc] = null
                        best = domain
                    } else if (dc !in merged) {
                        merged[dc] = v
                    }
                }
            }
            if (best != null) break
        }
        return best to merged
    }
}
