package com.example.feeder.discovery

import com.example.feeder.feed.VideoMetadata
import com.example.feeder.storage.FeedItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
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

/** Shared contactable Feeder UA with the canonical repository URL. */
const val FEEDER_HTTP_USER_AGENT: String =
    "Feeder/0.1.0 (+https://github.com/sxskptcx/Feeder)"

internal val discoveryJson = Json { ignoreUnknownKeys = true }

// Phase 8.0b: every hot discovery parser uses precompiled regexes (never
// allocate an ICU Pattern per page/item/query, which caused native heap spikes).
private val GOOGLE_NEWS_LINK_REGEX = Regex("""<link>(https://news\.google\.com/rss/articles/[^<]+)</link>""")
private val GOOGLE_NEWS_ARTICLE_ID_REGEX = Regex("""/rss/articles/([^?"#]+)""")
private val GOOGLE_NEWS_SIGNATURE_REGEX = Regex("""data-n-a-sg="([^"]+)"""")
private val GOOGLE_NEWS_TIMESTAMP_REGEX = Regex("""data-n-a-ts="([^"]+)"""")
private val GOOGLE_NEWS_PAGE_ID_REGEX = Regex("""data-n-a-id="([^"]+)"""")
private val LATIN_3_PLUS_REGEX = Regex("[\\p{L}]{3,}")
private val YOUTUBE_PATH_ID_REGEX = Regex("""(?:v=|/)([A-Za-z0-9_-]{11})(?:[&?/#]|$)""")
private val YOUTUBE_EXACT_ID_REGEX = Regex("[A-Za-z0-9_-]{11}")
private val VIEW_COUNT_TEXT_REGEX = Regex("""(\d+(?:\.\d+)?)\s*([kmb])?""")
private val YOUTUBE_EXTRACT_PATTERNS = listOf(
    Regex("""youtube\.com/watch\?[^"'\s<>]*?\bv=([A-Za-z0-9_-]{11})""", RegexOption.IGNORE_CASE),
    Regex("""youtu\.be/([A-Za-z0-9_-]{11})""", RegexOption.IGNORE_CASE),
    Regex("""youtube\.com/shorts/([A-Za-z0-9_-]{11})""", RegexOption.IGNORE_CASE),
    Regex(""""videoId"\s*:\s*"([A-Za-z0-9_-]{11})""""),
)
private val REDDIT_POST_REFS_REGEX = Regex(
    """reddit\.com/r/([A-Za-z0-9_]+)/comments/([a-z0-9]{5,8})""",
    RegexOption.IGNORE_CASE,
)
private val REDDIT_SEARCH_HITS_REGEX = Regex(
    """(?:https?://)?(?:www\.)?reddit\.com/r/([A-Za-z0-9_]+)/comments/([a-z0-9]{5,8})(?:/([^"'\s<>\\]*))?""",
    RegexOption.IGNORE_CASE,
)
private val REDDIT_SEARCH_TITLE_REGEX = Regex(
    """<(?:h[1-4]|a)[^>]*>(.*?)</(?:h[1-4]|a)>""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
)
private val REDDIT_POST_IDS_REGEX = Regex(
    """reddit\.com/r/[A-Za-z0-9_]+/comments/([a-z0-9]{5,8})""",
    RegexOption.IGNORE_CASE,
)
private val X_STATUS_URL_CANDIDATE_REGEX = Regex(
    """(?:https?://)?(?:www\.|mobile\.|m\.)?(?:x|twitter)\.com/[A-Za-z0-9_/]+""",
    RegexOption.IGNORE_CASE,
)
private val TIKTOK_LITERAL_URL_REGEX = Regex(
    """tiktok\.com/@([A-Za-z0-9_.-]{1,30})/video/(\d{10,25})""",
)
private val TIKTOK_ENCODED_URL_REGEX = Regex(
    """tiktok\.com%2F%40([A-Za-z0-9_.-]{1,30})%2Fvideo%2F(\d{10,25})""",
    RegexOption.IGNORE_CASE,
)
private val TIKTOK_VIDEO_URL_REGEX = Regex(
    """tiktok\.com/@([A-Za-z0-9_.]{1,30})/video/(\d{10,25})""",
)
private val TIKTOK_PLAYER_V1_REGEX = Regex("""/player/v1/(\d{15,22})""")
private val TIKTOK_PLAYER_VIDEO_ID_REGEX = Regex(""""videoId"\s*:\s*"(\d{15,22})"""")
private val IFRAME_SRC_REGEX = Regex("""src="([^"]+)"""")
private val BRAVE_GO_HREF_REGEX = Regex("""href=["']([^"']*?/go/v1/[A-Za-z0-9_\-=%]+)["']""")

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
private val discoveryHttpExecutor = ThreadPoolExecutor(
    48,
    48,
    30L,
    TimeUnit.SECONDS,
    LinkedBlockingQueue(),
    ThreadFactory { runnable ->
        Thread(runnable, "feeder-discovery-http").apply { isDaemon = true }
    },
).apply { allowCoreThreadTimeOut(true) }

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

/** Hard cap on any discovery response body so a hostile/garbled page cannot balloon RAM. */
internal const val MAX_HTTP_BODY_CHARS: Int = 2_000_000

/**
 * Reads at most [maxChars] UTF-16 chars from [reader] without buffering the
 * whole response. Consolidates duplicate streams on large HTML pages.
 */
internal fun readBoundedText(
    reader: java.io.Reader,
    maxChars: Int = MAX_HTTP_BODY_CHARS,
): String {
    val limit = maxChars.coerceAtLeast(0)
    if (limit == 0) return ""
    val out = StringBuilder(minOf(limit, 64 * 1024))
    val buffer = CharArray(8 * 1024)
    var total = 0
    while (total < limit) {
        val wanted = minOf(buffer.size, limit - total)
        val read = reader.read(buffer, 0, wanted)
        if (read <= 0) break
        out.append(buffer, 0, read)
        total += read
    }
    return out.toString()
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
                        stream.bufferedReader().use { reader -> readBoundedText(reader, 240) }
                    }.orEmpty().let { com.example.feeder.graph.EntityTextPolicy.collapseWhitespace(it) }.trim()
                }.getOrDefault("")
                throw HttpStatusException(code, url, retryAfter, snippet)
            }
            conn.inputStream.use { stream ->
                stream.bufferedReader().use { reader -> readBoundedText(reader) }
            }
        },
    )
    DiscoveryHttpCache.put(cacheKey, body)
    return body
}

/** Raw HTTP response used by cookie-authenticated endpoints (no shared cache). */
data class DiscoveryHttpResponse(
    val status: Int,
    val finalUrl: String,
    val body: String,
)

internal suspend fun httpGetRaw(
    url: String,
    headers: Map<String, String> = emptyMap(),
    accept: String = "*/*",
    connectTimeoutMs: Int = 2_500,
    readTimeoutMs: Int = 3_500,
    userAgent: String = DISCOVERY_UA,
): DiscoveryHttpResponse = cancellableHttp(
    url = url,
    configure = { conn ->
        conn.requestMethod = "GET"
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.instanceFollowRedirects = true
        conn.useCaches = false
        conn.setRequestProperty("User-Agent", userAgent)
        conn.setRequestProperty("Accept", accept)
        headers.forEach { (name, value) ->
            if (name.isNotBlank() && value.isNotBlank()) conn.setRequestProperty(name, value)
        }
    },
    block = { conn ->
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.use { raw ->
            raw.bufferedReader().use { reader -> readBoundedText(reader) }
        }.orEmpty()
        DiscoveryHttpResponse(
            status = code,
            finalUrl = conn.url?.toString().orEmpty().ifBlank { url },
            body = body,
        )
    },
)

/** Keyless Google Translate proxy fallback for Yahoo Video when direct Yahoo is blocked. */
internal fun yahooTranslateFallbackUrl(url: String): String? {
    val prefix = "https://video.search.yahoo.com"
    if (!url.startsWith(prefix)) return null
    val rest = url.removePrefix(prefix)
    if (!rest.startsWith("/")) return null
    val separator = if (rest.contains('?')) "&" else "?"
    return "https://video-search-yahoo-com.translate.goog$rest" +
        "${separator}_x_tr_sl=auto&_x_tr_tl=en&_x_tr_hl=en"
}

private val yahooDirectRetryAfterMs = java.util.concurrent.atomic.AtomicLong(0L)
private val yahooProxySemaphore = Semaphore(2)

/**
 * GET a Yahoo Video URL, transparently falling back to the keyless Google
 * Translate proxy host when direct Yahoo returns an error/TLS failure. Once a
 * direct failure is observed, direct Yahoo is skipped for 60 s so a batch of
 * queries does not pay 23 failed requests before switching over. Proxy calls
 * are globally capped at 2 in flight with one short retry on 429 to avoid
 * Google Translate throttling.
 */
internal suspend fun httpGetYahooString(
    url: String,
    accept: String = "text/html",
    connectTimeoutMs: Int = FetchBudgetPolicy.CONNECT_TIMEOUT_MS,
    readTimeoutMs: Int = FetchBudgetPolicy.READ_TIMEOUT_MS,
    userAgent: String = DISCOVERY_UA,
    allowProxy: Boolean = false,
): String {
    if (allowProxy) {
        val now = System.currentTimeMillis()
        val skipDirect = now < yahooDirectRetryAfterMs.get()
        if (!skipDirect) {
            try {
                val body = httpGetString(url, accept, connectTimeoutMs, readTimeoutMs, userAgent)
                yahooDirectRetryAfterMs.set(0L)
                return body
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (error.isHttpThrottle()) throw error
                yahooDirectRetryAfterMs.compareAndSet(0L, now + 60_000L)
            }
        }
        val proxy = yahooTranslateFallbackUrl(url) ?: return httpGetString(
            url, accept, connectTimeoutMs, readTimeoutMs, userAgent,
        )
        return yahooProxySemaphore.withPermit {
            try {
                httpGetString(proxy, accept, connectTimeoutMs, readTimeoutMs, userAgent)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!error.isHttpThrottle()) throw error
                delay(650L)
                httpGetString(proxy, accept, connectTimeoutMs, readTimeoutMs, userAgent)
            }
        }
    }
    return httpGetString(url, accept, connectTimeoutMs, readTimeoutMs, userAgent)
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
        conn.inputStream.use { stream ->
            stream.bufferedReader().use { reader -> readBoundedText(reader) }
        }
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
        conn.inputStream.use { stream ->
            stream.bufferedReader().use { reader -> readBoundedText(reader) }
        }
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
    GOOGLE_NEWS_LINK_REGEX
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
    GOOGLE_NEWS_ARTICLE_ID_REGEX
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
    val signature = GOOGLE_NEWS_SIGNATURE_REGEX
        .find(html)?.groupValues?.get(1) ?: return null
    val timestamp = GOOGLE_NEWS_TIMESTAMP_REGEX
        .find(html)?.groupValues?.get(1) ?: return null
    val articleId = linkId?.takeIf { it.isNotBlank() }
        ?: GOOGLE_NEWS_PAGE_ID_REGEX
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
    LATIN_3_PLUS_REGEX.containsMatchIn(query)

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
    val clean = query?.trim()?.let { com.example.feeder.graph.EntityTextPolicy.collapseWhitespace(it) }.orEmpty()
    if (clean.isEmpty()) return items
    return items.map { it.copy(discoveryQuery = clean) }
}

/**
 * Extract canonical YouTube video IDs from search-engine HTML/redirect URLs.
 */
private fun isYouTubeIdChar(c: Char): Boolean =
    c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-'

private fun takeYouTubeIdAt(text: String, index: Int): String? {
    if (index < 0 || index + 11 > text.length) return null
    for (i in index until index + 11) if (!isYouTubeIdChar(text[i])) return null
    // Never truncate a longer token into a different, syntactically valid ID.
    if (index + 11 < text.length && isYouTubeIdChar(text[index + 11])) return null
    return text.substring(index, index + 11)
}

/** Manual scan (no native ICU matcher over multi-megabyte search HTML). */
internal fun extractYouTubeVideoIds(html: String, limit: Int = 20): List<String> {
    if (limit <= 0 || html.isBlank()) return emptyList()
    val cleaned = html.replace("&amp;", "&").replace("\\/", "/")
    val decoded = runCatching { java.net.URLDecoder.decode(cleaned, "UTF-8") }.getOrElse { cleaned }
    val out = LinkedHashSet<String>()
    fun add(id: String?): Boolean {
        if (id != null) out += id
        return out.size >= limit
    }
    for (text in listOf(cleaned, decoded)) {
        // youtube.com/watch?...v=<id>
        var from = 0
        while (true) {
            val idx = text.indexOf("youtube.com/watch", from, ignoreCase = true)
            if (idx < 0) break
            var end = idx + "youtube.com/watch".length
            while (end < text.length && text[end] != '"' && text[end] != '\'' &&
                !text[end].isWhitespace() && text[end] != '<' && text[end] != '>'
            ) end++
            val query = text.substring(idx, end)
            var vFrom = 0
            while (true) {
                val v = query.indexOf("v=", vFrom)
                if (v < 0) break
                val parameterStart = query.getOrNull(v - 1)
                if (parameterStart == '?' || parameterStart == '&') {
                    if (add(takeYouTubeIdAt(query, v + 2))) return out.toList()
                }
                vFrom = v + 2
            }
            from = idx + 1
        }
        // youtu.be/<id>
        from = 0
        while (true) {
            val idx = text.indexOf("youtu.be/", from, ignoreCase = true)
            if (idx < 0) break
            if (add(takeYouTubeIdAt(text, idx + "youtu.be/".length))) return out.toList()
            from = idx + 1
        }
        // youtube.com/shorts/<id>, /embed/<id>, /live/<id>
        for (path in listOf("shorts", "embed", "live")) {
            from = 0
            val prefix = "youtube.com/$path/"
            while (true) {
                val idx = text.indexOf(prefix, from, ignoreCase = true)
                if (idx < 0) break
                if (add(takeYouTubeIdAt(text, idx + prefix.length))) return out.toList()
                from = idx + 1
            }
        }
        // "videoId" : "<id>"
        from = 0
        while (true) {
            val idx = text.indexOf("\"videoId\"", from)
            if (idx < 0) break
            var i = idx + "\"videoId\"".length
            while (i < text.length && text[i].isWhitespace()) i++
            if (i < text.length && text[i] == ':') {
                i++
                while (i < text.length && text[i].isWhitespace()) i++
                if (i < text.length && text[i] == '"') {
                    if (add(takeYouTubeIdAt(text, i + 1))) return out.toList()
                }
            }
            from = idx + 1
        }
        if (out.size >= limit) break
    }
    return out.toList()
}

/**
 * Parse YouTube's public keyless oEmbed JSON into a discovery card. Returns
 * null on malformed JSON or missing title/author so callers can try another id.
 */
internal fun parseYouTubeOEmbed(body: String, videoId: String): FeedItem? {
    if (videoId.isBlank() || !YOUTUBE_EXACT_ID_REGEX.matches(videoId)) return null
    val root = runCatching {
        discoveryJson.parseToJsonElement(body) as? JsonObject
    }.getOrNull() ?: return null
    val title = root["title"]?.jsonPrimitive?.content.orEmpty()
        .let { com.example.feeder.graph.EntityTextPolicy.collapseWhitespace(it) }
        .trim()
        .take(180)
    val author = root["author_name"]?.jsonPrimitive?.content.orEmpty()
        .let { com.example.feeder.graph.EntityTextPolicy.collapseWhitespace(it) }
        .trim()
        .take(120)
    if (title.isBlank()) return null
    val thumb = root["thumbnail_url"]?.jsonPrimitive?.content.orEmpty().trim()
    return FeedItem(
        id = 0L,
        pageUrl = "https://www.youtube.com/watch?v=$videoId",
        source = "YOUTUBE",
        title = title,
        creator = author.ifBlank { "YouTube" },
        durationSec = 0,
        thumbnailUrl = thumb.takeIf { it.startsWith("http", ignoreCase = true) }.orEmpty(),
    )
}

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
        val match = VIEW_COUNT_TEXT_REGEX.find(lower) ?: return 0L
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
 * Decoded Reddit `embed.reddit.com` post metadata used as the keyless
 * zero-login fallback for Reddit video playback/metadata.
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
    /** Rich post metadata when the embed page exposes it. */
    val selftext: String = "",
    val score: Long = 0L,
    val flair: String = "",
)

