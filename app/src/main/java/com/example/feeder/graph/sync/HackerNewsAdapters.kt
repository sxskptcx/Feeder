package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityKinds
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import java.net.URI
import java.net.URLEncoder
import java.time.LocalDate
import java.util.Locale
import kotlin.math.min

data class AlgoliaParsedPage(
    val batch: ParsedSourceBatch,
    val nbPages: Int = 0,
    val nbHits: Int = 0,
    val page: Int = 0,
    val oldestCreatedAtI: Long? = null,
)

/** Shared Hacker News story mapping and Firebase/Algolia parsers matching the 2.3 seed formulas. */
object HackerNewsParser {
    internal val POINT_ANCHORS: List<Pair<Double, Double>> = listOf(
        0.0 to 0.05,
        10.0 to 0.18,
        50.0 to 0.32,
        200.0 to 0.52,
        1_000.0 to 0.75,
        5_000.0 to 0.95,
    )

    internal fun parseStoryIds(body: String): List<String> {
        val element = parseSourceJson(body)
        val array = element as? JsonArray
            ?: throw EntityParseException("Hacker News story list is not a JSON array")
        return array.mapNotNull { item ->
            val text = item.sourceString()?.trim().orEmpty()
            if (text.isNotEmpty() && text.all { it.isDigit() }) text else null
        }
    }

    fun parseFirebaseItem(
        body: String,
        requestedId: String? = null,
        today: LocalDate = currentUtcDate(),
    ): ParsedSourceBatch = parseFirebaseItems(listOf(body), listOf(requestedId), today)

    fun parseFirebaseItems(
        rawItems: List<String?>,
        requestedIds: List<String?> = emptyList(),
        today: LocalDate = currentUtcDate(),
    ): ParsedSourceBatch {
        val builder = EntityBatchBuilder(today)
        var skipped = 0
        var rawCount = 0
        rawItems.forEachIndexed { index, raw ->
            rawCount += 1
            val body = raw?.trim().orEmpty()
            if (body.isEmpty()) {
                skipped += 1
                return@forEachIndexed
            }
            val element = try {
                parseSourceJson(body)
            } catch (_: Exception) {
                skipped += 1
                return@forEachIndexed
            }
            if (element is JsonNull) {
                skipped += 1
                return@forEachIndexed
            }
            val item = element as? JsonObject
            if (item == null) {
                skipped += 1
                return@forEachIndexed
            }
            if (item.sourceBoolean("deleted") || item.sourceBoolean("dead")) {
                skipped += 1
                return@forEachIndexed
            }
            val id = item.sourceString("id")?.trim().orEmpty()
                .ifBlank { requestedIds.getOrNull(index)?.trim().orEmpty() }
            val added = addHnStory(
                builder = builder,
                source = "hn_firebase",
                sourceId = id,
                titleRaw = item.sourceString("title"),
                url = item.sourceString("url"),
                authorRaw = item.sourceString("by"),
                pointsRaw = item.sourceString("score"),
                createdAt = null,
                createdTs = item.sourceString("time"),
                today = today,
            )
            if (!added) skipped += 1
        }
        return builder.build(skippedCount = skipped, rawCount = rawCount)
    }

