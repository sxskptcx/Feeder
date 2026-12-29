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
            val postBlocks = Regex("""data-postdata=""").findAll(html).count()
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

    override suspend fun search(
        subreddit: String,
        query: String,
        sort: String,
        timeWindow: String,
        limit: Int,
        afterCursor: String?,
    ): RedditFetchResult {
        val sub = ShredditProtocol.normalizeSubreddit(subreddit)
        val cleanQuery = RedditDiscoveryPolicy.normalizeQuery(query)
        if (cleanQuery.isEmpty() || limit <= 0) {
            return RedditFetchResult(mode = mode, outcome = RedditFetchOutcome.EMPTY)
        }
        // Embed search is subreddit-scoped only; global topic search uses
        // SearchEngine / Shreddit and the matcher fallback in the fetcher.
        if (sub.isEmpty()) {
            return RedditFetchResult(
                mode = mode,
                outcome = RedditFetchOutcome.UNAVAILABLE,
                errorCode = "SUBREDDIT_REQUIRED",
            )
        }
        val url = "https://embed.reddit.com/r/$sub/?embed=true"
        val started = clockMs()
        return try {
            val html = fetch(url, "text/html", 3_000, 5_000)
            val feedItems = parseRedditEmbedFeed(html, sub)
            val matched = feedItems.asSequence()
                .filter { item ->
                    val text = listOf(item.title, item.description, "r/$sub").joinToString(" ")
                    RedditDiscoveryPolicy.matchQuery(cleanQuery, text).matched
                }
                .take(limit.coerceAtLeast(1))
                .toList()
            val postBlocks = Regex("""data-postdata=""").findAll(html).count()
            RedditFetchResult(
                items = matched,
                mode = mode,
                outcome = if (matched.isNotEmpty()) RedditFetchOutcome.SUCCESS else RedditFetchOutcome.EMPTY,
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