/*
 * Phase 8.0a: the embed/post HTML parsers below are deliberately
 * regex-free on large documents. ICU/JNI regex matchers copy the whole input
 * into native memory; parsing a ~770 KB embed page with dozens of per-post
 * regexes across 12 concurrent fetches ballooned native heap to >4 GB and
 * aborted the process in a JNI OutOfMemoryError. Manual scanning + a single
 * linear HTML-entity decoder keep the same results with bounded Java-heap
 * allocations and zero native matcher state.
 */
private const val MAX_ENTITY_CHARS = 12

private val SUBREDDIT_PATH_REGEX = Regex("""/r/([A-Za-z0-9_]+)/comments/""")
private val PACKAGED_URL_REGEX = Regex(""""url"\s*:\s*"(https://packaged-media\.redd\.it/[^"]+)"""")
private val REDDIT_USER_REGEX = Regex("""https?://(?:www\.)?reddit\.com/user/([A-Za-z0-9_-]+)""")
private val POST_ID_REGEX = Regex("""(?:t3_|/comments/)([a-z0-9]{5,8})""")
private val RESOLUTION_REGEX = Regex("""res_(\d+)p""")
private val VENDOR_URL_REGEX = Regex(
    """https?://(?:www\.|m\.)?(?:youtube\.com/(?:watch\?v=|shorts/)[A-Za-z0-9_-]+|youtu\.be/[A-Za-z0-9_-]+|vimeo\.com/\d+|streamable\.com/[A-Za-z0-9]+|dailymotion\.com/video/[A-Za-z0-9]+|clips\.twitch\.tv/[A-Za-z0-9_-]+|twitch\.tv/videos/\d+)""",
    RegexOption.IGNORE_CASE,
)

internal fun decodeHtmlEntities(raw: String, maxLength: Int = 1_000_000): String {
    val limit = minOf(raw.length, maxLength.coerceAtLeast(0))
    if (limit == 0) return ""
    var first = -1
    var i = 0
    while (i < limit) {
        if (raw[i] == '&') {
            first = i
            break
        }
        i++
    }
    if (first < 0) {
        return if (raw.length == limit) raw else raw.substring(0, limit)
    }
    val out = StringBuilder(limit)
    out.append(raw, 0, first)
    i = first
    while (i < limit) {
        val c = raw[i]
        if (c != '&') {
            out.append(c)
            i++
            continue
        }
        val semi = raw.indexOf(';', i + 1)
        if (semi < 0 || semi >= limit || semi - i > MAX_ENTITY_CHARS + 2) {
            out.append(c)
            i++
            continue
        }
        val replacement = decodeHtmlEntity(raw.substring(i + 1, semi))
        if (replacement != null) {
            out.append(replacement)
            i = semi + 1
        } else {
            out.append(c)
            i++
        }
    }
    return out.toString()
}

private fun decodeHtmlEntity(entity: String): String? = when (entity) {
    "amp" -> "&"
    "quot" -> "\""
    "apos", "#39", "#x27", "#X27" -> "'"
    "lt" -> "<"
    "gt" -> ">"
    "nbsp" -> " "
    else -> when {
        entity.startsWith("#x", ignoreCase = true) -> {
            entity.substring(2).toIntOrNull(16)
                ?.let { if (it in 0..0x10FFFF) String(Character.toChars(it)) else null }
        }
        entity.startsWith("#") -> {
            entity.substring(1).toIntOrNull()
                ?.let { if (it in 0..0x10FFFF) String(Character.toChars(it)) else null }
        }
        else -> null
    }
}

private fun stripHtmlTags(raw: String): String {
    if (raw.isEmpty()) return ""
    val text = StringBuilder(raw.length)
    var i = 0
    while (i < raw.length) {
        val c = raw[i]
        if (c != '<') {
            text.append(c)
            i++
            continue
        }
        val closing = i + 1 < raw.length && raw[i + 1] == '/'
        val nameStart = if (closing) i + 2 else i + 1
        var j = nameStart
        while (j < raw.length && (raw[j].isLetterOrDigit() || raw[j] == '-')) j++
        val name = raw.substring(nameStart, j).lowercase()
        if (!closing && (name == "script" || name == "style")) {
            val end = findClosingTag(raw, name, j)
            text.append(' ')
            i = if (end >= 0) end else raw.length
            continue
        }
        val gt = raw.indexOf('>', j)
        if (gt < 0) {
            text.append(raw, i, raw.length)
            break
        }
        text.append(' ')
        i = gt + 1
    }
    val decoded = decodeHtmlEntities(text.toString())
    val out = StringBuilder(decoded.length)
    var pendingSpace = false
    for (ch in decoded) {
        if (ch.isWhitespace()) {
            if (out.isNotEmpty()) pendingSpace = true
        } else {
            if (pendingSpace) {
                out.append(' ')
                pendingSpace = false
            }
            out.append(ch)
        }
    }
    return out.toString()
}

private fun findClosingTag(raw: String, name: String, from: Int): Int {
    var idx = from
    while (idx < raw.length) {
        val start = raw.indexOf("</", idx)
        if (start < 0) return -1
        if (raw.regionMatches(start + 2, name, 0, name.length, ignoreCase = true)) {
            val end = raw.indexOf('>', start + 2 + name.length)
            if (end >= 0) return end + 1
        }
        idx = start + 2
    }
    return -1
}

private fun findTagEnd(html: String, from: Int): Int {
    var i = from
    var quote = '\u0000'
    while (i < html.length) {
        val c = html[i]
        if (quote != '\u0000') {
            if (c == quote) quote = '\u0000'
        } else if (c == '"' || c == '\'') {
            quote = c
        } else if (c == '>') {
            return i
        }
        i++
    }
    return -1
}

private fun findAttributeValue(tag: String, attribute: String): String? {
    var from = 0
    while (true) {
        val idx = tag.indexOf(attribute, from)
        if (idx < 0) return null
        val before = if (idx == 0) ' ' else tag[idx - 1]
        if (before.isLetterOrDigit() || before == '_' || before == '-') {
            from = idx + attribute.length
            continue
        }
        var i = idx + attribute.length
        while (i < tag.length && tag[i].isWhitespace()) i++
        if (i >= tag.length || tag[i] != '=') {
            from = idx + attribute.length
            continue
        }
        i++
        while (i < tag.length && tag[i].isWhitespace()) i++
        if (i >= tag.length) return null
        val quote = tag[i]
        if (quote == '"' || quote == '\'') {
            val end = tag.indexOf(quote, i + 1)
            if (end < 0) return null
            return tag.substring(i + 1, end)
        }
        var end = i
        while (end < tag.length && !tag[end].isWhitespace() && tag[end] != '>') end++
        return tag.substring(i, end)
    }
}

private fun findTagAttributeValue(html: String, tagName: String, attribute: String): String? {
    val open = "<$tagName"
    var from = 0
    while (true) {
        val tagStart = html.indexOf(open, from)
        if (tagStart < 0) return null
        val afterName = tagStart + open.length
        if (afterName < html.length &&
            (html[afterName].isLetterOrDigit() || html[afterName] == '-' || html[afterName] == '_')
        ) {
            from = afterName
            continue
        }
        val tagEnd = findTagEnd(html, afterName)
        val endExclusive = if (tagEnd < 0) html.length else tagEnd + 1
        val tag = html.substring(tagStart, endExclusive)
        findAttributeValue(tag, attribute)?.let { return it }
        if (tagEnd < 0) return null
        from = tagEnd + 1
    }
}

private data class PostDataMatch(val start: Int, val raw: String)

private fun findPostDataMatches(html: String): List<PostDataMatch> {
    val marker = "data-postdata=\""
    val out = ArrayList<PostDataMatch>()
    var from = 0
    while (true) {
        val idx = html.indexOf(marker, from)
        if (idx < 0) break
        val valueStart = idx + marker.length
        val end = html.indexOf('"', valueStart)
        if (end < 0) break
        out += PostDataMatch(idx, html.substring(valueStart, end))
        from = end + 1
    }
    return out
}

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
    val openEnd = findTagEnd(html, attrIndex)
    if (openEnd < 0) return null
    val closeIndex = html.indexOf("</$tagName", openEnd + 1)
    if (closeIndex < 0) return null
    return stripHtmlTags(html.substring(openEnd + 1, closeIndex))
}

