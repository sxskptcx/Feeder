package com.example.feeder.discovery

/**
 * Query formulation, budgets, and endpoint routing for strictly query-only X
 * discovery (Bing News primary + Yahoo Video backup -> FxTwitter validation).
 * Pure JVM and deterministic.
 */
object XDiscoveryPolicy {

    const val BING_MAX_QUERIES: Int = 12
    const val BING_MAX_PAGES: Int = 2
    const val YAHOO_MAX_QUERIES: Int = 4

    const val FX_MIN_RESOLVES: Int = 24
    const val FX_MAX_RESOLVES: Int = 90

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
        val words = query.trim().split(Regex("[^\\p{L}\\p{N}']+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (words.isEmpty()) return ""
        val content = words.filter { it.lowercase() !in GRAMMAR_STOP_WORDS }
        val chosen = (content.ifEmpty { words }).take(maxWords.coerceAtLeast(1))
        return chosen.joinToString(" ")
    }

    /** Clean keyword variants (preserving bare queries first). */
    fun queryVariants(queries: List<String>, maxVariants: Int = BING_MAX_QUERIES): List<String> {
        val out = LinkedHashSet<String>()
        for (raw in queries) {
            val compact = compactQuery(raw, 4)
            if (compact.isNotBlank() && isSearchableQuery(compact)) out += compact
            if (out.size >= maxVariants) break
        }
        return out.take(maxVariants)
    }

    fun fxResolveBudget(limit: Int): Int =
        (limit.coerceAtLeast(1) * 5).coerceIn(FX_MIN_RESOLVES, FX_MAX_RESOLVES)

    fun videoIntentQuery(query: String): String {
        val trimmed = query.trim()
        return if (trimmed.isEmpty() || VIDEO_INTENT.containsMatchIn(trimmed)) trimmed else "$trimmed video"
    }

    fun bingNewsUrl(query: String, first: Int): String =
        "https://www.bing.com/news/search?q=" +
            ("site:x.com ${videoIntentQuery(query)}").encodeQuery() +
            "&first=${first.coerceAtLeast(1)}&setlang=en-US&cc=US&mkt=en-US"

    fun yahooVideoUrl(query: String): String =
        "https://video.search.yahoo.com/search/video?p=" +
            ("x.com $query").encodeQuery()

    fun vxTwitterApiUrl(tweetUrl: String): String =
        tweetUrl.replaceFirst("https://x.com/", "https://api.vxtwitter.com/")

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
