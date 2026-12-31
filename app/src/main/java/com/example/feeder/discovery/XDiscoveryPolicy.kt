package com.example.feeder.discovery

/**
 * Query formulation, budgets, and endpoint routing for strictly query-only X
 * discovery (Bing News primary + Yahoo Video backup -> FxTwitter validation).
 * Pure JVM and deterministic.
 */
object XDiscoveryPolicy {

    // Slice 6.6: trim low-yield search fan-out. Live probes show one Yahoo
    // Video page already returns ~60 canonical status URLs, so fewer queries /
    // pages keep the X slice inside its bounded wall budget.
    const val BING_MAX_QUERIES: Int = 13
    const val BING_MAX_PAGES: Int = 2
    const val YAHOO_MAX_QUERIES: Int = 13
    val BING_PAGE_FIRSTS: List<Int> = listOf(1, 11)
    val YAHOO_PAGE_OFFSETS: List<Int> = listOf(1, 31)

    // Resolution attempts are tied to the requested slot count instead of a
    // fixed 120-candidate fan-out (asked=25 -> max 63 attempts, not 120).
    const val FX_MIN_RESOLVES: Int = 16
    const val FX_MAX_RESOLVES: Int = 64
    const val FX_RESOLVE_HEADROOM_MULTIPLIER: Double = 2.5

    /** Search-engine scraping stops early; resolution uses the rest of the slice. */
    const val SEARCH_WINDOW_MS: Long = 5_000L

    /** Bounded per-query resolve allocations while filling the X shortfall. */
    const val MIN_RESOLVE_ATTEMPTS_PER_QUERY: Int = 5
    const val MAX_RESOLVE_ATTEMPTS_PER_QUERY: Int = 16

    /**
     * Spread the global resolve budget across distinct queries without
     * starving small query slices or allowing one query to consume it all.
     */
    fun perQueryResolveCap(totalResolves: Int, queryCount: Int): Int {
        if (totalResolves <= 0) return 0
        val queries = queryCount.coerceAtLeast(1)
        val even = kotlin.math.ceil(totalResolves.toDouble() / queries).toInt()
        return even.coerceIn(MIN_RESOLVE_ATTEMPTS_PER_QUERY, MAX_RESOLVE_ATTEMPTS_PER_QUERY)
    }

    /** Min remaining budget for a resolution start (Fx timeout reservation is stricter). */
    const val MIN_RESOLVE_BUDGET_MS: Long = 1_000L

    data class LatencyHistogram(
        val count: Int = 0,
        val minMs: Long = 0L,
        val p50Ms: Long = 0L,
        val p95Ms: Long = 0L,
        val maxMs: Long = 0L,
    ) {
        fun format(): String =
            if (count <= 0) "n0/-/-/-/-" else "$count/$minMs/$p50Ms/$p95Ms/$maxMs"

        companion object {
            fun from(samples: Collection<Long>): LatencyHistogram {
                if (samples.isEmpty()) return LatencyHistogram()
                val sorted = samples.sorted()
                fun percentile(p: Double): Long {
                    val idx = ((sorted.size - 1) * p).toInt().coerceIn(0, sorted.lastIndex)
                    return sorted[idx].coerceAtLeast(0L)
                }
                return LatencyHistogram(
                    count = sorted.size,
                    minMs = sorted.first().coerceAtLeast(0L),
                    p50Ms = percentile(0.50),
                    p95Ms = percentile(0.95),
                    maxMs = sorted.last().coerceAtLeast(0L),
                )
            }
        }
    }

    data class ResolveAllocation(
        val take: Int = 0,
        val allocatedTotal: Int = 0,
        val surfaceSpent: Int = 0,
    )

