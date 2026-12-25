package com.tgwsproxy.android.core

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Port of proxy/balancer.py: assigns a CF proxy base domain per DC. */
class Balancer {
    @Volatile
    var domains: List<String> = emptyList()
        private set
    private val dcToDomain = ConcurrentHashMap<Int, String>()
    private val mediaCursor = AtomicInteger()

    @Synchronized
    fun updateDomainsList(list: List<String>) {
        if (list.isEmpty()) return
        if (domains.sorted() == list.sorted()) return
        domains = list.toList()
        dcToDomain.clear()
        for (dc in intArrayOf(1, 2, 3, 4, 5, 203)) dcToDomain[dc] = domains.random()
    }

    fun updateDomainForDc(dc: Int, domain: String): Boolean {
        if (dcToDomain[dc] == domain) return false
        dcToDomain[dc] = domain
        return true
    }

    /** Domains that recently failed (domain -> time of failure, ms) are tried last. */
    private val failedAt = ConcurrentHashMap<String, Long>()
    private val latencyMs = ConcurrentHashMap<String, Long>()
    private val throughputKbps = ConcurrentHashMap<String, Long>()

    fun markFailed(domain: String) {
        failedAt[domain] = System.nanoTime() / 1_000_000
    }

    fun markOk(domain: String, rttMs: Long = -1L) {
        failedAt.remove(domain)
        if (rttMs >= 0L) {
            val prev = latencyMs[domain]
            latencyMs[domain] = if (prev == null) rttMs else (prev * 3 + rttMs) / 4
        }
    }

    /** Records observed download throughput (bytes/elapsedMs) for media domain ranking. */
    fun recordThroughput(domain: String, bytes: Long, elapsedMs: Long) {
        if (bytes < 64 * 1024L || elapsedMs < 200L) return
        val kbps = (bytes * 1000L / elapsedMs) / 1024L
        if (kbps <= 0L) return
        val prev = throughputKbps[domain]
        throughputKbps[domain] = if (prev == null) kbps else (prev * 2 + kbps) / 3
    }

    private fun recentlyFailed(domain: String): Boolean {
        val t = failedAt[domain] ?: return false
        return System.nanoTime() / 1_000_000 - t < FAIL_COOLDOWN_MS
    }

    fun domainsForDc(dc: Int): List<String> {
        val current = dcToDomain[dc]
        val ordered = ArrayList<String>()
        if (current != null) ordered.add(current)
        val rest = domains.filter { it != current }.shuffled().sortedBy { latencyMs[it] ?: Long.MAX_VALUE }
        ordered.addAll(rest)
        // Stable partition: healthy domains first, recently failed ones at the end.
        val (bad, good) = ordered.partition(::recentlyFailed)
        return good + bad
    }

    /**
     * Rotates healthy domains across concurrent media/sticker connections so they do not
     * pile onto a single Cloudflare domain and hit per-domain concurrent WS limits.
     */
    fun domainsForMedia(dc: Int): List<String> {
        val base = domainsForDc(dc)
        val (bad, good) = base.partition(::recentlyFailed)
        if (good.size <= 1) return good + bad
        // Prefer domains with higher measured KB/s throughput; rotate among top candidates
        // so parallel video chunks still spread across multiple healthy Cloudflare domains.
        val ranked = good.sortedByDescending { throughputKbps[it] ?: Long.MIN_VALUE }
        val topCount = minOf(ranked.size, if (throughputKbps.size >= 3) 4 else ranked.size)
        val top = ranked.take(topCount)
        val tail = ranked.drop(topCount)
        val shift = Math.floorMod(mediaCursor.getAndIncrement(), top.size)
        val rotated = top.drop(shift) + top.take(shift)
        return rotated + tail + bad
    }

    companion object {
        const val FAIL_COOLDOWN_MS = 5 * 60_000L
    }
}

/** Port of the CF proxy domain list handling in proxy/config.py. */
object CfDomains {
    private const val DOMAINS_URL =
        "https://raw.githubusercontent.com/Flowseal/tg-ws-proxy/main/.github/cfproxy-domains.txt"
    private const val MIN_VALID_DOMAINS = 3

    /** Same DNS-bypass pins as _GITHUB_IPS in proxy/utils.py. */
    private val GITHUB_IPS = mapOf(
        "raw.githubusercontent.com" to "185.199.109.133",
    )

    private val ENCODED = listOf(
        "virkgj.com", "vmmzovy.com", "mkuosckvso.com", "zaewayzmplad.com", "twdmbzcm.com",
        "awzwsldi.com", "clngqrflngqin.com", "tjacxbqtj.com", "bxaxtxmrw.com", "dmohrsgmohcrwb.com",
        "vwbmtmoi.com", "khgrre.com", "ulihssf.com", "tmhqsdqmfpmk.com", "xwuwoqbm.com",
        "orgcnunpj.com", "zhkuldz.com", "zypoljnslxa.com", "efabnxaowuzs.com", "zaftuzsftqdq.com",
    )
    private val SUFFIX = String(intArrayOf(46, 99, 111, 46, 117, 107).map { it.toChar() }.toCharArray())

