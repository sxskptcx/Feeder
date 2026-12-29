package com.example.feeder.discovery

/**
 * Pure-JVM contract for X tweet resolution fallback order.
 *
 * Discovery search surfaces only yield tweet URLs. Every URL is validated by
 * media-capable resolvers in order: FxTwitter (primary) and vxTwitter (fast
 * hedge), then the undocumented X syndication endpoint. The official X oEmbed
 * endpoint is display/metadata validation only - it never supplies media URLs
 * or metrics and must never be required for a tweet to be considered valid.
 */
object XResolverPolicy {

    enum class Stage(val id: String, val label: String) {
        FX_TWITTER("fxtwitter", "FxTwitter"),
        VX_TWITTER("vxtwitter", "vxTwitter"),
        X_SYNDICATION("x-syndication", "X syndication"),
        X_OEMBED("x-oembed", "X oEmbed"),
    }

    /** Ordered fallback chain (primary -> metadata/display validation only). */
    val CHAIN: List<Stage> = listOf(
        Stage.FX_TWITTER,
        Stage.VX_TWITTER,
        Stage.X_SYNDICATION,
        Stage.X_OEMBED,
    )

    fun stageOrder(): List<Stage> = CHAIN

    /** True when a stage can yield playable media; oEmbed is display-only. */
    fun isResolveCapable(stage: Stage): Boolean = stage != Stage.X_OEMBED

    /** Official X oEmbed is display/metadata validation only. */
    fun isDisplayOnly(stage: Stage): Boolean = stage == Stage.X_OEMBED

    /** Minimum remaining resolver budget before paying for a slow yt-dlp fallback. */
    const val MIN_YTDLP_FALLBACK_MS: Long = 4_500L

    /** Minimum remaining budget for a lightweight vxTwitter HTTP fallback. */
    const val MIN_VX_FALLBACK_MS: Long = 1_200L

    data class StatusRef(
        val statusId: String,
        val handle: String,
        val canonicalUrl: String,
    )

    private val HOST_REGEX = Regex(
        """^(?:www\.|mobile\.|m\.)?(?:x|twitter)\.com$""",
        RegexOption.IGNORE_CASE,
    )
    private val HANDLE_REGEX = Regex("""^[A-Za-z0-9_]{1,15}$""")
    private val STATUS_ID_REGEX = Regex("""^\d{5,25}$""")
    private val RESERVED_FIRST_SEGMENTS = setOf(
        "i", "search", "hashtag", "intent", "home", "explore", "notifications",
        "messages", "settings", "compose", "login", "signup", "tos", "privacy",
    )

