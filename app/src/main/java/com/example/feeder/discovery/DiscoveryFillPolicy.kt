package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Pure-JVM multi-round fill orchestration.
 *
 * Computes per-source deficits (largest-remainder quotas), runs only short
 * sources concurrently with individual wall-clock deadlines, dedupes/stages
 * their yields, trims each source to its remaining quota, then repeats only
 * the still-missing deficits. A slow or failing source can never corrupt or
 * block the others. The returned commit is either complete (all quotas met) or
 * a bounded, balanced best-effort set; the worker commits each source
 * progressively via `onSourceResult`.
 */
object DiscoveryFillPolicy {

    const val DEFAULT_MAX_ROUNDS: Int = 3
    const val DEFAULT_MIN_COMMIT_ITEMS: Int = 60

    data class FillCommit(
        val itemsBySource: Map<String, List<FeedItem>> = emptyMap(),
        val items: List<FeedItem> = emptyList(),
        /** Full targets for every weighted source. */
        val targets: Map<String, Int> = emptyMap(),
        /** Still-missing slots after the fill deadline. */
        val deficits: Map<String, Int> = emptyMap(),
        val rounds: Int = 0,
        val complete: Boolean = false,
        val balancedPartial: Boolean = false,
        val committed: Boolean = false,
        val sourceResults: Map<String, List<FetchResult>> = emptyMap(),
        val elapsedMs: Long = 0L,
    )

    suspend fun fill(
        weights: Map<String, Double>,
        currentCounts: Map<String, Int>,
        totalTarget: Int = PoolQuotaPolicy.TOTAL,
        overallDeadlineMs: Long = FetchBudgetPolicy.HARD_DEADLINE_MS,
        perSourceDeadlineMs: Long? = null,
        maxRounds: Int = DEFAULT_MAX_ROUNDS,
        existingUrls: Set<String> = emptySet(),
        minCommitItems: Int = DEFAULT_MIN_COMMIT_ITEMS,
        /** Minimum remaining fill budget required to start a round beyond the first. */
        minRoundBudgetMs: Long = FetchBudgetPolicy.MIN_FETCH_BUDGET_MS,
        nowMs: () -> Long = { System.currentTimeMillis() },
        onRound: ((round: Int, deficits: Map<String, Int>) -> Unit)? = null,
        /** Called as soon as ONE source's result is accepted (progressive commit). */
        onSourceResult: (suspend (FetchResult) -> Unit)? = null,
        fetch: suspend (source: String, quota: Int, round: Int) -> FetchResult,
    ): FillCommit {
        val startMs = nowMs()
        val overallDeadlineAt = startMs + overallDeadlineMs.coerceAtLeast(1L)
        val targets = PoolQuotaPolicy.targets(weights, totalTarget)
        val activeSources = targets.filterValues { it > 0 }.keys.toList()

        val counts = LinkedHashMap<String, Int>()
        for (source in targets.keys) {
            counts[source] = (currentCounts[source] ?: 0).coerceAtLeast(0)
        }
        val stagedBySource = LinkedHashMap<String, MutableList<FeedItem>>()
        val sourceResults = LinkedHashMap<String, MutableList<FetchResult>>()
        val seenUrls = HashSet(existingUrls)
        var roundsRun = 0

        for (round in 1..maxRounds.coerceAtLeast(0)) {
            val deficits = PoolQuotaPolicy.deficits(counts, weights, totalTarget)
            val sourcesToRun = deficits.filterValues { it > 0 }.keys.toList()
            if (sourcesToRun.isEmpty()) break
            if (nowMs() >= overallDeadlineAt) break
            if (round > 1 &&
                FetchBudgetPolicy.remainingMs(overallDeadlineAt, nowMs()) <
                minRoundBudgetMs.coerceAtLeast(0L)
            ) {
                break
            }
            roundsRun = round
            onRound?.invoke(round, deficits)

            val roundNow = nowMs()
            val stateMutex = Mutex()
            coroutineScope {
                sourcesToRun.forEach { source ->
                    launch {
                        val deficit = deficits.getValue(source)
                        val sourceBudget = (perSourceDeadlineMs
                            ?: FetchBudgetPolicy.sourceDeadlineMs(source))
                            .coerceIn(100L, FetchBudgetPolicy.HARD_DEADLINE_MS)
                        val remainingOverall =
                            FetchBudgetPolicy.remainingMs(overallDeadlineAt, roundNow)
                        val result = if (remainingOverall <= 0L) {
                            FetchResult(
                                source = source,
                                requested = deficit,
                                error = "overall deadline exceeded",
                            )
                        } else {
                            val budget = minOf(sourceBudget, remainingOverall)
                            try {
                                withTimeoutOrNull(budget) {
                                    fetch(source, deficit, round)
                                } ?: FetchResult(
                                    source = source,
                                    requested = deficit,
                                    error = "source deadline exceeded",
                                )
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                FetchResult(
                                    source = source,
                                    requested = deficit,
                                    error = error.message ?: "fetch failed",
                                )
                            }
                        }
                        val accepted = stateMutex.withLock {
                            val sourceKey = result.source.uppercase()
                            val remainingSlot = PoolQuotaPolicy
                                .deficits(counts, weights, totalTarget)
                                .getOrDefault(sourceKey, 0)
                            val kept = ArrayList<FeedItem>()
                            var extraDeduped = 0
                            for (item in result.items) {
                                if (kept.size >= remainingSlot) break
                                if (item.pageUrl.isBlank()) continue
                                if (!seenUrls.add(item.pageUrl)) {
                                    extraDeduped++
                                    continue
                                }
                                kept += item
                            }
                            val acceptedResult = result.copy(
                                items = kept,
                                requested = if (result.requested == 0) remainingSlot else result.requested,
                                deduped = result.deduped + extraDeduped,
                            )
                            sourceResults.getOrPut(sourceKey) { ArrayList() } += acceptedResult
                            if (kept.isNotEmpty()) {
                                stagedBySource.getOrPut(sourceKey) { ArrayList() } += kept
                                counts[sourceKey] = (counts[sourceKey] ?: 0) + kept.size
                            }
                            acceptedResult
                        }
                        // Progressive commit hook: fired per healthy source as
                        // soon as its own result lands, never waiting for the
                        // slowest platform in the round.
                        onSourceResult?.invoke(accepted)
                    }
                }
            }
            if (PoolQuotaPolicy.isBalanced(counts, weights, totalTarget)) break
        }

        val finalDeficits = PoolQuotaPolicy.deficits(counts, weights, totalTarget)
        val complete = finalDeficits.values.all { it <= 0 }
        val itemsBySource = stagedBySource.mapValues { it.value.toList() }
        val totalStaged = itemsBySource.values.sumOf { it.size }
        val balancedPartial = !complete && isBalancedPartial(
            bytesBySource = itemsBySource.mapValues { it.value.size },
            weights = weights,
            total = totalStaged,
            minItems = minCommitItems,
        )
        return FillCommit(
            itemsBySource = itemsBySource,
            items = activeSources.flatMap { itemsBySource[it].orEmpty() },
            targets = targets,
            deficits = finalDeficits,
            rounds = roundsRun,
            complete = complete,
            balancedPartial = balancedPartial,
            committed = complete || balancedPartial,
            sourceResults = sourceResults.mapValues { it.value.toList() },
            elapsedMs = (nowMs() - startMs).coerceAtLeast(0L),
        )
    }

