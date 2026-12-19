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
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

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

private const val DISCOVERY_UA =
    "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36 Feeder/0.1.0"

/** Desktop UA for engines that serve richer HTML to desktop clients (Bing videos). */
internal const val DESKTOP_SEARCH_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

internal val discoveryJson = Json { ignoreUnknownKeys = true }

/** Non-2xx HTTP answer; [status] lets callers distinguish throttles (429). */
internal class HttpStatusException(
    val status: Int,
    url: String,
) : IOException("HTTP $status for $url")

/** GET [url] and return the body as a string. Throws IOException on non-2xx. */
internal fun httpGetString(
    url: String,
    accept: String = "application/json",
    connectTimeoutMs: Int = 8_000,
    readTimeoutMs: Int = 12_000,
    userAgent: String = DISCOVERY_UA,
): String {
    // C6: a repeated idempotent GET (same URL and client) is served from the
    // shared cache. Errors are never cached.
    val cacheKey = DiscoveryHttpCache.key(url, userAgent)
    DiscoveryHttpCache.get(cacheKey)?.let { cached ->
        android.util.Log.d("DiscoveryHttp", "cache hit ${url.take(120)}")
        return cached
    }
    val conn = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = connectTimeoutMs
        readTimeout = readTimeoutMs
        instanceFollowRedirects = true
        setRequestProperty("User-Agent", userAgent)
        setRequestProperty("Accept", accept)
    }
    try {
        val code = conn.responseCode
        if (code !in 200..299) throw HttpStatusException(code, url)
        val body = conn.inputStream.use { it.bufferedReader().readText() }
        DiscoveryHttpCache.put(cacheKey, body)
        return body
    } finally {
        conn.disconnect()
    }
}

/**
 * HEAD [url] without following redirects and return the Location header.
 *
 * Used for Brave's opaque `/go/v1` wrappers: the token is never decoded, only
 * resolved, and the EXACT SERP URL must be the Referer - a bare
 * `https://search.brave.com/` gets a 200 cloak page with no Location.
 * Returns null when there is no redirect.
 */
internal fun httpHeadLocation(
    url: String,
    referer: String,
    connectTimeoutMs: Int = 8_000,
    readTimeoutMs: Int = 12_000,
    userAgent: String = DISCOVERY_UA,
): String? {
    val conn = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = "HEAD"
        connectTimeout = connectTimeoutMs
        readTimeout = readTimeoutMs
        instanceFollowRedirects = false
        setRequestProperty("User-Agent", userAgent)
        setRequestProperty("Referer", referer)
        setRequestProperty("Accept", "text/html")
    }
    try {
        conn.responseCode
        return conn.getHeaderField("Location")?.takeIf { it.startsWith("http") }
    } finally {
        conn.disconnect()
    }
}

internal fun String.encodeQuery(): String = URLEncoder.encode(this, "UTF-8")

/** POST a form body and return the response text. Throws IOException on non-2xx. */
internal fun httpPostForm(
    url: String,
    form: String,
    connectTimeoutMs: Int = 8_000,
    readTimeoutMs: Int = 12_000,
    userAgent: String = DISCOVERY_UA,
): String {
    val conn = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = "POST"
        doOutput = true
        connectTimeout = connectTimeoutMs
        readTimeout = readTimeoutMs
        instanceFollowRedirects = true
        setRequestProperty("User-Agent", userAgent)
        setRequestProperty("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
        setRequestProperty("Accept", "*/*")
    }
    try {
        conn.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        if (code !in 200..299) throw HttpStatusException(code, url)
        return conn.inputStream.use { it.bufferedReader().readText() }
    } finally {
        conn.disconnect()
    }
}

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

private fun feedItem(
    pageUrl: String,
    source: String,
    title: String,
    creator: String,
    durationSec: Int,
    thumbnailUrl: String = "",
    viewCount: Long = 0,
    likeCount: Long = 0,
    description: String = "",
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
        played = false,
    )
}

/**
 * Stamps the discovery query that surfaced these items so the feed can show
 * WHY each video was served. Bounded; never a preference signal.
 */
