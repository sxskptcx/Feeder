package com.example.feeder.discovery

/**
 * Capacity, query-formulation and endpoint-routing policy for query-only X
 * discovery. Pure JVM and deterministic.
 *
 * X has no public search: each query is sent to search-engine surfaces, found
 * tweet URLs are validated through FxTwitter, and only real video tweets are
 * returned. These budgets size one run so it can actually fill X's ~20/100
 * share instead of capping at a handful of tweets.
 */
object XDiscoveryPolicy {

    /** Search-engine query slices per surface (the routed X slice has ~20). */
    const val GOOGLE_NEWS_MAX_QUERIES: Int = 4
    const val GOOGLE_NEWS_LINKS_PER_QUERY: Int = 20
    const val GOOGLE_NEWS_DECODE_BATCH: Int = 20
    const val GOOGLE_NEWS_MIN_DECODES: Int = 24
    const val GOOGLE_NEWS_MAX_DECODES: Int = 80

    const val BING_MAX_QUERIES: Int = 6
    const val BING_MAX_PAGES: Int = 4
    const val BRAVE_MAX_QUERIES: Int = 3
    const val DDG_MAX_QUERIES: Int = 2

    const val FX_MIN_RESOLVES: Int = 40
    const val FX_MAX_RESOLVES: Int = 120

    private val VIDEO_INTENT = Regex(
        """\b(video|videos|clip|clips|short|shorts|documentary|documentaries|trailer|compilation|highlights|episode|film|movie|reel|reels)\b""",
        RegexOption.IGNORE_CASE,
    )

    /** Searchable, trimmed, deduped queries from the routed slice. */
    fun searchableQueries(queries: List<String>): List<String> =
        queries.asSequence()
            .map { it.trim() }
            .filter { isSearchableQuery(it) }
            .distinct()
            .toList()

    /**
     * Enough Google News article decodes to expect the requested video count
     * (measured ~25% video hit rate for plain queries, better with intent).
     */
    fun googleDecodeBudget(limit: Int): Int =
        (limit.coerceAtLeast(1) * 4).coerceIn(
            GOOGLE_NEWS_MIN_DECODES,
            GOOGLE_NEWS_MAX_DECODES,
        )

    /** Enough FxTwitter validations for the requested target. */
    fun fxResolveBudget(limit: Int): Int =
        (limit.coerceAtLeast(1) * 6).coerceIn(FX_MIN_RESOLVES, FX_MAX_RESOLVES)

    /**
     * Adds a video-intent word only when the query does not already carry
     * one: search engines index video posts far more densely for `... video`.
     */
    fun videoIntentQuery(query: String): String {
        val trimmed = query.trim()
        return if (trimmed.isEmpty() || VIDEO_INTENT.containsMatchIn(trimmed)) trimmed else "$trimmed video"
    }

    fun googleNewsRssUrl(query: String): String =
        "https://news.google.com/rss/search?q=" + ("site:x.com $query").encodeQuery() +
            "&hl=en-US&gl=US&ceid=US:en"

    fun bingNewsUrl(query: String, first: Int): String =
        "https://www.bing.com/news/search?q=" +
            ("site:x.com ${videoIntentQuery(query)}").encodeQuery() +
            "&first=${first.coerceAtLeast(1)}&setlang=en-US&cc=US&mkt=en-US"

    /**
     * One run's engine order: the budget-chosen primary endpoint first, then
     * the other search endpoints that are ready now (no cooling/disabled one
     * is ever touched). Unknown ids are ignored.
     */
    fun engineOrder(primary: String?, ready: Set<String>): List<String> {
        val usable = EndpointBudgetPolicy.X_SEARCH_ENDPOINTS.filter { it in ready }
        if (usable.isEmpty()) return emptyList()
        val ordered = ArrayList<String>(usable.size)
        if (primary != null && primary in usable) ordered += primary
        for (id in usable) {
            if (id !in ordered) ordered += id
        }
        return ordered
    }
}