    /** Port of _dd(): only for decoding CF proxy domains. */
    fun decode(s: String): String {
        if (!s.endsWith(".com")) return s
        val p = s.dropLast(4)
        val n = p.count { it.isLetter() }
        val sb = StringBuilder()
        for (c in p) {
            if (c.isLetter()) {
                val base = if (c > '`') 97 else 65
                sb.append((Math.floorMod(c.code - base - n, 26) + base).toChar())
            } else {
                sb.append(c)
            }
        }
        return sb.toString() + SUFFIX
    }

    val DEFAULT_DOMAINS: List<String> by lazy { ENCODED.map(::decode) }

    fun isValidDomain(domain: String): Boolean {
        if (domain.isEmpty() || domain.length > 253) return false
        if (domain.startsWith('.') || domain.endsWith('.')) return false
        val labels = domain.split('.')
        if (labels.size < 2) return false
        for (label in labels) {
            if (label.isEmpty() || label.length > 63) return false
            if (label.first() == '-' || label.last() == '-') return false
            if (!label.all { it.isLetterOrDigit() || it == '-' }) return false
        }
        val tld = labels.last()
        return tld.length >= 2 && tld.any { it.isLetter() }
    }

    fun normalizePool(domains: List<String>): List<String> {
        val seen = HashSet<String>()
        val out = ArrayList<String>()
        for (d in domains) {
            val item = d.trim().lowercase()
            if (!isValidDomain(item)) continue
            if (seen.add(item)) out.add(item)
        }
        return out
    }

    fun fetchDomainList(): List<String> {
        val query = (1..7).map { (('a'..'z') + ('A'..'Z')).random() }.joinToString("")
        val url = "$DOMAINS_URL?$query"
        return try {
            val text = httpGet(url)
            text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.map(::decode)
        } catch (e: Exception) {
            ProxyLog.w("Failed to fetch CF proxy domain list: ${e.brief()}")
            emptyList()
        }
    }

    /** Refresh [balancer] from GitHub; keeps the current pool on low-quality payloads. */
    fun refresh(balancer: Balancer) {
        val fetched = fetchDomainList()
        val pool = normalizePool(fetched)
        if (pool.size >= MIN_VALID_DOMAINS) {
            balancer.updateDomainsList(pool)
            ProxyLog.i("CF proxy domain pool updated from GitHub (${pool.size} domains)")
            return
        }
        if (fetched.isNotEmpty()) {
            ProxyLog.w(
                "Ignoring fetched CF proxy domains due to low-quality payload " +
                    "(total=${fetched.size}, valid=${pool.size}, required>=$MIN_VALID_DOMAINS); keeping current domain pool"
            )
        } else {
            ProxyLog.w("CF proxy domain refresh failed or empty response; keeping current domain pool")
        }
    }

    /** HTTPS GET that first tries the pinned GitHub IP (DNS bypass), then normal resolution. */
    fun httpGet(url: String, timeoutMs: Int = 4_000): String {
        val u = URL(url)
        val pinned = GITHUB_IPS[u.host]
        if (pinned != null) {
            try {
                return pinnedGet(pinned, u, timeoutMs)
            } catch (e: Exception) {
                ProxyLog.d { "Pinned GET ${u.host} via $pinned failed: ${e.brief()}" }
            }
        }
        val conn = u.openConnection() as HttpURLConnection
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.setRequestProperty("User-Agent", "tg-ws-proxy")
        try {
            if (conn.responseCode != 200) throw java.io.IOException("HTTP ${conn.responseCode}")
            return conn.inputStream.use { String(it.readBytes(), Charsets.UTF_8) }
        } finally {
            conn.disconnect()
        }
    }

    private fun pinnedGet(ip: String, u: URL, timeoutMs: Int): String {
        val sock = NetPlatform.connect(ip, 443, timeoutMs, 64 * 1024, tls = true, sni = u.host, verifyHost = true)
        sock.use { s ->
            val path = if (u.query != null) "${u.path}?${u.query}" else u.path
            // HTTP/1.0 keeps the response un-chunked and closes the connection.
            val req = "GET $path HTTP/1.0\r\nHost: ${u.host}\r\nUser-Agent: tg-ws-proxy\r\n" +
                "Accept-Encoding: identity\r\nConnection: close\r\n\r\n"
            s.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
            val buf = ByteArrayOutputStream()
            val inp = s.getInputStream()
            val tmp = ByteArray(16 * 1024)
            while (true) {
                val n = inp.read(tmp)
                if (n < 0) break
                buf.write(tmp, 0, n)
                if (buf.size() > 4 * 1024 * 1024) throw java.io.IOException("response too large")
            }
            val raw = buf.toByteArray()
            val sep = indexOf(raw, "\r\n\r\n".toByteArray())
            if (sep < 0) throw java.io.IOException("malformed response")
            val head = String(raw, 0, sep, Charsets.ISO_8859_1)
            val status = head.lineSequence().first().split(' ').getOrNull(1)?.toIntOrNull()
            if (status != 200) throw java.io.IOException("HTTP $status")
            return String(raw, sep + 4, raw.size - sep - 4, Charsets.UTF_8)
        }
    }

    private fun indexOf(hay: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}
