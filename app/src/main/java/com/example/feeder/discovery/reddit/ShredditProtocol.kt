package com.example.feeder.discovery.reddit

import com.example.feeder.discovery.RedditNsfwPolicy
import com.example.feeder.discovery.decodeHtmlEntities
import com.example.feeder.feed.VideoMetadata
import com.example.feeder.storage.FeedItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.Instant
import java.time.OffsetDateTime

/**
 * SINGLE source of truth for every live Reddit (Shreddit) endpoint URL, query
 * parameter, request header/JS option, and HTML/JS selector.
 *
 * Modern Reddit only: always https://www.reddit.com/.
 * Future Reddit markup changes should require editing this one file.
 */
object ShredditProtocol {

    const val ORIGIN = "https://www.reddit.com"
    const val LOGIN_URL = "$ORIGIN/login/"
    const val REGISTER_URL = "$ORIGIN/register/"
    const val LOGIN_PATH = "/login"
    const val REGISTER_PATH = "/register"

    /** Endpoint routes verified/attempted in priority order. */
    const val SEARCH_SVC_SUBREDDIT = "/svc/shreddit/r/%s/search/"
    const val SEARCH_SVC_GLOBAL = "/svc/shreddit/search"
    const val SEARCH_HTML_SUBREDDIT = "/r/%s/search/"
    const val BROWSE_SVC = "/svc/shreddit/community-more-posts/%s/"
    const val BROWSE_HTML_SUBREDDIT = "/r/%s/%s/"

    /** Request header options passed to same-origin fetch inside the WebView. */
    const val FETCH_ACCEPT = "text/html,application/json;q=0.9,*/*;q=0.5"
    const val FETCH_CREDENTIALS = "same-origin"

    /** WebView / CookieManager origin and cookie marker (never persisted). */
    const val COOKIE_URL = "https://www.reddit.com"
    const val SESSION_COOKIE_NAME = "reddit_session"

    val SORT_VALUES = setOf("hot", "new", "top", "rising", "relevance", "comments")
    val TIME_VALUES = setOf("hour", "day", "week", "month", "year", "all")

    // ---- Selectors / markers (all markup assumptions live here) ----

