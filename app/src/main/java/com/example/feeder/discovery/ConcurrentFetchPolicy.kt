package com.example.feeder.discovery

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bounded-concurrency fetch helper: runs at most [concurrency] jobs at once,
 * cancels late work at [deadlineAtMs], and stops accepting results once
 * [quota] items are collected. Pure-JVM suspend helper, unit-testable with
 * fake fetchers and clocks.
 */
object ConcurrentFetchPolicy {

    suspend fun <J, R> fetchConcurrentUntilQuota(
        jobs: List<J>,
        concurrency: Int,
        quota: Int,
        deadlineAtMs: Long? = null,
        nowMs: () -> Long = { System.currentTimeMillis() },
        fetch: suspend (J) -> List<R>,
    ): List<R> = coroutineScope {
        val max = quota.coerceAtLeast(0)
        if (max == 0 || jobs.isEmpty()) return@coroutineScope emptyList()
        val accepted = AtomicInteger(0)
        val results = Collections.synchronizedList(ArrayList<R>(max))
        val semaphore = Semaphore(concurrency.coerceAtLeast(1))
        jobs.map { job ->
            async {
                semaphore.withPermit {
                    if (accepted.get() >= max) return@withPermit
                    if (deadlineAtMs != null && nowMs() >= deadlineAtMs) return@withPermit
                    val remaining = deadlineAtMs?.let {
                        (it - nowMs()).coerceAtLeast(0L)
                    }
                    val produced = try {
                        if (remaining == null) {
                            fetch(job)
                        } else if (remaining <= 0L) {
                            emptyList()
                        } else {
                            withTimeoutOrNull(remaining) { fetch(job) } ?: emptyList()
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    }
                    if (produced.isEmpty()) return@withPermit
                    synchronized(results) {
                        for (item in produced) {
                            if (accepted.get() >= max) break
                            if (accepted.incrementAndGet() > max) break
                            results += item
                        }
                    }
                }
            }
        }.awaitAll()
        results.toList()
    }
}