    fun parseAlgoliaSearch(
        body: String,
        today: LocalDate = currentUtcDate(),
    ): AlgoliaParsedPage {
        val root = parseSourceJson(body) as? JsonObject
            ?: throw EntityParseException("Hacker News Algolia response is not a JSON object")
        val hits = root.sourceArray("hits") ?: JsonArray(emptyList())
        val rawCount = hits.size
        val nbPages = root.sourceString("nbPages")?.trim()?.toIntOrNull() ?: 0
        val nbHits = root.sourceString("nbHits")?.trim()?.toIntOrNull() ?: 0
        val page = root.sourceString("page")?.trim()?.toIntOrNull() ?: 0
        if (rawCount == 0) {
            return AlgoliaParsedPage(
                batch = ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0),
                nbPages = nbPages,
                nbHits = nbHits,
                page = page,
                oldestCreatedAtI = null,
            )
        }
        val builder = EntityBatchBuilder(today)
        var skipped = 0
        var oldestCreatedAtI: Long? = null
        for (element in hits) {
            val hit = element as? JsonObject
            if (hit == null) {
                skipped += 1
                continue
            }
            val createdI = parseLongOrNull(hit.sourceString("created_at_i"))
            if (createdI != null && createdI > 0L) {
                oldestCreatedAtI = oldestCreatedAtI?.let { min(it, createdI) } ?: createdI
            }
            val objectId = hit.sourceString("objectID")?.trim().orEmpty()
            val storyId = hit.sourceString("story_id")?.trim().orEmpty()
            val sourceId = objectId.ifBlank { storyId }
            val added = addHnStory(
                builder = builder,
                source = "hn_algolia",
                sourceId = sourceId,
                titleRaw = hit.sourceString("title"),
                url = hit.sourceString("url"),
                authorRaw = hit.sourceString("author"),
                pointsRaw = hit.sourceString("points"),
                createdAt = hit.sourceString("created_at"),
                createdTs = hit.sourceString("created_at_i"),
                today = today,
            )
            if (!added) skipped += 1
        }
        return AlgoliaParsedPage(
            batch = builder.build(skippedCount = skipped, rawCount = rawCount),
            nbPages = nbPages,
            nbHits = nbHits,
            page = page,
            oldestCreatedAtI = oldestCreatedAtI,
        )
    }

    internal fun addHnStory(
        builder: EntityBatchBuilder,
        source: String,
        sourceId: String,
        titleRaw: String?,
        url: String?,
        authorRaw: String?,
        pointsRaw: String?,
        createdAt: String?,
        createdTs: String?,
        today: LocalDate,
    ): Boolean {
        val title = cleanSourceText(titleRaw, 180)
        if (title.isEmpty() || title.length < 4) return false
        val (kind, group) = classify(title)
        val relDate = parseSourceDateIso(createdAt) ?: epochToSourceDate(createdTs)
        val pointsInt = parseLongOrNull(pointsRaw) ?: pointsRaw?.trim()?.toDoubleOrNull()?.toLong() ?: 0L
        val popularity = logScore(pointsInt.toDouble(), POINT_ANCHORS)
        val host = parseSourceHost(url)
        val tags = ArrayList<String>()
        if (host.isNotEmpty()) tags += host
        tags += "hacker news"
        tags += "hn"
        tags += "hn:$source"
        val key = builder.add(
            source = source,
            sourceId = sourceId,
            nameRaw = title,
            kindRaw = kind,
            categories = listOf(group, "Hacker News"),
            tags = tags,
            aliases = emptyList(),
            popularity = popularity,
            releaseYear = parseSourceYear(relDate),
            releaseDate = relDate,
        ) ?: return false
        val author = cleanSourceText(authorRaw, 80)
        if (author.isNotEmpty()) {
            val authorKey = builder.addRelated(
                source = source,
                sourceId = relatedSourceId(author),
                name = author,
                kind = EntityKinds.CREATOR,
                categories = listOf("Creator", "HN Author"),
                popularity = 0.12,
            )
            builder.relate(key, "author", authorKey, 0.6)
        }
        if (host.isNotEmpty()) {
            val hostKey = builder.addRelated(
                source = source,
                sourceId = relatedSourceId(host),
                name = host,
                kind = EntityKinds.TOPIC,
                categories = listOf("Website", "Tech"),
                popularity = 0.15,
            )
            builder.relate(key, "source_host", hostKey, 0.45)
        }
        return true
    }

    /** Mirrors `_classify_hn` keyword order and substring checks from the seed builder. */
    internal fun classify(title: String): Pair<String, String> {
        val text = title.lowercase(Locale.ROOT)
        val scienceWords = listOf(
            "physics", "biology", "neuron", "genome", "space", "nasa", "telescope",
            "quantum", "climate", "chemistry", "math", "arxiv", "research", "study", "science",
        )
        if (scienceWords.any { text.contains(it) }) return EntityKinds.SCIENCE to "Science"
        val historyWords = listOf(
            "history", "ancient", "war", "empire", "medieval", "archaeology", "civilization",
        )
        if (historyWords.any { text.contains(it) }) return EntityKinds.HISTORY to "History"
        val techWords = listOf(
            "sqlite", "linux", "kernel", "rust", "python", "kotlin", "compiler", "database",
            "cpu", "gpu", "chip", "software", "security", "crypto", "ai", "llm", "server",
            "programming", "open source", "github", "android", "apple", "web", "cloud",
            "startup", "hardware", "dev",
        )
        if (techWords.any { text.contains(it) }) return EntityKinds.TECH to "Tech"
        return EntityKinds.TOPIC to "Hacker News"
    }

    /** Mirrors Python `urlparse(url).netloc.lower().removeprefix("www.")`. */
    internal fun parseSourceHost(rawUrl: String?): String {
        val url = rawUrl?.trim().orEmpty()
        if (url.isEmpty()) return ""
        val authority = runCatching { URI(url).rawAuthority }.getOrNull()
            ?: Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://([^/?#]+)").find(url)?.groupValues?.getOrNull(1)
            ?: return ""
        return authority.lowercase(Locale.ROOT).removePrefix("www.").trim()
    }

    private fun parseLongOrNull(raw: String?): Long? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        return text.toLongOrNull() ?: text.toDoubleOrNull()?.toLong()
    }
}