    private val POST_OPEN_REGEX = Regex(
        """<shreddit-post\b([^>]*)>""",
        RegexOption.IGNORE_CASE,
    )
    private val POST_BLOCK_REGEX = Regex(
        """<shreddit-post\b([^>]*)>(.*?)</shreddit-post>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val ATTR_REGEX = Regex(
        """([A-Za-z_:][-A-Za-z0-9_:.]*)\s*=\s*(?:"([^"]*)"|'([^']*)')""",
    )
    private val VIDEO_TAG_REGEX = Regex(
        """<shreddit-(?:player(?:-2)?|video-player)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val PLAYER_SRC_REGEX = Regex(
        """<shreddit-(?:player(?:-2)?|video-player)\b[^>]*\b(?:src|data-src)\s*=\s*["']([^"']+)["']""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val PACKAGED_MEDIA_REGEX = Regex(
        """\bpackaged-media-json\s*=\s*(?:"([^"]*)"|'([^']*)')""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val V_REDDIT_ID_REGEX = Regex(
        """(?:https?:)?//(?:v|preview)\.redd\.it/([A-Za-z0-9]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val V_REDDIT_URL_REGEX = Regex(
        """v\.redd\.it/([A-Za-z0-9]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val EXTERNAL_VIDEO_LINK_REGEX = Regex(
        """^https?://(?:www\.|m\.)?(?:youtube\.com/(?:watch\?v=|shorts/)|youtu\.be/|vimeo\.com/\d+|streamable\.com/[A-Za-z0-9]+|dailymotion\.com/video/[A-Za-z0-9]+|clips\.twitch\.tv/[A-Za-z0-9_-]+|twitch\.tv/videos/\d+)""",
        RegexOption.IGNORE_CASE,
    )
    private val TEXT_BODY_REGEXES = listOf(
        Regex(
            """<div\b[^>]*\bslot\s*=\s*["']text-body["'][^>]*>(.*?)</div>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        ),
        Regex(
            """<shreddit-post-text-body\b[^>]*>(.*?)</shreddit-post-text-body>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        ),
        Regex(
            """<div\b[^>]*\bdata-testid\s*=\s*["']text-body["'][^>]*>(.*?)</div>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        ),
    )
    private val TITLE_SLOT_REGEX = Regex(
        """<(?:a|h1|h2|div)\b[^>]*\b(?:slot\s*=\s*["']title["']|data-testid\s*=\s*["']post-title["'])[^>]*>(.*?)</(?:a|h1|h2|div)>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val FLAIR_INNER_REGEXES = listOf(
        Regex(
            """<shreddit-post-flair\b[^>]*>(.*?)</shreddit-post-flair>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        ),
        Regex(
            """<span\b[^>]*\bclass\s*=\s*["'][^"']*flair[^"']*["'][^>]*>(.*?)</span>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        ),
    )
    private val TAG_STRIP_REGEX = Regex("""<[^>]+>""")
    private val WHITESPACE = Regex("""\s+""")
    private val SCRIPT_STYLE_REGEX = Regex(
        """<(?:script|style)\b[^>]*>.*?</(?:script|style)>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val FACE_PARTIAL_TAG_REGEX = Regex(
        """<faceplate-partial\b[^>]*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val LOAD_AFTER_SLOT_REGEX = Regex(
        """\bslot\s*=\s*["']load-after["']""",
        RegexOption.IGNORE_CASE,
    )
    private val SRC_ATTR_REGEX = Regex(
        """\bsrc\s*=\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )

    /** Legitimate empty-results markup from modern Shreddit (not a wall). */
    private val EMPTY_STATE_MARKERS = listOf(
        "there doesn't seem to be anything here",
        "there doesn’t seem to be anything here",
        "no posts found",
        "no results found",
        "data-testid=\"empty-feed\"",
        "data-testid=\"no-posts\"",
        "shreddit-feed-empty",
        "empty-state",
        "nsfw-empty",
        "data-testid=\"search-no-results\"",
        "we couldn't find any results",
        "no results for",
    )

    /** Markers of bot / CAPTCHA / network-security walls. */
    private val CHALLENGE_MARKERS = listOf(
        "captcha",
        "g-recaptcha",
        "hcaptcha",
        "challenges.cloudflare.com",
        "verify you are human",
        "whoa there, pardner",
        "blocked by network security",
        "you've been blocked",
        "you have been blocked",
        "access denied",
        "please wait for verification",
        "enable javascript and cookies to continue",
        "name=\"solution\"",
        "request blocked",
        "unusual traffic",
    )

    /** Markers that the page is a login/register wall rather than content. */
    private val LOGIN_MARKERS = listOf(
        "login-form",
        "loginform",
        "log in to continue",
        "login to continue",
        "sign in to continue",
        "user-login",
        "data-testid=\"login-form\"",
        "name=\"password\"",
        "id=\"login-username\"",
        "forgot your password",
    )

    private val json = Json { ignoreUnknownKeys = true }

    fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    fun decode(value: String): String =
        runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)

    fun normalizeSort(raw: String): String {
        val lower = raw.trim().lowercase()
        return if (lower in SORT_VALUES) lower else "relevance"
    }

    fun normalizeTimeWindow(raw: String): String {
        val lower = raw.trim().lowercase()
        return if (lower in TIME_VALUES) lower else "year"
    }

    fun normalizeSubreddit(raw: String): String =
        raw.trim().removePrefix("r/").removePrefix("/r/").trim('/').lowercase()

    fun isLoginOrRegisterUrl(url: String): Boolean {
        val path = runCatching { java.net.URI(url).path }.getOrNull().orEmpty().lowercase()
        return path.startsWith(LOGIN_PATH) || path.startsWith(REGISTER_PATH)
    }

    // ---- Route builders (isolated here; verified live on device) ----

    /**
     * Scoped subreddit search routes in priority order:
     *  1. /svc/shreddit/r/{sub}/search/ (partial HTML with <shreddit-post>)
     *  2. /svc/shreddit/search (global partial with subreddit scope params)
     *  3. /r/{sub}/search/ HTML fallback
     * When [subreddit] is empty the global search routes are used.
     */
    fun searchRoutes(
        subreddit: String,
        query: String,
        sort: String,
        timeWindow: String,
        limit: Int,
        afterCursor: String? = null,
    ): List<String> {
        val sub = normalizeSubreddit(subreddit)
        val s = normalizeSort(sort)
        val t = normalizeTimeWindow(timeWindow)
        val q = encode(query)
        val lim = limit.coerceIn(1, 100)
        val after = afterCursor?.takeIf { it.isNotBlank() }?.let { "&after=${encode(it)}" }.orEmpty()
        val routes = ArrayList<String>(3)
        // LIVE-VERIFIED (authenticated WebView): Reddit's /svc/shreddit search
        // routes currently return the full app shell with zero <shreddit-post>
        // elements. The /r/{sub}/search/ HTML route returns server-rendered
        // search result units; canonical post pages carry <shreddit-post>.
        if (sub.isNotEmpty()) {
            routes += "$ORIGIN/r/$sub/search/?q=$q&restrict_sr=on&sort=$s&t=$t&limit=$lim$after"
            routes += "$ORIGIN/svc/shreddit/r/$sub/search/?q=$q&restrict_sr=on&sort=$s&t=$t&limit=$lim$after"
            routes += "$ORIGIN$SEARCH_SVC_GLOBAL?q=$q&subreddit=$sub&restrict_sr=on&sort=$s&t=$t&limit=$lim$after"
        } else {
            routes += "$ORIGIN/search/?q=$q&sort=$s&t=$t&limit=$lim$after"
            routes += "$ORIGIN$SEARCH_SVC_GLOBAL?q=$q&sort=$s&t=$t&limit=$lim$after"
        }
        return routes
    }

    /**
     * Browse routes:
     *  1. /svc/shreddit/community-more-posts/{sort}/ partial
     *  2. /r/{sub}/{sort}/ HTML fallback
     */
    fun browseRoutes(
        subreddit: String,
        sort: String,
        limit: Int,
        afterCursor: String? = null,
    ): List<String> {
        val sub = normalizeSubreddit(subreddit)
        val s = if (normalizeSort(sort) in setOf("hot", "new", "top", "rising")) {
            normalizeSort(sort)
        } else {
            "hot"
        }
        val lim = limit.coerceIn(1, 100)
        val after = afterCursor?.takeIf { it.isNotBlank() }?.let { "&after=${encode(it)}" }.orEmpty()
        // LIVE-VERIFIED (authenticated WebView): the partial route requires
        // `name={subreddit}&t=DAY` (not `subreddit=`); after-cursor comes from
        // faceplate-partial[slot="load-after"] src.
        return listOf(
            "$ORIGIN/svc/shreddit/community-more-posts/$s/?name=${encode(sub)}&t=DAY&limit=$lim$after",
            "$ORIGIN/r/$sub/$s/?limit=$lim$after",
        )
    }

    // ---- Detection ----

    fun hasPostTags(html: String): Boolean = POST_OPEN_REGEX.containsMatchIn(html)

    fun hasValidEmptyState(html: String): Boolean {
        val lower = html.lowercase()
        return EMPTY_STATE_MARKERS.any { lower.contains(it) }
    }

    fun hasChallengeMarker(html: String): Boolean {
        val lower = html.lowercase()
        return CHALLENGE_MARKERS.any { lower.contains(it) }
    }

    fun hasLoginMarker(html: String): Boolean {
        val lower = html.lowercase()
        return LOGIN_MARKERS.any { lower.contains(it) }
    }

    /**
     * Typed response classifier. HTTP 200 with zero posts is NEVER silently an
     * empty success unless the page carries a legitimate empty-state marker.
     */
    fun classifyResponse(
        status: Int,
        finalUrl: String,
        body: String,
        postTagCount: Int,
    ): RedditFetchOutcome? {
        if (status == 429) return RedditFetchOutcome.THROTTLED
        if (status == 401) return RedditFetchOutcome.EXPIRED
        if (status == 403) {
            return if (hasChallengeMarker(body)) {
                RedditFetchOutcome.CHALLENGED
            } else {
                RedditFetchOutcome.EXPIRED
            }
        }
        if (status !in 200..299) return RedditFetchOutcome.ERROR
        if (isLoginOrRegisterUrl(finalUrl)) return RedditFetchOutcome.EXPIRED
        if (postTagCount > 0) return null
        if (hasChallengeMarker(body)) return RedditFetchOutcome.CHALLENGED
        if (hasLoginMarker(body)) return RedditFetchOutcome.EXPIRED
        if (hasValidEmptyState(body)) return RedditFetchOutcome.EMPTY
        // HTTP 200 with no <shreddit-post> and no genuine empty-state marker
        // is treated as a wall/challenge, never as "0 results".
        return RedditFetchOutcome.CHALLENGED
    }

    // ---- Pure Kotlin <shreddit-post> parser ----

    data class ShredditParseResult(
        val items: List<FeedItem> = emptyList(),
        val afterCursor: String? = null,
        val totalPostTags: Int = 0,
        val videoPostCount: Int = 0,
        val nonVideoSkipped: Int = 0,
        val nsfwSkipped: Int = 0,
    )

    private fun parseAttrs(raw: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (match in ATTR_REGEX.findAll(raw)) {
            val name = match.groupValues[1].lowercase()
            val value = match.groupValues[2].ifEmpty { match.groupValues[3] }
            if (name.isNotEmpty()) out[name] = decodeHtmlEntities(value)
        }
        return out
    }

    private fun stripTags(raw: String): String =
        decodeHtmlEntities(
            raw.replace(SCRIPT_STYLE_REGEX, " ")
                .replace(TAG_STRIP_REGEX, " "),
        )
            .replace(WHITESPACE, " ")
            .trim()

    private fun parseTimestampMs(raw: String): Long {
        val text = raw.trim()
        if (text.isEmpty()) return 0L
        text.toDoubleOrNull()?.let { value ->
            if (!value.isFinite() || value <= 0.0) return 0L
            return if (value > 10_000_000_000.0) value.toLong() else (value * 1000.0).toLong()
        }
        runCatching { return Instant.parse(text).toEpochMilli() }
        runCatching { return OffsetDateTime.parse(text).toInstant().toEpochMilli() }
        // Trim trailing timezone forms not handled above and retry once.
        val trimmedZ = text.replace("Z", "+00:00")
        runCatching { return OffsetDateTime.parse(trimmedZ).toInstant().toEpochMilli() }
        return 0L
    }

    private fun parseCount(raw: String?): Long {
        val clean = raw?.trim()?.lowercase().orEmpty()
        if (clean.isEmpty()) return 0L
        clean.replace(",", "").toLongOrNull()?.let { return it.coerceAtLeast(0L) }
        val match = Regex("""(\d+(?:\.\d+)?)\s*([kmb])?""").find(clean) ?: return 0L
        val base = match.groupValues[1].toDoubleOrNull() ?: return 0L
        val mult = when (match.groupValues[2]) {
            "k" -> 1_000.0
            "m" -> 1_000_000.0
            "b" -> 1_000_000_000.0
            else -> 1.0
        }
        return (base * mult).toLong().coerceAtLeast(0L)
    }

    private fun isTruthyFlag(attrs: Map<String, String>, rawAttrs: String, names: List<String>): Boolean {
        for (name in names) {
            val value = attrs[name]
            if (value != null) {
                val lower = value.trim().lowercase()
                return lower.isEmpty() || lower !in setOf("false", "0", "no", "off")
            }
            val presence = Regex(
                """(?:^|\s)${Regex.escape(name)}(?:\s*=|\s|$)""",
                RegexOption.IGNORE_CASE,
            )
            if (presence.containsMatchIn(" $rawAttrs ")) {
                // Ensure a present attribute isn't explicitly false.
                if (!Regex(
                        """\b${Regex.escape(name)}\s*=\s*["']?(?:false|0|no|off)["']?""",
                        RegexOption.IGNORE_CASE,
                    ).containsMatchIn(rawAttrs)
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun decodeMediaJson(raw: String): Pair<String, Int> {
        if (raw.isBlank()) return "" to 0
        val decoded = decodeHtmlEntities(raw).replace("\\u0026", "&").replace("\\/", "/")
        var bestUrl = ""
        var duration = 0
        // Prefer manifest/mp4 URLs; HLS is handled separately via v.redd.it id.
        runCatching {
            val root = json.parseToJsonElement(decoded)
            fun walk(element: JsonElement, depth: Int) {
                if (depth > 24) return
                when (element) {
                    is JsonObject -> {
                        val url = (element["url"] as? JsonPrimitive)?.content
                        if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                            if (bestUrl.isEmpty() || url.contains(".m3u8") || url.contains(".mp4")) {
                                bestUrl = url
                            }
                        }
                        val dur = (element["duration"] as? JsonPrimitive)?.content?.toDoubleOrNull()
                        if (dur != null && dur > 0) {
                            duration = maxOf(duration, dur.toInt())
                        }
                        for (value in element.values) walk(value, depth + 1)
                    }
                    is JsonArray -> for (child in element) walk(child, depth + 1)
                    else -> Unit
                }
            }
            walk(root, 0)
        }
        if (bestUrl.isEmpty()) {
            Regex(""""url"\s*:\s*"(https?://[^"]+)"""").find(decoded)?.groupValues?.getOrNull(1)?.let {
                bestUrl = it
            }
        }
        if (duration <= 0) {
            Regex(""""duration"\s*:\s*([0-9]+(?:\.[0-9]+)?)""").find(decoded)
                ?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let {
                    duration = it.toInt()
                }
        }
        return bestUrl to duration
    }

    private fun extractStreamUrl(
        inner: String,
        attrs: Map<String, String>,
        contentHref: String,
        packagedRaw: String,
    ): String {
        val packagedUrl = decodeMediaJson(packagedRaw).first
        val playerSrc = PLAYER_SRC_REGEX.find(inner)?.groupValues?.getOrNull(1)
            ?.let { decodeHtmlEntities(it).replace("\\u0026", "&") }
            .orEmpty()
        val allText = listOf(
            inner,
            contentHref,
            attrs["content-href"].orEmpty(),
            attrs["url"].orEmpty(),
            packagedRaw,
            playerSrc,
        ).joinToString("\n")
        val vId = V_REDDIT_ID_REGEX.find(allText)?.groupValues?.getOrNull(1)
            ?: V_REDDIT_URL_REGEX.find(allText)?.groupValues?.getOrNull(1)
        // Prefer HLS playlist when we know the v.redd.it id: Reddit's HLS
        // manifest carries both video and audio tracks.
        if (!vId.isNullOrBlank()) return "https://v.redd.it/$vId/HLSPlaylist.m3u8"
        val direct = listOf(playerSrc, packagedUrl).firstOrNull { it.startsWith("http") }
        if (!direct.isNullOrBlank()) return direct
        // Relative player src on Shreddit.
        if (playerSrc.startsWith("/")) return ORIGIN + playerSrc
        return ""
    }

    fun extractAfterCursor(html: String): String? {
        for (tag in FACE_PARTIAL_TAG_REGEX.findAll(html)) {
            val raw = tag.value
            if (!LOAD_AFTER_SLOT_REGEX.containsMatchIn(raw)) continue
            val src = SRC_ATTR_REGEX.find(raw)?.groupValues?.getOrNull(1)
                ?.let { decodeHtmlEntities(it).replace("\\u0026", "&") }
                ?: continue
            Regex("""[?&]after=([^&"'\s]+)""").find(src)?.groupValues?.getOrNull(1)?.let {
                val decoded = decode(it)
                if (decoded.isNotBlank()) return decoded
            }
        }
        return null
    }

    data class ShredditSearchHit(
        val postId: String,
        val subreddit: String,
        val pageUrl: String,
        val title: String,
        val author: String = "",
        val nsfw: Boolean = false,
        val postType: String = "",
        val contentUrl: String = "",
        val isVideoHint: Boolean = false,
        val isNonVideoHint: Boolean = false,
        val score: Long = 0L,
    )

    private val EXTERNAL_VIDEO_ANYWHERE_REGEX = Regex(
        """(?:youtube\.com/(?:watch\?v=|shorts/)|youtu\.be/|vimeo\.com/\d+|streamable\.com/[A-Za-z0-9]+|dailymotion\.com/video/[A-Za-z0-9]+|clips\.twitch\.tv/[A-Za-z0-9_-]+|twitch\.tv/videos/\d+)""",
        RegexOption.IGNORE_CASE,
    )
    private val IMAGE_URL_REGEX = Regex(
        """(?:^|/|\.)(?:i\.redd\.it|preview\.redd\.it|i\.imgur\.com|imgur\.com)/(?:[^"'\s<>]*\.(?:jpe?g|png|gif|webp|bmp)|[A-Za-z0-9]+)|\.(?:jpe?g|png|gif|webp|bmp)(?:\?|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val SELF_POST_TYPES = setOf("self", "text")
    private val IMAGE_POST_TYPES = setOf("image", "gallery")

    private fun jsonString(obj: JsonObject?, key: String): String {
        val v = obj?.get(key) as? JsonPrimitive ?: return ""
        return v.contentOrNull.orEmpty().trim()
    }

    private fun jsonBool(obj: JsonObject?, key: String): Boolean {
        val v = obj?.get(key) as? JsonPrimitive ?: return false
        return v.booleanOrNull == true || v.contentOrNull.equals("true", ignoreCase = true)
    }

    private fun jsonFirst(obj: JsonObject?, vararg keys: String): String {
        for (key in keys) {
            val value = jsonString(obj, key)
            if (value.isNotEmpty()) return value
        }
        return ""
    }

    /**
     * Parses the live authenticated `/r/{sub}/search/` HTML page. Reddit's
     * search SDUI renders results as `data-testid="search-post-unit"` blocks
     * carrying a `search-telemetry-tracker` JSON context (post id/title/nsfw,
     * author profile, subreddit) plus a `post-title` permalink. Canonical post
     * pages fetched afterwards provide the rich `<shreddit-post>` metadata.
     */
    fun parseSearchPage(
        html: String,
        subredditHint: String = "",
        limit: Int = 20,
    ): List<ShredditSearchHit> {
        if (html.isBlank() || limit <= 0) return emptyList()
        val marker = "data-testid=\"search-post-unit\""
        val positions = Regex(Regex.escape(marker)).findAll(html).map { it.range.first }.toList()
        if (positions.isEmpty()) return emptyList()
        val out = ArrayList<ShredditSearchHit>()
        val seen = HashSet<String>()
        for ((idx, start) in positions.withIndex()) {
            if (out.size >= limit) break
            val end = positions.getOrNull(idx + 1) ?: minOf(html.length, start + 12_000)
            val slice = html.substring(start, end)
            val ctxRaw = Regex("""data-faceplate-tracking-context="([^"]+)"""").find(slice)
                ?.groupValues?.getOrNull(1) ?: ""
            val ctxDecoded = decodeHtmlEntities(ctxRaw)
            val root = runCatching { json.parseToJsonElement(ctxDecoded).jsonObject }.getOrNull()
            val postObj = root?.get("post")?.let { runCatching { it.jsonObject }.getOrNull() }
            val profileObj = root?.get("profile")?.let { runCatching { it.jsonObject }.getOrNull() }
            val subObj = root?.get("subreddit")?.let { runCatching { it.jsonObject }.getOrNull() }
            val postId = jsonString(postObj, "id").removePrefix("t3_").trim()
            val href = Regex("""<a\b[^>]*data-testid="post-title"[^>]*href="([^"]+)"""")
                .find(slice)?.groupValues?.getOrNull(1)
                ?.let { decodeHtmlEntities(it) }
                ?: Regex("""href="(/r/[A-Za-z0-9_]+/comments/[a-z0-9]+/[^"]*)"""")
                    .find(slice)?.groupValues?.getOrNull(1)
                    ?.let { decodeHtmlEntities(it) }
                ?: ""
            val path = href.substringBefore('?').substringBefore('#').trim()
            val idFromHref = Regex("""/comments/([a-z0-9]+)""", RegexOption.IGNORE_CASE)
                .find(path)?.groupValues?.getOrNull(1)?.lowercase().orEmpty()
            val id = postId.ifBlank { idFromHref }
            if (id.isEmpty()) continue
            val subFromPath = Regex("""/r/([A-Za-z0-9_]+)/comments/""")
                .find(path)?.groupValues?.getOrNull(1).orEmpty()
            val sub = subFromPath
                .ifBlank { jsonString(subObj, "name") }
                .ifBlank { subredditHint }
            val pagePath = if (path.startsWith("/r/")) {
                path
            } else if (sub.isNotEmpty()) {
                "/r/$sub/comments/$id/"
            } else {
                ""
            }
            if (pagePath.isEmpty()) continue
            if (!seen.add(id.lowercase())) continue
            val title = decodeHtmlEntities(jsonString(postObj, "title"))
                .ifBlank {
                    Regex("""data-testid="post-title"[^>]*aria-label="([^"]*)"""")
                        .find(slice)?.groupValues?.getOrNull(1)
                        ?.let { decodeHtmlEntities(it) }.orEmpty()
                }
                .ifBlank { "(Reddit video)" }
            val nsfw = jsonBool(postObj, "nsfw") ||
                RedditNsfwPolicy.isKnownNsfwSubreddit(sub) ||
                RedditNsfwPolicy.isNsfwFlair(title.take(120))
            val postType = jsonFirst(postObj, "type", "post_type", "postType", "post_hint")
                .lowercase()
            val postHint = jsonFirst(postObj, "post_hint", "postHint").lowercase()
            val contentUrl = jsonFirst(
                postObj,
                "url",
                "url_overridden_by_dest",
                "content_url",
                "contentUrl",
                "media_url",
            )
            val selfText = jsonFirst(postObj, "selftext", "self_text")
            val isVideoFlag = jsonBool(postObj, "is_video") ||
                jsonBool(postObj, "isVideo") ||
                jsonBool(postObj, "is_reddit_video")
            val isGalleryFlag = jsonBool(postObj, "is_gallery") ||
                jsonBool(postObj, "isGallery") ||
                (postObj?.containsKey("gallery_data") == true) ||
                (postObj?.containsKey("galleryData") == true)
            val mediaBlob = listOf("media", "secure_media", "reddit_video", "preview")
                .mapNotNull { key -> postObj?.get(key)?.toString() }
                .joinToString(" ")
            val lowerSlice = slice.lowercase()
            val lowerUrl = contentUrl.lowercase()
            val sliceHasVideo = lowerSlice.contains("v.redd.it/") ||
                lowerSlice.contains("<shreddit-player") ||
                lowerSlice.contains("data-testid=\"video-player") ||
                lowerSlice.contains("post-type=\"video\"") ||
                lowerSlice.contains("data-is-video=\"true\"")
            val urlIsVideo = lowerUrl.contains("v.redd.it/") ||
                mediaBlob.contains("reddit_video", ignoreCase = true) ||
                isVideoFlag ||
                postType == "video" ||
                postHint.contains("video") ||
                sliceHasVideo
            val externalVideo = EXTERNAL_VIDEO_ANYWHERE_REGEX.containsMatchIn(contentUrl) ||
                EXTERNAL_VIDEO_ANYWHERE_REGEX.containsMatchIn(slice)
            val imageUrl = contentUrl.isNotEmpty() && IMAGE_URL_REGEX.containsMatchIn(contentUrl)
            val hostedVideo = urlIsVideo && !externalVideo
            // Search result slices contain thumbnail preview images for video
            // posts too, so never classify from image tags inside the slice;
            // only explicit post metadata/content URL may mark an image post.
            val imagePost = !hostedVideo && !externalVideo &&
                (postType in IMAGE_POST_TYPES || isGalleryFlag || imageUrl)
            val selfPost = !hostedVideo && !externalVideo && !imagePost &&
                (postType in SELF_POST_TYPES || selfText.isNotBlank())
            val explicitNonVideoType = postType in SELF_POST_TYPES || postType in IMAGE_POST_TYPES
            val videoHint = hostedVideo || externalVideo
            val nonVideoHint = !videoHint && (
                imagePost || selfPost || isGalleryFlag || explicitNonVideoType
                )
            val score = parseCount(jsonFirst(postObj, "score", "ups"))
            out += ShredditSearchHit(
                postId = id,
                subreddit = sub,
                pageUrl = "$ORIGIN$pagePath",
                title = title.take(180),
                author = jsonString(profileObj, "name"),
                nsfw = nsfw,
                postType = postType,
                contentUrl = contentUrl,
                isVideoHint = videoHint,
                isNonVideoHint = nonVideoHint,
                score = score,
            )
        }
        return out
    }

    /**
     * Parses `<shreddit-post>` elements from Shreddit HTML (partial or full page).
     * Non-video posts (text, image, gallery, link-only) are filtered out BEFORE
     * quota counting. NSFW posts are dropped when [allowNsfw] is false.
     */
    fun parsePosts(
        html: String,
        subredditHint: String = "",
        allowNsfw: Boolean = false,
        limit: Int = 50,
    ): ShredditParseResult {
        if (html.isBlank()) return ShredditParseResult(afterCursor = null)
        val openTags = POST_OPEN_REGEX.findAll(html).toList()
        val blocks = ArrayList<Pair<String, String>>()
        val closed = POST_BLOCK_REGEX.findAll(html).toList()
        if (closed.isNotEmpty()) {
            for (match in closed) {
                blocks += match.groupValues[1] to match.groupValues[2]
            }
        } else {
            // Tolerate unclosed/malformed fragments: slice between opening tags.
            for ((index, open) in openTags.withIndex()) {
                val start = open.range.last + 1
                val end = openTags.getOrNull(index + 1)?.range?.first ?: html.length
                if (end > start) blocks += open.groupValues[1] to html.substring(start, end)
            }
        }
        val out = ArrayList<FeedItem>()
        var videoPosts = 0
        var nonVideoSkipped = 0
        var nsfwSkipped = 0
        for ((rawAttrs, inner) in blocks) {
            if (out.size >= limit.coerceAtLeast(1)) break
            val attrs = parseAttrs(rawAttrs)
            val postType = attrs["post-type"]?.trim()?.lowercase()
                ?: attrs["type"]?.trim()?.lowercase().orEmpty()
            val packagedRaw = PACKAGED_MEDIA_REGEX.find(rawAttrs)?.groupValues
                ?.let { it[1].ifEmpty { it[2] } }
                ?: PACKAGED_MEDIA_REGEX.find(inner)?.groupValues?.let { it[1].ifEmpty { it[2] } }
                ?: ""
            val contentHref = attrs["content-href"].orEmpty()
            val rawHref = contentHref.trim()
            val rawAttrUrl = attrs["url"]?.trim().orEmpty()
            val externalVideoLink = EXTERNAL_VIDEO_LINK_REGEX.containsMatchIn(rawHref) ||
                EXTERNAL_VIDEO_LINK_REGEX.containsMatchIn(rawAttrUrl)
            val hasVideoMarkup = postType == "video" ||
                VIDEO_TAG_REGEX.containsMatchIn(inner) ||
                packagedRaw.isNotBlank() ||
                V_REDDIT_URL_REGEX.containsMatchIn(inner) ||
                V_REDDIT_URL_REGEX.containsMatchIn(rawHref) ||
                V_REDDIT_URL_REGEX.containsMatchIn(rawAttrUrl) ||
                externalVideoLink
            if (!hasVideoMarkup) {
                nonVideoSkipped++
                continue
            }
            videoPosts++
            val permalink = attrs["permalink"]?.trim().orEmpty()
            val contentHrefClean = contentHref.trim()
            val idFromAttr = attrs["id"]?.trim()?.removePrefix("t3_").orEmpty()
            val idFromFullname = attrs["data-fullname"]?.trim()?.removePrefix("t3_").orEmpty()
            val idFromUrl = Regex("""/comments/([a-z0-9]{4,12})""", RegexOption.IGNORE_CASE)
                .find(permalink.ifBlank { contentHrefClean })
                ?.groupValues?.getOrNull(1)
                ?.lowercase()
                .orEmpty()
            val postId = idFromAttr.ifBlank { idFromFullname }.ifBlank { idFromUrl }
            val subFromAttr = attrs["subreddit-prefixed-name"]?.trim()?.removePrefix("r/").orEmpty()
            val subFromPermalink = Regex("""/r/([A-Za-z0-9_]+)/comments/""")
                .find(permalink.ifBlank { contentHrefClean })
                ?.groupValues?.getOrNull(1).orEmpty()
            val sub = subFromAttr.ifBlank { subFromPermalink }.ifBlank { normalizeSubreddit(subredditHint) }
            val pageUrl = when {
                permalink.startsWith("http") -> permalink
                permalink.startsWith("/") -> "$ORIGIN$permalink"
                contentHrefClean.startsWith("https://www.reddit.com/r/") &&
                    contentHrefClean.contains("/comments/") -> contentHrefClean
                sub.isNotEmpty() && postId.isNotEmpty() ->
                    "$ORIGIN/r/$sub/comments/$postId/"
                else -> ""
            }
            if (pageUrl.isEmpty()) continue
            val normalizedPageUrl = if (pageUrl.contains("/comments/")) {
                pageUrl.substringBefore('?')
            } else {
                pageUrl
            }
            val titleRaw = attrs["post-title"]
                ?: TITLE_SLOT_REGEX.find(inner)?.groupValues?.getOrNull(1)?.let(::stripTags)
                ?: ""
            val title = VideoMetadata.cleanDescription(titleRaw, 180)
                .ifBlank { "(Reddit video)" }
            if (title == "[removed]" || title == "[deleted]") continue
            val authorRaw = attrs["author"]?.trim()?.removePrefix("u/").orEmpty()
            val author = authorRaw.ifBlank { "unknown" }
            val body = attrs["selftext"]
                ?: TEXT_BODY_REGEXES.firstNotNullOfOrNull { regex ->
                    regex.find(inner)?.groupValues?.getOrNull(1)?.let(::stripTags)
                }
                ?: ""
            val description = VideoMetadata.cleanDescription(body)
            val flair = attrs["link-flair-text"]
                ?: attrs["flair-text"]
                ?: attrs["post-flair-text"]
                ?: FLAIR_INNER_REGEXES.firstNotNullOfOrNull { regex ->
                    regex.find(inner)?.groupValues?.getOrNull(1)?.let(::stripTags)
                }
                ?: ""
            val cleanFlair = flair.trim().take(40).takeUnless {
                it.equals("none", ignoreCase = true) || it.equals("null", ignoreCase = true)
            }.orEmpty()
            val categories = if (cleanFlair.isNotBlank()) listOf(cleanFlair) else emptyList()
            val score = parseCount(attrs["score"] ?: attrs["ups"])
            val commentCount = parseCount(attrs["comment-count"] ?: attrs["num-comments"])
            val createdMs = parseTimestampMs(
                attrs["created-timestamp"]
                    ?: attrs["created-utc"]
                    ?: attrs["created"]
                    ?: "",
            )
            val nsfwFlag = isTruthyFlag(
                attrs,
                rawAttrs,
                listOf("nsfw", "over18", "over-18", "is-nsfw"),
            )
            val isNsfw = nsfwFlag ||
                RedditNsfwPolicy.isKnownNsfwSubreddit(sub) ||
                RedditNsfwPolicy.isNsfwFlair(cleanFlair) ||
                RedditNsfwPolicy.isNsfwFlair(title.take(120))
            if (isNsfw && !allowNsfw) {
                nsfwSkipped++
                continue
            }
            val mediaUrl = extractStreamUrl(inner, attrs, contentHrefClean, packagedRaw)
            val duration = decodeMediaJson(packagedRaw).second.let { parsedDuration ->
                if (parsedDuration > 0) parsedDuration else parseCount(
                    attrs["video-duration"] ?: attrs["duration"],
                ).toInt()
            }
            val poster = attrs["poster"]?.trim().orEmpty().ifBlank {
                Regex("""<faceplate-img\b[^>]*\bsrc\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                    .find(inner)?.groupValues?.getOrNull(1)
                    ?.let { decodeHtmlEntities(it) }
                    .orEmpty()
            }.ifBlank {
                attrs["thumbnail"]?.trim().orEmpty()
            }.takeIf { it.startsWith("http") }
                ?: attrs["thumbnail"]?.trim().orEmpty().takeIf { it.startsWith("http") }.orEmpty()
            val item = FeedItem(
                id = 0L,
                pageUrl = normalizedPageUrl,
                source = "REDDIT",
                title = title,
                creator = "u/$author",
                durationSec = duration.coerceAtLeast(0),
                thumbnailUrl = poster,
                likeCount = score.coerceAtLeast(0L),
                commentCount = commentCount.coerceAtLeast(0L),
                description = description,
                publishedAt = createdMs.coerceAtLeast(0L),
                isNsfw = isNsfw,
                categories = categories,
                mediaUrl = mediaUrl,
            )
            out += item
        }
        return ShredditParseResult(
            items = out,
            afterCursor = extractAfterCursor(html),
            totalPostTags = openTags.size,
            videoPostCount = videoPosts,
            nonVideoSkipped = nonVideoSkipped,
            nsfwSkipped = nsfwSkipped,
        )
    }
}
