package com.example.feeder.discovery

import kotlin.math.ceil

/**
 * Pool sizing compatibility constants for the discovery worker/UI. Live
 * quota math lives in [PoolQuotaPolicy].
 */
object DiscoveryPolicy {

    const val LOW_WATER_MARK = PoolQuotaPolicy.LOW_WATER_MARK
    const val HIGH_WATER_MARK = PoolQuotaPolicy.TOTAL
    const val BATCH_SIZE = PoolQuotaPolicy.TOTAL

    /**
     * Ceiling for unique videos staged from one query when a source is filling
     * a quota shortfall. When plenty of distinct queries exist the adaptive
     * staging gate still keeps the per-query cap at one for diversity.
     */
    const val MAX_VIDEOS_PER_QUERY = 12
}

/** Pure staging gates plus the quota-shortfall adaptive per-query cap. */
object DiscoveryStagingPolicy {

    /**
     * How many unique videos a single normalized query may contribute while
     * [remainingSlots] slots still need filling across [distinctQueries]
     * available query texts. Plenty of fresh queries keep the diverse 1:1
     * behavior; a single/small query pool fans out so the platform quota can
     * still fill instead of stopping at one card per query.
     */
    fun adaptivePerQueryCap(remainingSlots: Int, distinctQueries: Int): Int {
        if (remainingSlots <= 0) return 0
        val need = if (distinctQueries <= 0) {
            remainingSlots
        } else {
            ceil(remainingSlots.toDouble() / distinctQueries.toDouble()).toInt()
        }
        return need.coerceIn(1, DiscoveryPolicy.MAX_VIDEOS_PER_QUERY)
    }

    /**
     * Adaptive staging gate used by the worker fill loop. Unlike the legacy
     * [capOnePerQuery] diversity gate this tracks per-source query counts and
     * allows multiple unique URLs from the same query when a shortfall needs
     * them. URL uniqueness is still enforced strictly by the caller/fill loop.
     */
    fun capForFill(
        source: String,
        items: List<com.example.feeder.storage.FeedItem>,
        usedCounts: MutableMap<String, Int>,
        remainingSlots: Int,
    ): List<com.example.feeder.storage.FeedItem> {
        if (remainingSlots <= 0 || items.isEmpty()) return emptyList()
        if (source.equals("REDDIT", ignoreCase = true)) return items
        val keys = items.mapNotNull { item ->
            val raw = item.discoveryQuery.ifBlank { item.title }
            QueryHistoryCodec.normalizedKey(raw).takeIf { it.isNotEmpty() }
        }
        val cap = adaptivePerQueryCap(remainingSlots, keys.distinct().size)
        val out = ArrayList<com.example.feeder.storage.FeedItem>(minOf(items.size, remainingSlots))
        val seenUrls = HashSet<String>(out.size * 2)
        for (item in items) {
            if (out.size >= remainingSlots) break
            val url = item.pageUrl.trim()
            if (url.isEmpty() || !seenUrls.add(url)) continue
            val raw = item.discoveryQuery.ifBlank { item.title }
            val key = QueryHistoryCodec.normalizedKey(raw)
            if (key.isNotEmpty()) {
                val used = usedCounts[key] ?: 0
                if (used >= cap) continue
                usedCounts[key] = used + 1
            }
            out += item
        }
        return out
    }