/** Hacker News Firebase adapter with a bounded per-batch item fan-out and resumable cursor. */
class HackerNewsFirebaseAdapter(
    private val lists: List<String> = listOf("topstories", "newstories"),
    private val itemsPerBatch: Int = 15,
    private val today: LocalDate = currentUtcDate(),
) : EntitySourceAdapter {
    private val cleanLists: List<String> = lists
        .map { cleanSourceText(it, 40).lowercase(Locale.ROOT) }
        .filter { it.isNotEmpty() }

    override val sourceId: String = "hn_firebase"
    override val bucketKey: String = EntityRatePolicies.HN_FIREBASE
    override val defaultCadenceMs: Long = 900_000L
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "Story metadata and links from Hacker News (https://news.ycombinator.com/) via the official Firebase API."

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        if (cleanLists.isEmpty()) {
            return EntitySyncResult.Unavailable("Hacker News Firebase adapter has no configured story lists")
        }
        val (sliceIndex, offset) = parseCursor(cursor?.cursor)
            ?: return EntitySyncResult.Failed("Invalid HN Firebase cursor: ${cursor?.cursor}", retryable = false)
        if (sliceIndex >= cleanLists.size) {
            return EntitySyncResult.Batch(
                entities = emptyList(),
                relations = emptyList(),
                nextCursor = null,
                hasMore = false,
                etag = cursor?.etag,
                lastModified = cursor?.lastModified,
                skippedCount = 0,
                rawCount = 0,
            )
        }
        val listName = cleanLists[sliceIndex]
        val listUrl = "https://hacker-news.firebaseio.com/v0/$listName.json"
        val listRequest = EntityHttpRequest(
            url = listUrl,
            bucket = bucketKey,
            allowRetries = false,
            requireJsonResponse = true,
        )
        val listResult = try {
            httpClient.execute(listRequest)
        } catch (cancelled: CancellationException) {
            throw cancelled
        }
        val ids: List<String> = when (listResult) {
            is EntityHttpResult.NotModified -> return EntitySyncResult.NotModified(
                etag = listResult.etag,
                lastModified = listResult.lastModified,
            )
            is EntityHttpResult.Failure -> return failureToSyncResult(listResult, httpClient, bucketKey)
            is EntityHttpResult.Success -> try {
                HackerNewsParser.parseStoryIds(listResult.body)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val detail = error.message?.replace(Regex("\\s+"), " ")?.trim()?.take(160)
                return EntitySyncResult.Failed(
                    reason = if (detail.isNullOrBlank()) "Invalid Hacker News story list" else detail,
                    retryable = false,
                )
            }
        }
        if (offset >= ids.size) {
            val nextSlice = sliceIndex + 1
            val nextCursor = if (nextSlice < cleanLists.size) SyncCursor(cursor = "$nextSlice:0") else null
            return EntitySyncResult.Batch(
                entities = emptyList(),
                relations = emptyList(),
                nextCursor = nextCursor,
                hasMore = nextCursor != null,
                etag = listResult.etag,
                lastModified = listResult.lastModified,
                skippedCount = 0,
                rawCount = 0,
            )
        }
        val batchLimit = itemsPerBatch.coerceIn(1, 50)
        val endIndex = min(ids.size, offset + batchLimit)
        val itemBodies = ArrayList<String>()
        val requestedIds = ArrayList<String>()
        var consumed = 0
        var transportSkipped = 0
        var rateLimitRetryMs = 0L
        for (id in ids.subList(offset, endIndex)) {
            val itemRequest = EntityHttpRequest(
                url = "https://hacker-news.firebaseio.com/v0/item/$id.json",
                bucket = bucketKey,
                allowRetries = false,
                requireJsonResponse = true,
            )
            val itemResult = try {
                httpClient.execute(itemRequest)
            } catch (cancelled: CancellationException) {
                throw cancelled
            }
            when (itemResult) {
                is EntityHttpResult.Success -> {
                    itemBodies += itemResult.body
                    requestedIds += id
                    consumed += 1
                }
                is EntityHttpResult.NotModified -> {
                    consumed += 1
                    transportSkipped += 1
                }
                is EntityHttpResult.Failure -> {
                    if (itemResult.status == 429 || itemResult.status == 503) {
                        val cooldown = httpClient.cooldownRemainingMs(bucketKey)
                        rateLimitRetryMs = maxOf(itemResult.retryAfterMs, cooldown)
                        if (consumed == 0) {
                            return EntitySyncResult.RateLimited(rateLimitRetryMs)
                        }
                        break
                    }
                    consumed += 1
                    transportSkipped += 1
                }
            }
        }
        val parsed = HackerNewsParser.parseFirebaseItems(itemBodies, requestedIds, today)
        val combined = parsed.copy(
            skippedCount = parsed.skippedCount + transportSkipped,
            rawCount = parsed.rawCount + transportSkipped,
        )
        val nextOffset = offset + consumed
        val nextCursor = when {
            nextOffset < ids.size -> SyncCursor(cursor = "$sliceIndex:$nextOffset")
            sliceIndex + 1 < cleanLists.size -> SyncCursor(cursor = "${sliceIndex + 1}:0")
            else -> null
        }
        return EntitySyncResult.Batch(
            entities = combined.entities,
            relations = combined.relations,
            nextCursor = nextCursor,
            hasMore = nextCursor != null,
            etag = listResult.etag,
            lastModified = listResult.lastModified,
            skippedCount = combined.skippedCount,
            rawCount = combined.rawCount,
        )
    }

    companion object {
        internal fun parseCursor(raw: String?): Pair<Int, Int>? {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return 0 to 0
            val parts = text.split(':', limit = 2)
            val sliceIndex = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: return null
            val offset = if (parts.size > 1) {
                parts[1].trim().toIntOrNull() ?: return null
            } else {
                0
            }
            if (sliceIndex < 0 || offset < 0) return null
            return sliceIndex to offset
        }
    }
}

