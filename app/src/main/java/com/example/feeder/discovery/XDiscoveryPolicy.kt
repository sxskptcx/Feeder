package com.example.feeder.discovery

/**
 * Query formulation, budgets, and endpoint routing for strictly query-only X
 * discovery (Bing News primary + Yahoo Video backup -> FxTwitter validation).
 * Pure JVM and deterministic.
 */
object XDiscoveryPolicy {

    const val BING_MAX_QUERIES: Int = 12
    const val BING_MAX_PAGES: Int = 3
    const val YAHOO_MAX_QUERIES: Int = 6
    val BING_PAGE_FIRSTS: List<Int> = listOf(1, 11, 21)
    val YAHOO_PAGE_OFFSETS: List<Int> = listOf(1, 31, 61)

    const val FX_MIN_RESOLVES: Int = 32
    const val FX_MAX_RESOLVES: Int = 120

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

    /**
     * Sends the full coherent query text (never stop-word stripped or cut to a
     * fixed word count) so multi-word suffixes such as `before and after`,
     * `slow motion` and `street tour` reach the wire intact.
     */
    fun queryVariants(queries: List<String>, maxVariants: Int = BING_MAX_QUERIES): List<String> {
        val out = LinkedHashSet<String>()
        for (raw in queries) {
            val clean = raw.trim().replace(Regex("\\s+"), " ")
            if (clean.isNotBlank() && isSearchableQuery(clean)) out += clean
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
        // Live Fold 6 probe: "x.com <q>" yielded 0-3 tweet URLs per query while
        // "site:x.com <q> video" yielded ~60/page. Keep video intent sharp.
        append(("site:x.com ${videoIntentQuery(query)}").encodeQuery())
        if (offset > 1) append("&b=").append(offset)
        if (vl.isNotBlank()) append("&vl=").append(vl)
    }

    fun fxTwitterV2StatusUrl(tweetUrl: String): String {
        val id = Regex("""/status/(\d{5,25})""").find(tweetUrl)?.groupValues?.get(1)
        return if (id != null) {
            "https://api.fxtwitter.com/2/status/$id"
        } else {
            tweetUrl.replaceFirst("https://x.com/", "https://api.fxtwitter.com/")
        }
    }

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
