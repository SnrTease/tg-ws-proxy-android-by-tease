package com.tgwsproxy.android.core

import java.util.concurrent.atomic.AtomicLong

/** Port of proxy/stats.py (thread-safe counters). */
class Stats {
    val connectionsTotal = AtomicLong()
    val connectionsActive = AtomicLong()
    val connectionsWs = AtomicLong()
    val connectionsTcpFallback = AtomicLong()
    val connectionsCfproxy = AtomicLong()
    val connectionsFronting = AtomicLong()
    val connectionsBad = AtomicLong()
    val wsErrors = AtomicLong()
    val bytesUp = AtomicLong()
    val bytesDown = AtomicLong()
    val poolHits = AtomicLong()
    val poolMisses = AtomicLong()
    val cfPoolHits = AtomicLong()
    val cfPoolMisses = AtomicLong()

    data class Snapshot(
        val total: Long = 0,
        val active: Long = 0,
        val ws: Long = 0,
        val tcpFallback: Long = 0,
        val cfproxy: Long = 0,
        val fronting: Long = 0,
        val bad: Long = 0,
        val wsErrors: Long = 0,
        val bytesUp: Long = 0,
        val bytesDown: Long = 0,
        val poolHits: Long = 0,
        val poolMisses: Long = 0,
        val cfPoolHits: Long = 0,
        val cfPoolMisses: Long = 0,
    )

    fun snapshot() = Snapshot(
        connectionsTotal.get(), connectionsActive.get(), connectionsWs.get(),
        connectionsTcpFallback.get(), connectionsCfproxy.get(), connectionsFronting.get(),
        connectionsBad.get(), wsErrors.get(), bytesUp.get(), bytesDown.get(),
        poolHits.get(), poolMisses.get(), cfPoolHits.get(), cfPoolMisses.get(),
    )

    fun summary(): String {
        val s = snapshot()
        val pool = s.poolHits + s.poolMisses
        val cfPool = s.cfPoolHits + s.cfPoolMisses
        return "total=${s.total} active=${s.active} ws=${s.ws} tcp_fb=${s.tcpFallback} " +
            "cf=${s.cfproxy} front=${s.fronting} bad=${s.bad} err=${s.wsErrors} " +
            "pool=${if (pool > 0) "${s.poolHits}/$pool" else "n/a"} " +
            "cf_pool=${if (cfPool > 0) "${s.cfPoolHits}/$cfPool" else "n/a"} " +
            "up=${humanBytes(s.bytesUp)} down=${humanBytes(s.bytesDown)}"
    }
}
