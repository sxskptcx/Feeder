package com.example.feeder.discovery.reddit

import com.example.feeder.discovery.DESKTOP_SEARCH_UA
import com.example.feeder.discovery.HttpStatusException
import com.example.feeder.discovery.RedditDiscoveryPolicy
import com.example.feeder.discovery.httpGetString
import com.example.feeder.discovery.isHttpThrottle
import com.example.feeder.discovery.parseRedditEmbedPost
import com.example.feeder.discovery.parseRedditSearchHits
import com.example.feeder.discovery.RedditNsfwPolicy
import com.example.feeder.feed.VideoMetadata
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Zero-login scoped search fallback: `site:reddit.com/r/{sub} "{query}"` (or
 * global `site:reddit.com "{query}"`) over tightly bounded web engines, then
 * resolves normalized Reddit post permalinks through the official embed post
 * resolver. Bounded query count and timeouts keep it a fallback, not a crawl.
 */
class SearchEngineRedditSource(
    private val fetch: suspend (url: String, accept: String, connectMs: Int, readMs: Int) -> String =
        { url, accept, connectMs, readMs ->
            httpGetString(
                url = url,
                accept = accept,
                connectTimeoutMs = connectMs,
                readTimeoutMs = readMs,
                userAgent = DESKTOP_SEARCH_UA,
            )
        },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val allowNsfw: () -> Boolean = { false },
) : RedditSubredditSource {

    override val mode: RedditSourceMode = RedditSourceMode.SEARCH_ENGINE

    override fun isAvailable(): Boolean = true

    override suspend fun browse(
        subreddit: String,
        sort: String,
        limit: Int,
        afterCursor: String?,
    ): RedditFetchResult = RedditFetchResult(
        mode = mode,
        outcome = RedditFetchOutcome.UNAVAILABLE,
        errorCode = "SEARCH_ONLY",
    )

    override suspend fun search(
        subreddit: String,
        query: String,
        sort: String,
        timeWindow: String,
        limit: Int,
        afterCursor: String?,
    ): RedditFetchResult {
        val cleanQuery = RedditDiscoveryPolicy.normalizeQuery(query)
        if (cleanQuery.isEmpty() || limit <= 0) {
            return RedditFetchResult(mode = mode, outcome = RedditFetchOutcome.EMPTY)
        }
        val sub = ShredditProtocol.normalizeSubreddit(subreddit)
        val siteQuery = if (sub.isNotEmpty()) {
            "site:reddit.com/r/$sub \"$cleanQuery\""
        } else {
            "site:reddit.com \"$cleanQuery\""
        }
        val encoded = ShredditProtocol.encode(siteQuery)
        val engines = listOf(
            "bing" to "https://www.bing.com/search?q=$encoded&count=20&setlang=en-US&cc=us",
            "ddg" to "https://html.duckduckgo.com/html/?q=$encoded",
        )
        val started = clockMs()
        val hits = ArrayList<com.example.feeder.discovery.RedditSearchHit>()
        val seenIds = HashSet<String>()
        var rawHits = 0
        var lastFailure: Exception? = null
        var lastStatus: Int? = null
        for ((_, url) in engines) {
            if (hits.size >= MAX_HITS || clockMs() - started > ENGINE_BUDGET_MS) break
            try {
                val html = fetch(url, "text/html", 2_000, 3_500)
                val found = parseRedditSearchHits(
                    html,
                    subreddit = sub.takeIf { it.isNotEmpty() },
                    limit = MAX_HITS,
                ).filter { hit ->
                    RedditDiscoveryPolicy.matchQuery(
                        cleanQuery,
                        listOf(hit.title, hit.snippet).joinToString(" "),
                    ).matched
                }
                rawHits += found.size
                for (hit in found) {
                    if (seenIds.add(hit.postId.lowercase())) hits += hit
                    if (hits.size >= MAX_HITS) break
                }
                if (hits.isNotEmpty()) break
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastFailure = error
                lastStatus = (error as? HttpStatusException)?.status
                if (error.isHttpThrottle()) break
            }
        }
        if (hits.isEmpty()) {
            val outcome = when {
                lastFailure == null -> RedditFetchOutcome.EMPTY
                lastStatus == 429 || lastFailure.isHttpThrottle() -> RedditFetchOutcome.THROTTLED
                else -> RedditFetchOutcome.ERROR
            }
            return RedditFetchResult(
                items = emptyList(),
                mode = mode,
                outcome = outcome,
                statusCode = lastStatus,
                errorCode = lastStatus?.let { "HTTP_$it" } ?: lastFailure?.javaClass?.simpleName,
                route = "web-search:$siteQuery",
                latencyMs = (clockMs() - started).coerceAtLeast(0L),
                totalPostsSeen = rawHits,
            )
        }
        val toResolve = hits.take(MAX_RESOLVES)
        val semaphore = Semaphore(2)
        val resolved = coroutineScope {
            toResolve.map { hit ->
                async {
                    semaphore.withPermit {
                        resolveHit(hit, sub, cleanQuery, started)
                    }
                }
            }.awaitAll().filterNotNull()
        }
        return RedditFetchResult(
            items = resolved,
            mode = mode,
            outcome = if (resolved.isNotEmpty()) RedditFetchOutcome.SUCCESS else RedditFetchOutcome.EMPTY,
            statusCode = 200,
            errorCode = if (resolved.isEmpty()) "NO_VERIFIED_POSTS" else null,
            route = "web-search:$siteQuery",
            latencyMs = (clockMs() - started).coerceAtLeast(0L),
            totalPostsSeen = rawHits,
        )
    }

    private suspend fun resolveHit(
        hit: com.example.feeder.discovery.RedditSearchHit,
        requestedSub: String,
        query: String,
        started: Long,
    ): FeedItem? {
        if (clockMs() - started > TOTAL_BUDGET_MS) return null
        val hitSub = hit.subreddit.trim()
        if (requestedSub.isNotEmpty() && !hitSub.equals(requestedSub, ignoreCase = true)) return null
        val url = if (hitSub.isNotEmpty()) {
            "https://embed.reddit.com/r/$hitSub/comments/${hit.postId}/?embed=true"
        } else {
            "https://embed.reddit.com/comments/${hit.postId}/?embed=true"
        }
        val html = try {
            fetch(url, "text/html", 2_000, 3_500)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }
        val post = parseRedditEmbedPost(html) ?: return null
        val ownerSub = post.subreddit.ifBlank { hitSub }
        if (requestedSub.isNotEmpty() && ownerSub.isNotBlank() &&
            !ownerSub.equals(requestedSub, ignoreCase = true)
        ) return null
        val nsfw = post.nsfw ||
            RedditNsfwPolicy.isKnownNsfwSubreddit(ownerSub) ||
            RedditNsfwPolicy.isKnownNsfwSubreddit(hitSub)
        if (nsfw && !allowNsfw()) return null
        if (post.title.isBlank()) return null
        if (!RedditDiscoveryPolicy.matchQuery(
                query,
                listOf(post.title, post.selftext, post.flair).joinToString(" "),
            ).matched &&
            !RedditDiscoveryPolicy.matchQuery(query, listOf(hit.title, hit.snippet).joinToString(" ")).matched
        ) return null
        val permalinkSub = ownerSub.ifBlank { hitSub }
        val pageUrl = if (permalinkSub.isNotBlank()) {
            "https://www.reddit.com/r/$permalinkSub/comments/${hit.postId}/"
        } else {
            "https://www.reddit.com/comments/${hit.postId}/"
        }
        val categories = post.flair.trim().takeIf { it.isNotEmpty() }?.let { listOf(it.take(40)) }.orEmpty()
        return FeedItem(
            id = 0L,
            pageUrl = pageUrl,
            source = "REDDIT",
            title = post.title,
            creator = "u/${post.author}",
            durationSec = post.durationSec.coerceAtLeast(0),
            thumbnailUrl = post.thumbnailUrl,
            likeCount = post.score.coerceAtLeast(0L),
            description = post.selftext,
            isNsfw = nsfw,
            categories = categories,
            mediaUrl = post.streamUrl,
        )
    }

    companion object {
        const val MAX_HITS = 8
        const val MAX_RESOLVES = 4
        private const val ENGINE_BUDGET_MS = 5_500L
        private const val TOTAL_BUDGET_MS = 10_000L
    }
}