private fun findJsonLong(decoded: String, field: String): Long? {
    val needle = "\"$field\""
    var from = 0
    while (true) {
        val idx = decoded.indexOf(needle, from)
        if (idx < 0) return null
        var i = idx + needle.length
        while (i < decoded.length && decoded[i].isWhitespace()) i++
        if (i >= decoded.length || decoded[i] != ':') {
            from = idx + needle.length
            continue
        }
        i++
        while (i < decoded.length && decoded[i].isWhitespace()) i++
        val start = i
        if (i < decoded.length && decoded[i] == '-') i++
        while (i < decoded.length && decoded[i].isDigit()) i++
        if (i > start) return decoded.substring(start, i).toLongOrNull()
        from = idx + needle.length
    }
}

private fun containsJsonTrue(decoded: String, field: String): Boolean {
    val needle = "\"$field\""
    var from = 0
    while (true) {
        val idx = decoded.indexOf(needle, from)
        if (idx < 0) return false
        var i = idx + needle.length
        while (i < decoded.length && decoded[i].isWhitespace()) i++
        if (i >= decoded.length || decoded[i] != ':') {
            from = idx + needle.length
            continue
        }
        i++
        while (i < decoded.length && decoded[i].isWhitespace()) i++
        if (decoded.regionMatches(i, "true", 0, 4, ignoreCase = true)) return true
        from = idx + needle.length
    }
}