    /**
     * Fair per-menu-item staging with adaptive per-query fan-out.
     *
     * Candidates are grouped per active menu item (plus a backfill bucket for
     * non-menu/unknown items). Within each item, candidates are round-robin
     * merged across their queries and shuffled, with the adaptive per-query cap
     * applied per item so one query cannot monopolize its item. Items are then
     * consumed in shuffled round-robin order: every active item gets a fair
     * share while healthy items automatically absorb any shortfall from items
     * that genuinely resolved fewer unique videos.
     */
    fun stageBalancedByMenuItem(
        source: String,
        items: List<com.example.feeder.storage.FeedItem>,
        remainingSlots: Int,
        menuItems: Collection<String>,
        menuItemOf: (com.example.feeder.storage.FeedItem) -> String,
        random: kotlin.random.Random = kotlin.random.Random.Default,
        preserveOrder: Boolean = false,
    ): List<com.example.feeder.storage.FeedItem> {
        if (remainingSlots <= 0 || items.isEmpty()) return emptyList()
        val uniqueItems = ArrayList<com.example.feeder.storage.FeedItem>(items.size)
        val seenUrls = HashSet<String>(items.size * 2)
        for (item in items) {
            val url = item.pageUrl.trim()
            if (url.isEmpty() || !seenUrls.add(url)) continue
            uniqueItems += item
        }
        if (uniqueItems.isEmpty()) return emptyList()
        val canonicalActive = LinkedHashMap<String, String>()
        for (label in menuItems) {
            val clean = label.trim()
            if (clean.isEmpty()) continue
            canonicalActive.putIfAbsent(clean.lowercase(), clean)
        }
        val activeNorm = canonicalActive.keys.toList()
        val buckets = LinkedHashMap<String, MutableList<com.example.feeder.storage.FeedItem>>()
        val otherBucket = ArrayList<com.example.feeder.storage.FeedItem>()
        for (item in uniqueItems) {
            val rawMenu = menuItemOf(item).trim()
            val norm = rawMenu.lowercase()
            val key = when {
                norm.isNotEmpty() && norm in canonicalActive ->
                    "m:${canonicalActive.getValue(norm).lowercase()}"
                rawMenu.isNotEmpty() && activeNorm.isEmpty() -> "m:$norm"
                else -> OTHER_BUCKET
            }
            if (key == OTHER_BUCKET) otherBucket += item
            else buckets.getOrPut(key) { ArrayList() } += item
        }
        fun queryQueue(
            bucket: List<com.example.feeder.storage.FeedItem>,
            slots: Int,
        ): ArrayDeque<com.example.feeder.storage.FeedItem> {
            if (bucket.isEmpty() || slots <= 0) return ArrayDeque()
            val byQuery = LinkedHashMap<String, MutableList<com.example.feeder.storage.FeedItem>>()
            for (item in bucket) {
                val key = QueryHistoryCodec.normalizedKey(
                    item.discoveryQuery.ifBlank { item.title },
                ).ifEmpty { "_" }
                byQuery.getOrPut(key) { ArrayList() } += item
            }
            val queryKeys = byQuery.keys.toList()
            val cap = adaptivePerQueryCap(slots, queryKeys.size)
            val lists = LinkedHashMap<String, List<com.example.feeder.storage.FeedItem>>()
            for ((key, raw) in byQuery) {
                lists[key] = if (preserveOrder) raw.take(cap) else raw.shuffled(random).take(cap)
            }
            val order = if (preserveOrder) queryKeys else queryKeys.shuffled(random)
            val merged = com.example.feeder.discovery.MenuBalancePolicy.interleave(
                lists,
                order,
                slots,
            )
            return ArrayDeque(merged)
        }
        val activeKeys = if (preserveOrder) {
            buckets.keys.toList()
        } else {
            buckets.keys.toList().shuffled(random)
        }
        val queues = ArrayList<ArrayDeque<com.example.feeder.storage.FeedItem>>()
        for (key in activeKeys) {
            val raw = buckets.getValue(key)
            // Give each item a generous local cap so a healthy item can
            // backfill after shorter items exhaust.
            val queue = queryQueue(raw, remainingSlots.coerceAtLeast(1))
            if (queue.isNotEmpty()) queues += queue
        }
        val out = ArrayList<com.example.feeder.storage.FeedItem>(remainingSlots)
        val emittedUrls = HashSet<String>(seenUrls.size)
        fun drainRoundRobin(roundQueues: List<ArrayDeque<com.example.feeder.storage.FeedItem>>) {
            while (out.size < remainingSlots) {
                var progressed = false
                for (queue in roundQueues) {
                    if (out.size >= remainingSlots) break
                    if (queue.isEmpty()) continue
                    val item = queue.removeFirst()
                    if (emittedUrls.add(item.pageUrl)) {
                        out += item
                        progressed = true
                    }
                }
                if (!progressed) break
            }
        }
        drainRoundRobin(queues)
        if (out.size < remainingSlots && otherBucket.isNotEmpty()) {
            val otherQueue = queryQueue(otherBucket, remainingSlots - out.size)
            val remaining = remainingSlots - out.size
            val refill = ArrayList<com.example.feeder.storage.FeedItem>(remaining)
            while (refill.size < remaining && otherQueue.isNotEmpty()) {
                val item = otherQueue.removeFirst()
                if (emittedUrls.add(item.pageUrl)) refill += item
            }
            out += refill
        }
        return out
    }

    /**
     * Worker entry point: balance the full hard-blocked-filtered candidate pool
     * per menu item, then use prioritized/fresh candidates first and recycle
     * non-prioritized stale candidates oldest-first only for remaining deficit.
     */
    fun stageBalancedSelection(
        source: String,
        items: List<com.example.feeder.storage.FeedItem>,
        remainingSlots: Int,
        menuItems: Collection<String>,
        menuItemOf: (com.example.feeder.storage.FeedItem) -> String,
        hardBlocked: Set<String>,
        staleEligible: Map<String, Long>,
        random: kotlin.random.Random = kotlin.random.Random.Default,
    ): List<com.example.feeder.storage.FeedItem> {
        if (remainingSlots <= 0 || items.isEmpty()) return emptyList()
        val partition = SeenUrlGate.partitionForStaging(
            items = items,
            hardBlocked = hardBlocked,
            staleEligible = staleEligible,
        )
        val primary = stageBalancedByMenuItem(
            source = source,
            items = partition.primary,
            remainingSlots = remainingSlots,
            menuItems = menuItems,
            menuItemOf = menuItemOf,
            random = random,
        )
        val deficit = remainingSlots - primary.size
        if (deficit <= 0 || partition.staleFallback.isEmpty()) return primary
        val used = primary.mapTo(HashSet()) { it.pageUrl }
        val orderedStale = partition.staleFallback
            .filter { it.pageUrl !in used }
            .sortedBy { staleEligible[it.pageUrl] ?: Long.MAX_VALUE }
        val stale = stageBalancedByMenuItem(
            source = source,
            items = orderedStale,
            remainingSlots = deficit,
            menuItems = menuItems,
            menuItemOf = menuItemOf,
            random = random,
            preserveOrder = true,
        )
        return primary + stale
    }

    private const val OTHER_BUCKET = "__other__"

    /** Legacy pure diversity gate: at most one staged card per normalized query key (non-Reddit). */
    fun capOnePerQuery(
        source: String,
        items: List<com.example.feeder.storage.FeedItem>,
        usedKeys: MutableSet<String>,
    ): List<com.example.feeder.storage.FeedItem> {
        if (source.equals("REDDIT", ignoreCase = true)) return items
        val out = ArrayList<com.example.feeder.storage.FeedItem>(items.size)
        for (item in items) {
            val raw = item.discoveryQuery.ifBlank { item.title }
            val key = QueryHistoryCodec.normalizedKey(raw)
            if (key.isNotEmpty() && !usedKeys.add(key)) continue
            out += item
        }
        return out
    }
}