/** Hacker News Algolia search adapter with bounded page + date-window cursor (1,000-hit cap). */
class HackerNewsAlgoliaAdapter(
    private val keywords: List<String> = DEFAULT_KEYWORDS,
    private val hitsPerPage: Int = 200,
    private val maxPagesPerWindow: Int = 5,
    private val maxDateWindows: Int = 3,
    private val today: LocalDate = currentUtcDate(),
) : EntitySourceAdapter {
    private val cleanKeywords: List<String> = keywords
        .map { cleanSourceText(it, 120) }
        .filter { it.isNotEmpty() }

    override val sourceId: String = "hn_algolia"
    override val bucketKey: String = EntityRatePolicies.HN_ALGOLIA
    override val defaultCadenceMs: Long = 3_600_000L
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "Hacker News search results from the Algolia HN Search API (https://hn.algolia.com/api)."

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        if (cleanKeywords.isEmpty()) {
            return EntitySyncResult.Unavailable("Hacker News Algolia adapter has no configured keyword slices")
        }
        val state = parseCursor(cursor?.cursor)
            ?: return EntitySyncResult.Failed("Invalid HN Algolia cursor: ${cursor?.cursor}", retryable = false)
        if (state.keywordIndex >= cleanKeywords.size) {
            return EntitySyncResult.Batch(
                entities = emptyList(),
                relations = emptyList(),
                nextCursor = null,
                hasMore = false,
                etag = cursor?.etag,
                lastModified = cursor?.lastModified,
                skippedCount = 0,
                rawCount = 0,
            )
        }
        val pageSize = hitsPerPage.coerceIn(1, 1_000)
        val maxPages = maxPagesPerWindow.coerceIn(1, 5)
        val maxWindows = maxDateWindows.coerceIn(1, 20)
        val keyword = cleanKeywords[state.keywordIndex]
        val encodedQuery = URLEncoder.encode(keyword, "UTF-8")
        val url = buildString {
            append("https://hn.algolia.com/api/v1/search?")
            append("query=").append(encodedQuery)
            append("&tags=story")
            append("&hitsPerPage=").append(pageSize)
            append("&page=").append(state.page)
            if (state.before != null) {
                append("&numericFilters=")
                    .append(URLEncoder.encode("created_at_i<${state.before}", "UTF-8"))
            }
        }
        val request = EntityHttpRequest(
            url = url,
            bucket = bucketKey,
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            allowRetries = false,
            requireJsonResponse = true,
        )
        return fetchParsedSource(httpClient, request, bucketKey) { body ->
            val parsed = HackerNewsParser.parseAlgoliaSearch(body, today)
            val hitsInPage = parsed.batch.rawCount
            val consumedInWindow = state.page * pageSize + hitsInPage
            val moreHitsInWindow = parsed.nbHits > consumedInWindow && hitsInPage > 0
            val nextPage = state.page + 1
            val canNextPage = hitsInPage > 0 &&
                nextPage < parsed.nbPages &&
                nextPage < maxPages &&
                nextPage * pageSize < 1_000
            val nextCursor = when {
                canNextPage -> CursorState(
                    keywordIndex = state.keywordIndex,
                    windowIndex = state.windowIndex,
                    page = nextPage,
                    before = state.before,
                )
                moreHitsInWindow &&
                    state.windowIndex + 1 < maxWindows &&
                    parsed.oldestCreatedAtI != null &&
                    parsed.oldestCreatedAtI > 0L -> CursorState(
                    keywordIndex = state.keywordIndex,
                    windowIndex = state.windowIndex + 1,
                    page = 0,
                    before = parsed.oldestCreatedAtI,
                )
                state.keywordIndex + 1 < cleanKeywords.size -> CursorState(
                    keywordIndex = state.keywordIndex + 1,
                    windowIndex = 0,
                    page = 0,
                    before = null,
                )
                else -> null
            }
            AdapterPage(
                parsed = parsed.batch,
                nextCursor = nextCursor?.toSyncCursor(),
                hasMore = nextCursor != null,
            )
        }
    }

    internal data class CursorState(
        val keywordIndex: Int,
        val windowIndex: Int,
        val page: Int,
        val before: Long?,
    ) {
        fun toSyncCursor(): SyncCursor = SyncCursor(
            cursor = if (before == null) {
                "$keywordIndex:$windowIndex:$page"
            } else {
                "$keywordIndex:$windowIndex:$page:$before"
            },
        )
    }

    companion object {
        /** Exact keyword list from collect_hn (Algolia) in scripts/generate_entity_seed.py. */
        val DEFAULT_KEYWORDS: List<String> = listOf(
            "sqlite", "python", "rust", "linux", "compiler", "database",
            "physics", "astronomy", "biology", "machine learning",
            "startup", "security", "hardware", "open source",
        )

        internal fun parseCursor(raw: String?): CursorState? {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return CursorState(0, 0, 0, null)
            val parts = text.split(':')
            if (parts.size < 3) return null
            val keywordIndex = parts[0].trim().toIntOrNull() ?: return null
            val windowIndex = parts[1].trim().toIntOrNull() ?: return null
            val page = parts[2].trim().toIntOrNull() ?: return null
            val beforeRaw = parts.getOrNull(3)?.trim().orEmpty()
            val before = if (beforeRaw.isEmpty()) null else (beforeRaw.toLongOrNull() ?: return null)
            if (keywordIndex < 0 || windowIndex < 0 || page < 0) return null
            if (before != null && before <= 0L) return null
            return CursorState(keywordIndex, windowIndex, page, before)
        }
    }
}

private suspend fun failureToSyncResult(
    failure: EntityHttpResult.Failure,
    httpClient: EntityHttpClient,
    bucketKey: String,
): EntitySyncResult {
    if (failure.status == 429 || failure.status == 503) {
        val persistedCooldown = httpClient.cooldownRemainingMs(bucketKey)
        return EntitySyncResult.RateLimited(maxOf(failure.retryAfterMs, persistedCooldown))
    }
    return EntitySyncResult.Failed(reason = failure.error, retryable = failure.retryable)
}