    /**
     * Best-effort commit check: enough candidates were staged, no source
     * exceeds its full target, and the sources that did deliver are within one
     * slot of their proportional share (normalized over the delivering
     * sources). This rejects a single-source 11-video partial while allowing a
     * usable balanced subset after a deadline.
     */
    fun isBalancedPartial(
        bytesBySource: Map<String, Int>,
        weights: Map<String, Double>,
        total: Int,
        minItems: Int = DEFAULT_MIN_COMMIT_ITEMS,
    ): Boolean {
        if (total < minItems || total <= 0) return false
        val delivering = bytesBySource.filterValues { it > 0 }
        if (delivering.isEmpty()) return false
        val fullTargets = PoolQuotaPolicy.targets(weights, PoolQuotaPolicy.TOTAL)
        for ((source, count) in delivering) {
            val target = fullTargets[source] ?: continue
            if (target <= 0) return false
            if (count > target) return false
        }
        val normalized = delivering.keys.associateWith { source ->
            val raw = weights[source] ?: 0.0
            if (raw.isFinite() && raw > 0.0) raw else 0.0
        }
        val sum = normalized.values.sum()
        if (sum <= 0.0) return false
        val expected = PoolQuotaPolicy.targets(
            normalized.mapValues { it.value / sum },
            total,
        )
        for ((source, count) in delivering) {
            val want = expected[source] ?: 0
            val low = floor(want.toDouble()).toInt() - 1
            val high = ceil(want.toDouble()).toInt() + 1
            if (count < low || count > high) return false
        }
        return true
    }
}