    /**
     * Allocates fresh resolve slots under the global max-resolve cap and the
     * per-surface cap. The global cap is authoritative; per-surface caps are
     * rounded so `surfaces * perSurfaceCap >= maxResolves` for even/odd caps
     * and can never sum-drop already-allocated work.
     */
    fun allocateResolveSlots(
        freshCount: Int,
        limit: Int,
        currentItems: Int,
        allocationsUsed: Int,
        surfaceSpent: Int,
        surfaceCount: Int,
        maxResolves: Int,
    ): ResolveAllocation {
        if (freshCount <= 0) return ResolveAllocation(0, allocationsUsed, surfaceSpent)
        val remainingNeed = (limit - currentItems).coerceAtLeast(0)
        if (remainingNeed <= 0 || maxResolves <= 0) {
            return ResolveAllocation(0, allocationsUsed, surfaceSpent)
        }
        val used = allocationsUsed.coerceAtLeast(0)
        val maxTotal = minOf(
            maxResolves,
            used + fxResolveCapForRemaining(remainingNeed),
        )
        val totalBudget = (maxTotal - used).coerceAtLeast(0)
        val surfaces = surfaceCount.coerceAtLeast(1)
        val perSurfaceCap = ((maxResolves + surfaces - 1) / surfaces).coerceAtLeast(1)
        val surfaceBudget = (perSurfaceCap - surfaceSpent.coerceAtLeast(0)).coerceAtLeast(0)
        val take = minOf(freshCount.coerceAtLeast(0), totalBudget, surfaceBudget)
        return ResolveAllocation(
            take = take,
            allocatedTotal = used + take,
            surfaceSpent = surfaceSpent.coerceAtLeast(0) + take,
        )
    }

    /**
     * `resolveImpossible` must never consider total allocations == maxResolves:
     * slots already allocated by a surface still have to run (the old
     * `allocations >= maxResolves` check with even per-surface caps dropped
     * queued attempts). Only a real circuit break stops queued work.
     */
    fun isResolveImpossible(
        throttled: Boolean,
        deadlineReached: Boolean,
        resolverRequests: Int,
        resolverOk: Int,
        resolverErrors: Int,
    ): Boolean =
        throttled || deadlineReached ||
            (resolverRequests >= 6 && resolverOk == 0 && resolverErrors >= 6)

    /**
     * Compact per-run X telemetry line (slice 6.6). `yieldPct` is fresh video
     * resolves / fresh resolve attempts (cached positives are reported
     * separately in `cachedPos`).
     */
    data class PhaseTelemetry(
        val asked: Int = 0,
        val urlsFound: Int = 0,
        val deduped: Int = 0,
        val filteredSeen: Int = 0,
        val cachedNeg: Int = 0,
        val cachedPos: Int = 0,
        val resolveAttempted: Int = 0,
        val resolvedVideo: Int = 0,
        val nonVideoSkipped: Int = 0,
        val notFound: Int = 0,
        val fxTimeout: Int = 0,
        val vxFallback: Int = 0,
        val ytdlpFallback: Int = 0,
        val elapsedMs: Long = 0L,
        val fxLatency: LatencyHistogram = LatencyHistogram(),
        val vxLatency: LatencyHistogram = LatencyHistogram(),
        val searchLatency: LatencyHistogram = LatencyHistogram(),
        val hedgeStarts: Int = 0,
        val hedgeVxWins: Int = 0,
        val fxWins: Int = 0,
        /** Per-surface produced item counts (BING / YAHOO yield split). */
        val surfaceItems: Map<String, Int> = emptyMap(),
    ) {
        val yieldPct: Double
            get() = if (resolveAttempted <= 0) 0.0
            else resolvedVideo.coerceAtLeast(0) * 100.0 / resolveAttempted

        fun format(): String {
            val yieldText = String.format(java.util.Locale.US, "%.1f", yieldPct)
            return "x phase: asked=$asked urlsFound=$urlsFound deduped=$deduped " +
                "filteredSeen=$filteredSeen cachedNeg=$cachedNeg cachedPos=$cachedPos " +
                "resolveAttempted=$resolveAttempted resolvedVideo=$resolvedVideo " +
                "nonVideoSkipped=$nonVideoSkipped notFound=$notFound fxTimeout=$fxTimeout " +
                "vxFallback=$vxFallback ytdlpFallback=$ytdlpFallback elapsedMs=$elapsedMs " +
                "yieldPct=$yieldText hedgeStarts=$hedgeStarts hedgeVxWins=$hedgeVxWins " +
                "fxWins=$fxWins fxLatencyMs=${fxLatency.format()} " +
                "vxLatencyMs=${vxLatency.format()} searchLatencyMs=${searchLatency.format()}" +
                if (surfaceItems.isEmpty()) {
                    ""
                } else {
                    " surfaceItems=" + surfaceItems.entries.joinToString(",") { "${it.key}=${it.value}" }
                }
        }
    }

