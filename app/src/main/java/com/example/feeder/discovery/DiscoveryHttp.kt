package com.example.feeder.discovery

import com.example.feeder.feed.VideoMetadata
import com.example.feeder.storage.FeedItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * HTTP + JSON/HTML parsing layer for platform discovery.
 *
 * Everything here is unauthenticated and key-free. The parse functions are
 * pure (String -> List<FeedItem>) so they can be unit-tested on the JVM with
 * captured payloads. Fetcher orchestration (which endpoint, which random
 * pool entry) lives in [PlatformFetchers].
 *
 * FeedItem ids are left as 0 here; the DiscoveryWorker assigns storage ids
 * on insert.
 */

internal const val DISCOVERY_UA =
    "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36 Feeder/0.1.0"

/** Desktop UA for engines that serve richer HTML to desktop clients (Bing videos). */
internal const val DESKTOP_SEARCH_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

internal val discoveryJson = Json { ignoreUnknownKeys = true }

/** Non-2xx HTTP answer; [status] lets callers distinguish throttles (429). */
internal class HttpStatusException(
    val status: Int,
    url: String,
    val retryAfterSec: Long = 0L,
    val bodySnippet: String = "",
) : IOException("HTTP $status for $url")

/** HTTP 429 or a message carrying it, used for telemetry throttled state. */
internal fun Throwable.isHttpThrottle(): Boolean =
    (this as? HttpStatusException)?.status == 429 ||
        message?.contains("HTTP 429") == true

/** True for connect/read timeouts, distinct from HTTP status failures. */
internal fun Throwable.isHttpTimeout(): Boolean =
    this is SocketTimeoutException ||
        message?.contains("timeout", ignoreCase = true) == true ||
        message?.contains("timed out", ignoreCase = true) == true

/**
 * Shared daemon pool for cancellable discovery HTTP. Keeping one pool reuses
 * IO threads across fetchers; connections are closed on coroutine cancellation
 * by disconnecting the active [HttpURLConnection], which unblocks reads.
 */
private val discoveryHttpExecutor = Executors.newCachedThreadPool { runnable ->
    Thread(runnable, "feeder-discovery-http").apply { isDaemon = true }
}

/**
 * Run one blocking connection operation on the shared pool and resume the
 * coroutine when it completes. Cancellation interrupts the worker and calls
 * [HttpURLConnection.disconnect] on the live connection so a slow/throttled
 * source cannot keep an IO thread or a cancelled worker alive.
 */
private suspend fun <T> cancellableHttp(
    url: String,
    configure: (HttpURLConnection) -> Unit,
    block: (HttpURLConnection) -> T,
): T = suspendCancellableCoroutine { cont ->
    val liveConnection = AtomicReference<HttpURLConnection?>(null)
    val future = discoveryHttpExecutor.submit {
        var conn: HttpURLConnection? = null
        var healthy = false
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                useCaches = false
                configure(this)
            }
            liveConnection.set(conn)
            if (!cont.isActive) {
                try {
                    conn.disconnect()
                } catch (_: Exception) {
                    // Cancellation cleanup.
                }
                return@submit
            }
            val result = block(conn)
            healthy = true
            if (cont.isActive) cont.resume(result)
        } catch (error: Throwable) {
            if (cont.isActive) cont.resumeWithException(error)
        } finally {
            liveConnection.set(null)
            // Healthy GET/HEAD/POST bodies are fully consumed and closed in
            // block(); leave the socket in the JDK keep-alive pool for reuse.
            // Cancellation, errors and non-2xx responses disconnect instead.
            if (!healthy) {
                try {
                    conn?.disconnect()
                } catch (_: Exception) {
                    // Best-effort cleanup.
                }
            }
        }
    }
    cont.invokeOnCancellation {
        future.cancel(true)
        liveConnection.getAndSet(null)?.let { conn ->
            try {
                conn.disconnect()
            } catch (_: Exception) {
                // Best-effort cancellation cleanup.
            }
        }
    }
}

/**
 * GET [url] and return the body as a string. Suspend + cancellation-aware.
 * Throws [HttpStatusException] on non-2xx and [SocketTimeoutException] on
 * connect/read timeouts (so callers can tell throttles from network timeouts).
 */
internal suspend fun httpGetString(
    url: String,
    accept: String = "application/json",
    connectTimeoutMs: Int = FetchBudgetPolicy.CONNECT_TIMEOUT_MS,
    readTimeoutMs: Int = FetchBudgetPolicy.READ_TIMEOUT_MS,
    userAgent: String = DISCOVERY_UA,
): String {
    // C6: a repeated idempotent GET (same URL and client) is served from the
    // shared cache. Errors are never cached.
    val cacheKey = DiscoveryHttpCache.key(url, userAgent)
    DiscoveryHttpCache.get(cacheKey)?.let { cached -> return cached }
    val body = cancellableHttp(
        url = url,
        configure = { conn ->
            conn.requestMethod = "GET"
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", userAgent)
            conn.setRequestProperty("Accept", accept)
            conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        },
        block = { conn ->
            val code = conn.responseCode
            if (code !in 200..299) {
                val retryAfter = conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull() ?: 0L
                val snippet = runCatching {
                    conn.errorStream?.use { stream ->
                        stream.bufferedReader().use { it.readText().take(240) }
                    }.orEmpty().replace(Regex("\\s+"), " ").trim()
                }.getOrDefault("")
                throw HttpStatusException(code, url, retryAfter, snippet)
            }
            conn.inputStream.use { it.bufferedReader().readText() }
        },
    )
    DiscoveryHttpCache.put(cacheKey, body)
    return body
}

/**
 * HEAD [url] without following redirects and return the Location header.
 * Suspend + cancellation-aware.
 *
 * Used for Brave's opaque `/go/v1` wrappers: the token is never decoded, only
 * resolved, and the EXACT SERP URL must be the Referer - a bare
 * `https://search.brave.com/` gets a 200 cloak page with no Location.
 * Returns null when there is no redirect.
 */
internal suspend fun httpHeadLocation(
    url: String,
    referer: String,
    connectTimeoutMs: Int = FetchBudgetPolicy.CONNECT_TIMEOUT_MS,
    readTimeoutMs: Int = FetchBudgetPolicy.READ_TIMEOUT_MS,
    userAgent: String = DISCOVERY_UA,
): String? = cancellableHttp(
    url = url,
    configure = { conn ->
        conn.requestMethod = "HEAD"
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("User-Agent", userAgent)
        conn.setRequestProperty("Referer", referer)
        conn.setRequestProperty("Accept", "text/html")
    },
    block = { conn ->
        val code = conn.responseCode
        if (code >= 400) throw HttpStatusException(code, url)
        conn.getHeaderField("Location")?.takeIf { it.startsWith("http") }
    },
)

internal fun String.encodeQuery(): String = URLEncoder.encode(this, "UTF-8")

/** POST a form body and return the response text. Suspend + cancellation-aware. */
internal suspend fun httpPostForm(
    url: String,
    form: String,
    connectTimeoutMs: Int = FetchBudgetPolicy.CONNECT_TIMEOUT_MS,
    readTimeoutMs: Int = FetchBudgetPolicy.READ_TIMEOUT_MS,
    userAgent: String = DISCOVERY_UA,
): String = cancellableHttp(
    url = url,
    configure = { conn ->
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", userAgent)
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
        conn.setRequestProperty("Accept", "*/*")
    },
    block = { conn ->
        conn.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        if (code !in 200..299) throw HttpStatusException(code, url)
        conn.inputStream.use { it.bufferedReader().readText() }
    },
)

/** POST a JSON body and return the response text. Suspend + cancellation-aware. */
internal suspend fun httpPostJson(
    url: String,
    jsonBody: String,
    connectTimeoutMs: Int = FetchBudgetPolicy.CONNECT_TIMEOUT_MS,
    readTimeoutMs: Int = FetchBudgetPolicy.READ_TIMEOUT_MS,
    userAgent: String = DESKTOP_SEARCH_UA,
): String = cancellableHttp(
    url = url,
    configure = { conn ->
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", userAgent)
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        conn.setRequestProperty("Accept", "application/json")
    },
    block = { conn ->
        conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        if (code !in 200..299) throw HttpStatusException(code, url)
        conn.inputStream.use { it.bufferedReader().readText() }
    },
)

// ----------------------------------------------------------------------
// Google News RSS -> X post URLs.
//
// Google News indexes x.com posts and its RSS is server-rendered (verified
// Dec 2026: 7 of 8 items decoded to real /status/ URLs). The item link is a
// Google redirect, so the original URL is recovered through Google's own
// batchexecute endpoint - the same two-step the web player does.
// ----------------------------------------------------------------------

