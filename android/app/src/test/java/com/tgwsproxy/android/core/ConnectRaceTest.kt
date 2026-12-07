package com.tgwsproxy.android.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.Executors

class ConnectRaceTest {
    private val executor = Executors.newCachedThreadPool()

    @After
    fun tearDown() {
        executor.shutdownNow()
    }

    @Test
    fun slowDeadCandidateDoesNotDelayHealthyOne() {
        val discarded = Collections.synchronizedList(ArrayList<String>())
        val failed = ArrayList<String>()
        val t0 = System.nanoTime()
        val won = ConnectRace<String>(executor, maxParallel = 3, staggerMs = 200, discard = { discarded.add(it) })
            .run(listOf("dead", "good", "late"), onFail = { c, _ -> failed.add(c) }) { c ->
                when (c) {
                    "dead" -> { Thread.sleep(3_000); throw IOException("timeout") }
                    // Started at ~200 ms, wins at ~700 ms; "late" is launched at ~400 ms.
                    "good" -> { Thread.sleep(500); "ws-good" }
                    else -> { Thread.sleep(1_000); "ws-late" }
                }
            }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertEquals("ws-good" to "good", won)
        assertTrue("took $ms ms", ms < 1_500)
        Thread.sleep(1_500) // let the late attempt finish
        assertEquals(listOf("ws-late"), discarded.toList())
    }

    @Test
    fun failuresMoveOnImmediatelyAndAllFailedReturnsNull() {
        val failed = Collections.synchronizedList(ArrayList<String>())
        val t0 = System.nanoTime()
        val won = ConnectRace<String>(executor, maxParallel = 2, staggerMs = 5_000, discard = {})
            .run(listOf("a", "b", "c", "d"), onFail = { c, _ -> failed.add(c) }) { throw IOException("refused $it") }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertNull(won)
        assertEquals(setOf("a", "b", "c", "d"), failed.toSet())
        assertTrue("took $ms ms", ms < 1_000)
    }

    @Test
    fun balancerPutsRecentlyFailedDomainsLast() {
        val b = Balancer()
        b.updateDomainsList(listOf("a.uk", "b.uk", "c.uk", "d.uk"))
        b.markFailed("a.uk")
        b.markFailed("c.uk")
        repeat(20) {
            val order = b.domainsForDc(2)
            assertEquals(setOf("a.uk", "c.uk"), order.takeLast(2).toSet())
        }
        b.markOk("a.uk")
        repeat(20) { assertEquals("c.uk", b.domainsForDc(2).last()) }
    }
}