/** Checks `"field":true` in raw or HTML-escaped (`&quot;`) JSON without decoding the whole block. */
private fun containsHtmlJsonTrue(raw: String, field: String): Boolean {
    if (containsJsonTrue(raw, field)) return true
    val needles = arrayOf("&quot;$field&quot;", "&#34;$field&#34;")
    for (needle in needles) {
        var from = 0
        while (true) {
            val idx = raw.indexOf(needle, from)
            if (idx < 0) break
            var i = idx + needle.length
            while (i < raw.length && raw[i].isWhitespace()) i++
            if (i < raw.length && raw[i] == ':') {
                i++
                while (i < raw.length && raw[i].isWhitespace()) i++
                if (raw.regionMatches(i, "true", 0, 4, ignoreCase = true)) return true
            }
            from = idx + needle.length
        }
    }
    return false
}

private fun extractJsonString(decoded: String, field: String): String {
    val needle = "\"$field\""
    var from = 0
    while (true) {
        val idx = decoded.indexOf(needle, from)
        if (idx < 0) return ""
        var i = idx + needle.length
        while (i < decoded.length && decoded[i].isWhitespace()) i++
        if (i >= decoded.length || decoded[i] != ':') {
            from = idx + needle.length
            continue
        }
        i++
        while (i < decoded.length && decoded[i].isWhitespace()) i++
        if (i >= decoded.length || decoded[i] != '"') return ""
        i++
        val raw = StringBuilder()
        var escaped = false
        while (i < decoded.length) {
            val c = decoded[i]
            if (escaped) {
                raw.append('\\').append(c)
                escaped = false
                i++
                continue
            }
            if (c == '\\') {
                escaped = true
                i++
                continue
            }
            if (c == '"') break
            raw.append(c)
            i++
        }
        return decodeHtmlEntities(
            raw.toString()
                .replace("\\/", "/")
                .replace("\\\"", "\"")
                .replace("\\u0026", "&"),
        )
    }
}

