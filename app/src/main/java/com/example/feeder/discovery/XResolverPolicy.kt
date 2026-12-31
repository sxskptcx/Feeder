package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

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
    const val MIN_VX_FALLBACK_MS: Long = 800L

    /** Parallel vxTwitter hedge starts after this much FxTwitter wait. */
    const val HEDGE_DELAY_MS: Long = 450L
    /** A live VX 429 opens a short circuit instead of hammering it per tweet. */
    const val VX_THROTTLE_COOLDOWN_MS: Long = 60_000L

    fun shouldStartVxHedge(nowMs: Long, blockedUntilMs: Long): Boolean =
        nowMs >= blockedUntilMs

    /**
     * Shared VX 429 circuit breaker. The first 429 opens an exact 60 s cooldown;
     * in-flight burst 429s do not extend it, and hedges resume automatically
     * once the cooldown elapses.
     */
    class VxThrottleCircuit(
        private val cooldownMs: Long = VX_THROTTLE_COOLDOWN_MS,
    ) {
        @Volatile
        private var blockedUntilMs: Long = 0L

        fun isBlocked(nowMs: Long): Boolean = nowMs < blockedUntilMs

        fun blockedUntilMs(): Long = blockedUntilMs

        fun remainingMs(nowMs: Long): Long = (blockedUntilMs - nowMs).coerceAtLeast(0L)

        @Synchronized
        fun recordThrottle(nowMs: Long): Long {
            val now = nowMs.coerceAtLeast(0L)
            if (now < blockedUntilMs) return blockedUntilMs
            val until = now + cooldownMs.coerceAtLeast(0L)
            blockedUntilMs = until
            return until
        }

        @Synchronized
        fun reset() {
            blockedUntilMs = 0L
        }
    }

    /** Safety margin kept after reserving the vx fallback budget. */
    const val FX_RESERVE_MARGIN_MS: Long = 200L

    /** FxTwitter is not started when the remaining X budget is below this. */
    const val MIN_FX_START_BUDGET_MS: Long = 2_000L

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
     * Clamps one FxTwitter request so a timeout still leaves room for the
     * lightweight vxTwitter fallback (and a 200 ms margin). Returns null when
     * remaining budget is too small to start a meaningful Fx attempt.
     */
    fun fxRequestTimeouts(
        connectCapMs: Int,
        readCapMs: Int,
        deadlineAtMs: Long?,
        nowMs: Long,
    ): Pair<Int, Int>? {
        if (deadlineAtMs == null) return connectCapMs to readCapMs
        val remaining = (deadlineAtMs - nowMs).coerceAtLeast(0L)
        if (remaining < MIN_FX_START_BUDGET_MS) return null
        val usable = (remaining - MIN_VX_FALLBACK_MS - FX_RESERVE_MARGIN_MS).coerceAtLeast(0L)
        if (usable < 300L) return null
        val connect = minOf(connectCapMs.coerceAtLeast(100).toLong(), usable).toInt()
        val read = minOf(readCapMs.coerceAtLeast(100).toLong(), usable).toInt()
        return connect to read
    }

    /** vxTwitter fallback timeouts bound to the remaining source deadline. */
    fun vxRequestTimeouts(
        connectCapMs: Int,
        readCapMs: Int,
        deadlineAtMs: Long?,
        nowMs: Long,
    ): Pair<Int, Int>? {
        if (deadlineAtMs == null) return connectCapMs to readCapMs
        val remaining = (deadlineAtMs - nowMs).coerceAtLeast(0L)
        if (remaining < MIN_VX_FALLBACK_MS) return null
        val connect = minOf(connectCapMs.coerceAtLeast(100).toLong(), remaining).toInt()
        val read = minOf(readCapMs.coerceAtLeast(100).toLong(), remaining).toInt()
        return connect to read
    }

    /** Typed result of one FxTwitter or vxTwitter resolution attempt. */
    sealed interface AttemptResult {
        data class Video(val item: FeedItem) : AttemptResult
        data class Negative(val kind: XStatusResolutionCache.NegativeKind) : AttemptResult
        data class Throttled(val retryAfterSec: Long) : AttemptResult
        data class Failed(val timedOut: Boolean = false) : AttemptResult
    }

    data class HedgeOutcome(
        val result: AttemptResult,
        val fxWon: Boolean = false,
        val vxWon: Boolean = false,
        val vxUsed: Boolean = false,
        val hedgeStarted: Boolean = false,
        val cancelled: String? = null,
    )

    /**
     * Races FxTwitter against a delayed vxTwitter hedge:
     *  - vxTwitter only starts if FxTwitter has not finished after [hedgeDelayMs];
     *  - the first valid video media result wins; FxTwitter is preferred when
     *    it completes before (or at the same time as) the hedge;
     *  - a definitive Fx negative/throttle cancels the fence-sitting hedge;
     *  - if Fx fails fast (before the delay), vx is launched immediately;
     *  - the losing request's coroutine is always cancelled.
     */
    suspend fun hedgeRace(
        hedgeDelayMs: Long = HEDGE_DELAY_MS,
        fx: suspend () -> AttemptResult,
        vx: suspend () -> AttemptResult,
    ): HedgeOutcome = coroutineScope {
        val fxDeferred: Deferred<AttemptResult> = async { fx() }
        var hedgeStarted = false
        val vxDeferred: Deferred<AttemptResult> = async {
            delay(hedgeDelayMs.coerceAtLeast(0L))
            hedgeStarted = true
            vx()
        }
        var fxDone: AttemptResult? = null
        var vxDone: AttemptResult? = null
        var vxInvoked = false

        fun fromVx(vxResult: AttemptResult, fxRes: AttemptResult?, started: Boolean): HedgeOutcome =
            when (vxResult) {
                is AttemptResult.Video -> HedgeOutcome(
                    result = vxResult,
                    vxWon = true,
                    vxUsed = true,
                    hedgeStarted = started,
                    cancelled = if (fxRes == null) "fx" else null,
                )
                is AttemptResult.Negative -> HedgeOutcome(
                    result = vxResult,
                    vxUsed = true,
                    hedgeStarted = started,
                )
                is AttemptResult.Failed, is AttemptResult.Throttled -> HedgeOutcome(
                    result = fxRes ?: vxResult,
                    vxUsed = true,
                    hedgeStarted = started,
                )
            }

        while (true) {
            val f = fxDone
            if (f != null) {
                when (f) {
                    is AttemptResult.Video, is AttemptResult.Negative, is AttemptResult.Throttled -> {
                        if (!vxDeferred.isCompleted) vxDeferred.cancel()
                        return@coroutineScope HedgeOutcome(
                            result = f,
                            fxWon = f is AttemptResult.Video,
                            vxUsed = hedgeStarted,
                            hedgeStarted = hedgeStarted,
                            cancelled = if (hedgeStarted) "vx" else null,
                        )
                    }
                    is AttemptResult.Failed -> {
                        val v = vxDone
                        if (v != null) {
                            return@coroutineScope fromVx(v, f, hedgeStarted)
                        }
                        if (!hedgeStarted) {
                            vxDeferred.cancel()
                            vxInvoked = true
                            val vr = vx()
                            return@coroutineScope fromVx(vr, f, false)
                        }
                        // Hedge already in flight: wait for its result.
                        val vr = try {
                            vxDeferred.await()
                        } catch (cancelled: CancellationException) {
                            if (!kotlinx.coroutines.currentCoroutineContext().isActive) throw cancelled
                            AttemptResult.Failed(timedOut = true)
                        }
                        return@coroutineScope fromVx(vr, f, hedgeStarted)
                    }
                }
            }
            val v = vxDone
            if (v != null) {
                if (v is AttemptResult.Video) {
                    // Prefer Fx if it also already completed with a video.
                    if (fxDeferred.isCompleted) {
                        val fr = try {
                            fxDeferred.await()
                        } catch (_: CancellationException) {
                            null
                        }
                        if (fr is AttemptResult.Video) {
                            vxDeferred.cancel()
                            return@coroutineScope HedgeOutcome(
                                result = fr,
                                fxWon = true,
                                vxUsed = true,
                                hedgeStarted = hedgeStarted,
                                cancelled = "vx",
                            )
                        }
                    }
                    fxDeferred.cancel()
                    return@coroutineScope HedgeOutcome(
                        result = v,
                        vxWon = true,
                        vxUsed = true,
                        hedgeStarted = hedgeStarted,
                        cancelled = "fx",
                    )
                }
                if (v is AttemptResult.Negative) {
                    // vx already performed a fast media check; give Fx only a
                    // short grace to overturn it with a video, then trust the
                    // negative so non-video tweets do not hold a resolver slot
                    // for the full multi-second Fx latency.
                    val grace = if (fxDeferred.isCompleted) {
                        runCatchingNonCancel { fxDeferred.await() }
                    } else {
                        withTimeoutOrNull(150L) { fxDeferred.await() }
                    }
                    if (grace is AttemptResult.Video) {
                        vxDeferred.cancel()
                        return@coroutineScope HedgeOutcome(
                            result = grace,
                            fxWon = true,
                            vxUsed = true,
                            hedgeStarted = hedgeStarted,
                            cancelled = "vx",
                        )
                    }
                    fxDeferred.cancel()
                    return@coroutineScope HedgeOutcome(
                        result = v,
                        vxUsed = true,
                        hedgeStarted = hedgeStarted,
                        cancelled = "fx",
                    )
                }
                // vx error: wait for authoritative Fx.
            }
            val next = select<Pair<String, AttemptResult>> {
                if (fxDone == null) fxDeferred.onAwait { "fx" to it }
                if (vxDone == null) vxDeferred.onAwait { "vx" to it }
            }
            if (next.first == "fx") {
                fxDone = next.second
            } else {
                vxDone = next.second
                vxInvoked = true
            }
        }
        @Suppress("UNREACHABLE_CODE")
        HedgeOutcome(AttemptResult.Failed())
    }

    private suspend fun runCatchingNonCancel(block: suspend () -> AttemptResult): AttemptResult? =
        try {
            block()
        } catch (cancelled: CancellationException) {
            if (!kotlinx.coroutines.currentCoroutineContext().isActive) throw cancelled
            null
        }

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