internal fun tagDiscoveryQuery(items: List<FeedItem>, query: String?): List<FeedItem> {
    val clean = query?.trim().orEmpty().take(80)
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
// Reddit — Arctic Shift /api/posts/search response:
// { "data": [ { permalink, title, author, score, is_video, url, thumbnail,
//               media: { reddit_video: { duration, ... } } } ] }
// Only posts that actually carry a reddit video are kept.
// Note: Arctic Shift only supports sort_type=default|created_utc.
// ----------------------------------------------------------------------

internal fun parseArcticShiftPosts(body: String): List<FeedItem> {
    val root = discoveryJson.parseToJsonElement(body).obj() ?: return emptyList()
    if (root["error"] != null) return emptyList()
    val data = root["data"]?.arr() ?: return emptyList()
    return data.mapNotNull { el ->
        val p = el.obj() ?: return@mapNotNull null
        // Reject posts that were removed/deleted after archiving: they resolve
        // to missing media and were the main source of Reddit playback errors.
        if (p.str("removed_by_category").isNotBlank()) return@mapNotNull null
        val title = p.str("title")
        if (title == "[removed]" || title == "[deleted]") return@mapNotNull null
        val redditVideo = p["media"]?.obj()?.get("reddit_video")?.obj()
            ?: p["secure_media"]?.obj()?.get("reddit_video")?.obj()
            ?: return@mapNotNull null
        // is_video=true is not enough: external links/crossposts set it without
        // reddit_video media and fail at playback. Require real playable URLs.
        val playableUrl = sequenceOf("hls_url", "fallback_url", "dash_url")
            .map { redditVideo.str(it) }
            .firstOrNull { it.startsWith("http", ignoreCase = true) }
            ?: return@mapNotNull null
        val permalink = p.str("permalink")
        if (permalink.isBlank() || !permalink.startsWith("/r/")) return@mapNotNull null
        val duration = redditVideo.int("duration")
        feedItem(
            pageUrl = "https://www.reddit.com$permalink",
            source = "REDDIT",
            title = title,
            creator = "u/" + p.str("author").ifBlank { "unknown" },
            durationSec = duration,
            thumbnailUrl = p.str("thumbnail").takeIf { it.startsWith("http") }.orEmpty(),
            viewCount = p.long("view_count"),
            likeCount = p.long("score").takeIf { it > 0 } ?: p.long("ups"),
            description = VideoMetadata.cleanDescription(p.str("selftext")),
        )?.takeIf { playableUrl.isNotBlank() }
    }
}

// ----------------------------------------------------------------------
// X — two unauthenticated syndication shapes:
//   a) JSON:  cdn.syndication.twimg.com/timeline/profile?screen_name=...
//       { "body": { "items": [ tweet, ... ] } }
//   b) HTML:  syndication.twitter.com/srv/timeline-profile/screen-name/<u>
//       <script id="__NEXT_DATA__" type="application/json">{...}</script>
//       -> props.pageProps.timeline.entries[].content.tweet
// Tweets carry media under mediaDetails / extended_entities.media /
// entities.media; videos have type "video" or a video_info object.
// ----------------------------------------------------------------------

private val NEXT_DATA_REGEX = Regex(
    """<script\b[^>]*\bid\s*=\s*["']__NEXT_DATA__["'][^>]*>(.*?)</script>""",
    setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
)

internal fun parseSyndicationTimeline(body: String): List<FeedItem> {
    val trimmed = body.trim()
    val root: JsonObject = when {
        trimmed.startsWith("{") ->
            discoveryJson.parseToJsonElement(trimmed).obj() ?: return emptyList()
        else -> {
            val html = NEXT_DATA_REGEX.find(trimmed)?.groupValues?.get(1)
                ?: return emptyList()
            discoveryJson.parseToJsonElement(html).obj() ?: return emptyList()
        }
    }
    val items: JsonArray = when {
        // JSON variant: body.items
        root["body"]?.obj()?.get("items")?.arr() != null ->
            root["body"]!!.obj()!!["items"]!!.arr()!!
        // HTML __NEXT_DATA__ variant: props.pageProps.timeline.entries
        root["props"]?.obj()?.get("pageProps")?.obj()?.get("timeline")?.obj()?.get("entries")?.arr() != null ->
            root["props"]!!.obj()!!["pageProps"]!!.obj()!!["timeline"]!!.obj()!!["entries"]!!.arr()!!
        // JSON variant fallback: timeline.entries at root
        root["timeline"]?.obj()?.get("entries")?.arr() != null ->
            root["timeline"]!!.obj()!!["entries"]!!.arr()!!
        else -> return emptyList()
    }

    return items.mapNotNull { el ->
        val item = el.obj() ?: return@mapNotNull null
        val tweet = item["content"]?.obj()?.get("tweet")?.obj() ?: item
        val rawId = tweet.str("id_str").ifBlank { tweet.str("id") }
        val entryId = item.str("entry_id").removePrefix("tweet-")
        val id = rawId.takeIf { it.isNotBlank() && it != "0" }
            ?: entryId.takeIf { it.isNotBlank() && it.all(Char::isDigit) }
            ?: return@mapNotNull null
        val user = tweet["user"]?.obj() ?: tweet["legacy"]?.obj()?.get("user")?.obj()
        val screenName = user?.str("screen_name").orEmpty().ifBlank {
            // Older embed items omit user and carry permalink "<handle>/status/<id>".
            tweet.str("permalink").substringBefore('/').takeIf { it.isNotBlank() && !it.contains(" ") }.orEmpty()
        }
        if (screenName.isBlank()) return@mapNotNull null

        val legacy = tweet["legacy"]?.obj()
        // Prefer non-empty media arrays: an empty mediaDetails must not hide
        // the real video entries in extended_entities/entities.
        val mediaLists = listOfNotNull(
            tweet["mediaDetails"]?.arr(),
            tweet["extended_entities"]?.obj()?.get("media")?.arr(),
            tweet["entities"]?.obj()?.get("media")?.arr(),
            legacy?.get("extended_entities")?.obj()?.get("media")?.arr(),
            legacy?.get("entities")?.obj()?.get("media")?.arr(),
        )
        val video = mediaLists.asSequence()
            .flatten()
            .mapNotNull { it.obj() }
            .firstOrNull { mo ->
                val videoInfo = mo["video_info"] ?: mo["videoInfo"]
                mo.str("type") == "video" || (videoInfo != null && videoInfo !is kotlinx.serialization.json.JsonNull)
            } ?: return@mapNotNull null

        val durationMs = (video["video_info"] ?: video["videoInfo"])?.obj()?.long("duration_millis") ?: 0L
        val text = tweet.str("text").ifBlank { tweet.str("full_text") }
            .ifBlank { legacy?.str("full_text").orEmpty() }
        val thumb = video.str("media_url_https")
        val viewCount = tweet.long("view_count").takeIf { it > 0 }
            ?: tweet["views"]?.obj()?.long("count")
            ?: tweet.long("views").takeIf { it > 0 }
            ?: 0L
        val likeCount = tweet.long("favorite_count").takeIf { it > 0 }
            ?: tweet.long("likes").takeIf { it > 0 }
            ?: legacy?.long("favorite_count")
            ?: 0L

        feedItem(
            pageUrl = "https://x.com/$screenName/status/$id",
            source = "X",
            title = text,
            creator = "@$screenName",
            durationSec = (durationMs / 1000).toInt(),
            thumbnailUrl = thumb,
            viewCount = viewCount,
            likeCount = likeCount,
        )
    }
}

// ----------------------------------------------------------------------
// TikTok — kept for reference/utility: TikWM feed search is Cloudflare-
// challenged from many IPs, so discovery uses yt-dlp creator pages instead
// (see PlatformFetchers.fetchTikTok). Single-video resolution still uses
// the TikWM /api/ endpoint in StreamResolver.
// { "code": 0, "data": [ { video_id|aweme_id, title, cover, play_count,
//     duration, author: { unique_id, nickname } } ] }
// ----------------------------------------------------------------------

internal fun parseTikwmSearch(body: String): List<FeedItem> {
    val root = discoveryJson.parseToJsonElement(body).obj() ?: return emptyList()
    if (root.int("code") != 0) return emptyList()
    val data = root["data"]?.arr() ?: return emptyList()
    return data.mapNotNull { el ->
        val v = el.obj() ?: return@mapNotNull null
        val videoId = v.str("video_id").ifBlank { v.str("aweme_id") }
        val author = v["author"]?.obj()
        val uniqueId = author?.str("unique_id").orEmpty()
            .ifBlank { author?.str("uniqueId").orEmpty() }
        if (videoId.isBlank() || uniqueId.isBlank()) return@mapNotNull null
        feedItem(
            pageUrl = "https://www.tiktok.com/@$uniqueId/video/$videoId",
            source = "TIKTOK",
            title = v.str("title"),
            creator = "@$uniqueId",
            durationSec = v.int("duration"),
            thumbnailUrl = v.str("cover").ifBlank { v.str("origin_cover") },
            viewCount = v.long("play_count"),
            likeCount = v.long("digg_count"),
        )
    }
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
        )
    }
}