    /**
     * Normalizes x.com / twitter.com / mobile subdomain status links to one
     * canonical numeric status id + canonical x.com URL. Rejects non-status
     * paths (/i/, /search, /hashtag/, /intent/, bare profiles, extra path
     * segments such as quote/photo subroutes) and non-status query-only links.
     */
    fun parseStatusUrl(rawUrl: String): StatusRef? {
        val cleaned = rawUrl.trim().replace("&amp;", "&")
        if (cleaned.isEmpty()) return null
        val uri = runCatching { java.net.URI(cleaned) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase() ?: return null
        if (!HOST_REGEX.matches(host)) return null
        val segments = uri.rawPath.orEmpty()
            .split('/')
            .filter { it.isNotEmpty() }
        if (segments.size != 3) return null
        val handle = segments[0]
        val kind = segments[1]
        val id = segments[2]
        if (!kind.equals("status", ignoreCase = true)) return null
        if (handle.lowercase() in RESERVED_FIRST_SEGMENTS) return null
        if (!HANDLE_REGEX.matches(handle)) return null
        if (!STATUS_ID_REGEX.matches(id)) return null
        // Reject quote-only/link-wrapper params that do not point at the
        // canonical status itself.
        if (uri.rawQuery.orEmpty().lowercase().contains("quote")) return null
        return StatusRef(
            statusId = id,
            handle = handle,
            canonicalUrl = "https://x.com/$handle/status/$id",
        )
    }

    fun canonicalStatusUrl(tweetUrl: String): String? = parseStatusUrl(tweetUrl)?.canonicalUrl

    fun statusId(tweetUrl: String): String? = parseStatusUrl(tweetUrl)?.statusId

    fun tweetId(tweetUrl: String): String? = statusId(tweetUrl)

    /**
     * Deleted/private/not-found single posts are definitive per-ID outcomes:
     * skip/cache that ID only and never degrade the shared resolver/platform
     * circuit. Throttles and 5xx/timeouts remain genuine circuit signals.
     */
    fun affectsPlatformCircuit(status: Int): Boolean =
        status != 401 && status != 403 && status != 404 && status != 410

    fun negativeKindForStatus(status: Int): XStatusResolutionCache.NegativeKind? = when (status) {
        401, 403 -> XStatusResolutionCache.NegativeKind.PRIVATE
        404, 410 -> XStatusResolutionCache.NegativeKind.NOT_FOUND
        else -> null
    }

    /** True when the remaining X budget is large enough for slow yt-dlp work. */
    fun shouldFallbackToYtDlp(remainingBudgetMs: Long): Boolean =
        remainingBudgetMs >= MIN_YTDLP_FALLBACK_MS

    /** True when the remaining X budget is large enough for the fast vxTwitter fallback. */
    fun shouldTryVxFallback(remainingBudgetMs: Long): Boolean =
        remainingBudgetMs >= MIN_VX_FALLBACK_MS

    /**
     * Token formula used by X's syndication widget: React-style
     * `((id / 1e15) * PI).toString(36)` with zeros and dot stripped.
     */
    fun syndicationToken(tweetId: String): String {
        val id = tweetId.filter { it.isDigit() }.toDoubleOrNull() ?: return ""
        if (id <= 0.0) return ""
        val value = (id / 1e15) * Math.PI
        return shortestBase36(value).replace("0", "").replace(".", "")
    }

    private val BASE36 = "0123456789abcdefghijklmnopqrstuvwxyz"

    /**
     * JavaScript `Number.prototype.toString(36)` shortest-roundtrip form for
     * a positive double. Finds the fewest fractional base-36 digits whose
     * rounded value parses back to the exact same IEEE-754 double.
     */
    private fun shortestBase36(value: Double): String {
        val exact = java.math.BigDecimal(value)
        var integerPart = exact.toBigInteger()
        val fraction = exact - java.math.BigDecimal(integerPart)
        val thirtySix = java.math.BigDecimal(36)
        val thirtySixBig = java.math.BigInteger.valueOf(36)
        var power = java.math.BigDecimal.ONE
        for (digits in 1..25) {
            power = power.multiply(thirtySix)
            var scaled = fraction.multiply(power)
                .setScale(0, java.math.RoundingMode.HALF_UP)
                .toBigInteger()
            if (scaled >= power.toBigInteger()) {
                scaled = scaled.subtract(power.toBigInteger())
                integerPart = integerPart.add(java.math.BigInteger.ONE)
            }
            val integerText = integerPart.toString(36)
            val fractionChars = CharArray(digits) { '0' }
            var remaining = scaled
            for (index in 0 until digits) {
                val (quotient, remainder) = remaining.divideAndRemainder(thirtySixBig)
                fractionChars[digits - 1 - index] = BASE36[remainder.toInt()]
                remaining = quotient
            }
            val fractionText = String(fractionChars)
            var parsed = 0.0
            for (c in integerText) parsed = parsed * 36.0 + BASE36.indexOf(c)
            var place = 1.0 / 36.0
            for (c in fractionText) {
                parsed += BASE36.indexOf(c) * place
                place /= 36.0
            }
            if (java.lang.Double.doubleToLongBits(parsed) ==
                java.lang.Double.doubleToLongBits(value)
            ) {
                return "$integerText.$fractionText"
            }
        }
        return exact.toPlainString()
    }

    fun syndicationUrl(tweetUrl: String): String? {
        val id = tweetId(tweetUrl) ?: return null
        val token = syndicationToken(id)
        if (token.isEmpty()) return null
        return "https://cdn.syndication.twimg.com/tweet-result?id=$id&lang=en&token=$token"
    }

    fun oEmbedUrl(tweetUrl: String): String =
        "https://publish.x.com/oembed?url=" + tweetUrl.encodeQuery()
}
