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

    const val BING_MAX_QUERIES: Int = 24
    const val BING_MAX_PAGES: Int = 3
    const val BRAVE_MAX_QUERIES: Int = 3
    const val DDG_MAX_QUERIES: Int = 2

    const val FX_MIN_RESOLVES: Int = 60
    const val FX_MAX_RESOLVES: Int = 360

    private val VIDEO_INTENT = Regex(
        """\b(video|videos|clip|clips|short|shorts|documentary|documentaries|trailer|compilation|highlights|episode|film|movie|reel|reels)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val GRAMMAR_STOP_WORDS = setOf(
        "a", "an", "the", "and", "or", "how", "to", "for", "with", "without",
        "no", "of", "in", "on", "at", "from", "your", "my", "is", "are",
        "this", "that", "in", "into", "about", "by", "as", "it", "its",
        "moments", "highlights", "clips", "shorts", "quick",
    )

    /**
     * Compacts long natural-language fallback queries into a keyword search
     * phrase search engines actually answer (max 5 content words).
     */
    fun compactQuery(query: String, maxWords: Int = 5): String {
        val words = query.trim().split(Regex("[^\\p{L}\\p{N}']+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (words.isEmpty()) return ""
        val content = words.filter { it.lowercase() !in GRAMMAR_STOP_WORDS }
        val chosen = (content.ifEmpty { words }).take(maxWords.coerceAtLeast(1))
        return chosen.joinToString(" ")
    }

    /**
     * Broadens each query with a short 2-keyword variant so news/web indexes
     * return more literal x.com status links per run (the resolver then filters
     * to real video tweets). Variants preserve the query's reason/menu share.
     */
    fun queryVariants(queries: List<String>, maxVariants: Int = BING_MAX_QUERIES): List<String> {
        val out = LinkedHashSet<String>()
        for (raw in queries) {
            val compact = compactQuery(raw, 5)
            if (compact.isNotBlank() && isSearchableQuery(compact)) out += compact
            val short = compactQuery(raw, 2)
            if (short.isNotBlank() && short.lowercase() != compact.lowercase() &&
                isSearchableQuery(short)
            ) {
                out += short
            }
            if (out.size >= maxVariants) break
        }
        return out.take(maxVariants)
    }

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

    /** Enough FxTwitter/vxTwitter validations for the requested target. */
    fun fxResolveBudget(limit: Int): Int =
        (limit.coerceAtLeast(1) * 8).coerceIn(FX_MIN_RESOLVES, FX_MAX_RESOLVES)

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

    /** vxTwitter fallback API URL for a normalized x.com status URL. */
    fun vxTwitterApiUrl(tweetUrl: String): String =
        tweetUrl.replaceFirst("https://x.com/", "https://api.vxtwitter.com/")

    /**
     * Attributes decoded Google News destinations to their originating query.
     * Response entries preserve request order; when counts match it is 1:1,
     * otherwise queries are cycled in request order instead of blaming the
     * first query for the whole batch.
     */
    fun attributeGoogleNewsUrls(
        decodedUrls: List<String>,
        articleQueries: List<String>,
    ): List<Pair<String, String>> {
        val urls = decodedUrls.map { it.trim() }.filter { it.isNotEmpty() }
        if (urls.isEmpty() || articleQueries.isEmpty()) return emptyList()
        return if (urls.size == articleQueries.size) {
            urls.zip(articleQueries)
        } else {
            urls.mapIndexed { index, url -> url to articleQueries[index % articleQueries.size] }
        }
    }

    /**
     * One run's engine order: the ready search surfaces, preferring measured
     * yield when stats exist; otherwise the budget-chosen primary first then
     * the default surface order. No cooling/disabled surface is ever touched
     * and unknown ids are ignored.
     */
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

    /**
     * Measured-yield score for one surface from persisted stats. Exposed so
     * callers and tests share the exact same smoothing rule.
     */
    fun yieldScore(entry: SurfaceYieldEntry?): Double = SurfaceYieldPolicy.score(entry)
}