// ----------------------------------------------------------------------
// Instagram discovery - profile pages are login-gated/broken in 2026, so
// post URLs are discovered via web search HTML and resolved later, one by
// one, through the yt-dlp single-post path at playback time.
// ----------------------------------------------------------------------

// Every post shape resolves the same way; /p/ can be a photo and is then
// silently quarantined by the zero-error pipeline.
private val IG_URL_REGEX = Regex("""instagram\.com/(reel|p|tv)/([A-Za-z0-9_-]+)""")
// DDG result hrefs are often percent-encoded: instagram.com%2Freel%2F<code>
private val IG_URL_ENCODED_REGEX = Regex(
    """instagram\\?\\.com%2F(reel|p|tv)%2F([A-Za-z0-9_-]+)""",
    RegexOption.IGNORE_CASE,
)

internal fun parseInstagramLinks(body: String, limit: Int): List<FeedItem> {
    val reel = LinkedHashSet<String>()
    val other = LinkedHashSet<String>()
    fun add(shape: String, code: String) {
        val url = "https://www.instagram.com/${shape.lowercase()}/$code/"
        // Reels are videos and public far more often than /p/ posts (which are
        // frequently photos or login-gated), so they fill the batch first.
        if (shape.equals("reel", ignoreCase = true)) reel += url else other += url
    }
    IG_URL_REGEX.findAll(body).forEach { add(it.groupValues[1], it.groupValues[2]) }
    IG_URL_ENCODED_REGEX.findAll(body).forEach { add(it.groupValues[1], it.groupValues[2]) }
    return (reel + other).take(limit)
        .mapNotNull { url ->
            feedItem(
                pageUrl = url,
                source = "INSTAGRAM",
                title = "Instagram post",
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
    val regex = Regex(
        """https?://(?:www\.|mobile\.)?(?:x|twitter)\.com/([A-Za-z0-9_]{1,15})/status/(\d{5,25})""",
    )
    return regex.findAll(html)
        .map { "https://x.com/${it.groupValues[1]}/status/${it.groupValues[2]}" }
        .distinct()
        .toList()
}


/**
 * C3 - one FxTwitter answer as a FeedItem (video tweets only). Uses kotlinx
 * JSON so it is testable on the JVM.
 */
internal fun parseFxTwitterPost(body: String, fallbackUrl: String = ""): FeedItem? {
    return try {
    val root = kotlinx.serialization.json.Json.parseToJsonElement(body)
        as? kotlinx.serialization.json.JsonObject ?: return null
    val tweet = root["tweet"] as? kotlinx.serialization.json.JsonObject ?: return null
    val media = tweet["media"] as? kotlinx.serialization.json.JsonObject ?: return null
    val videos = media["videos"] as? kotlinx.serialization.json.JsonArray ?: return null
    val video = videos.firstOrNull() as? kotlinx.serialization.json.JsonObject ?: return null
    fun str(obj: kotlinx.serialization.json.JsonObject, key: String): String =
        (obj[key] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
    val mediaUrl = str(video, "url")
    if (mediaUrl.isBlank()) return null
    val author = tweet["author"] as? kotlinx.serialization.json.JsonObject
    val text = str(tweet, "text")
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
    val literal = Regex(
        """tiktok\.com/@([A-Za-z0-9_.]{1,30})/video/(\d{10,25})""",
    )
    val encoded = Regex(
        """tiktok\.com%2F%40([A-Za-z0-9_.]{1,30})%2Fvideo%2F(\d{10,25})""",
        RegexOption.IGNORE_CASE,
    )
    val found = ArrayList<String>()
    literal.findAll(html).forEach {
        found += "https://www.tiktok.com/@${it.groupValues[1]}/video/${it.groupValues[2]}"
    }
    encoded.findAll(html).forEach {
        found += "https://www.tiktok.com/@${it.groupValues[1]}/video/${it.groupValues[2]}"
    }
    return found.distinct()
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
