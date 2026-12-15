package com.example.feeder.discovery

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

internal val discoveryJson = Json { ignoreUnknownKeys = true }

/** GET [url] and return the body as a string. Throws IOException on non-2xx. */
internal fun httpGetString(
    url: String,
    accept: String = "application/json",
    connectTimeoutMs: Int = 8_000,
    readTimeoutMs: Int = 12_000,
    userAgent: String = DISCOVERY_UA,
): String {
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
        if (code !in 200..299) throw IOException("HTTP $code for $url")
        return conn.inputStream.use { it.bufferedReader().readText() }
    } finally {
        conn.disconnect()
    }
}

internal fun String.encodeQuery(): String = URLEncoder.encode(this, "UTF-8")

private fun JsonElement.obj(): JsonObject? = runCatching { jsonObject }.getOrNull()
private fun JsonElement.arr(): JsonArray? = runCatching { jsonArray }.getOrNull()
private fun JsonObject.str(key: String): String =
    this[key]?.jsonPrimitive?.content?.trim().orEmpty()
private fun JsonObject.long(key: String): Long =
    this[key]?.jsonPrimitive?.longOrNull
        ?: this[key]?.jsonPrimitive?.content?.toLongOrNull()
        ?: 0L
private fun JsonObject.int(key: String): Int =
    this[key]?.jsonPrimitive?.intOrNull
        ?: this[key]?.jsonPrimitive?.content?.toIntOrNull()
        ?: 0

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
        played = false,
    )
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
        if (videoId.isBlank()) return@mapNotNull null
        val thumb = o["videoThumbnails"]?.arr()
            ?.mapNotNull { t -> t.obj()?.str("url") }
            ?.firstOrNull { it.startsWith("http") }
            .orEmpty()
        feedItem(
            pageUrl = "https://www.youtube.com/watch?v=$videoId",
            source = "YOUTUBE",
            title = o.str("title"),
            creator = o.str("author"),
            durationSec = o.int("lengthSeconds"),
            thumbnailUrl = thumb,
            viewCount = o.long("viewCount"),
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
        val redditVideo = p["media"]?.obj()?.get("reddit_video")?.obj()
            ?: p["secure_media"]?.obj()?.get("reddit_video")?.obj()
        val isVideo = p.str("is_video").equals("true", ignoreCase = true)
        if (redditVideo == null && !isVideo) return@mapNotNull null
        val permalink = p.str("permalink")
        if (permalink.isBlank()) return@mapNotNull null
        val duration = redditVideo?.int("duration") ?: 0
        feedItem(
            pageUrl = "https://www.reddit.com$permalink",
            source = "REDDIT",
            title = p.str("title"),
            creator = "u/" + p.str("author"),
            durationSec = duration,
            thumbnailUrl = p.str("thumbnail").takeIf { it.startsWith("http") }.orEmpty(),
            viewCount = p.long("score"),
        )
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
    """<script id="__NEXT_DATA__" type="application/json">(.*?)</script>""",
    RegexOption.DOT_MATCHES_ALL,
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
        val id = tweet.str("id_str").ifBlank { tweet.str("id") }
        if (id.isBlank()) return@mapNotNull null
        val user = tweet["user"]?.obj() ?: tweet["legacy"]?.obj()?.get("user")?.obj()
        val screenName = user?.str("screen_name").orEmpty()
        if (screenName.isBlank()) return@mapNotNull null

        val legacy = tweet["legacy"]?.obj()
        val media = tweet["mediaDetails"]?.arr()
            ?: tweet["extended_entities"]?.obj()?.get("media")?.arr()
            ?: tweet["entities"]?.obj()?.get("media")?.arr()
            ?: legacy?.get("extended_entities")?.obj()?.get("media")?.arr()
            ?: legacy?.get("entities")?.obj()?.get("media")?.arr()
            ?: return@mapNotNull null
        val video = media.firstOrNull { m ->
            val mo = m.obj() ?: return@firstOrNull false
            mo.str("type") == "video" || mo["video_info"] != null
        }?.obj() ?: return@mapNotNull null

        val durationMs = video["video_info"]?.obj()?.long("duration_millis")
            ?: legacy?.let { 0L } ?: 0L
        val text = tweet.str("text").ifBlank { tweet.str("full_text") }
            .ifBlank { legacy?.str("full_text").orEmpty() }
        val thumb = video.str("media_url_https")

        feedItem(
            pageUrl = "https://x.com/$screenName/status/$id",
            source = "X",
            title = text,
            creator = "@$screenName",
            durationSec = (durationMs / 1000).toInt(),
            thumbnailUrl = thumb,
            viewCount = tweet.long("favorite_count"),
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
        )
    }
}

// ----------------------------------------------------------------------
// Instagram discovery — yt-dlp profile pages are login-gated/broken in
// 2026, so reel URLs are discovered via DuckDuckGo lite HTML search
// ("site:instagram.com/reel <tag>") and resolved later, one by one, through
// the working yt-dlp single-reel path at playback time.
// ----------------------------------------------------------------------

private val REEL_URL_REGEX = Regex("""instagram\.com/reel/([A-Za-z0-9_-]+)""")
// DDG result hrefs are often percent-encoded: instagram.com%2Freel%2F<code>
private val REEL_URL_ENCODED_REGEX = Regex("""instagram\\?\\.com%2Freel%2F([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)

internal fun parseDuckDuckGoReelLinks(body: String, limit: Int): List<FeedItem> =
    (REEL_URL_REGEX.findAll(body).map { it.groupValues[1] } +
        REEL_URL_ENCODED_REGEX.findAll(body).map { it.groupValues[1] })
        .distinct()
        .take(limit)
        .map { "https://www.instagram.com/reel/$it/" }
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