private fun extractFirstTagInnerText(html: String, tagName: String): String? {
    val open = "<$tagName"
    var from = 0
    while (true) {
        val start = html.indexOf(open, from, ignoreCase = true)
        if (start < 0) return null
        val after = start + open.length
        if (after < html.length &&
            (html[after].isLetterOrDigit() || html[after] == '-' || html[after] == '_')
        ) {
            from = after
            continue
        }
        val openEnd = findTagEnd(html, after)
        if (openEnd < 0) return null
        val close = html.indexOf("</$tagName", openEnd + 1, ignoreCase = true)
        if (close < 0) return null
        return html.substring(openEnd + 1, close)
    }
}

private fun extractRedditVideoIdFromPreview(value: String): String? {
    val prefix = "v.redd.it/"
    val idx = value.indexOf(prefix, ignoreCase = true)
    if (idx < 0) return null
    var end = idx + prefix.length
    while (end < value.length && (value[end].isLetterOrDigit())) end++
    return if (end > idx + prefix.length) value.substring(idx + prefix.length, end) else null
}

private fun findVendorVideoUrl(text: String): String {
    var from = 0
    while (true) {
        val start = text.indexOf("http", from)
        if (start < 0) return ""
        var end = start
        while (end < text.length && !text[end].isWhitespace() &&
            text[end] != '"' && text[end] != '\'' && text[end] != '<' && text[end] != '>'
        ) {
            end++
        }
        val candidate = text.substring(start, end).replace("\\/", "/").trim()
        if (VENDOR_URL_REGEX.matches(candidate)) return candidate
        from = start + 4
    }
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
    val postDataMatches = findPostDataMatches(html)
    if (postDataMatches.isEmpty()) return emptyList()
    val out = ArrayList<FeedItem>()
    val seen = HashSet<String>()
    for ((index, match) in postDataMatches.withIndex()) {
        val blockEnd = postDataMatches.getOrNull(index + 1)?.start ?: html.length
        val block = html.substring(match.start, blockEnd)
        val rawJson = decodeHtmlEntities(match.raw)
        val obj = runCatching {
            discoveryJson.parseToJsonElement(rawJson).jsonObject
        }.getOrNull() ?: continue
        if (obj["promoted"]?.jsonPrimitive?.booleanOrNull == true) continue
        val id = obj["id"]?.jsonPrimitive?.content.orEmpty().removePrefix("t3_")
        if (id.isEmpty()) continue
        val postUrl = obj["url"]?.jsonPrimitive?.content.orEmpty()
        val effectiveSub = subreddit.ifBlank {
            SUBREDDIT_PATH_REGEX.find(postUrl)?.groupValues?.get(1).orEmpty()
        }
        val pageUrl = postUrl.substringBefore('?').ifBlank {
            "https://www.reddit.com/r/$effectiveSub/comments/$id/"
        }
        if (!pageUrl.contains("/comments/$id")) continue
        val playerSrc = findTagAttributeValue(block, "shreddit-player", "src")
            ?.let(::decodeHtmlEntities)
        val previewVideoId = findAttributeValue(block, "preview")
            ?.let(::extractRedditVideoIdFromPreview)
        if (requirePlayableMedia && playerSrc.isNullOrBlank() && previewVideoId.isNullOrBlank()) continue
        if (!seen.add(pageUrl)) continue
        val title = elementTextByAttr(block, "data-testid=\"post-title\"")
            ?.takeIf { it.isNotBlank() }
            ?: "(Reddit video)"
        val author = elementTextByAttr(block, "data-testid=\"user-name\"")
            ?.removePrefix("u/")?.takeIf { it.isNotBlank() }
            ?: "unknown"
        val packaged = findAttributeValue(block, "packaged-media-json")
            ?.let(::decodeHtmlEntities)
        val durationSec = (packaged?.let { findJsonLong(it, "duration") }
            ?: findJsonLong(block, "duration")
            ?: 0L).toInt()
        val poster = findAttributeValue(block, "poster")?.let(::decodeHtmlEntities).orEmpty()
            .ifBlank {
                findTagAttributeValue(block, "faceplate-img", "src")
                    ?.let(::decodeHtmlEntities).orEmpty()
            }
        val nsfwFlag = obj["nsfw"]?.jsonPrimitive?.booleanOrNull == true ||
            obj["over_18"]?.jsonPrimitive?.booleanOrNull == true ||
            obj["over18"]?.jsonPrimitive?.booleanOrNull == true ||
            containsHtmlJsonTrue(block, "nsfw") ||
            containsHtmlJsonTrue(block, "over_18") ||
            containsHtmlJsonTrue(block, "over18")
        val subredditOver18 = obj["subreddit_over_18"]?.jsonPrimitive?.booleanOrNull == true ||
            containsHtmlJsonTrue(block, "subreddit_over_18") ||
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
    var from = 0
    while (true) {
        val postIdx = decoded.indexOf("\"post\"", from)
        if (postIdx < 0) break
        val windowEnd = (postIdx + 700).coerceAtMost(decoded.length)
        val window = decoded.substring(postIdx, windowEnd)
        val raw = extractJsonString(window, "url")
        val clean = raw.replace("\\/", "/").trim()
        if (clean.isNotEmpty() && VENDOR_URL_REGEX.matches(clean)) return clean
        from = postIdx + 6
    }
    return findVendorVideoUrl(decoded)
}

/** Parses a single `embed.reddit.com/r/<sub>/comments/<id>/?embed=true` page. */
internal fun parseRedditEmbedPost(html: String): RedditEmbedPost? {
    if (html.isBlank()) return null
    val playerSrc = findTagAttributeValue(html, "shreddit-player", "src")
        ?.let(::decodeHtmlEntities)
        ?.takeIf { it.startsWith("http") }
    val packagedRaw = findAttributeValue(html, "packaged-media-json")
        ?.let(::decodeHtmlEntities).orEmpty()
    val previewVideoId = findAttributeValue(html, "preview")
        ?.let(::extractRedditVideoIdFromPreview)
    val mp4Url = if (packagedRaw.isNotBlank()) {
        PACKAGED_URL_REGEX.findAll(packagedRaw)
            .map { decodeHtmlEntities(it.groupValues[1]).replace("\\u0026", "&") }
            .maxByOrNull { url ->
                RESOLUTION_REGEX.find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            }
    } else null
    val streamUrl = playerSrc
        ?: mp4Url
        ?: previewVideoId?.let { "https://v.redd.it/$it/HLSPlaylist.m3u8" }
    val externalUrl = if (streamUrl == null) extractRedditExternalVideoUrl(html) else ""
    if (streamUrl == null && externalUrl.isBlank()) return null
    val postId = POST_ID_REGEX.find(html)?.groupValues?.get(1).orEmpty()
    val subreddit = SUBREDDIT_PATH_REGEX.find(html)?.groupValues?.get(1).orEmpty()
    val title = extractFirstTagInnerText(html, "h1")
        ?.let(::stripHtmlTags)
        ?.takeIf { it.isNotBlank() }
        ?: "(Reddit video)"
    val author = REDDIT_USER_REGEX.find(html)?.groupValues?.get(1) ?: "unknown"
    val durationSec = findJsonLong(packagedRaw, "duration")?.toInt() ?: 0
    val decoded = decodeHtmlEntities(html)
    val nsfw = containsJsonTrue(decoded, "nsfw") ||
        containsJsonTrue(decoded, "over_18") ||
        containsJsonTrue(decoded, "over18") ||
        containsJsonTrue(decoded, "subreddit_over_18") ||
        RedditNsfwPolicy.isKnownNsfwSubreddit(subreddit)
    val poster = findAttributeValue(html, "poster")
        ?.let(::decodeHtmlEntities).orEmpty()
    val rawSelftext = extractJsonString(decoded, "selftext")
    val selftext = VideoMetadata.cleanDescription(
        stripHtmlTags(rawSelftext.replace("\\n", "\n")),
    )
    val score = findJsonLong(decoded, "score")?.coerceAtLeast(0L) ?: 0L
    val flair = extractJsonString(decoded, "link_flair_text")
        .ifBlank { extractJsonString(decoded, "post_flair") }
        .trim()
        .take(40)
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
        selftext = selftext.take(2000),
        score = score,
        flair = flair,
    )
}

