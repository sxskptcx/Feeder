package com.example.feeder.discovery.reddit

import com.example.feeder.discovery.HttpStatusException
import com.example.feeder.discovery.RedditDiscoveryPolicy
import com.example.feeder.discovery.httpGetString
import com.example.feeder.discovery.isHttpThrottle
import com.example.feeder.discovery.parseRedditEmbedFeed
import com.example.feeder.discovery.parseRedditEmbedFeedCandidates
import com.example.feeder.discovery.parseRedditEmbedPost
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.CancellationException

/**
 * Zero-login official Reddit embed feed. Promoted to primary browse source
 * when logged out, and a fallback when Shreddit is expired/challenged/missing.
 */
class EmbedRedditSource(
    private val fetch: suspend (url: String, accept: String, connectMs: Int, readMs: Int) -> String =
        { url, accept, connectMs, readMs ->
            httpGetString(
                url = url,
                accept = accept,
                connectTimeoutMs = connectMs,
                readTimeoutMs = readMs,
                userAgent = com.example.feeder.discovery.DESKTOP_SEARCH_UA,
            )
        },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : RedditSubredditSource {

    override val mode: RedditSourceMode = RedditSourceMode.EMBED

    override fun isAvailable(): Boolean = true

    override suspend fun browse(
        subreddit: String,
        sort: String,
        limit: Int,
        afterCursor: String?,
    ): RedditFetchResult {
        val sub = ShredditProtocol.normalizeSubreddit(subreddit)
        if (sub.isEmpty() || limit <= 0) {
            return RedditFetchResult(mode = mode, outcome = RedditFetchOutcome.EMPTY)
        }
        val normalizedSort = sort.trim().lowercase()
        val url = if (normalizedSort.isNotEmpty() && normalizedSort != "hot" &&
            normalizedSort in setOf("new", "top", "rising")
        ) {
            "https://embed.reddit.com/r/$sub/$normalizedSort/?embed=true"
        } else {
            "https://embed.reddit.com/r/$sub/?embed=true"
        }
        val started = clockMs()
        return try {
            val html = fetch(url, "text/html", 3_000, 5_000)
            val items = parseRedditEmbedFeed(html, sub).take(limit.coerceAtLeast(1))
            val postBlocks = countMarker(html)
            val outcome = when {
                items.isNotEmpty() -> RedditFetchOutcome.SUCCESS
                postBlocks > 0 -> RedditFetchOutcome.EMPTY
                ShredditProtocol.hasChallengeMarker(html) -> RedditFetchOutcome.CHALLENGED
                ShredditProtocol.hasLoginMarker(html) -> RedditFetchOutcome.EXPIRED
                else -> RedditFetchOutcome.EMPTY
            }
            RedditFetchResult(
                items = items,
                mode = mode,
                outcome = outcome,
                statusCode = 200,
                route = url,
                latencyMs = (clockMs() - started).coerceAtLeast(0L),
                totalPostsSeen = postBlocks,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failureResult(error, url, started)
        }
    }

    // Post search removed: embed source only browses subreddit feeds.
    override suspend fun search(
        subreddit: String,
        query: String,
        sort: String,
        timeWindow: String,
        limit: Int,
        afterCursor: String?,
    ): RedditFetchResult = RedditFetchResult(
        mode = mode,
        outcome = RedditFetchOutcome.UNAVAILABLE,
        errorCode = "POST_SEARCH_REMOVED",
    )

    companion object {
        /**
         * Subreddit-scoped embed search URL. Keeps the query explicit
         * (`/r/{sub}/search/?q=...&restrict_sr=1`) instead of silently
         * browsing the bare subreddit feed.
         */
        fun scopedSearchUrl(
            subreddit: String,
            query: String,
            sort: String = "relevance",
            timeWindow: String = "year",
            limit: Int = 25,
        ): String {
            val sub = ShredditProtocol.normalizeSubreddit(subreddit)
            val cleanQuery = RedditDiscoveryPolicy.normalizeQuery(query)
            val q = ShredditProtocol.encode(cleanQuery)
            val s = ShredditProtocol.normalizeSort(sort)
            val t = ShredditProtocol.normalizeTimeWindow(timeWindow)
            val lim = limit.coerceIn(1, 100)
            return "https://embed.reddit.com/r/$sub/search/?q=$q&restrict_sr=1" +
                "&sort=$s&t=$t&limit=$lim&embed=true"
        }
    }

    private fun failureResult(error: Exception, url: String, started: Long): RedditFetchResult {
        val status = (error as? HttpStatusException)?.status
        val outcome = when {
            status == 429 -> RedditFetchOutcome.THROTTLED
            status == 401 || status == 403 -> RedditFetchOutcome.EXPIRED
            error.isHttpThrottle() -> RedditFetchOutcome.THROTTLED
            else -> RedditFetchOutcome.ERROR
        }
        return RedditFetchResult(
            items = emptyList(),
            mode = mode,
            outcome = outcome,
            statusCode = status,
            errorCode = status?.let { "HTTP_$it" } ?: error.javaClass.simpleName,
            route = url,
            latencyMs = (clockMs() - started).coerceAtLeast(0L),
        )
    }
}

private fun countMarker(text: String): Int {
    var count = 0
    var from = 0
    while (true) {
        val idx = text.indexOf("data-postdata=\"", from)
        if (idx < 0) return count
        count++
        from = idx + 14
    }
}
