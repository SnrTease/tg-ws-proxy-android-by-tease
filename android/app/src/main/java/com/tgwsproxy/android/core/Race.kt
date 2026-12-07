package com.tgwsproxy.android.core

import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * Staggered parallel connect ("happy eyeballs") over a list of candidates.
 *
 * The first candidate starts immediately; another one is started every
 * [staggerMs] while nothing has succeeded yet, or right away when an attempt
 * fails, with at most [maxParallel] attempts in flight. The first success wins;
 * sockets from attempts that succeed later are passed to [discard].
 *
 * The desktop version tries CF domains strictly one by one with a 10 s timeout
 * each, so a few dead domains in a row could delay a connection by 20-30 s,
 * longer than Telegram waits for a proxy (it then shows the proxy as
 * unavailable). Racing keeps the fallback within a couple of seconds.
 */
internal class ConnectRace<T : Any>(
    private val executor: Executor,
    private val maxParallel: Int = 6,
    private val staggerMs: Long = 200,
    private val discard: (T) -> Unit,
) {
    private val lock = Any()
    private var done = false
    private val results = LinkedBlockingQueue<Pair<Any, Result<T>>>()

    /**
     * Returns the winning (connection, candidate) or null if every candidate failed.
     * [onFail] is called on the calling thread for each failed candidate.
     * [onLateFail] (optional) is called on a worker thread for candidates that fail
     * after a winner has already been chosen.
     */
    @Suppress("UNCHECKED_CAST")
    fun <C : Any> run(
        candidates: List<C>,
        onFail: (C, Throwable) -> Unit,
        onLateFail: ((C, Throwable) -> Unit)? = null,
        connect: (C) -> T,
    ): Pair<T, C>? {
        if (candidates.isEmpty()) return null
        var next = 0
        var inFlight = 0

        fun launch(): Boolean {
            val candidate = candidates[next++]
            val task = Runnable {
                val r = try {
                    Result.success(connect(candidate))
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                val late = synchronized(lock) {
                    if (done) true else {
                        results.put(candidate to r)
                        false
                    }
                }
                if (late) {
                    r.getOrNull()?.let(discard)
                    r.exceptionOrNull()?.let { onLateFail?.invoke(candidate, it) }
                }
            }
            return try {
                executor.execute(task)
                inFlight++
                true
            } catch (e: RejectedExecutionException) {
                false
            }
        }

        try {
            if (!launch()) return null
            while (true) {
                val canLaunchMore = next < candidates.size && inFlight < maxParallel
                if (inFlight == 0) {
                    if (next >= candidates.size || !launch()) return null
                    continue
                }
                val item = if (canLaunchMore) {
                    results.poll(staggerMs, TimeUnit.MILLISECONDS)
                } else {
                    results.take()
                }
                if (item == null) {
                    // Stagger interval elapsed without a result: start one more attempt.
                    launch()
                    continue
                }
                inFlight--
                val (candidateObj, r) = item
                val candidate = candidateObj as C
                val value = r.getOrNull()
                if (value != null) return value to candidate
                onFail(candidate, r.exceptionOrNull()!!)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } finally {
            // Stop accepting results and close any winner-candidates that arrived meanwhile.
            val leftovers = synchronized(lock) {
                done = true
                ArrayList<Pair<Any, Result<T>>>().also { results.drainTo(it) }
            }
            for ((_, r) in leftovers) r.getOrNull()?.let(discard)
        }
    }
}
