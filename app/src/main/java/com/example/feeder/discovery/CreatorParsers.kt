package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

private val YT_CHANNEL_ID_REGEX = Regex("^UC[A-Za-z0-9_-]{22}$")
private val YT_CHANNEL_HTML_REGEXES = listOf(
    Regex(""""externalId":"(UC[A-Za-z0-9_-]{22})""""),
    Regex(""""channelId":"(UC[A-Za-z0-9_-]{22})""""),
    Regex(""""browseId":"(UC[A-Za-z0-9_-]{22})""""),
)
private val VIEW_COUNT_REGEX = Regex("""(\d+(?:\.\d+)?)\s*([kmb])?""")
private val YT_RSS_ENTRY_REGEX = Regex("""<entry>(.*?)</entry>""", RegexOption.DOT_MATCHES_ALL)
private val YT_RSS_VIDEO_ID_REGEX = Regex("""<yt:videoId>([^<]+)</yt:videoId>""")
private val YT_RSS_TITLE_REGEX = Regex("""<title>(.*?)</title>""", RegexOption.DOT_MATCHES_ALL)
private val YT_RSS_PUBLISHED_REGEX = Regex("""<published>([^<]+)</published>""")
private val YT_RSS_DESCRIPTION_REGEX = Regex("""<media:description>(.*?)</media:description>""", RegexOption.DOT_MATCHES_ALL)
private val YT_RSS_THUMB_REGEX = Regex("""<media:thumbnail url="([^"]+)"""")
private val YT_RSS_VIEWS_REGEX = Regex("""<media:statistics views="(\d+)"""")
private val YT_RSS_LIKES_REGEX = Regex("""<media:starRating count="(\d+)"""")
private val LOCKUP_DURATION_REGEX = Regex(""""text":"(\d{1,2}:\d{2}(?::\d{2})?)"""")

/** Pure parsers for direct Creator / Subreddit fetching (JVM-testable). */

internal fun JsonObject.jStr(key: String): String =
    (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

internal fun JsonObject.jLong(key: String): Long =
    (this[key] as? JsonPrimitive)?.longOrNull
        ?: (this[key] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.toLong()
        ?: 0L

internal fun JsonElement?.asObj(): JsonObject? = this as? JsonObject
internal fun JsonElement?.asArr(): JsonArray? = this as? JsonArray

/** Resolves @handle -> UC… from an InnerTube WEB `/youtubei/v1/search` answer. */
internal fun parseYouTubeChannelIdFromSearch(body: String, handle: String): String? {
    val root = runCatching { discoveryJson.parseToJsonElement(body) }.getOrNull() ?: return null
    val wanted = handle.trim().trimStart('@').lowercase()
    val candidates = ArrayList<String>()
    fun walk(el: JsonElement?, depth: Int) {
        if (depth > 40 || el == null) return
        when (el) {
            is JsonObject -> {
                val cr = el["channelRenderer"] as? JsonObject
                if (cr != null) {
                    val id = cr.jStr("channelId")
                    if (YT_CHANNEL_ID_REGEX.matches(id)) {
                        val label = (cr.jStr("canonicalBaseUrl") + " " +
                            (cr["title"] as? JsonObject)?.jStr("simpleText").orEmpty()).lowercase()
                        if (wanted.isEmpty() || label.contains(wanted)) candidates.add(0, id) else candidates.add(id)
                    }
                }
                for (v in el.values) walk(v, depth + 1)
            }
            is JsonArray -> for (v in el) walk(v, depth + 1)
            else -> Unit
        }
    }
    walk(root, 0)
    return candidates.firstOrNull()
}

internal fun parseYouTubeChannelIdFromHtml(html: String): String? {
    for (regex in YT_CHANNEL_HTML_REGEXES) {
        val id = regex.find(html)?.groupValues?.get(1)
        if (!id.isNullOrBlank()) return id
    }
    return null
}

private fun parseYouTubeDuration(raw: String): Int {
    val clean = raw.trim()
    if (clean.isEmpty() || clean.equals("LIVE", ignoreCase = true)) return 0
    val parts = clean.split(':').mapNotNull { it.trim().toIntOrNull() }
    return when (parts.size) {
        2 -> parts[0] * 60 + parts[1]
        3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
        else -> 0
    }.coerceAtLeast(0)
}

private fun parseYouTubeViewCount(raw: String): Long {
    val lower = raw.lowercase().replace(",", "").trim()
    val match = VIEW_COUNT_REGEX.find(lower) ?: return 0L
    val num = match.groupValues[1].toDoubleOrNull() ?: return 0L
    val mult = when (match.groupValues[2]) {
        "k" -> 1_000.0
        "m" -> 1_000_000.0
        "b" -> 1_000_000_000.0
        else -> 1.0
    }
    return (num * mult).toLong().coerceAtLeast(0L)
}

/** Atom RSS feed (`/feeds/videos.xml?channel_id=UC...`) includes ~15 latest uploads + descriptions. */
internal fun parseYouTubeRssFeed(
    body: String,
    handle: String,
    channelId: String,
    nowMs: Long = System.currentTimeMillis(),
): List<FeedItem> {
    if (body.isBlank()) return emptyList()
    val entries = YT_RSS_ENTRY_REGEX
        .findAll(body).map { it.groupValues[1] }.toList()
    val out = ArrayList<FeedItem>()
    for (entry in entries) {
        val videoId = YT_RSS_VIDEO_ID_REGEX.find(entry)
            ?.groupValues?.get(1)?.trim().orEmpty()
        if (videoId.isBlank()) continue
        val title = YT_RSS_TITLE_REGEX
            .find(entry)?.groupValues?.get(1)?.let(::decodeHtmlEntities)?.trim().orEmpty()
        val publishedRaw = YT_RSS_PUBLISHED_REGEX.find(entry)
            ?.groupValues?.get(1)?.trim().orEmpty()
        val descriptionRaw = YT_RSS_DESCRIPTION_REGEX
            .find(entry)?.groupValues?.get(1)?.let(::decodeHtmlEntities).orEmpty()
        val thumb = YT_RSS_THUMB_REGEX.find(entry)?.groupValues?.get(1).orEmpty()
        val views = YT_RSS_VIEWS_REGEX.find(entry)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val likes = YT_RSS_LIKES_REGEX.find(entry)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val publishedAt = TimeWindowPolicy.parseIso8601Ms(publishedRaw)
            ?: TimeWindowPolicy.parseRelativeAgeMs(publishedRaw, nowMs)
            ?: 0L
        val item = feedItem(
            pageUrl = "https://www.youtube.com/watch?v=$videoId",
            source = "YOUTUBE",
            title = title,
            creator = handle,
            durationSec = 0,
            thumbnailUrl = thumb,
            viewCount = views,
            likeCount = likes,
            description = descriptionRaw,
            publishedAt = publishedAt,
        ) ?: continue
        out += item
    }
    return out
}

private fun extractYtInitialData(html: String): JsonObject? {
    val match = Regex("""var\s+ytInitialData\s*=\s*(\{.*?\});\s*</script>""", RegexOption.DOT_MATCHES_ALL)
        .find(html) ?: return null
    return runCatching {
        discoveryJson.parseToJsonElement(match.groupValues[1]) as? JsonObject
    }.getOrNull()
}

private fun collectByKey(
    root: JsonElement?,
    key: String,
    out: MutableList<JsonObject>,
    depth: Int = 0,
) {
    if (depth > 40) return
    when (root) {
        is JsonObject -> {
            (root[key] as? JsonObject)?.let { out += it }
            for (value in root.values) collectByKey(value, key, out, depth + 1)
        }
        is JsonArray -> for (value in root) collectByKey(value, key, out, depth + 1)
        else -> Unit
    }
}

private fun firstContinuationToken(root: JsonElement?): String? {
    val found = ArrayList<String>()
    fun walk(el: JsonElement?, depth: Int) {
        if (depth > 40 || el == null) return
        when (el) {
            is JsonObject -> {
                (el["continuationCommand"] as? JsonObject)?.jStr("token")
                    ?.takeIf { it.isNotBlank() }?.let { found += it }
                for (v in el.values) walk(v, depth + 1)
            }
            is JsonArray -> for (v in el) walk(v, depth + 1)
            else -> Unit
        }
    }
    walk(root, 0)
    return found.firstOrNull()
}

internal data class YouTubeChannelPage(
    val items: List<FeedItem> = emptyList(),
    val continuationToken: String? = null,
)

/** Parses `youtube.com/@handle/videos` HTML (lockupViewModel cards). */
internal fun parseYouTubeChannelVideosHtml(
    html: String,
    handle: String,
    nowMs: Long = System.currentTimeMillis(),
): YouTubeChannelPage {
    val root = extractYtInitialData(html) ?: return YouTubeChannelPage()
    val lockups = ArrayList<JsonObject>()
    collectByKey(root, "lockupViewModel", lockups)
    val out = ArrayList<FeedItem>()
    val seen = HashSet<String>()
    for (lockup in lockups) {
        val id = lockup.jStr("contentId")
        if (!YT_ID_REGEX.matches(id) || !seen.add(id)) continue
        val metadata = lockup["metadata"].asObj()
            ?.get("lockupMetadataViewModel").asObj() ?: continue
        val title = metadata["title"].asObj()?.jStr("content").orEmpty()
        val rows = metadata["metadata"].asObj()
            ?.get("contentMetadataViewModel").asObj()
            ?.get("metadataRows").asArr().orEmpty()
        val parts = ArrayList<String>()
        for (row in rows) {
            for (part in row.asObj()?.get("metadataParts").asArr().orEmpty()) {
                val text = part.asObj()?.get("text").asObj()?.jStr("content").orEmpty()
                if (text.isNotBlank()) parts += text
            }
        }
        val views = parts.firstOrNull { it.any(Char::isDigit) && !it.contains("ago") }
            ?.let(::parseYouTubeViewCount) ?: 0L
        val ageText = parts.firstOrNull { it.contains("ago", ignoreCase = true) }.orEmpty()
        val publishedAt = TimeWindowPolicy.parseRelativeAgeMs(ageText, nowMs) ?: 0L
        val thumb = lockup["contentImage"].asObj()
            ?.get("thumbnailViewModel").asObj()
            ?.get("image").asObj()
            ?.get("sources").asArr()?.firstOrNull().asObj()
            ?.jStr("url").orEmpty()
        val durationText = LOCKUP_DURATION_REGEX
            .find(lockup.toString())?.groupValues?.get(1).orEmpty()
        val item = feedItem(
            pageUrl = "https://www.youtube.com/watch?v=$id",
            source = "YOUTUBE",
            title = title,
            creator = handle,
            durationSec = parseYouTubeDuration(durationText),
            thumbnailUrl = thumb,
            viewCount = views,
            publishedAt = publishedAt,
        ) ?: continue
        out += item
    }
    val next = firstContinuationToken(root)
    return YouTubeChannelPage(out, next)
}

/** Parses an InnerTube `browse` continuation response (lockupViewModel cards). */
internal fun parseYouTubeContinuationPage(
    body: String,
    handle: String,
    nowMs: Long = System.currentTimeMillis(),
): YouTubeChannelPage {
    val root = runCatching { discoveryJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
        ?: return YouTubeChannelPage()
    val lockups = ArrayList<JsonObject>()
    collectByKey(root, "lockupViewModel", lockups)
    val out = ArrayList<FeedItem>()
    val seen = HashSet<String>()
    for (lockup in lockups) {
        val id = lockup.jStr("contentId")
        if (!YT_ID_REGEX.matches(id) || !seen.add(id)) continue
        val metadata = lockup["metadata"].asObj()
            ?.get("lockupMetadataViewModel").asObj() ?: continue
        val title = metadata["title"].asObj()?.jStr("content").orEmpty()
        val rows = metadata["metadata"].asObj()
            ?.get("contentMetadataViewModel").asObj()
            ?.get("metadataRows").asArr().orEmpty()
        val parts = ArrayList<String>()
        for (row in rows) {
            for (part in row.asObj()?.get("metadataParts").asArr().orEmpty()) {
                val text = part.asObj()?.get("text").asObj()?.jStr("content").orEmpty()
                if (text.isNotBlank()) parts += text
            }
        }
        val views = parts.firstOrNull { it.any(Char::isDigit) && !it.contains("ago") }
            ?.let(::parseYouTubeViewCount) ?: 0L
        val ageText = parts.firstOrNull { it.contains("ago", ignoreCase = true) }.orEmpty()
        val publishedAt = TimeWindowPolicy.parseRelativeAgeMs(ageText, nowMs) ?: 0L
        val durationText = LOCKUP_DURATION_REGEX
            .find(lockup.toString())?.groupValues?.get(1).orEmpty()
        val item = feedItem(
            pageUrl = "https://www.youtube.com/watch?v=$id",
            source = "YOUTUBE",
            title = title,
            creator = handle,
            durationSec = parseYouTubeDuration(durationText),
            viewCount = views,
            publishedAt = publishedAt,
        ) ?: continue
        out += item
    }
    return YouTubeChannelPage(out, firstContinuationToken(root))
}

/**
 * Parses `youtube.com/@handle/search?query=...` HTML. Channel search returns
 * videoRenderer cards with descriptionSnippet, so theme matches inside the
 * description (not only the title) are discoverable too.
 */
internal fun parseYouTubeChannelSearchHtml(
    html: String,
    handle: String,
    nowMs: Long = System.currentTimeMillis(),
): List<FeedItem> {
    val root = extractYtInitialData(html) ?: return emptyList()
    val json = root.toString()
    val page = parseYouTubeInnerTubeSearch(json)
    return page.items.map { item ->
        item.copy(creator = handle)
    }
}

/** Extracts `videoDetails.shortDescription` from an InnerTube player response. */
internal fun parseYouTubePlayerDescription(body: String): String? {
    val root = runCatching { discoveryJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
        ?: return null
    return root["videoDetails"].asObj()?.jStr("shortDescription")?.takeIf { it.isNotBlank() }
}

internal fun parseYouTubePlayerTitle(body: String): String? {
    val root = runCatching { discoveryJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
        ?: return null
    return root["videoDetails"].asObj()?.jStr("title")?.takeIf { it.isNotBlank() }
}

/** One FxTwitter `/2/profile/{handle}/media` page. */
internal data class FxProfilePage(
    val items: List<FeedItem> = emptyList(),
    val bottomCursor: String? = null,
    val skippedReposts: Int = 0,
    val skippedTombstones: Int = 0,
)

internal fun parseFxTwitterProfilePage(
    body: String,
    handle: String,
): FxProfilePage {
    val root = runCatching { discoveryJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
        ?: return FxProfilePage()
    val results = root["results"].asArr() ?: return FxProfilePage()
    val cursor = root["cursor"].asObj()?.jStr("bottom")?.takeIf { it.isNotBlank() }
    val out = ArrayList<FeedItem>()
    var skippedReposts = 0
    var skippedTombstones = 0
    for (el in results) {
        val obj = el as? JsonObject ?: continue
        if (obj["is_tombstone"]?.let { (it as? JsonPrimitive)?.booleanOrNull } == true ||
            obj.jStr("type").equals("tombstone", ignoreCase = true)
        ) {
            skippedTombstones++
            continue
        }
        if (obj["reposted_by"] !is JsonNull && obj["reposted_by"] != null) {
            skippedReposts++
            continue
        }
        val media = obj["media"].asObj()
        val all = media?.get("all").asArr() ?: media?.get("videos").asArr()
        val video = all?.mapNotNull { it as? JsonObject }?.firstOrNull { m ->
            val type = m.jStr("type").lowercase()
            val format = m.jStr("format").lowercase()
            val url = m.jStr("url")
            type == "video" || format.contains("video") ||
                url.contains(".mp4", ignoreCase = true) || url.contains(".m3u8", ignoreCase = true)
        } ?: continue
        val author = obj["author"].asObj()
        val screen = author?.jStr("screen_name").orEmpty().ifBlank { handle.trimStart('@') }
        val text = obj.jStr("text")
        val url = obj.jStr("url").ifBlank {
            val id = obj.jStr("id")
            if (id.isNotBlank()) "https://x.com/$screen/status/$id" else ""
        }
        if (url.isBlank()) continue
        val created = obj.jLong("created_timestamp").let { if (it > 0L) it * 1000L else 0L }
        val likes = obj.jLong("likes")
        val views = obj.jLong("views")
        val duration = video.jLong("duration").toInt().coerceAtLeast(0)
        val thumb = video.jStr("thumbnail_url").ifBlank { video.jStr("url") }
        val item = feedItem(
            pageUrl = url,
            source = "X",
            title = text.take(180).ifBlank { "X video by @$screen" },
            creator = "@$screen",
            durationSec = duration,
            thumbnailUrl = thumb,
            viewCount = views,
            likeCount = likes,
            description = text,
            publishedAt = created,
        ) ?: continue
        out += item
    }
    return FxProfilePage(
        items = out,
        bottomCursor = cursor,
        skippedReposts = skippedReposts,
        skippedTombstones = skippedTombstones,
    )
}

/** Strictly owner-scoped Instagram links (only instagram.com/<username>/reel|p/<code>). */
internal fun parseInstagramOwnerLinks(html: String, username: String, limit: Int = 24): List<FeedItem> {
    if (html.isBlank() || limit <= 0) return emptyList()
    val user = username.trim().trimStart('@')
    if (user.isEmpty()) return emptyList()
    val cleaned = html.replace("&amp;", "&").replace("\\/", "/")
    val decoded = runCatching { java.net.URLDecoder.decode(cleaned, "UTF-8") }.getOrElse { cleaned }
    val regex = Regex(
        """instagram\.com/$user/(reel|tv|p)/([A-Za-z0-9_-]{6,20})""",
        RegexOption.IGNORE_CASE,
    )
    val found = LinkedHashSet<String>()
    for (source in listOf(cleaned, decoded)) {
        regex.findAll(source).forEach {
            found += "https://www.instagram.com/${it.groupValues[1].lowercase()}/${it.groupValues[2]}/"
        }
    }
    return found.take(limit).mapNotNull { url ->
        feedItem(
            pageUrl = url,
            source = "INSTAGRAM",
            title = "Instagram by @$user",
            creator = "@$user",
            durationSec = 0,
        )
    }
}

private val YT_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
