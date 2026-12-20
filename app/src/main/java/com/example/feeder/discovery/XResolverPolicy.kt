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

    private val STATUS_ID_REGEX = Regex(
        """https?://(?:www\.|mobile\.)?(?:x|twitter)\.com/[A-Za-z0-9_]{1,15}/status/(\d{5,25})""",
        RegexOption.IGNORE_CASE,
    )

    fun tweetId(tweetUrl: String): String? =
        STATUS_ID_REGEX.find(tweetUrl)?.groupValues?.get(1)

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
