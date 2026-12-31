package com.example.feeder.discovery.instagram

import com.example.feeder.storage.FeedItem
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** Captured Instagram session cookies, safe to persist encrypted only. */
@Serializable
data class InstagramCookieJar(
    val essential: Map<String, String> = emptyMap(),
    val domainCookies: Map<String, Map<String, String>> = emptyMap(),
)

/**
 * Pure cookie/auth/response policy for the opt-in Instagram session.
 * No Android APIs so it is fully unit-testable on the JVM.
 */
object InstagramCookiePolicy {
    val ESSENTIAL_NAMES: List<String> = listOf("sessionid", "ds_user_id", "csrftoken")
    val DOMAINS: List<String> = listOf(".instagram.com", "www.instagram.com", "i.instagram.com")
    const val APP_ID = "936619743392459"

    private val json = Json { ignoreUnknownKeys = true }
    private val SCRIPT_JSON_REGEX = Regex(
        """<script\b[^>]*type\s*=\s*["']application/json["'][^>]*>(.*?)</script>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val CODE_REGEX = Regex("""^[A-Za-z0-9_-]{5,64}$""")
    private val HTML_ENTITIES = Regex("""&(?:quot|#34|amp|lt|gt);""")

    fun parseCookieHeader(raw: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        if (raw.isBlank()) return out
        for (part in raw.split(';')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val name = part.substring(0, eq).trim()
            val value = part.substring(eq + 1).trim().removeSurrounding("\"")
            if (name.isNotEmpty() && value.isNotEmpty()) out[name] = value
        }
        return out
    }

    fun buildJar(domainHeaders: Map<String, String>): InstagramCookieJar {
        val parsed = LinkedHashMap<String, Map<String, String>>()
        for ((rawDomain, header) in domainHeaders) {
            val domain = rawDomain.trim().lowercase()
            val cookies = parseCookieHeader(header)
            if (domain.isEmpty() || cookies.isEmpty()) continue
            parsed[domain] = cookies
        }
        val essential = LinkedHashMap<String, String>()
        val preferred = DOMAINS + parsed.keys.filterNot { it in DOMAINS }
        for (name in ESSENTIAL_NAMES) {
            for (domain in preferred) {
                val value = parsed[domain]?.get(name).orEmpty()
                if (value.isNotBlank()) {
                    essential[name] = value
                    break
                }
            }
        }
        return InstagramCookieJar(essential = essential, domainCookies = parsed)
    }

    fun isComplete(jar: InstagramCookieJar): Boolean =
        !jar.essential["sessionid"].isNullOrBlank() &&
            !jar.essential["ds_user_id"].isNullOrBlank()

    fun csrfToken(jar: InstagramCookieJar): String = jar.essential["csrftoken"].orEmpty()

    /** Builds the Cookie header from the captured jar for one request host. */
    fun cookieHeader(jar: InstagramCookieJar, host: String): String {
        val merged = LinkedHashMap<String, String>()
        jar.domainCookies[".instagram.com"]?.let { merged.putAll(it) }
        jar.domainCookies[host.lowercase()]?.let { merged.putAll(it) }
        merged.putAll(jar.essential)
        return merged.entries
            .filter { it.value.isNotBlank() }
            .joinToString("; ") { "${it.key}=${it.value}" }
    }

    /** Redacted cookie summary for logs (names only, never values). */
    fun redactedNames(jar: InstagramCookieJar): String {
        val names = LinkedHashSet<String>()
        names += jar.essential.keys
        jar.domainCookies.values.forEach { names += it.keys }
        return names.filter { it.isNotBlank() }.sorted().joinToString(",")
    }

    /**
     * yt-dlp Netscape cookie file with LF line endings (`\n`). Callers must
     * write it to a private per-invocation file in cacheDir and delete it
     * immediately after the extractor exits.
     */
    fun netscapeCookieFile(jar: InstagramCookieJar, expiresEpochSec: Long = 0L): String {
        val lines = ArrayList<String>()
        lines += "# Netscape HTTP Cookie File"
        fun field(value: String): String =
            value.replace("\t", "").replace("\r", "").replace("\n", "").trim()
        fun emit(domain: String, cookies: Map<String, String>) {
            val includeSubdomains = if (domain.startsWith(".")) "TRUE" else "FALSE"
            for ((name, value) in cookies) {
                if (name.isBlank() || value.isBlank()) continue
                lines += listOf(
                    field(domain),
                    includeSubdomains,
                    "/",
                    "TRUE",
                    expiresEpochSec.coerceAtLeast(0L).toString(),
                    field(name),
                    field(value),
                ).joinToString("\t")
            }
        }
        val dot = LinkedHashMap<String, String>()
        jar.domainCookies[".instagram.com"]?.let { dot.putAll(it) }
        dot.putAll(jar.essential)
        if (dot.isNotEmpty()) emit(".instagram.com", dot)
        for (domain in DOMAINS.drop(1)) {
            val cookies = jar.domainCookies[domain] ?: continue
            if (cookies.isNotEmpty()) emit(domain, cookies)
        }
        return lines.joinToString("\n", postfix = "\n")
    }

    /**
     * Explicit auth failure detector only. A single 401/403 is NOT fatal here:
     * the WebView source counts repeated 401/403 responses before expiring the
     * session, and 429 is a throttle (cooldown), never a login failure.
     */
    fun explicitAuthFailureReason(
        @Suppress("UNUSED_PARAMETER") status: Int,
        finalUrl: String,
        body: String,
    ): String? {
        val lowerUrl = finalUrl.lowercase()
        if (lowerUrl.contains("/accounts/login")) return "LOGIN_REDIRECT"
        if (lowerUrl.contains("/challenge")) return "CHALLENGE_REDIRECT"
        val lowerBody = body.lowercase()
        if (lowerBody.contains("login_required") ||
            lowerBody.contains("\"require_login\":true") ||
            lowerBody.contains("\"require_login\": true") ||
            lowerBody.contains("challenge_required") ||
            lowerBody.contains("/challenge/") ||
            lowerBody.contains("checkpoint_required")
        ) {
            return "LOGIN_REQUIRED"
        }
        return null
    }

    /** 401/403 are auth signals only when repeated on same-origin WebView fetch. */
    fun isRepeatedAuthFailureStatus(status: Int): Boolean = status == 401 || status == 403

    fun isLoginOrChallengeUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("/accounts/login") || lower.contains("/challenge")
    }

    fun isSameOriginInstagramUrl(url: String): Boolean =
        url.startsWith("https://www.instagram.com/") || url == "https://www.instagram.com"

    fun shouldFetch(state: InstagramSessionState): Boolean =
        state == InstagramSessionState.CONNECTED

    /**
     * Parses a same-origin www.instagram.com web search payload (e.g.
     * /api/v1/fbsearch/web/top_serp/) into Reels/video items, preferring the
     * direct MP4 from video_versions when present.
     */
    fun parseWebSearchItems(raw: String, query: String, limit: Int): List<FeedItem> =
        parseItemsFromPayload(raw, query, limit)

    /**
     * Safe structural summary for request bodies (never logs values): JSON
     * object keys, form-urlencoded parameter names, or a bounded type tag.
     */
    fun describeRequestBodyForLog(raw: String, maxNames: Int = 20): String {
        if (raw.isBlank()) return "empty"
        var trimmed = raw.trim()
        var unwrapped = 0
        while (unwrapped < 2) {
            val parsed = runCatching { json.parseToJsonElement(trimmed) }.getOrNull()
            if (parsed is JsonPrimitive && parsed.isString) {
                val inner = parsed.content.trim()
                if (inner.isNotEmpty() && inner != trimmed) {
                    trimmed = inner
                    unwrapped++
                    continue
                }
            }
            break
        }
        val prefix = if (unwrapped > 0) "string$unwrapped+" else ""
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[") &&
            trimmed.contains('=') && trimmed.contains('&')
        ) {
            val names = trimmed.split('&').map { it.substringBefore('=') }.take(maxNames)
            return "${prefix}form[" + names.joinToString(",") + "]"
        }
        val parsed = runCatching { json.parseToJsonElement(trimmed) }.getOrNull()
        return when {
            parsed is JsonObject -> "${prefix}json[" + parsed.keys.take(maxNames).joinToString(",") + "]"
            parsed is JsonArray -> "${prefix}json-array(${parsed.size})"
            parsed != null -> "${prefix}json-scalar(len=${trimmed.length})"
            else -> "${prefix}text(len=${trimmed.length},first=${trimmed.take(1)})"
        }
    }

    /** Top-level JSON key summary for sanitized diagnostics (never logs values). */
    fun topLevelJsonKeys(raw: String, maxKeys: Int = 12): String {
        if (raw.isBlank()) return "empty"
        val root = runCatching { json.parseToJsonElement(raw) }.getOrNull()
        return when (root) {
            is JsonObject -> root.keys.take(maxKeys.coerceAtLeast(1)).joinToString(",")
                .ifBlank { "none" }
            is JsonArray -> "array(${root.size})"
            null -> "non-json"
            else -> "scalar"
        }
    }

    /**
     * True when the primary fbsearch/web/top_serp endpoint failed or returned
     * an unexpected shape, so the real search page should be opened to observe
     * and wire the endpoint Instagram's own frontend calls.
     */
    fun needsSearchPageFallback(status: Int, raw: String): Boolean {
        if (status !in 200..299) return true
        val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: return true
        val statusText = (root["status"] as? JsonPrimitive)?.contentOrNull
            ?.trim()?.lowercase().orEmpty()
        if (statusText == "fail") return true
        return root.keys.none { it in WEB_SEARCH_KEYS }
    }

    /** Redacts sensitive query values and truncates before any logging. */
    fun sanitizeUrlForLog(url: String, maxLen: Int = 260): String {
        if (url.isBlank()) return "-"
        val cleaned = url.trim().substringBefore('#')
        val base = cleaned.substringBefore('?')
        val query = cleaned.substringAfter('?', "")
        if (query.isBlank()) return base.take(maxLen)
        val safeQuery = query.split('&').joinToString("&") { part ->
            val key = part.substringBefore('=')
            val lower = key.lowercase()
            if (SENSITIVE_QUERY_KEYS.any { lower.contains(it) }) "$key=REDACTED" else part
        }
        return "$base?$safeQuery".take(maxLen)
    }

    private val WEB_SEARCH_KEYS = setOf(
        "media", "items", "users", "hashtags", "places", "results", "data",
        "sections", "rank_token", "status",
    )
    private val SENSITIVE_QUERY_KEYS = listOf(
        "session", "cookie", "csrf", "token", "secret", "pass",
    )

    /**
     * Parses media/reel items from a top_serp JSON body or a data-sjs HTML
     * page (embedded application/json script blocks). Never trusts a stale
     * hardcoded GraphQL doc_id.
     */
    fun parseItemsFromPayload(raw: String, query: String, limit: Int): List<FeedItem> {
        if (raw.isBlank() || limit <= 0) return emptyList()
        val roots = ArrayList<JsonElement>()
        runCatching { json.parseToJsonElement(raw) }.getOrNull()?.let { roots += it }
        if (roots.isEmpty()) {
            SCRIPT_JSON_REGEX.findAll(raw).forEach { match ->
                val decoded = decodeEntities(match.groupValues[1])
                runCatching { json.parseToJsonElement(decoded) }.getOrNull()?.let { roots += it }
            }
        }
        if (roots.isEmpty()) return emptyList()
        val out = LinkedHashMap<String, FeedItem>()
        var visited = 0
        fun walk(element: JsonElement, depth: Int, inheritedCode: String) {
            if (depth > 40 || out.size >= limit || visited > 25_000) return
            visited++
            when (element) {
                is JsonObject -> {
                    // GraphQL relay/search shapes sometimes keep the shortcode on
                    // the parent edge and nest the media payload under `media`.
                    val effective = if (inheritedCode.isNotEmpty() &&
                        !element.containsKey("code") && !element.containsKey("shortcode") &&
                        (element.containsKey("media_type") || element.containsKey("video_versions") ||
                            element.containsKey("video_url") || element.containsKey("image_versions2"))
                    ) {
                        JsonObject(element + ("code" to JsonPrimitive(inheritedCode)))
                    } else {
                        element
                    }
                    parseMediaObject(effective, query, limit)?.let { item ->
                        if (out.size < limit) out.putIfAbsent(item.pageUrl, item)
                    }
                    val ownCode = element.str("code", "shortcode")
                    for ((key, value) in element) {
                        val childInherited = if (ownCode.isNotEmpty() &&
                            (key == "media" || key == "clip" || key == "reel")
                        ) {
                            ownCode
                        } else {
                            ""
                        }
                        walk(value, depth + 1, childInherited)
                    }
                }
                is JsonArray -> for (value in element) walk(value, depth + 1, inheritedCode)
                else -> Unit
            }
        }
        roots.forEach { walk(it, 0, "") }
        return out.values.take(limit)
    }

    private fun decodeEntities(raw: String): String =
        raw.replace(HTML_ENTITIES) { match ->
            when (match.value) {
                "&quot;", "&#34;" -> "\""
                "&amp;" -> "&"
                "&lt;" -> "<"
                "&gt;" -> ">"
                else -> match.value
            }
        }

    private fun JsonObject.str(vararg keys: String): String {
        for (key in keys) {
            val raw = this[key] as? JsonPrimitive ?: continue
            val value = raw.contentOrNull?.trim().orEmpty()
            if (value.isNotEmpty()) return value
        }
        return ""
    }

    private fun JsonObject.long(vararg keys: String): Long {
        for (key in keys) {
            val raw = this[key] as? JsonPrimitive ?: continue
            val text = raw.contentOrNull?.trim().orEmpty()
            text.toLongOrNull()?.let { return it }
            text.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { return it.toLong() }
            if (raw.booleanOrNull == true) return 1L
        }
        return 0L
    }

    private fun JsonObject.dbl(vararg keys: String): Double {
        for (key in keys) {
            val raw = this[key] as? JsonPrimitive ?: continue
            raw.contentOrNull?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { return it }
        }
        return 0.0
    }

    private fun JsonObject.videoVersionUrl(): String {
        val versions = this["video_versions"] as? JsonArray ?: return ""
        var fallback = ""
        for (entry in versions) {
            val version = entry as? JsonObject ?: continue
            val url = version.str("url", "src")
            if (!url.startsWith("http")) continue
            if (fallback.isEmpty()) fallback = url
            if (url.contains(".mp4", ignoreCase = true)) return url
        }
        return fallback
    }

    /**
     * Sanitized structural shape summary for diagnostics/live capture audits.
     * Emits only key names, counters, paths and structural type tags — never
     * captions, usernames, URLs, cookies or header values.
     */
    fun describePayloadShape(raw: String, maxPaths: Int = 6): String {
        if (raw.isBlank()) return "empty"
        val root = runCatching { json.parseToJsonElement(raw) }.getOrNull()
            ?: return "non-json(len=${raw.length})"
        val topKeys = when (root) {
            is JsonObject -> root.keys.take(8).joinToString(",").ifBlank { "none" }
            is JsonArray -> "array(${root.size})"
            else -> "scalar"
        }
        val dataNull = root is JsonObject && root["data"] is JsonNull
        val errors = (root as? JsonObject)?.get("errors")?.let { (it as? JsonArray)?.size ?: 1 } ?: 0
        var objects = 0
        var mediaLike = 0
        var videoLike = 0
        var invalidCodes = 0
        var edges = 0
        var visited = 0
        val paths = LinkedHashSet<String>()
        val typeTags = LinkedHashSet<String>()
        fun videoLike(obj: JsonObject): Boolean {
            val mediaType = obj.long("media_type", "mediaType")
            val productType = obj.str("product_type", "productType").lowercase()
            val direct = obj.videoVersionUrl().ifBlank {
                obj.str("video_url", "playable_url", "videoUrl", "playable_url_quality_hd")
            }
            val flag = (obj["is_video"] as? JsonPrimitive)?.let { p ->
                p.booleanOrNull ?: p.contentOrNull?.equals("true", ignoreCase = true) ?: false
            } ?: false
            return direct.isNotBlank() || mediaType == 2L || flag ||
                productType.contains("clip") || productType.contains("reel") ||
                obj.containsKey("video_versions") || obj.containsKey("video_duration")
        }
        fun walk(element: JsonElement, depth: Int, path: String) {
            if (depth > 40 || visited > 15_000) return
            visited++
            when (element) {
                is JsonObject -> {
                    objects++
                    val code = element.str("code", "shortcode", "media_code")
                    val mediaFields = element.containsKey("media_type") ||
                        element.containsKey("video_versions") ||
                        element.containsKey("video_url") ||
                        element.containsKey("product_type")
                    val hasIdentity = code.isNotEmpty() &&
                        (element.containsKey("caption") || element.containsKey("image_versions2") ||
                            element.containsKey("user") || element.containsKey("owner"))
                    if (mediaFields || hasIdentity) {
                        mediaLike++
                        if (paths.size < maxPaths) paths += path.ifEmpty { "$" }
                        val tag = buildString {
                            append(element.str("media_type", "mediaType").ifEmpty { "?" })
                            append("/")
                            append(element.str("product_type", "productType").ifEmpty { "-" })
                            append(if (element.containsKey("video_versions")) "+vv" else "")
                            append(if (element.containsKey("video_url")) "+vu" else "")
                        }
                        if (typeTags.size < 6) typeTags += tag
                        if (code.isNotEmpty() && !CODE_REGEX.matches(code)) invalidCodes++
                        if (code.isNotEmpty() && videoLike(element)) videoLike++
                    }
                    if (element.containsKey("node") && element.containsKey("cursor")) edges++
                    for ((key, value) in element) {
                        walk(value, depth + 1, if (path.isEmpty()) key else "$path.$key")
                    }
                }
                is JsonArray -> for (value in element) walk(value, depth + 1, "$path[]")
                else -> Unit
            }
        }
        walk(root, 0, "")
        return "keys=$topKeys len=${raw.length} objects=$objects mediaLike=$mediaLike " +
            "videoLike=$videoLike invalidCodes=$invalidCodes edges=$edges " +
            "dataNull=$dataNull errors=$errors types=${typeTags.joinToString("|")} " +
            "paths=${paths.joinToString(";")}"
    }

    private fun parseMediaObject(obj: JsonObject, query: String, limit: Int): FeedItem? {
        val code = obj.str("code", "shortcode", "media_code")
        if (code.isEmpty() || !CODE_REGEX.matches(code)) return null
        val mediaType = obj.long("media_type", "mediaType")
        val productType = obj.str("product_type", "productType").lowercase()
        val videoVersions = obj["video_versions"] as? JsonArray
        val directUrl = obj.videoVersionUrl()
            .ifBlank { obj.str("video_url", "playable_url", "videoUrl", "playable_url_quality_hd") }
        val hasMediaFields = obj.containsKey("media_type") || obj.containsKey("video_versions") ||
            obj.containsKey("product_type") || obj.containsKey("taken_at") ||
            obj.containsKey("user") || obj.containsKey("owner") ||
            obj.containsKey("image_versions2") || obj.containsKey("caption") ||
            obj.containsKey("video_url") || obj.containsKey("is_video")
        if (!hasMediaFields) return null
        val isVideoFlag = (obj["is_video"] as? JsonPrimitive)?.let { p ->
            p.booleanOrNull ?: p.contentOrNull?.equals("true", ignoreCase = true) ?: false
        } ?: false
        val isVideo = directUrl.isNotBlank() || mediaType == 2L || isVideoFlag ||
            productType.contains("clip") || productType.contains("reel") ||
            videoVersions != null || obj.containsKey("video_duration")
        if (!isVideo) return null
        if (mediaType == 1L || mediaType == 8L) return null
        val userObj = (obj["user"] as? JsonObject) ?: (obj["owner"] as? JsonObject)
        val creatorName = userObj?.str("username", "name").orEmpty().ifBlank { "Instagram" }
        val captionObj = obj["caption"]
        val captionText = when (captionObj) {
            is JsonObject -> captionObj.str("text", "caption")
            is JsonPrimitive -> captionObj.contentOrNull.orEmpty()
            else -> ""
        }.trim()
        val title = captionText.lineSequence().firstOrNull()?.trim().orEmpty()
            .ifBlank { obj.str("title") }
            .ifBlank { "Instagram reel" }
            .take(160)
        val imageCandidates = (obj["image_versions2"] as? JsonObject)?.get("candidates") as? JsonArray
        val thumbnail = imageCandidates?.firstNotNullOfOrNull { entry ->
            (entry as? JsonObject)?.str("url")?.takeIf { it.startsWith("http") }
        }.orEmpty().ifBlank { obj.str("thumbnail_url", "display_url") }
        val takenAt = obj.long("taken_at", "taken_at_timestamp", "device_timestamp")
        val publishedAt = when {
            takenAt <= 0L -> 0L
            takenAt < 10_000_000_000L -> takenAt * 1000L
            else -> takenAt
        }
        val duration = obj.dbl("video_duration", "duration").toInt().coerceAtLeast(0)
        val durationFromMs = if (duration <= 0) {
            (obj.dbl("duration_ms") / 1000.0).toInt().coerceAtLeast(0)
        } else duration
        val pageUrl = "https://www.instagram.com/reel/$code/"
        if (limit <= 0) return null
        return FeedItem(
            id = 0L,
            pageUrl = pageUrl,
            source = "INSTAGRAM",
            title = title,
            creator = creatorName,
            durationSec = durationFromMs,
            thumbnailUrl = thumbnail.takeIf { it.startsWith("http") }.orEmpty(),
            viewCount = obj.long("play_count", "view_count", "video_view_count", "ig_play_count")
                .coerceAtLeast(0L),
            likeCount = obj.long("like_count", "likeCount").coerceAtLeast(0L),
            description = captionText.take(1200),
            publishedAt = publishedAt,
            mediaUrl = directUrl.takeIf { it.startsWith("http") }.orEmpty(),
            discoveryQuery = query,
        )
    }
}
