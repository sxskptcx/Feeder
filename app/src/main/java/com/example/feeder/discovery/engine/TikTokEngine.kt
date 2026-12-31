package com.example.feeder.discovery.engine

import com.example.feeder.discovery.DESKTOP_SEARCH_UA
import com.example.feeder.discovery.httpGetString
import com.example.feeder.discovery.httpGetYahooString
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLEncoder

data class TikTokEngineResult(
    val items: List<FeedItem>,
    val queries: List<String>,
    val outcomes: Map<String, Boolean>,
    val throttled: Boolean,
    val error: String?,
)

/**
 * Topic-relevance-first TikTok search.
 *
 * Routes (all keyless, live-probed on device):
 *  - Yahoo Video `tiktok <query>` — title/snippet + /video/ URL (primary),
 *  - Bing Videos `tiktok <query>` — backup when Yahoo yields nothing,
 *  - TikTok `/embed/tag/<slug>` — only for single-token topic hashtags.
 *
 * Every candidate must mention the menu topic in real metadata (title,
 * description, creator handle) or come from the exact hashtag embed for that
 * single-token topic. There is NO fallback to unrelated generic queries: an
 * empty result is reported honestly in the funnel.
 */
class TikTokEngine(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private data class SearchQuery(
        val text: String,
        val menuLabel: String,
        val menuItemId: String,
    )

    suspend fun fetch(
        queries: List<EngineQuery>,
        limit: Int,
        excludedUrls: Set<String>,
        deadlineAtMs: Long?,
        funnel: FunnelBuilder,
        round: Int = 1,
    ): TikTokEngineResult {
        if (limit <= 0) return TikTokEngineResult(emptyList(), emptyList(), emptyMap(), false, "no quota")
        if (queries.isEmpty()) {
            return TikTokEngineResult(emptyList(), emptyList(), emptyMap(), false, "no queries")
        }
        val ordered = queries.distinctBy { it.text.trim().lowercase() }.take(MAX_QUERIES)
        ordered.forEach { funnel.addQuery(it.text) }
        val outcomes = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        val throttled = java.util.concurrent.atomic.AtomicBoolean(false)
        val errors = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val sem = Semaphore(4)
        val raw = coroutineScope {
            ordered.map { q ->
                async {
                    sem.withPermit {
                        val sq = SearchQuery(q.text, q.menuItemLabel, q.menuItemId)
                        searchOne(sq, round, deadlineAtMs, funnel, outcomes, throttled, errors)
                    }
                }
            }.awaitAll().flatten()
        }
        funnel.raw(raw.size)
        val out = ArrayList<FeedItem>()
        val seen = HashSet<String>()
        for (item in raw) {
            if (out.size >= limit) break
            val canonical = canonicalTikTokUrl(item.pageUrl) ?: continue
            val normalized = item.copy(pageUrl = canonical)
            if (!seen.add(canonical)) {
                funnel.deduped(1)
                continue
            }
            if (canonical in excludedUrls) {
                funnel.filtered("excluded_url")
                continue
            }
            val composite = normalized.discoveryQuery
            val label = composite.substringBefore("|").trim()
            val wireQuery = composite.substringAfter("|").substringBeforeLast("|").trim()
            if (!isRelevant(normalized, label)) {
                funnel.filtered("relevance")
                continue
            }
            out += normalized.copy(discoveryQuery = wireQuery.ifBlank { label })
        }
        return TikTokEngineResult(
            items = out,
            queries = ordered.map { it.text },
            outcomes = outcomes.toMap(),
            throttled = throttled.get(),
            error = if (out.isEmpty() && errors.isNotEmpty()) errors.first() else null,
        )
    }

    private suspend fun searchOne(
        q: SearchQuery,
        round: Int,
        deadlineAtMs: Long?,
        funnel: FunnelBuilder,
        outcomes: MutableMap<String, Boolean>,
        throttled: java.util.concurrent.atomic.AtomicBoolean,
        errors: java.util.concurrent.ConcurrentLinkedQueue<String>,
    ): List<FeedItem> {
        val out = ArrayList<FeedItem>()
        val seenUrls = HashSet<String>()
        fun addAll(items: List<FeedItem>, tag: String) {
            for (item in items) {
                val key = canonicalTikTokUrl(item.pageUrl) ?: continue
                if (seenUrls.add(key)) {
                    out += item.copy(
                        pageUrl = key,
                        source = "TIKTOK",
                        discoveryQuery = "${q.menuLabel}|${q.text}|$tag",
                    )
                }
            }
        }
        if (deadlineAtMs != null && clockMs() + 400L >= deadlineAtMs) return emptyList()
        val remaining = deadlineAtMs?.let { (it - clockMs()).coerceAtLeast(300L) } ?: 5000L

        // Primary: Yahoo Video search with real title/snippet metadata.
        val yahoo = try {
            val encoded = URLEncoder.encode("tiktok ${q.text}", "UTF-8")
            val html = withTimeoutOrNull(minOf(remaining, 4800L)) {
                httpGetYahooString(
                    url = "https://video.search.yahoo.com/search/video?p=$encoded&b=1",
                    accept = "text/html",
                    connectTimeoutMs = minOf(3000L, remaining).toInt().coerceAtLeast(400),
                    readTimeoutMs = minOf(4500L, remaining).toInt().coerceAtLeast(400),
                    userAgent = DESKTOP_SEARCH_UA,
                    allowProxy = true,
                )
            }.orEmpty()
            parseYahooTikTok(html, q.menuLabel, q.text, maxItems = 8)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            if (e.message?.contains("429") == true) throttled.set(true)
            errors += "yahoo:${e.javaClass.simpleName}"
            emptyList()
        }
        outcomes["tiktok-yahoo"] = (outcomes["tiktok-yahoo"] ?: false) || yahoo.isNotEmpty()
        addAll(yahoo, "yahoo")

        // Backup: Bing Videos (only when Yahoo produced nothing for this query).
        if (out.isEmpty() && (deadlineAtMs == null || clockMs() + 800L < deadlineAtMs)) {
            val bing = try {
                val encoded = URLEncoder.encode("tiktok ${q.text}", "UTF-8")
                val html = withTimeoutOrNull(
                    minOf(deadlineAtMs?.let { it - clockMs() } ?: 4200L, 4200L).coerceAtLeast(500L),
                ) {
                    httpGetString(
                        url = "https://www.bing.com/videos/search?q=$encoded&first=1&setlang=en-US&cc=us",
                        accept = "text/html",
                        connectTimeoutMs = 2500,
                        readTimeoutMs = 3500,
                        userAgent = DESKTOP_SEARCH_UA,
                    )
                }.orEmpty()
                parseBingTikTok(html, q.menuLabel, q.text, maxItems = 8)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (e.message?.contains("429") == true) throttled.set(true)
                errors += "bing:${e.javaClass.simpleName}"
                emptyList()
            }
            outcomes["tiktok-bing"] = (outcomes["tiktok-bing"] ?: false) || bing.isNotEmpty()
            addAll(bing, "bing")
        }

        // Tag embed: exact hashtag surface, valid only for single-token topics.
        val slug = tagEmbedSlug(q.menuLabel)
        if (slug != null &&
            (deadlineAtMs == null || clockMs() + 600L < deadlineAtMs)
        ) {
            val tagItems = try {
                val remainingNow = deadlineAtMs?.let { (it - clockMs()).coerceAtLeast(400L) } ?: 4500L
                val html = withTimeoutOrNull(minOf(remainingNow, 4200L)) {
                    httpGetString(
                        url = "https://www.tiktok.com/embed/tag/${URLEncoder.encode(slug, "UTF-8")}",
                        accept = "text/html",
                        connectTimeoutMs = 3000,
                        readTimeoutMs = 4000,
                        userAgent = DESKTOP_SEARCH_UA,
                    )
                }.orEmpty()
                parseTagEmbed(html, q.menuLabel, q.text, maxItems = 6)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
            outcomes["tiktok-tag"] = (outcomes["tiktok-tag"] ?: false) || tagItems.isNotEmpty()
            // Tag results carry no title metadata; include only when SERP had
            // nothing and the topic is an exact single-token hashtag.
            if (out.isEmpty()) addAll(tagItems, "tag")
        }
        return out
    }

    /** True when candidate metadata mentions the menu topic (word-boundary, Unicode-safe). */
    fun isRelevant(item: FeedItem, menuLabel: String): Boolean {
        val tokens = SubredditDiscovery.tokens(menuLabel)
            .filter { it.length >= 2 && it != "tiktok" }
            .distinct()
        if (tokens.isEmpty()) return true
        // Tag-embed fallback items have no real captions; they are relevant by
        // construction only when the exact single-token hashtag matches.
        val title = item.title.trim()
        // Legacy placeholder cards embedded the query into the title; reject
        // them rather than letting them self-validate.
        if (title.startsWith("TikTok: ", ignoreCase = true)) return false
        if (title.startsWith("TikTok #", ignoreCase = true)) {
            val tag = title.removePrefix("TikTok #").trim().lowercase()
            return tokens.size == 1 && tokens.first().equals(tag, ignoreCase = true)
        }
        val haystack = listOf(item.title, item.description, item.creator)
            .joinToString(" ").lowercase()
        return tokens.any { token -> containsWord(haystack, token) }
    }

    companion object {
        private const val MAX_QUERIES = 10
        private val URL_RE = Regex("""https?://(?:www\.)?tiktok\.com/@([A-Za-z0-9._-]+)/video/(\d+)""")
        private val URL_RE_GENERIC = Regex("""tiktok\.com/@([A-Za-z0-9._-]+)/video/(\d+)""")

        fun canonicalTikTokUrl(raw: String): String? {
            val m = URL_RE.find(raw) ?: URL_RE_GENERIC.find(raw) ?: return null
            return "https://www.tiktok.com/@${m.groupValues[1]}/video/${m.groupValues[2]}"
        }

        private fun containsWord(haystack: String, token: String): Boolean {
            if (token.isEmpty()) return false
            var from = 0
            while (true) {
                val idx = haystack.indexOf(token, from)
                if (idx < 0) return false
                val before = if (idx == 0) ' ' else haystack[idx - 1]
                val afterIdx = idx + token.length
                val after = if (afterIdx >= haystack.length) ' ' else haystack[afterIdx]
                if (!before.isLetterOrDigit() && !after.isLetterOrDigit()) return true
                from = idx + 1
            }
        }

        /** Strict single-token alphanumeric hashtag guard for /embed/tag/<slug>. */
        fun tagEmbedSlug(menuLabel: String): String? {
            val trimmed = menuLabel.trim()
            if (trimmed.isEmpty() || !trimmed.all { it.isLetterOrDigit() }) return null
            val tokens = SubredditDiscovery.tokens(trimmed)
            if (tokens.size != 1) return null
            val slug = trimmed.lowercase()
            return slug.takeIf { it.isNotEmpty() }
        }

        private fun decodeHtmlEntities(raw: String): String {
            var out = raw
                .replace("&quot;", "\"")
                .replace("&#34;", "\"")
                .replace("&#x22;", "\"")
                .replace("&amp;", "&")
                .replace("&#39;", "'")
                .replace("&#x27;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&nbsp;", " ")
                .replace("\\/", "/")
            out = Regex("""&#(x[0-9a-fA-F]+|\d+);""").replace(out) { match ->
                val body = match.groupValues[1]
                val cp = if (body.startsWith("x", ignoreCase = true)) {
                    body.drop(1).toIntOrNull(16)
                } else {
                    body.toIntOrNull()
                }
                if (cp != null && cp in 1..0x10FFFF && cp !in 0xD800..0xDFFF) {
                    String(Character.toChars(cp))
                } else {
                    match.value
                }
            }
            return out
        }

        private fun unescapeJsonString(raw: String): String {
            if (!raw.contains('\\')) return raw
            val sb = StringBuilder(raw.length)
            var i = 0
            while (i < raw.length) {
                val c = raw[i]
                if (c == '\\' && i + 1 < raw.length) {
                    when (val n = raw[i + 1]) {
                        'n', 'r', 't' -> {
                            sb.append(' ')
                            i += 2
                        }
                        '"', '\\', '/' -> {
                            sb.append(n)
                            i += 2
                        }
                        'u' -> {
                            val hex = if (i + 6 <= raw.length) raw.substring(i + 2, i + 6) else ""
                            val cp = hex.toIntOrNull(16)
                            if (cp != null && cp in 1..0x10FFFF && cp !in 0xD800..0xDFFF) {
                                sb.append(Character.toChars(cp))
                                i += 6
                            } else {
                                sb.append(n)
                                i += 2
                            }
                        }
                        else -> {
                            sb.append(n)
                            i += 2
                        }
                    }
                } else {
                    sb.append(c)
                    i++
                }
            }
            return sb.toString()
        }

        private fun stripHtml(raw: String): String {
            val decoded = decodeHtmlEntities(unescapeJsonString(raw))
            return decoded
                .replace(Regex("<[^>]+>"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        private fun cleanTitle(raw: String): String = stripHtml(raw).take(180)

        private val DOT_ALL = setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        private val PLACEHOLDER_TITLE = Regex("""^TikTok:\s+.*$""", RegexOption.IGNORE_CASE)
        private val TIKTOK_URL_RE = Regex("""https?://(?:www\.)?tiktok\.com/@[A-Za-z0-9._-]+/video/\d+""")

        private data class SerpMeta(
            val title: String,
            val description: String,
            val thumbnail: String,
        )

        private fun firstGroup(source: String, patterns: List<Regex>): String {
            for (pattern in patterns) {
                val found = pattern.find(source)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                if (found.isNotEmpty()) return found
            }
            return ""
        }

        /**
         * Resilient SERP metadata extraction across current markup, alternate
         * attributes, and nearby JSON-LD/embedded JSON script blobs. Never
         * invents a title: blank metadata returns empty strings and callers
         * drop the candidate.
         */
        private fun extractMetadata(
            window: String,
            preferTileClasses: Boolean,
        ): SerpMeta {
            val decoded = decodeHtmlEntities(window)
            val titlePatterns = ArrayList<Regex>()
            val descPatterns = ArrayList<Regex>()
            if (preferTileClasses) {
                titlePatterns += Regex(
                    """class="[^"]*(?:tile-title|video-title|title)[^"]*"[^>]*>(.*?)</""",
                    DOT_ALL,
                )
                descPatterns += Regex(
                    """class="[^"]*(?:tile-desc|video-desc|desc|snippet)[^"]*"[^>]*>(.*?)</""",
                    DOT_ALL,
                )
            }
            titlePatterns += listOf(
                Regex(""""(?:name|title|headline)"\s*:\s*"((?:\\.|[^"\\]){3,240})""""),
                Regex("""<(?:h1|h2|h3)[^>]*>(.*?)</(?:h1|h2|h3)>""", DOT_ALL),
                Regex("""<meta[^>]+(?:property|name)="(?:og:title|twitter:title)"[^>]+content="([^"]{4,240})"""", RegexOption.IGNORE_CASE),
                Regex("""<meta[^>]+content="([^"]{4,240})"[^>]+(?:property|name)="(?:og:title|twitter:title)"""", RegexOption.IGNORE_CASE),
                Regex("""(?:aria-label|title|alt)="([^"]{4,240})""""),
            )
            descPatterns += listOf(
                Regex(""""(?:description|snippet|caption|text)"\s*:\s*"((?:\\.|[^"\\]){3,300})""""),
                Regex("""<meta[^>]+(?:property|name)="(?:og:description|description)"[^>]+content="([^"]{3,300})"""", RegexOption.IGNORE_CASE),
                Regex("""<meta[^>]+content="([^"]{3,300})"[^>]+(?:property|name)="(?:og:description|description)"""", RegexOption.IGNORE_CASE),
            )
            val rawTitle = cleanTitle(firstGroup(decoded, titlePatterns))
            val rawDesc = cleanTitle(firstGroup(decoded, descPatterns))
            val safeTitle = if (PLACEHOLDER_TITLE.matches(rawTitle)) "" else rawTitle
            val safeDesc = if (PLACEHOLDER_TITLE.matches(rawDesc)) "" else rawDesc
            val thumb = Regex(
                """(?:"(?:thumbnailUrl|thumbnail|image|thumbnail_url)"\s*:\s*"|(?:src|data-src)="|content=")(https?://[^"\\\s]+)""",
                RegexOption.IGNORE_CASE,
            ).find(decoded)?.groupValues?.getOrNull(1).orEmpty()
            return SerpMeta(safeTitle, safeDesc, thumb)
        }

        private fun windowAround(html: String, pos: Int, preferList: Boolean): String {
            if (preferList) {
                val liStart = html.lastIndexOf("<li", pos)
                val liEndIdx = html.indexOf("</li>", pos)
                if (liStart >= 0 && liEndIdx >= 0 && pos - liStart <= 3200) {
                    return html.substring(liStart.coerceAtMost(pos), (liEndIdx + 5).coerceAtLeast(pos))
                }
            }
            val start = (pos - 1300).coerceAtLeast(0)
            val end = (pos + 1600).coerceAtMost(html.length)
            return html.substring(start, end)
        }

        private fun buildItem(
            url: String,
            menuLabel: String,
            query: String,
            tag: String,
            meta: SerpMeta,
        ): FeedItem? {
            val title = meta.title.ifBlank { meta.description.take(80) }
            if (title.isBlank()) return null
            val handle = url.substringAfter("tiktok.com/@", "").substringBefore("/video/")
            return FeedItem(
                id = 0L,
                pageUrl = url,
                source = "TIKTOK",
                title = title,
                creator = if (handle.isNotBlank()) "@$handle" else "",
                durationSec = 0,
                thumbnailUrl = meta.thumbnail,
                description = meta.description,
                discoveryQuery = "$menuLabel|$query|$tag",
            )
        }

        /**
         * Parses Yahoo Video result tiles: data-referenceurl + tile-title text,
         * with resilient URL/JSON-LD/alternate-markup fallback. Metadata-less
         * URLs are always dropped (never fabricated "TikTok: <query>" titles).
         */
        fun parseYahooTikTok(html: String, menuLabel: String, query: String, maxItems: Int): List<FeedItem> {
            if (html.isBlank() || maxItems <= 0) return emptyList()
            val decoded = decodeHtmlEntities(html).replace("\\/", "/")
            val out = ArrayList<FeedItem>()
            val seen = HashSet<String>()
            for (m in TIKTOK_URL_RE.findAll(decoded)) {
                if (out.size >= maxItems) break
                val url = canonicalTikTokUrl(m.value) ?: continue
                if (!seen.add(url)) continue
                val window = windowAround(decoded, m.range.first, preferList = true)
                val meta = extractMetadata(window, preferTileClasses = true)
                out += buildItem(url, menuLabel, query, "yahoo", meta) ?: continue
            }
            return out
        }

        /** Parses Bing Videos results for TikTok /video/ URLs + nearby metadata. */
        fun parseBingTikTok(html: String, menuLabel: String, query: String, maxItems: Int): List<FeedItem> {
            if (html.isBlank() || maxItems <= 0) return emptyList()
            val decoded = decodeHtmlEntities(html).replace("\\/", "/")
            val out = ArrayList<FeedItem>()
            val seen = HashSet<String>()
            for (m in TIKTOK_URL_RE.findAll(decoded)) {
                if (out.size >= maxItems) break
                val url = canonicalTikTokUrl(m.value) ?: continue
                if (!seen.add(url)) continue
                val window = windowAround(decoded, m.range.first, preferList = false)
                val meta = extractMetadata(window, preferTileClasses = false)
                out += buildItem(url, menuLabel, query, "bing", meta) ?: continue
            }
            return out
        }

        /** Parses TikTok `/embed/tag/<slug>` video cards. */
        fun parseTagEmbed(html: String, menuLabel: String, query: String, maxItems: Int): List<FeedItem> {
            if (html.isBlank() || maxItems <= 0) return emptyList()
            val out = ArrayList<FeedItem>()
            val seen = HashSet<String>()
            for (m in URL_RE.findAll(html)) {
                if (out.size >= maxItems) break
                val url = canonicalTikTokUrl(m.value) ?: continue
                if (!seen.add(url)) continue
                val handle = m.groupValues[1]
                out += FeedItem(
                    id = 0L,
                    pageUrl = url,
                    source = "TIKTOK",
                    title = "TikTok #${menuLabel.trim()}",
                    creator = "@$handle",
                    durationSec = 0,
                    discoveryQuery = "$menuLabel|$query|tag",
                )
            }
            return out
        }
    }
}