internal fun extractRedditPostRefs(html: String, limit: Int = 20): List<Pair<String, String>> {
    if (limit <= 0) return emptyList()
    val normalized = runCatching { java.net.URLDecoder.decode(html, "UTF-8") }.getOrElse { html }
        .replace("&amp;", "&")
        .replace("\\/", "/")
    val regex = REDDIT_POST_REFS_REGEX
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
    val urlRegex = REDDIT_SEARCH_HITS_REGEX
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
            val title = REDDIT_SEARCH_TITLE_REGEX.findAll(contextHtml)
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

/** Extracts deduped Reddit post IDs from search-engine HTML. */
internal fun extractRedditPostIds(html: String, limit: Int = 20): List<String> {
    if (limit <= 0) return emptyList()
    val normalized = runCatching { java.net.URLDecoder.decode(html, "UTF-8") }.getOrElse { html }
        .replace("&amp;", "&")
        .replace("\\/", "/")
    val regex = REDDIT_POST_IDS_REGEX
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

/**
 * Parse Instagram's public keyless oEmbed JSON (`/api/v1/oembed/?url=...`)
 * into real caption/title/author/thumbnail metadata. Falls back to the
 * generic discovery card when the payload is empty/malformed or carries no
 * usable title, so a failed enrichment never corrupts or hangs the feed.
 */
internal fun parseInstagramOEmbed(
    body: String,
    fallback: FeedItem,
): FeedItem {
    val root = runCatching {
        discoveryJson.parseToJsonElement(body) as? JsonObject
    }.getOrNull() ?: return fallback
    val title = root["title"]?.jsonPrimitive?.content.orEmpty()
        .let { com.example.feeder.graph.EntityTextPolicy.collapseWhitespace(it) }
        .trim()
        .take(180)
    val author = root["author_name"]?.jsonPrimitive?.content.orEmpty()
        .trim()
        .take(80)
    val thumb = root["thumbnail_url"]?.jsonPrimitive?.content.orEmpty()
        .trim()
    val usableTitle = title.takeUnless {
        it.isEmpty() || it.equals("Instagram", ignoreCase = true) ||
            it.equals("Instagram reel", ignoreCase = true) ||
            it.equals("Instagram post", ignoreCase = true)
    }
    if (usableTitle == null && author.isBlank()) return fallback
    return fallback.copy(
        title = usableTitle ?: fallback.title,
        creator = if (author.isNotBlank()) author else fallback.creator,
        thumbnailUrl = if (thumb.startsWith("http", ignoreCase = true)) thumb else fallback.thumbnailUrl,
    )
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
    val candidate = X_STATUS_URL_CANDIDATE_REGEX
    val found = LinkedHashSet<String>()
    for (source in listOf(cleaned, decoded)) {
        candidate.findAll(source).forEach { match ->
            val raw = match.value.let {
                if (it.startsWith("http", ignoreCase = true)) it else "https://$it"
            }
            XResolverPolicy.canonicalStatusUrl(raw)?.let { found += it }
        }
    }
    return found.toList()
}



private val X_QUOTE_KEYS = listOf(
    "quote", "quoted_status", "quoted_tweet", "quotedTweet",
    "quoted_status_result", "qrt",
)

/**
 * Extracts quote-tweet context (quoted text + quoted author) from FxTwitter /
 * vxTwitter / syndication JSON shapes. Searchable metadata only; never used to
 * validate a video by itself (own text or quote text still must mention the
 * menu topic at the relevance gate).
 */
private fun extractXQuoteText(vararg roots: JsonObject?): String {
    val parts = ArrayList<String>()
    fun authorOf(obj: JsonObject): String {
        val nested = (obj["author"] as? JsonObject) ?: (obj["user"] as? JsonObject)
        val fromNested = nested?.let { a ->
            listOf("screen_name", "username", "handle", "name").firstNotNullOfOrNull { key ->
                (a[key] as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() }
            }
        }
        val direct = listOf("author_screen_name", "user_screen_name", "author_handle", "screen_name")
            .firstNotNullOfOrNull { key ->
                (obj[key] as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() }
            }
        return (fromNested ?: direct).orEmpty().removePrefix("@")
    }
    fun textOf(obj: JsonObject): String =
        listOf("text", "full_text", "caption", "content", "note_tweet").firstNotNullOfOrNull { key ->
            (obj[key] as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() }
        }.orEmpty()
    fun visit(container: JsonObject?, depth: Int) {
        if (container == null || depth > 2 || parts.size >= 3) return
        for (key in X_QUOTE_KEYS) {
            val raw = container[key] ?: continue
            val obj = when (raw) {
                is JsonObject -> {
                    val result = raw["result"] as? JsonObject
                    if (result != null && textOf(result).isBlank()) result else raw
                }
                else -> null
            } ?: continue
            val text = textOf(obj)
            if (text.isNotBlank()) {
                val author = authorOf(obj)
                val prefix = if (author.isNotBlank()) "Quoted @$author: " else "Quoted: "
                val line = (prefix + text).replace(Regex("\\s+"), " ").trim().take(600)
                if (parts.none { it == line }) parts += line
            }
            visit(obj, depth + 1)
        }
    }
    for (root in roots) visit(root, 0)
    return parts.joinToString("\n").take(1000)
}

private fun xTitleAndDescription(ownText: String, quoteText: String): Pair<String, String> {
    val own = ownText.trim()
    val quote = quoteText.trim()
    val description = listOf(own, quote)
        .filter { it.isNotBlank() }
        .joinToString("\n")
        .take(1200)
    val titleSource = if (own.isNotBlank()) {
        own
    } else {
        quote.substringAfter("Quoted @", quote).let { rest ->
            if (rest.startsWith("Quoted: ")) rest.removePrefix("Quoted: ") else rest.substringAfter(": ", rest)
        }
    }
    return titleSource.trim().take(180) to description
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
        val quoteText = extractXQuoteText(root)
        val (titleText, descriptionText) = xTitleAndDescription(text, quoteText)
        val author = str("author_screen_name").ifBlank { str("user_screen_name") }
        val publishedAt = firstTimestampMs(
            str("created_timestamp"),
            str("created_at"),
            str("date"),
        )
        val rawPageUrl = str("tweetURL").ifBlank { fallbackUrl }
        val pageUrl = XResolverPolicy.canonicalStatusUrl(rawPageUrl) ?: rawPageUrl
        FeedItem(
            id = 0L,
            pageUrl = pageUrl,
            source = "X",
            title = titleText,
            creator = author.takeIf { it.isNotBlank() }?.let { "@${it.removePrefix("@")}" }.orEmpty(),
            durationSec = (strOf(videoExtended, "duration_millis").toLongOrNull() ?: 0L)
                .let { (it / 1000L).toInt() },
            // vxTwitter has no view count; keep the unknown sentinel (0) rather
            // than fabricating zero views. Engagement fields it does expose are
            // preserved; followers are not present on this endpoint.
            viewCount = 0L,
            likeCount = str("likes").toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
            commentCount = str("replies").toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
            thumbnailUrl = strOf(videoExtended, "thumbnail_url")
                .ifBlank { mediaUrl },
            description = descriptionText,
            videoLanguage = com.example.feeder.language.LanguagePolicy.normalizeCode(str("lang")),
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
        val quoteText = extractXQuoteText(tweet, root)
        val (titleText, descriptionText) = xTitleAndDescription(text, quoteText)
        val lang = com.example.feeder.language.LanguagePolicy.normalizeCode(str(tweet, "lang"))
        fun longOf(obj: kotlinx.serialization.json.JsonObject, vararg keys: String): Long =
            keys.asSequence()
                .mapNotNull { key ->
                    (obj[key] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()
                }
                .firstOrNull()
                ?.coerceAtLeast(0L)
                ?: 0L
        val views = longOf(tweet, "views", "view_count")
        val likes = longOf(tweet, "likes", "like_count")
        val replies = longOf(tweet, "replies", "reply_count")
        val created = firstTimestampMs(
            (tweet["created_timestamp"] as? kotlinx.serialization.json.JsonPrimitive)?.content,
            (tweet["created_at"] as? kotlinx.serialization.json.JsonPrimitive)?.content,
        )
        FeedItem(
            id = 0L,
            pageUrl = str(tweet, "url").ifBlank { fallbackUrl },
            source = "X",
            title = titleText,
            creator = author?.let { str(it, "screen_name") }?.takeIf { it.isNotBlank() }
                ?.let { "@$it" }.orEmpty(),
            durationSec = (video["duration"] as? kotlinx.serialization.json.JsonPrimitive)
                ?.content?.toDoubleOrNull()?.toInt() ?: 0,
            thumbnailUrl = str(video, "thumbnail_url"),
            viewCount = views,
            likeCount = likes,
            commentCount = replies,
            description = descriptionText,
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
    val literal = TIKTOK_LITERAL_URL_REGEX
    val encoded = TIKTOK_ENCODED_URL_REGEX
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
        val iframeSrc = IFRAME_SRC_REGEX.find(html)?.groupValues?.get(1).orEmpty()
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
        val quoteText = extractXQuoteText(root)
        val (titleText, descriptionText) = xTitleAndDescription(text, quoteText)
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
            title = titleText,
            creator = handle.takeIf { it.isNotBlank() }?.let { "@$it" }.orEmpty(),
            durationSec = 0,
            thumbnailUrl = str(media, "media_url_https"),
            description = descriptionText,
            publishedAt = publishedAt,
        )
    } catch (_: Exception) {
        null
    }
}

/** Normalizes any text containing a TikTok video URL, or null. */
internal fun tiktokVideoUrl(raw: String): String? {
    val match = TIKTOK_VIDEO_URL_REGEX.find(raw)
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
    val href = BRAVE_GO_HREF_REGEX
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