    private val VIDEO_INTENT = Regex(
        """\b(video|videos|clip|clips|short|shorts|documentary|trailer|compilation|highlights|episode|film|movie|reel|reels)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val GRAMMAR_STOP_WORDS = setOf(
        "a", "an", "the", "and", "or", "how", "to", "for", "with", "without",
        "no", "of", "in", "on", "at", "from", "your", "my", "is", "are",
        "this", "that", "into", "about", "by", "as", "it", "its",
    )

    fun compactQuery(query: String, maxWords: Int = 4): String {
        val words = com.example.feeder.graph.EntityTextPolicy.tokenList(query.trim(), allowApostrophe = true)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (words.isEmpty()) return ""
        val content = words.filter { it.lowercase() !in GRAMMAR_STOP_WORDS }
        val chosen = (content.ifEmpty { words }).take(maxWords.coerceAtLeast(1))
        return chosen.joinToString(" ")
    }

    /**
     * Sends the full coherent query text (never stop-word stripped or cut to a
     * fixed word count) so multi-word suffixes such as `before and after`,
     * `slow motion` and `street tour` reach the wire intact.
     */
    fun queryVariants(queries: List<String>, maxVariants: Int = BING_MAX_QUERIES): List<String> {
        val out = LinkedHashSet<String>()
        for (raw in queries) {
            val clean = com.example.feeder.graph.EntityTextPolicy.collapseWhitespace(raw.trim())
            if (clean.isNotBlank() && isSearchableQuery(clean)) out += clean
            if (out.size >= maxVariants) break
        }
        return out.take(maxVariants)
    }

    /** One successful resolve per query per independent search surface. */
    fun resolutionQueryKey(surface: String, query: String): String =
        "${surface.trim().lowercase()}:${query.trim().lowercase()}"

    fun fxResolveBudget(limit: Int): Int =
        kotlin.math.ceil(limit.coerceAtLeast(1) * FX_RESOLVE_HEADROOM_MULTIPLIER)
            .toInt()
            .coerceIn(FX_MIN_RESOLVES, FX_MAX_RESOLVES)

    /** Dynamic headroom for the remaining unfilled slots. */
    fun fxResolveCapForRemaining(remainingNeed: Int): Int =
        if (remainingNeed <= 0) 0
        else kotlin.math.ceil(remainingNeed * FX_RESOLVE_HEADROOM_MULTIPLIER).toInt()

    fun videoIntentQuery(query: String): String {
        val trimmed = query.trim()
        return if (trimmed.isEmpty() || VIDEO_INTENT.containsMatchIn(trimmed)) trimmed else "$trimmed video"
    }

    fun bingNewsUrl(
        query: String,
        first: Int,
        mkt: String = "en-US",
        cc: String = "US",
    ): String {
        val safeMkt = mkt.ifBlank { "en-US" }
        val safeCc = cc.ifBlank { "US" }
        return "https://www.bing.com/news/search?q=" +
            ("site:x.com ${videoIntentQuery(query)}").encodeQuery() +
            "&first=${first.coerceAtLeast(1)}&setlang=$safeMkt&cc=$safeCc&mkt=$safeMkt"
    }

    fun yahooVideoUrl(
        query: String,
        offset: Int = 1,
        vl: String = "",
    ): String = buildString {
        append("https://video.search.yahoo.com/search/video?p=")
        // Live probe: "x.com <q>" yielded 0-3 tweet URLs per query while
        // "site:x.com <q> video" yielded ~60/page. Keep video intent sharp.
        append(("site:x.com ${videoIntentQuery(query)}").encodeQuery())
        if (offset > 1) append("&b=").append(offset)
        if (vl.isNotBlank()) append("&vl=").append(vl)
    }

    fun fxTwitterV2StatusUrl(tweetUrl: String): String {
        val id = XResolverPolicy.statusId(tweetUrl)
        return if (id != null) {
            "https://api.fxtwitter.com/2/status/$id"
        } else {
            tweetUrl.replaceFirst("https://x.com/", "https://api.fxtwitter.com/")
        }
    }

    fun vxTwitterApiUrl(tweetUrl: String): String {
        val ref = XResolverPolicy.parseStatusUrl(tweetUrl)
        return if (ref != null) {
            "https://api.vxtwitter.com/${ref.handle}/status/${ref.statusId}"
        } else {
            tweetUrl.replaceFirst("https://x.com/", "https://api.vxtwitter.com/")
        }
    }

    fun vxTwitterStatusUrl(statusId: String): String =
        "https://api.vxtwitter.com/status/$statusId"


    data class CandidateBatch(
        val fresh: List<XResolverPolicy.StatusRef> = emptyList(),
        val deduped: Int = 0,
        val filteredSeen: Int = 0,
        val rejectedNonStatus: Int = 0,
    )

    /**
     * Canonicalizes + dedupes + pre-filters candidate URLs before ANY network
     * resolve: non-status paths are rejected, duplicate numeric status ids are
     * collapsed across queries/surfaces within the run, and already
     * seen/played/rejected ids are dropped.
     */
    fun prefilterStatusUrls(
        urls: Collection<String>,
        excludedStatusIds: Set<String> = emptySet(),
        excludedUrls: Set<String> = emptySet(),
        seenStatusIds: MutableSet<String>,
    ): CandidateBatch {
        val fresh = ArrayList<XResolverPolicy.StatusRef>()
        var deduped = 0
        var filteredSeen = 0
        var rejectedNonStatus = 0
        for (raw in urls) {
            val ref = XResolverPolicy.parseStatusUrl(raw)
            if (ref == null) {
                rejectedNonStatus++
                continue
            }
            if (!seenStatusIds.add(ref.statusId)) {
                deduped++
                continue
            }
            if (ref.statusId in excludedStatusIds ||
                ref.canonicalUrl in excludedUrls ||
                raw in excludedUrls
            ) {
                filteredSeen++
                continue
            }
            fresh += ref
        }
        return CandidateBatch(
            fresh = fresh,
            deduped = deduped,
            filteredSeen = filteredSeen,
            rejectedNonStatus = rejectedNonStatus,
        )
    }

    private val SEARCH_CHALLENGE_MARKERS = listOf(
        "captcha",
        "unusual traffic",
        "verify you are human",
        "are you a robot",
    )

    /** True when a 200 search response is really a captcha/challenge wall. */
    fun isSearchChallengePage(html: String): Boolean {
        if (html.isEmpty()) return false
        val lower = html.lowercase()
        return SEARCH_CHALLENGE_MARKERS.any { lower.contains(it) }
    }

    fun engineOrder(
        primary: String?,
        ready: Set<String>,
        yieldScores: Map<String, Double> = emptyMap(),
    ): List<String> {
        val usable = EndpointBudgetPolicy.X_SEARCH_ENDPOINTS.filter { it in ready }
        if (usable.isEmpty()) return emptyList()
        val ordered = ArrayList<String>(usable.size)
        if (primary != null && primary in usable) ordered += primary
        for (id in usable) {
            if (id !in ordered) ordered += id
        }
        return SurfaceYieldPolicy.order(ordered, yieldScores)
    }
}