/** Item links of a Google News RSS page, deduped and bounded. */
internal fun parseGoogleNewsLinks(rss: String, limit: Int = 12): List<String> =
    Regex("""<link>(https://news\.google\.com/rss/articles/[^<]+)</link>""")
        .findAll(rss)
        .map { it.groupValues[1].trim() }
        .distinct()
        .take(limit.coerceAtLeast(0))
        .toList()

/**
 * The three inputs needed to decode one Google News article id. Extracted
 * from the article page's `data-n-a-*` attributes.
 */
internal data class GoogleNewsArticle(
    val articleId: String,
    val timestamp: String,
    val signature: String,
)

/** The article id token from a Google News RSS item link, or null. */
internal fun googleNewsArticleId(link: String): String? =
    Regex("""/rss/articles/([^?"#]+)""")
        .find(link)
        ?.groupValues
        ?.get(1)
        ?.takeIf { it.isNotBlank() }

/**
 * Signature/timestamp/id from a Google News article page. [linkId] (the id
 * from the RSS link) wins when present; the page's own `data-n-a-id` is the
 * fallback.
 */
internal fun parseGoogleNewsArticle(html: String, linkId: String? = null): GoogleNewsArticle? {
    val signature = Regex("""data-n-a-sg="([^"]+)"""")
        .find(html)?.groupValues?.get(1) ?: return null
    val timestamp = Regex("""data-n-a-ts="([^"]+)"""")
        .find(html)?.groupValues?.get(1) ?: return null
    val articleId = linkId?.takeIf { it.isNotBlank() }
        ?: Regex("""data-n-a-id="([^"]+)"""")
            .find(html)?.groupValues?.get(1)
            ?.takeIf { it.isNotBlank() }
        ?: return null
    return GoogleNewsArticle(articleId, timestamp, signature)
}

private fun googleNewsPayload(article: GoogleNewsArticle): String {
    val safeId = article.articleId.filter { it.isLetterOrDigit() || it == '_' || it == '-' }
    val safeTs = article.timestamp.filter { it.isDigit() }
    val safeSig = article.signature.filter { it.isLetterOrDigit() || it == '_' || it == '-' }
    return """["garturlreq",[["X","X",["X","X"],null,null,1,1,"US:en",null,""" +
        """180,null,null,null,null,null,0,null,null,[1608992183,723341000]],""" +
        """"X","X",1,[2,3,4,8],1,0,"655000234",0,0,null,0],""" +
        """"$safeId","$safeTs","$safeSig"]"""
}

/**
 * The `f.req` form value that decodes one Google News article id. Kept for
 * single-item callers/tests; batched decoding uses [googleNewsDecodeBatchFreq].
 */
internal fun googleNewsDecodeFreq(
    articleId: String,
    timestamp: String,
    signature: String,
): String = googleNewsDecodeBatchFreq(listOf(GoogleNewsArticle(articleId, timestamp, signature)))

/**
 * The `f.req` form value that decodes several Google News articles in ONE
 * batchexecute POST: `[[["Fbv4je", payload], ...]]`. All inputs are
 * whitelisted, so hostile text cannot break the JSON.
 */
internal fun googleNewsDecodeBatchFreq(articles: List<GoogleNewsArticle>): String {
    if (articles.isEmpty()) return "[]"
    val entries = articles.joinToString(",") { article ->
        val payload = googleNewsPayload(article)
        // JsonPrimitive.toString() is the JSON string literal (quoted + escaped).
        val escaped = kotlinx.serialization.json.JsonPrimitive(payload).toString()
        """["Fbv4je",$escaped]"""
    }
    return "[[$entries]]"
}

/** Every original URL from a batchexecute answer, in response order. */
internal fun parseBatchExecuteUrls(body: String): List<String> {
    val urls = LinkedHashSet<String>()
    var cursor = 0
    while (cursor < body.length) {
        val marker = body.indexOf("garturlres", cursor)
        if (marker < 0) break
        val start = body.indexOf("http", marker)
        if (start < 0) break
        // Scan the (possibly JSON-escaped) string value. Answers can carry
        // `https:\/\/x.com\/...` inside an escaped inner JSON string; stop at
        // the closing quote and decode `\/` and \uXXXX as we go.
        val value = StringBuilder()
        var i = start
        while (i < body.length) {
            val c = body[i]
            if (c == '"' || c == ',' || c == ']') break
            if (c == '\\' && i + 1 < body.length) {
                val next = body[i + 1]
                when {
                    next == '/' -> {
                        value.append('/')
                        i += 2
                        continue
                    }
                    next == '"' -> break
                    next == 'u' && i + 5 < body.length -> {
                        val code = body.substring(i + 2, i + 6).toIntOrNull(16)
                        if (code != null) {
                            value.append(code.toChar())
                            i += 6
                            continue
                        }
                    }
                    else -> {
                        value.append(next)
                        i += 2
                        continue
                    }
                }
            }
            value.append(c)
            i++
        }
        val url = value.toString().trimEnd('"', ',', ']')
        if (url.startsWith("http") && !url.contains("news.google.com")) urls += url
        cursor = i.coerceAtLeast(marker + 1)
    }
    return urls.toList()
}

/** The first original URL from a batchexecute answer, or null. */
internal fun parseBatchExecuteUrl(body: String): String? = parseBatchExecuteUrls(body).firstOrNull()

/** FxTwitter API URL for a normalized x.com status URL. */
internal fun fxTwitterApiUrl(tweetUrl: String): String =
    tweetUrl.replaceFirst("https://x.com/", "https://api.fxtwitter.com/")

/**
 * True when [query] is usable as a literal web search: at least one word of
 * three or more letters. Chaos-mix entries ("🐢", "# z", "a a", "123 !") fail.
 */
internal fun isSearchableQuery(query: String): Boolean =
    Regex("[\\p{L}]{3,}").containsMatchIn(query)

/**
 * Parses numeric epoch seconds/milliseconds or an ISO/RFC date string into
 * epoch milliseconds. Returns 0 when the upstream response exposes no usable
 * timestamp (never fabricates a date).
 */
internal fun parseTimestampMs(raw: String?): Long {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return 0L
    val numeric = text.toDoubleOrNull()
    if (numeric != null && numeric.isFinite() && numeric > 0.0) {
        return if (numeric > 10_000_000_000.0) numeric.toLong() else (numeric * 1000.0).toLong()
    }
    return TimeWindowPolicy.parseIso8601Ms(text) ?: 0L
}

/** First positive timestamp among [raws] (0 when none is usable). */
internal fun firstTimestampMs(vararg raws: String?): Long =
    raws.asSequence().map { parseTimestampMs(it) }.firstOrNull { it > 0L } ?: 0L

private fun JsonElement.obj(): JsonObject? = runCatching { jsonObject }.getOrNull()
private fun JsonElement.arr(): JsonArray? = runCatching { jsonArray }.getOrNull()
private fun JsonObject.str(key: String): String {
    val element = this[key]
    if (element == null || element is kotlinx.serialization.json.JsonNull) return ""
    return runCatching { element.jsonPrimitive.content.trim() }.getOrDefault("")
}
private fun JsonObject.long(key: String): Long =
    this[key]?.jsonPrimitive?.longOrNull
        ?: this[key]?.jsonPrimitive?.content?.toLongOrNull()
        ?: 0L
private fun JsonObject.int(key: String): Int =
    this[key]?.jsonPrimitive?.intOrNull
        ?: this[key]?.jsonPrimitive?.content?.toIntOrNull()
        ?: 0
private fun JsonObject.bool(key: String): Boolean =
    this[key]?.jsonPrimitive?.content?.equals("true", ignoreCase = true) == true

private val YT_VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")

private fun safeHttp(url: String): String =
    url.takeIf { it.startsWith("http", ignoreCase = true) && it.none { c -> c.code < 0x20 || c.code == 0x7F } }.orEmpty()

internal fun feedItem(
    pageUrl: String,
    source: String,
    title: String,
    creator: String,
    durationSec: Int,
    thumbnailUrl: String = "",
    viewCount: Long = 0,
    likeCount: Long = 0,
    description: String = "",
    publishedAt: Long = 0L,
    sourceLabel: String = "",
    isNsfw: Boolean = false,
    isAiGenerated: Boolean = false,
): FeedItem? {
    val safeUrl = safeHttp(pageUrl)
    if (safeUrl.isBlank()) return null
    return FeedItem(
        id = 0L, // assigned by the DiscoveryWorker on insert
        pageUrl = safeUrl,
        source = source,
        title = title.ifBlank { "(untitled)" },
        creator = creator.ifBlank { source },
        durationSec = durationSec.coerceAtLeast(0),
        thumbnailUrl = safeHttp(thumbnailUrl),
        viewCount = viewCount.coerceAtLeast(0),
        likeCount = likeCount.coerceAtLeast(0),
        description = VideoMetadata.cleanDescription(description),
        publishedAt = publishedAt.coerceAtLeast(0L),
        isNsfw = isNsfw,
        isAiGenerated = isAiGenerated,
        sourceLabel = sourceLabel.take(120),
        played = false,
    )
}

/**
 * Stamps the discovery query that surfaced these items so the feed can show
 * WHY each video was served. Bounded; never a preference signal.
 */
internal fun tagDiscoveryQuery(items: List<FeedItem>, query: String?): List<FeedItem> {
    val clean = query?.trim()?.replace(Regex("\\s+"), " ").orEmpty()
    if (clean.isEmpty()) return items
    return items.map { it.copy(discoveryQuery = clean) }
}

// ----------------------------------------------------------------------
// YouTube — Invidious /api/v1/search response array.
// Each video entry: { type: "video", videoId, title, author, lengthSeconds,
// viewCount, videoThumbnails: [{ quality, url }] }
// (Search always carries lengthSeconds/viewCount; /trending on some
// instances returns them as 0, so discovery uses search only.)
// ----------------------------------------------------------------------

internal fun parseInvidiousVideoArray(body: String): List<FeedItem> {
    val root = discoveryJson.parseToJsonElement(body)
    val items = root.arr() ?: return emptyList()
    return items.mapNotNull { el ->
        val o = el.obj() ?: return@mapNotNull null
        val type = o.str("type").ifBlank { "video" }
        if (type != "video" && type != "shortVideo") return@mapNotNull null
        val videoId = o.str("videoId")
        if (!YT_VIDEO_ID_REGEX.matches(videoId)) return@mapNotNull null
        // Live/premium/paid entries are frequently unavailable or non-playable
        // as plain videos; skip them at discovery instead of surfacing errors.
        if (o.bool("liveNow") || o.bool("paid") || o.bool("premium")) return@mapNotNull null
        val title = o.str("title")
        if (title == "[Deleted video]" || title == "[Private video]") return@mapNotNull null
        val thumb = o["videoThumbnails"]?.arr()
            ?.mapNotNull { t -> t.obj()?.str("url") }
            ?.firstOrNull { it.startsWith("http") }
            .orEmpty()
        feedItem(
            pageUrl = "https://www.youtube.com/watch?v=$videoId",
            source = "YOUTUBE",
            title = title,
            creator = o.str("author"),
            durationSec = o.int("lengthSeconds"),
            thumbnailUrl = thumb,
            viewCount = o.long("viewCount"),
            description = o.str("description"),
        )
    }
}

// ----------------------------------------------------------------------
// Piped — /search and /nextpage/search share this JSON shape:
// { "items": [ { "type":"stream", "url":"/watch?v=ID", "title", "thumbnail",
//   "uploaderName", "duration", "views", "shortDescription" } ],
//   "nextpage": "..." }
// Only real 11-char YouTube video ids are admitted.
// ----------------------------------------------------------------------

internal fun parsePipedSearch(body: String): List<FeedItem> {
    val root = runCatching { discoveryJson.parseToJsonElement(body).obj() }.getOrNull()
        ?: return emptyList()
    val items = root["items"]?.arr() ?: return emptyList()
    return items.mapNotNull { el ->
        val o = el.obj() ?: return@mapNotNull null
        val type = o.str("type")
        if (type.isNotBlank() && type !in setOf("stream", "video", "shortVideo")) {
            return@mapNotNull null
        }
        val rawUrl = o.str("url").ifBlank { o.str("uploaderUrl") }
        val videoId = Regex("""(?:v=|/)([A-Za-z0-9_-]{11})(?:[&?/#]|$)""")
            .find(rawUrl)?.groupValues?.get(1)
            ?: o.str("id").takeIf { YT_VIDEO_ID_REGEX.matches(it) }
            ?: return@mapNotNull null
        if (!YT_VIDEO_ID_REGEX.matches(videoId)) return@mapNotNull null
        val title = o.str("title")
        if (title.isBlank() || title == "[Deleted video]" || title == "[Private video]") {
            return@mapNotNull null
        }
        if (o.bool("isLive") || o.bool("livestream")) return@mapNotNull null
        feedItem(
            pageUrl = "https://www.youtube.com/watch?v=$videoId",
            source = "YOUTUBE",
            title = title,
            creator = o.str("uploaderName").ifBlank { o.str("uploader") },
            durationSec = o.int("duration"),
            thumbnailUrl = o.str("thumbnail").ifBlank { o.str("thumbnailUrl") },
            viewCount = o.long("views"),
            description = o.str("shortDescription").ifBlank { o.str("description") },
        )
    }
}

// ----------------------------------------------------------------------
// Reddit post-search response (PullPush /reddit/search/submission; legacy
// Arctic Shift /api/posts/search shares the field shape):
// { "data": [ { permalink, title, author, score, is_video, url, thumbnail,
//               media: { reddit_video: { duration, ... } } } ] }
// Only posts that actually carry a reddit video are kept.
// ----------------------------------------------------------------------

/**
 * Arctic Shift /api/subreddits/search response:
 * { "data": [ { "display_name": "Minecraft", "subscribers": ... } ], "error": null }
 * Returns clean, bounded, deduped subreddit names in response order.
 */
internal fun parseArcticShiftSubreddits(body: String, limit: Int = 10): List<String> {
    if (limit <= 0) return emptyList()
    val root = runCatching { discoveryJson.parseToJsonElement(body).obj() }.getOrNull()
        ?: return emptyList()
    if (root.str("error").isNotBlank()) return emptyList()
    val data = root["data"]?.arr() ?: return emptyList()
    val nameRegex = Regex("^[A-Za-z0-9_]{2,32}$")
    return data.asSequence()
        .mapNotNull { element ->
            val obj = element.obj() ?: return@mapNotNull null
            obj.str("display_name")
                .ifBlank { obj.str("subreddit") }
                .trim()
                .trim('/')
                .takeIf { nameRegex.matches(it) }
        }
        .distinct()
        .take(limit)
        .toList()
}

/** Piped `/nextpage/search` cursor token from a search response, or null. */
internal fun parsePipedNextPageToken(body: String): String? =
    runCatching {
        discoveryJson.parseToJsonElement(body).obj()?.str("nextpage")
    }.getOrNull()?.takeIf { it.isNotBlank() }

/** Parsed page of a direct YouTube InnerTube WEB `/youtubei/v1/search` call. */
internal data class InnerTubeSearchPage(
    val items: List<FeedItem>,
    val continuationToken: String? = null,
)

/**
 * Walks an InnerTube WEB search response (both initial search and continuation)
 * and extracts both standard `videoRenderer` cards and Shorts
 * `shortsLockupViewModel` / `reelItemRenderer` cards plus the first continuation
 * token for pagination. Pure JVM and deterministic.
 */
internal fun parseYouTubeInnerTubeSearch(body: String): InnerTubeSearchPage {
    val root = runCatching { discoveryJson.parseToJsonElement(body) }.getOrNull()
        ?: return InnerTubeSearchPage(emptyList(), null)
    val found = LinkedHashMap<String, FeedItem>()
    var continuation: String? = null

    fun textOf(obj: JsonObject?, key: String): String {
        val node = obj?.get(key)?.obj() ?: return ""
        val simple = node.str("simpleText")
        if (simple.isNotBlank()) return simple
        val content = node.str("content")
        if (content.isNotBlank()) return content
        val runs = node["runs"]?.arr() ?: return ""
        return runs.mapNotNull { it.obj()?.str("text") }.joinToString("").trim()
    }

    fun parseDurationSec(raw: String): Int {
        val clean = raw.trim()
        if (clean.isBlank() || clean.equals("LIVE", ignoreCase = true)) return 0
        val parts = clean.split(':').mapNotNull { it.trim().toIntOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> 0
        }.coerceAtLeast(0)
    }

    fun parseViewCount(raw: String): Long {
        val lower = raw.lowercase().replace(",", "").trim()
        val match = Regex("""(\d+(?:\.\d+)?)\s*([kmb])?""").find(lower) ?: return 0L
        val num = match.groupValues[1].toDoubleOrNull() ?: return 0L
        val mult = when (match.groupValues[2]) {
            "k" -> 1_000.0
            "m" -> 1_000_000.0
            "b" -> 1_000_000_000.0
            else -> 1.0
        }
        return (num * mult).toLong().coerceAtLeast(0L)
    }

    fun walk(el: JsonElement, depth: Int) {
        if (depth > 32) return
        when (el) {
            is JsonObject -> {
                el["videoRenderer"]?.obj()?.let { vr ->
                    val id = vr.str("videoId")
                    if (YT_VIDEO_ID_REGEX.matches(id) && id !in found) {
                        val title = textOf(vr, "title")
                        val creator = textOf(vr, "ownerText").ifBlank { textOf(vr, "longBylineText") }
                        val durationSec = parseDurationSec(textOf(vr, "lengthText"))
                        val views = parseViewCount(textOf(vr, "viewCountText").ifBlank { textOf(vr, "shortViewCountText") })
                        val thumb = vr["thumbnail"]?.obj()?.get("thumbnails")?.arr()
                            ?.mapNotNull { it.obj()?.str("url") }
                            ?.lastOrNull { it.startsWith("http") }
                            .orEmpty()
                        val publishedText = textOf(vr, "publishedTimeText")
                        val publishedAt = TimeWindowPolicy.parseRelativeAgeMs(
                            publishedText,
                            System.currentTimeMillis(),
                        ) ?: 0L
                        val description = textOf(vr, "descriptionSnippet")
                        feedItem(
                            pageUrl = "https://www.youtube.com/watch?v=$id",
                            source = "YOUTUBE",
                            title = title,
                            creator = creator,
                            durationSec = durationSec,
                            thumbnailUrl = thumb,
                            viewCount = views,
                            description = description,
                            publishedAt = publishedAt,
                        )?.let { found[id] = it }
                    }
                    return
                }
                el["shortsLockupViewModel"]?.obj()?.let { sl ->
                    val id = sl["onTap"]?.obj()
                        ?.get("innertubeCommand")?.obj()
                        ?.get("reelWatchEndpoint")?.obj()
                        ?.str("videoId")
                        .orEmpty()
                    if (YT_VIDEO_ID_REGEX.matches(id) && id !in found) {
                        val overlay = sl["overlayMetadata"]?.obj()
                        val title = textOf(overlay, "primaryText")
                            .ifBlank { sl.str("accessibilityText").substringBefore(',').trim() }
                        val views = parseViewCount(textOf(overlay, "secondaryText"))
                        val thumb = sl["thumbnail"]?.obj()?.get("sources")?.arr()
                            ?.mapNotNull { it.obj()?.str("url") }
                            ?.lastOrNull { it.startsWith("http") }
                            .orEmpty()
                        val publishedAt = TimeWindowPolicy.parseRelativeAgeMs(
                            textOf(overlay, "secondaryText"),
                            System.currentTimeMillis(),
                        ) ?: 0L
                        feedItem(
                            pageUrl = "https://www.youtube.com/watch?v=$id",
                            source = "YOUTUBE",
                            title = title,
                            creator = "YouTube Shorts",
                            durationSec = 30,
                            thumbnailUrl = thumb,
                            viewCount = views,
                            publishedAt = publishedAt,
                        )?.let { found[id] = it }
                    }
                    return
                }
                if (continuation == null) {
                    el["continuationCommand"]?.obj()?.str("token")?.takeIf { it.isNotBlank() }?.let {
                        continuation = it
                    }
                }
                for (value in el.values) walk(value, depth + 1)
            }
            is JsonArray -> {
                for (child in el) walk(child, depth + 1)
            }
            else -> Unit
        }
    }

    walk(root, 0)
    return InnerTubeSearchPage(found.values.toList(), continuation)
}

/**
 * Decoded Reddit `embed.reddit.com` post metadata. Used only as a keyless
 * fallback when Arctic Shift / rxddit are unavailable (e.g. Arctic Shift 530).
 */
internal data class RedditEmbedPost(
    val postId: String,
    val subreddit: String,
    val title: String,
    val author: String,
    val streamUrl: String,
    val durationSec: Int,
    val thumbnailUrl: String = "",
    val nsfw: Boolean = false,
    /** External video-page URL for link posts (e.g. YouTube), resolved later. */
    val externalUrl: String = "",
)

private val HTML_ENTITY_REGEX = Regex("""&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);""")

internal fun decodeHtmlEntities(raw: String, maxLength: Int = 1_000_000): String {
    val input = if (raw.length > maxLength) raw.substring(0, maxLength) else raw
    return HTML_ENTITY_REGEX.replace(input) { match ->
        when (val entity = match.groupValues[1]) {
            "amp" -> "&"
            "quot" -> "\""
            "apos", "#39", "#x27", "#X27" -> "'"
            "lt" -> "<"
            "gt" -> ">"
            "nbsp" -> " "
            else -> {
                when {
                    entity.startsWith("#x", ignoreCase = true) -> {
                        entity.substring(2).toIntOrNull(16)
                            ?.let { if (it in 0..0x10FFFF) String(Character.toChars(it)) else null }
                            ?: match.value
                    }
                    entity.startsWith("#") -> {
                        entity.substring(1).toIntOrNull()
                            ?.let { if (it in 0..0x10FFFF) String(Character.toChars(it)) else null }
                            ?: match.value
                    }
                    else -> match.value
                }
            }
        }
    }
}

private fun stripHtmlTags(raw: String): String = raw
    .replace(Regex("""<script[^>]*>.*?</script>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
    .replace(Regex("""<style[^>]*>.*?</style>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
    .replace(Regex("""<[^>]+>"""), " ")
    .let(::decodeHtmlEntities)
    .replace(Regex("""\s+"""), " ")
    .trim()

/** Extracts the text of the first element carrying `attr="..."`, supporting nested tags. */
private fun elementTextByAttr(html: String, attr: String): String? {
    val attrIndex = html.indexOf(if (attr.endsWith("\"")) attr else "$attr=\"")
    if (attrIndex < 0) return null
    val tagStart = html.lastIndexOf('<', attrIndex)
    if (tagStart < 0) return null
    var nameEnd = tagStart + 1
    while (nameEnd < html.length && (html[nameEnd].isLetterOrDigit() || html[nameEnd] == '-')) {
        nameEnd++
    }
    val tagName = html.substring(tagStart + 1, nameEnd)
    if (tagName.isEmpty()) return null
    val openEnd = html.indexOf('>', attrIndex)
    if (openEnd < 0) return null
    val closeIndex = html.indexOf("</$tagName", openEnd + 1)
    if (closeIndex < 0) return null
    return stripHtmlTags(html.substring(openEnd + 1, closeIndex))
}

/**
 * Parses the video posts out of `https://embed.reddit.com/r/<sub>/?embed=true`.
 * Feed blocks carry `data-postdata` JSON, title text, and a `<shreddit-player>`
 * (or v.redd.it preview) only for playable video/multi-media posts.
 */
internal fun parseRedditEmbedFeed(html: String, subreddit: String = ""): List<FeedItem> =
    parseRedditEmbedFeedInternal(html, subreddit, requirePlayableMedia = true)

/**
 * Parses ALL post blocks (title/author/permalink/thumbnail) from the embed
 * feed, including external-link posts whose new embedv2 markup uses a
 * thumbnail (`faceplate-img`) instead of `<shreddit-player>`. Used only for
 * explicit Menu slots where each candidate is verified through its post page.
 */
internal fun parseRedditEmbedFeedCandidates(html: String, subreddit: String = ""): List<FeedItem> =
    parseRedditEmbedFeedInternal(html, subreddit, requirePlayableMedia = false)

private fun parseRedditEmbedFeedInternal(
    html: String,
    subreddit: String,
    requirePlayableMedia: Boolean,
): List<FeedItem> {
    if (html.isBlank()) return emptyList()
    val postDataMatches = Regex("""data-postdata="([^"]+)"""").findAll(html).toList()
    if (postDataMatches.isEmpty()) return emptyList()
    val out = ArrayList<FeedItem>()
    val seen = HashSet<String>()
    for ((index, match) in postDataMatches.withIndex()) {
        val blockEnd = postDataMatches.getOrNull(index + 1)?.range?.first ?: html.length
        val block = html.substring(match.range.first, blockEnd)
        val rawJson = decodeHtmlEntities(match.groupValues[1])
        val obj = runCatching {
            discoveryJson.parseToJsonElement(rawJson).jsonObject
        }.getOrNull() ?: continue
        if (obj["promoted"]?.jsonPrimitive?.booleanOrNull == true) continue
        val id = obj["id"]?.jsonPrimitive?.content.orEmpty().removePrefix("t3_")
        if (id.isEmpty()) continue
        val postUrl = obj["url"]?.jsonPrimitive?.content.orEmpty()
        val effectiveSub = subreddit.ifBlank {
            Regex("""/r/([A-Za-z0-9_]+)/comments/""").find(postUrl)?.groupValues?.get(1).orEmpty()
        }
        val pageUrl = postUrl.substringBefore('?').ifBlank {
            "https://www.reddit.com/r/$effectiveSub/comments/$id/"
        }
        if (!pageUrl.contains("/comments/$id")) continue
        val playerSrc = Regex("""<shreddit-player[^>]+src="([^"]+)"""").find(block)
            ?.groupValues?.get(1)?.let { decodeHtmlEntities(it) }
        val previewVideoId = Regex("""preview="https?://v\.redd\.it/([A-Za-z0-9]+)""")
            .find(block)?.groupValues?.get(1)
        if (requirePlayableMedia && playerSrc.isNullOrBlank() && previewVideoId.isNullOrBlank()) continue
        if (!seen.add(pageUrl)) continue
        val title = elementTextByAttr(block, "data-testid=\"post-title\"")
            ?.takeIf { it.isNotBlank() }
            ?: "(Reddit video)"
        val author = elementTextByAttr(block, "data-testid=\"user-name\"")
            ?.removePrefix("u/")?.takeIf { it.isNotBlank() }
            ?: "unknown"
        val decodedBlock = decodeHtmlEntities(block)
        val durationSec = Regex("""packaged-media-json="([^"]+)"""").find(block)
            ?.groupValues?.get(1)?.let { decodeHtmlEntities(it) }
            ?.let { Regex(""""duration"\s*:\s*(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
            ?: Regex(""""duration"\s*:\s*(\d+)""").find(decodedBlock)?.groupValues?.get(1)?.toIntOrNull()
            ?: 0
        val poster = Regex("""\bposter="([^"]+)"""").find(block)
            ?.groupValues?.get(1)?.let { decodeHtmlEntities(it) }.orEmpty()
            .ifBlank {
                Regex("""<faceplate-img[^>]+src="([^"]+)"""").find(block)
                    ?.groupValues?.get(1)?.let { decodeHtmlEntities(it) }.orEmpty()
            }
        val nsfwFlag = obj["nsfw"]?.jsonPrimitive?.booleanOrNull == true ||
            obj["over_18"]?.jsonPrimitive?.booleanOrNull == true ||
            obj["over18"]?.jsonPrimitive?.booleanOrNull == true
        val subredditOver18 = obj["subreddit_over_18"]?.jsonPrimitive?.booleanOrNull == true ||
            RedditNsfwPolicy.isKnownNsfwSubreddit(effectiveSub)
        val flair = obj["link_flair_text"]?.jsonPrimitive?.content.orEmpty()
        val nsfw = nsfwFlag || subredditOver18 || RedditNsfwPolicy.isNsfwFlair(flair)
        val createdMs = obj["created_timestamp"]?.jsonPrimitive?.longOrNull
            ?: obj["created_utc"]?.jsonPrimitive?.longOrNull?.let { it * 1000L }
            ?: 0L
        val aiFlag = obj["is_ai_generated"]?.jsonPrimitive?.booleanOrNull == true ||
            obj["ai_generated"]?.jsonPrimitive?.booleanOrNull == true ||
            obj["is_aigc"]?.jsonPrimitive?.booleanOrNull == true ||
            obj["aigc"]?.jsonPrimitive?.booleanOrNull == true
        val description = buildString {
            if (nsfw) append("nsfw")
            if (flair.isNotBlank()) {
                if (isNotEmpty()) append('\n')
                append(flair)
            }
        }
        out += FeedItem(
            id = 0L,
            pageUrl = pageUrl,
            source = "REDDIT",
            title = title.take(180),
            creator = "u/$author",
            durationSec = durationSec.coerceAtLeast(0),
            thumbnailUrl = poster.takeIf { it.startsWith("http") }.orEmpty(),
            description = description,
            publishedAt = createdMs.coerceAtLeast(0L),
            isNsfw = nsfw,
            isAiGenerated = aiFlag,
        )
        if (out.size >= 50) break
    }
    return out
}

/**
 * Extracts an external video link from a Reddit embed post page (e.g. an
 * r/videos YouTube link post: `"post":{"id":...,"url":"https://youtube..."}`).
 */
internal fun extractRedditExternalVideoUrl(html: String): String {
    if (html.isBlank()) return ""
    val decoded = decodeHtmlEntities(html).replace("\\u0026", "&")
    val postUrlRegex = Regex(
        """"post"\s*:\s*\{[^{}]{0,600}?"url"\s*:\s*"([^"]+)"""",
        RegexOption.DOT_MATCHES_ALL,
    )
    val candidates = ArrayList<String>()
    postUrlRegex.findAll(decoded).forEach { candidates += it.groupValues[1] }
    val vendorRegex = Regex(
        """https?://(?:www\.|m\.)?(?:youtube\.com/(?:watch\?v=|shorts/)[A-Za-z0-9_-]+|youtu\.be/[A-Za-z0-9_-]+|vimeo\.com/\d+|streamable\.com/[A-Za-z0-9]+|dailymotion\.com/video/[A-Za-z0-9]+|clips\.twitch\.tv/[A-Za-z0-9_-]+|twitch\.tv/videos/\d+)""",
        RegexOption.IGNORE_CASE,
    )
    for (raw in candidates) {
        val clean = raw.replace("\\/", "/").trim()
        if (vendorRegex.matches(clean)) return clean
    }
    return vendorRegex.find(decoded)?.value.orEmpty()
}

/** Parses a single `embed.reddit.com/r/<sub>/comments/<id>/?embed=true` page. */
internal fun parseRedditEmbedPost(html: String): RedditEmbedPost? {
    if (html.isBlank()) return null
    val playerSrc = Regex("""<shreddit-player[^>]+src="([^"]+)"""").find(html)
        ?.groupValues?.get(1)?.let { decodeHtmlEntities(it) }
        ?.takeIf { it.startsWith("http") }
    val packagedRaw = Regex("""packaged-media-json="([^"]+)"""").find(html)
        ?.groupValues?.get(1)?.let { decodeHtmlEntities(it) }.orEmpty()
    val previewVideoId = Regex("""preview="https?://v\.redd\.it/([A-Za-z0-9]+)""")
        .find(html)?.groupValues?.get(1)
    val mp4Url = if (packagedRaw.isNotBlank()) {
        Regex(""""url"\s*:\s*"(https://packaged-media\.redd\.it/[^"]+)"""")
            .findAll(packagedRaw)
            .map { decodeHtmlEntities(it.groupValues[1]).replace("\\u0026", "&") }
            .maxByOrNull { url ->
                Regex("""res_(\d+)p""").find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            }
    } else null
    val streamUrl = playerSrc
        ?: mp4Url
        ?: previewVideoId?.let { "https://v.redd.it/$it/HLSPlaylist.m3u8" }
    val externalUrl = if (streamUrl == null) extractRedditExternalVideoUrl(html) else ""
    if (streamUrl == null && externalUrl.isBlank()) return null
    val postId = Regex("""(?:t3_|/comments/)([a-z0-9]{5,8})""").find(html)
        ?.groupValues?.get(1).orEmpty()
    val subreddit = Regex("""/r/([A-Za-z0-9_]+)/comments/""").find(html)
        ?.groupValues?.get(1).orEmpty()
    val title = Regex("""<h1[^>]*>(.*?)</h1>""", RegexOption.DOT_MATCHES_ALL)
        .find(html)?.groupValues?.get(1)?.let(::stripHtmlTags)
        ?.takeIf { it.isNotBlank() }
        ?: "(Reddit video)"
    val author = Regex("""https?://(?:www\.)?reddit\.com/user/([A-Za-z0-9_-]+)""")
        .find(html)?.groupValues?.get(1) ?: "unknown"
    val durationSec = Regex(""""duration"\s*:\s*(\d+)""").find(packagedRaw)
        ?.groupValues?.get(1)?.toIntOrNull() ?: 0
    val decoded = decodeHtmlEntities(html)
    val nsfw = Regex(""""nsfw"\s*:\s*true""").containsMatchIn(decoded) ||
        Regex(""""over_18"\s*:\s*true""").containsMatchIn(decoded) ||
        Regex(""""over18"\s*:\s*true""").containsMatchIn(decoded) ||
        Regex(""""subreddit_over_18"\s*:\s*true""").containsMatchIn(decoded) ||
        RedditNsfwPolicy.isKnownNsfwSubreddit(subreddit)
    val poster = Regex("""\bposter="([^"]+)"""").find(html)
        ?.groupValues?.get(1)?.let { decodeHtmlEntities(it) }.orEmpty()
    return RedditEmbedPost(
        postId = postId,
        subreddit = subreddit,
        title = title.take(180),
        author = author,
        streamUrl = streamUrl.orEmpty(),
        durationSec = durationSec.coerceAtLeast(0),
        thumbnailUrl = poster.takeIf { it.startsWith("http") }.orEmpty(),
        nsfw = nsfw,
        externalUrl = externalUrl,
    )
}

/** Extracts (subreddit, postId) pairs from search-engine HTML. */
internal fun extractRedditPostRefs(html: String, limit: Int = 20): List<Pair<String, String>> {
    if (limit <= 0) return emptyList()
    val normalized = runCatching { java.net.URLDecoder.decode(html, "UTF-8") }.getOrElse { html }
        .replace("&amp;", "&")
        .replace("\\/", "/")
    val regex = Regex(
        """reddit\.com/r/([A-Za-z0-9_]+)/comments/([a-z0-9]{5,8})""",
        RegexOption.IGNORE_CASE,
    )
    val out = ArrayList<Pair<String, String>>()
    val seen = HashSet<String>()
    for (match in regex.findAll(normalized)) {
        val sub = match.groupValues[1]
        val id = match.groupValues[2].lowercase()
        if (seen.add(id)) out += sub to id
        if (out.size >= limit) break
    }
    return out
}

internal fun parseArcticShiftPosts(body: String): List<FeedItem> {
    val root = discoveryJson.parseToJsonElement(body).obj() ?: return emptyList()
    if (root["error"] != null && root["error"] !is kotlinx.serialization.json.JsonNull) return emptyList()
    val data = root["data"]?.arr() ?: return emptyList()
    val vReddItRegex = Regex("""^https?://v\.redd\.it/[A-Za-z0-9]+""", RegexOption.IGNORE_CASE)
    return data.mapNotNull { el ->
        val p = el.obj() ?: return@mapNotNull null
        // Reject posts that were removed/deleted after archiving: they resolve
        // to missing media and were the main source of Reddit playback errors.
        if (p.str("removed_by_category").isNotBlank()) return@mapNotNull null
        val title = p.str("title")
        if (title == "[removed]" || title == "[deleted]") return@mapNotNull null
        val redditVideo = p["media"]?.obj()?.get("reddit_video")?.obj()
            ?: p["secure_media"]?.obj()?.get("reddit_video")?.obj()
        val playableUrl = redditVideo?.let { rv ->
            sequenceOf("hls_url", "fallback_url", "dash_url")
                .map { rv.str(it) }
                .firstOrNull { it.startsWith("http", ignoreCase = true) }
        } ?: p.str("url").takeIf { vReddItRegex.containsMatchIn(it) }
            ?: return@mapNotNull null
        val permalink = p.str("permalink")
        if (permalink.isBlank() || !permalink.startsWith("/r/")) return@mapNotNull null
        val duration = redditVideo?.int("duration") ?: 0
        val over18 = p.bool("over_18") ||
            p.bool("subreddit_over_18") ||
            RedditNsfwPolicy.isKnownNsfwSubreddit(p.str("subreddit")) ||
            RedditNsfwPolicy.isNsfwFlair(p.str("link_flair_text")) ||
            RedditNsfwPolicy.isNsfwFlair(title)
        val aiFlag = p.bool("is_ai_generated") ||
            p.bool("ai_generated") ||
            p.bool("is_aigc") ||
            p.bool("aigc")
        val flairAndSelftext = listOf(p.str("selftext"), p.str("link_flair_text"))
            .filter { it.isNotBlank() }
            .joinToString("\n")
        feedItem(
            pageUrl = "https://www.reddit.com$permalink",
            source = "REDDIT",
            title = title,
            creator = "u/" + p.str("author").ifBlank { "unknown" },
            durationSec = duration,
            thumbnailUrl = p.str("thumbnail").takeIf { it.startsWith("http") }.orEmpty(),
            viewCount = p.long("view_count"),
            likeCount = p.long("score").takeIf { it > 0 } ?: p.long("ups"),
            description = if (over18) "nsfw\n$flairAndSelftext" else flairAndSelftext,
            publishedAt = TimeWindowPolicy.epochSecondsToMs(p["created_utc"]),
            isNsfw = over18,
            isAiGenerated = aiFlag,
        )?.takeIf { playableUrl.isNotBlank() }?.let { item ->
            val lang = com.example.feeder.language.LanguagePolicy.normalizeCode(p.str("language"))
            if (lang.isNotEmpty()) item.copy(videoLanguage = lang) else item
        }
    }
}

/** Oldest `created_utc` in an Arctic Shift posts page, for `before=` pagination. */
internal fun oldestArcticShiftCreatedUtc(body: String): Long? {
    val root = discoveryJson.parseToJsonElement(body).obj() ?: return null
    val data = root["data"]?.arr() ?: return null
    var oldest: Long? = null
    for (el in data) {
        val value = el.obj()?.long("created_utc") ?: 0L
        if (value > 0 && (oldest == null || value < oldest)) oldest = value
    }
    return oldest
}

/** One search-engine result pointing at a Reddit post (with snippet context). */
internal data class RedditSearchHit(
    val subreddit: String,
    val postId: String,
    val pageUrl: String,
    val title: String,
    val snippet: String,
)

/**
 * Extracts Reddit post results from search-engine HTML. Strictly filters to
 * the requested [subreddit] when supplied (case-insensitive exact match, never
 * cross-subreddit leakage) and returns the surrounding stripped text context
 * so the caller can verify query-token relevance in title/snippet.
 */
internal fun parseRedditSearchHits(
    html: String,
    subreddit: String? = null,
    limit: Int = 20,
): List<RedditSearchHit> {
    if (html.isBlank() || limit <= 0) return emptyList()
    val wantedSub = subreddit?.trim()?.removePrefix("r/")?.lowercase().orEmpty()
    val candidates = listOf(
        html.replace("&amp;", "&").replace("\\/", "/"),
        runCatching { java.net.URLDecoder.decode(html, "UTF-8") }.getOrElse { html }
            .replace("&amp;", "&").replace("\\/", "/"),
    )
    val urlRegex = Regex(
        """(?:https?://)?(?:www\.)?reddit\.com/r/([A-Za-z0-9_]+)/comments/([a-z0-9]{5,8})(?:/([^"'\s<>\\]*))?""",
        RegexOption.IGNORE_CASE,
    )
    val out = ArrayList<RedditSearchHit>()
    val seen = HashSet<String>()
    for (source in candidates) {
        for (match in urlRegex.findAll(source)) {
            val sub = match.groupValues[1]
            val id = match.groupValues[2].lowercase()
            if (wantedSub.isNotEmpty() && !sub.equals(wantedSub, ignoreCase = true)) continue
            val slug = match.groupValues[3].trim('/').take(120)
            val key = "${sub.lowercase()}|$id"
            if (!seen.add(key)) continue
            val start = (match.range.first - 160).coerceAtLeast(0)
            val end = (match.range.last + 300).coerceAtMost(source.length)
            val contextHtml = source.substring(start, end)
            val snippet = stripHtmlTags(contextHtml).take(420)
            // Prefer a nearby heading as a clean title.
            val title = Regex(
                """<(?:h[1-4]|a)[^>]*>(.*?)</(?:h[1-4]|a)>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            ).findAll(contextHtml)
                .map { stripHtmlTags(it.groupValues[1]) }
                .map { it.trim() }
                .filter { it.length in 3..180 && it.any { ch -> ch.isLetter() } }
                .minByOrNull { kotlin.math.abs(it.length - 64) }
                .orEmpty()
            val pageUrl = "https://www.reddit.com/r/$sub/comments/$id/" +
                if (slug.isNotBlank()) "$slug/" else ""
            out += RedditSearchHit(
                subreddit = sub,
                postId = id,
                pageUrl = pageUrl,
                title = title,
                snippet = snippet,
            )
            if (out.size >= limit) return out
        }
        if (out.isNotEmpty()) break
    }
    return out
}

/** Extracts deduped Reddit post IDs from search-engine HTML (for Arctic Shift lookup). */
internal fun extractRedditPostIds(html: String, limit: Int = 20): List<String> {
    if (limit <= 0) return emptyList()
    val normalized = runCatching { java.net.URLDecoder.decode(html, "UTF-8") }.getOrElse { html }
        .replace("&amp;", "&")
        .replace("\\/", "/")
    val regex = Regex("""reddit\.com/r/[A-Za-z0-9_]+/comments/([a-z0-9]{5,8})""", RegexOption.IGNORE_CASE)
    return regex.findAll(normalized)
        .map { it.groupValues[1].lowercase() }
        .distinct()
        .take(limit)
        .toList()
}

// ----------------------------------------------------------------------
// yt-dlp --flat-playlist --dump-single-json (TikTok creator pages):
// { "entries": [ { webpage_url|url, id, title, uploader, uploader_url,
//     duration, view_count, thumbnail, extractor } ] }
// TikTok flat entries often lack webpage_url; the page URL is then rebuilt
// from uploader_url + "/video/" + id.
// ----------------------------------------------------------------------

internal fun parseFlatPlaylist(body: String): List<FeedItem> {
    val root = discoveryJson.parseToJsonElement(body).obj() ?: return emptyList()
    val entries = root["entries"]?.arr() ?: return emptyList()
    return entries.mapNotNull { el ->
        val e = el.obj() ?: return@mapNotNull null
        var url = e.str("webpage_url").ifBlank { e.str("url") }
        if (!url.startsWith("http", ignoreCase = true)) {
            val uploaderUrl = e.str("uploader_url").ifBlank { e.str("channel_url") }
            val id = e.str("id")
            if (uploaderUrl.startsWith("http", ignoreCase = true) && id.isNotBlank()) {
                url = "$uploaderUrl/video/$id"
            }
        }
        if (!url.startsWith("http", ignoreCase = true)) return@mapNotNull null
        val haystack = "$url ${e.str("uploader_url")} ${e.str("channel_url")} ${e.str("extractor")} ${e.str("ie_key")}".lowercase()
        val source = when {
            haystack.contains("instagram") -> "INSTAGRAM"
            haystack.contains("tiktok") -> "TIKTOK"
            haystack.contains("youtube") || haystack.contains("youtu.be") -> "YOUTUBE"
            else -> return@mapNotNull null
        }
        val thumbs = e["thumbnails"]?.arr()
        val thumb = thumbs?.mapNotNull { t -> t.obj()?.str("url") }
            ?.lastOrNull { it.startsWith("http") }
            ?: e.str("thumbnail").takeIf { it.startsWith("http") }.orEmpty()
        val publishedAt = TimeWindowPolicy.epochSecondsToMs(e["timestamp"])
            .takeIf { it > 0L }
            ?: TimeWindowPolicy.parseIso8601Ms(e.str("upload_date"))
            ?: 0L
        feedItem(
            pageUrl = url,
            source = source,
            title = e.str("title"),
            creator = e.str("uploader").ifBlank { e.str("channel") },
            durationSec = e.int("duration"),
            thumbnailUrl = thumb,
            viewCount = e.long("view_count"),
            likeCount = e.long("like_count"),
            description = VideoMetadata.cleanDescription(e.str("description")),
            publishedAt = publishedAt,
        )
    }
}

// ----------------------------------------------------------------------
// Instagram discovery - profile pages are login-gated/broken in 2026, so
// post URLs are discovered via web search HTML and resolved later, one by
// one, through the yt-dlp single-post path at playback time.
// ----------------------------------------------------------------------

private val IG_URL_REGEX = Regex(
    """instagram\.com/(?:[A-Za-z0-9_.]+/)?(reel|tv|p)/([A-Za-z0-9_-]{6,20})""",
    RegexOption.IGNORE_CASE,
)
// Search-engine result hrefs are often percent-encoded or JSON-escaped:
// instagram.com%2Freel%2F<code> or instagram.com%2Fuser%2Freel%2F<code>
private val IG_URL_ENCODED_REGEX = Regex(
    """instagram(?:\\?\\.|[.\\]+)com%2F(?:[A-Za-z0-9_.]+%2F)?(reel|tv|p)%2F([A-Za-z0-9_-]{6,20})""",
    RegexOption.IGNORE_CASE,
)
private val IG_BASE64_WRAPPER_REGEX = Regex("""[?&]u=a1([A-Za-z0-9_\-]+)""")

internal fun canonicalInstagramUrl(raw: String): String? {
    val m = IG_URL_REGEX.find(raw) ?: return null
    val shape = m.groupValues[1].lowercase()
    val code = m.groupValues[2].trim('/', '\\', '"', '%')
    if (code.length < 6) return null
    return "https://www.instagram.com/$shape/$code/"
}

internal fun parseInstagramLinks(
    body: String,
    limit: Int,
    includePosts: Boolean = false,
): List<FeedItem> {
    if (limit <= 0) return emptyList()
    val cleaned = body.replace("&amp;", "&").replace("\\/", "/")
    val decoded = runCatching { java.net.URLDecoder.decode(cleaned, "UTF-8") }.getOrElse { cleaned }
    val reel = LinkedHashSet<String>()
    val other = LinkedHashSet<String>()
    fun add(shape: String, code: String) {
        val cleanCode = code.trim('/', '\\', '"', '%')
        if (cleanCode.length < 6) return
        if (shape.equals("p", ignoreCase = true) && !includePosts) return
        val url = "https://www.instagram.com/${shape.lowercase()}/$cleanCode/"
        if (shape.equals("reel", ignoreCase = true)) reel += url else other += url
    }
    for (source in listOf(cleaned, decoded)) {
        IG_URL_REGEX.findAll(source).forEach { add(it.groupValues[1], it.groupValues[2]) }
        IG_URL_ENCODED_REGEX.findAll(source).forEach { add(it.groupValues[1], it.groupValues[2]) }
    }
    // Bing/Google redirect wrappers base64url-encode the destination in `u=a1...`.
    IG_BASE64_WRAPPER_REGEX.findAll(cleaned).forEach { match ->
        runCatching {
            val raw = java.util.Base64.getUrlDecoder().decode(match.groupValues[1])
            String(raw, Charsets.UTF_8)
        }.getOrNull()?.let { destination ->
            IG_URL_REGEX.findAll(destination).forEach { add(it.groupValues[1], it.groupValues[2]) }
        }
    }
    return (reel + other).take(limit)
        .mapNotNull { url ->
            feedItem(
                pageUrl = url,
                source = "INSTAGRAM",
                title = "Instagram reel",
                creator = "Instagram",
                durationSec = 0,
            )
        }
        .toList()
}


/**
 * C3 - tweet URLs found by a web search (`site:x.com <query>`). X has no
 * public search, so the query goes through search engines and each result is
 * resolved later with FxTwitter. Returns normalized, deduped URLs.
 */
internal fun extractTweetUrls(html: String): List<String> {
    val cleaned = html.replace("&amp;", "&").replace("\\/", "/")
    val decoded = runCatching { java.net.URLDecoder.decode(cleaned, "UTF-8") }.getOrElse { cleaned }
    val regex = Regex(
        """https?://(?:www\.|mobile\.)?(?:x|twitter)\.com/([A-Za-z0-9_]{1,15})/status/(\d{5,25})""",
    )
    val found = LinkedHashSet<String>()
    for (source in listOf(cleaned, decoded)) {
        regex.findAll(source).forEach {
            found += "https://x.com/${it.groupValues[1]}/status/${it.groupValues[2]}"
        }
    }
    return found.toList()
}


/**
 * vxTwitter fallback answer as a FeedItem (video tweets only). Flat shape:
 * { tweetID, tweetURL, author_screen_name, text, mediaURLs: [...],
 *   media_extended: [{ url, thumbnail_url, duration_millis, type }] }
 */
internal fun parseVxTwitterPost(body: String, fallbackUrl: String = ""): FeedItem? {
    return try {
        val root = discoveryJson.parseToJsonElement(body) as? JsonObject ?: return null
        fun str(key: String): String =
            (root[key] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
        fun strOf(obj: JsonObject?, key: String): String =
            (obj?.get(key) as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
        val extendedList = (root["media_extended"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            .orEmpty()
        val isVideoUrl = { url: String ->
            url.startsWith("http") && (
                url.contains(".mp4", ignoreCase = true) ||
                    url.contains(".m3u8", ignoreCase = true) ||
                    url.contains(".webm", ignoreCase = true)
                )
        }
        val videoExtended = extendedList.firstOrNull { obj ->
            val type = strOf(obj, "type").lowercase()
            val url = strOf(obj, "url")
            type == "video" || type == "gif" || isVideoUrl(url)
        }
        val mediaUrl = videoExtended?.let { strOf(it, "url") }?.takeIf { it.startsWith("http") }
            ?: (root["mediaURLs"] as? JsonArray)
                ?.mapNotNull { el -> runCatching { el.jsonPrimitive.content }.getOrNull() }
                ?.firstOrNull { isVideoUrl(it) }
            ?: return null
        val text = str("text")
        val author = str("author_screen_name").ifBlank { str("user_screen_name") }
        val publishedAt = firstTimestampMs(
            str("created_timestamp"),
            str("created_at"),
            str("date"),
        )
        FeedItem(
            id = 0L,
            pageUrl = str("tweetURL").ifBlank { fallbackUrl },
            source = "X",
            title = text.take(180),
            creator = author.takeIf { it.isNotBlank() }?.let { "@${it.removePrefix("@")}" }.orEmpty(),
            durationSec = (strOf(videoExtended, "duration_millis").toLongOrNull() ?: 0L)
                .let { (it / 1000L).toInt() },
            thumbnailUrl = strOf(videoExtended, "thumbnail_url")
                .ifBlank { mediaUrl },
            description = text,
            publishedAt = publishedAt,
        )
    } catch (_: Exception) {
        null
    }
}

/**
 * C3 - one FxTwitter v1 (`/status/{id}` -> `tweet`) or v2 (`/2/status/{id}` ->
 * `status`) answer as a FeedItem (video tweets only), preserving the platform
 * `lang` field for layered language filtering. Uses kotlinx JSON so it is
 * testable on the JVM.
 */
internal fun parseFxTwitterPost(body: String, fallbackUrl: String = ""): FeedItem? {
    return try {
        val root = kotlinx.serialization.json.Json.parseToJsonElement(body)
            as? kotlinx.serialization.json.JsonObject ?: return null
        val tweet = (root["status"] as? kotlinx.serialization.json.JsonObject)
            ?: (root["tweet"] as? kotlinx.serialization.json.JsonObject)
            ?: return null
        val media = tweet["media"] as? kotlinx.serialization.json.JsonObject ?: return null
        val videos = media["videos"] as? kotlinx.serialization.json.JsonArray ?: return null
        fun str(obj: kotlinx.serialization.json.JsonObject, key: String): String =
            (obj[key] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
        // Accept v1 (`variants[]`) and v2 (`formats[]`): a video tweet can
        // expose its MP4/HLS only inside `formats` (or top-level `url`).
        val video = videos.mapNotNull { it as? kotlinx.serialization.json.JsonObject }
            .firstOrNull { video ->
                val direct = str(video, "url")
                if (direct.startsWith("http")) return@firstOrNull true
                val formats = video["formats"] as? kotlinx.serialization.json.JsonArray
                formats?.any { fmt ->
                    val obj = fmt as? kotlinx.serialization.json.JsonObject ?: return@any false
                    val url = str(obj, "url")
                    val container = str(obj, "container").lowercase()
                    url.startsWith("http") && (
                        container == "mp4" || container == "m3u8" ||
                            url.contains(".mp4", ignoreCase = true) ||
                            url.contains(".m3u8", ignoreCase = true)
                        )
                } == true
            } ?: return null
        val author = tweet["author"] as? kotlinx.serialization.json.JsonObject
        val text = str(tweet, "text")
        val lang = com.example.feeder.language.LanguagePolicy.normalizeCode(str(tweet, "lang"))
        val created = firstTimestampMs(
            (tweet["created_timestamp"] as? kotlinx.serialization.json.JsonPrimitive)?.content,
            (tweet["created_at"] as? kotlinx.serialization.json.JsonPrimitive)?.content,
        )
        FeedItem(
            id = 0L,
            pageUrl = str(tweet, "url").ifBlank { fallbackUrl },
            source = "X",
            title = text.take(180),
            creator = author?.let { str(it, "screen_name") }?.takeIf { it.isNotBlank() }
                ?.let { "@$it" }.orEmpty(),
            durationSec = (video["duration"] as? kotlinx.serialization.json.JsonPrimitive)
                ?.content?.toDoubleOrNull()?.toInt() ?: 0,
            thumbnailUrl = str(video, "thumbnail_url"),
            description = text,
            videoLanguage = lang,
            publishedAt = created,
        )
    } catch (_: Exception) {
        null
    }
}


/**
 * C5 - TikTok video URLs from search-engine HTML. Handles both literal links
 * and percent-encoded ones inside redirect parameters, and normalizes.
 */
internal fun extractTikTokUrls(html: String): List<String> {
    val cleaned = html.replace("&amp;", "&").replace("\\/", "/")
    val decoded = runCatching { java.net.URLDecoder.decode(cleaned, "UTF-8") }.getOrElse { cleaned }
    val literal = Regex(
        """tiktok\.com/@([A-Za-z0-9_.-]{1,30})/video/(\d{10,25})""",
    )
    val encoded = Regex(
        """tiktok\.com%2F%40([A-Za-z0-9_.-]{1,30})%2Fvideo%2F(\d{10,25})""",
        RegexOption.IGNORE_CASE,
    )
    val found = LinkedHashSet<String>()
    for (source in listOf(cleaned, decoded)) {
        literal.findAll(source).forEach {
            found += "https://www.tiktok.com/@${it.groupValues[1]}/video/${it.groupValues[2]}"
        }
        encoded.findAll(source).forEach {
            found += "https://www.tiktok.com/@${it.groupValues[1]}/video/${it.groupValues[2]}"
        }
    }
    return found.toList()
}

/**
 * Captured `/embed/v2/:id` player HTML carries its canonical `/player/v1/<id>`
 * pathname in the SSR payload (or a numeric video id attribute). Returns that
 * numeric id for display/validation; null for non-video HTML.
 */
internal fun parseTikTokEmbedV2Id(body: String): String? {
    val normalized = body
        .replace("\\u002F", "/")
        .replace("\\u002f", "/")
        .replace("\\/", "/")
    Regex("""/player/v1/(\d{15,22})""").find(normalized)?.let { return it.groupValues[1] }
    Regex(""""videoId"\s*:\s*"(\d{15,22})"""").find(normalized)?.let { return it.groupValues[1] }
    return null
}

/**
 * OEmbed metadata (TikTok official oEmbed / Meta tokenless Instagram oEmbed).
 * Metadata/display validation only - never a discovery search surface.
 */
internal fun parseOEmbedMetadata(
    body: String,
    source: String,
    fallbackUrl: String = "",
): FeedItem? {
    return try {
        val root = discoveryJson.parseToJsonElement(body) as? JsonObject ?: return null
        fun str(key: String): String =
            (root[key] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
        val title = str("title")
        val author = str("author_name")
        val thumbnail = str("thumbnail_url")
        val embedId = str("embed_product_id")
        val html = str("html")
        val iframeSrc = Regex("""src="([^"]+)"""").find(html)?.groupValues?.get(1).orEmpty()
        val hasDisplay = title.isNotBlank() || author.isNotBlank() ||
            thumbnail.isNotBlank() || embedId.isNotBlank() || html.isNotBlank()
        if (!hasDisplay) return null
        val providerUrl = str("provider_url")
        val publishedAt = firstTimestampMs(
            str("create_time"),
            str("taken_at"),
            str("taken_at_timestamp"),
        )
        val page = fallbackUrl.ifBlank {
            iframeSrc.takeIf { it.startsWith("http") }
                ?: providerUrl.takeIf { it.startsWith("http") }
                ?: ""
        }
        val defaultTitle = if (source.equals("TIKTOK", ignoreCase = true)) "TikTok video" else "OEmbed video"
        val defaultCreator = if (source.equals("TIKTOK", ignoreCase = true)) "TikTok" else source
        feedItem(
            pageUrl = page,
            source = source,
            title = title.ifBlank { defaultTitle },
            creator = author.ifBlank { defaultCreator },
            durationSec = 0,
            thumbnailUrl = thumbnail,
            description = html,
            publishedAt = publishedAt,
        )
    } catch (_: Exception) {
        null
    }
}

/**
 * X syndication tweet-result shape (undocumented fallback, metadata/media
 * resolution only): { text, user: { screen_name }, mediaDetails: [ {
 * media_url_https, video_info: { variants: [{ url, bitrate }] } } ] }
 */
internal fun parseXSyndication(body: String, fallbackUrl: String = ""): FeedItem? {
    return try {
        val root = discoveryJson.parseToJsonElement(body) as? JsonObject ?: return null
        fun str(obj: JsonObject, key: String): String =
            (obj[key] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
        val text = str(root, "text")
        val media = root["mediaDetails"]?.arr()?.firstOrNull()?.obj() ?: return null
        val variant = media["video_info"]?.obj()?.get("variants")?.arr()
            ?.mapNotNull { it.obj() }
            ?.filter { str(it, "url").startsWith("http") }
            ?.maxByOrNull { it["bitrate"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L }
            ?: return null
        val mediaUrl = str(variant, "url")
        if (mediaUrl.isBlank()) return null
        val user = root["user"]?.obj()
        val handle = user?.let { str(it, "screen_name") }.orEmpty()
        val publishedAt = firstTimestampMs(
            str(root, "created_timestamp"),
            str(root, "created_at"),
        )
        FeedItem(
            id = 0L,
            pageUrl = fallbackUrl.ifBlank { "https://x.com/$handle/status/${str(root, "id_str")}" },
            source = "X",
            title = text.take(180),
            creator = handle.takeIf { it.isNotBlank() }?.let { "@$it" }.orEmpty(),
            durationSec = 0,
            thumbnailUrl = str(media, "media_url_https"),
            description = text,
            publishedAt = publishedAt,
        )
    } catch (_: Exception) {
        null
    }
}

/** Normalizes any text containing a TikTok video URL, or null. */
internal fun tiktokVideoUrl(raw: String): String? {
    val match = Regex("""tiktok\.com/@([A-Za-z0-9_.]{1,30})/video/(\d{10,25})""").find(raw)
        ?: return null
    return "https://www.tiktok.com/@${match.groupValues[1]}/video/${match.groupValues[2]}"
}


/**
 * Brave wraps organic destinations in `search.brave.com/go/v1/...` tokens
 * (Nov 2026 change). The token is opaque: the resolver must send a HEAD with
 * the exact SERP Referer and read the Location header. This extracts the
 * wrappers so the fetcher can do that; it never tries to decode them.
 */
internal fun extractBraveGoLinks(html: String): List<String> {
    val href = Regex("""href=["']([^"']*?/go/v1/[A-Za-z0-9_\-=%]+)["']""")
    return href.findAll(html)
        .map { it.groupValues[1] }
        .filter {
            it.startsWith("/go/v1/") || it.contains("search.brave.com/go/v1/")
        }
        .map {
            if (it.startsWith("/")) "https://search.brave.com$it"
            else "https://search.brave.com" + it.substringAfter("search.brave.com")
        }
        .distinct()
        .toList()
}
