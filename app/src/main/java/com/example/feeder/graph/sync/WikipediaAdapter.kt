package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityKinds
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URLEncoder
import java.time.LocalDate
import java.util.Locale

data class WikipediaQuerySpec(
    val query: String,
    val kind: String,
    val group: String,
)

/** Pure Wikipedia Action API `list=search` parser matching collect_wikipedia in the seed builder. */
object WikipediaParser {
    internal val WORDCOUNT_ANCHORS: List<Pair<Double, Double>> = listOf(
        100.0 to 0.04,
        500.0 to 0.15,
        2_000.0 to 0.32,
        10_000.0 to 0.55,
        50_000.0 to 0.75,
        200_000.0 to 0.92,
    )

    fun parseSearch(
        body: String,
        query: String,
        kind: String,
        group: String,
        today: LocalDate = currentUtcDate(),
    ): ParsedSourceBatch {
        val root = parseSourceJson(body) as? JsonObject
            ?: throw EntityParseException("Wikipedia response is not a JSON object")
        val queryObj = root.sourceObject("query")
        val search = queryObj?.sourceArray("search") ?: JsonArray(emptyList())
        val rawCount = search.size
        if (rawCount == 0) {
            return ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0)
        }
        val redirectAliases = HashMap<String, MutableList<String>>()
        queryObj?.sourceArray("redirects")?.forEach { element ->
            val redirect = element as? JsonObject ?: return@forEach
            val from = cleanSourceText(redirect.sourceString("from"))
            val to = cleanSourceText(redirect.sourceString("to"))
            if (from.isNotEmpty() && to.isNotEmpty()) {
                redirectAliases.getOrPut(to.lowercase(Locale.ROOT)) { ArrayList() } += from
            }
        }
        val builder = EntityBatchBuilder(today)
        var skipped = 0
        for (element in search) {
            val row = element as? JsonObject
            if (row == null) {
                skipped += 1
                continue
            }
            val title = cleanSourceText(row.sourceString("title"))
            if (title.isEmpty() || title.length < 2) {
                skipped += 1
                continue
            }
            val low = title.lowercase(Locale.ROOT)
            if (low.startsWith("list of ") || low.contains("(disambiguation)")) {
                skipped += 1
                continue
            }
            val pageid = row.sourceString("pageid")?.trim().orEmpty()
            if (pageid.isEmpty()) {
                skipped += 1
                continue
            }
            val wordcount = row.sourceString("wordcount")?.trim()?.toDoubleOrNull() ?: 0.0
            val popularity = logScore(wordcount, WORDCOUNT_ANCHORS)
            val aliases = ArrayList<String>()
            redirectAliases[low]?.let { aliases += it }
            row.sourceArray("redirects")?.forEach { aliasElement ->
                val alias = cleanSourceText(aliasElement.sourceString())
                if (alias.isNotEmpty()) aliases += alias
            }
            val redirectElement = row["redirect"]
            if (redirectElement is JsonPrimitive && redirectElement.isString) {
                val alias = cleanSourceText(redirectElement.content)
                if (alias.isNotEmpty()) aliases += alias
            }
            val key = builder.add(
                source = "wikipedia",
                sourceId = pageid,
                nameRaw = title,
                kindRaw = kind,
                categories = listOf(group, "Wikipedia"),
                tags = listOf(query, group, "wikipedia"),
                aliases = aliases,
                popularity = popularity,
            )
            if (key == null) skipped += 1
        }
        return builder.build(skippedCount = skipped, rawCount = rawCount)
    }
}

/** Wikipedia Action API search adapter over the bounded WIKIPEDIA_QUERIES slices. */
class WikipediaAdapter(
    private val queries: List<WikipediaQuerySpec> = DEFAULT_QUERIES,
    private val today: LocalDate = currentUtcDate(),
) : EntitySourceAdapter {
    override val sourceId: String = "wikipedia"
    override val bucketKey: String = EntityRatePolicies.WIKIPEDIA
    override val defaultCadenceMs: Long = 86_400_000L
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "Wikipedia metadata from Wikimedia (https://en.wikipedia.org/) — text available under CC BY-SA 4.0."

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        if (queries.isEmpty()) {
            return EntitySyncResult.Unavailable("Wikipedia adapter has no configured search slices")
        }
        val rawCursor = cursor?.cursor?.trim().orEmpty()
        val index = if (rawCursor.isEmpty()) {
            0
        } else {
            val parsed = rawCursor.toIntOrNull()
                ?: return EntitySyncResult.Failed("Invalid Wikipedia cursor: $rawCursor", retryable = false)
            if (parsed < 0) {
                return EntitySyncResult.Failed("Invalid Wikipedia cursor: $rawCursor", retryable = false)
            }
            parsed
        }
        if (index >= queries.size) {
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
        val slice = queries[index]
        val encodedQuery = URLEncoder.encode(slice.query, "UTF-8")
        val encodedProps = URLEncoder.encode("size|wordcount|timestamp", "UTF-8")
        val url = "https://en.wikipedia.org/w/api.php?action=query&list=search" +
            "&srsearch=$encodedQuery&srlimit=500&srprop=$encodedProps&format=json"
        val request = EntityHttpRequest(
            url = url,
            bucket = bucketKey,
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            allowRetries = false,
            requireJsonResponse = true,
        )
        val nextIndex = index + 1
        val nextCursor = if (nextIndex < queries.size) {
            SyncCursor(cursor = nextIndex.toString())
        } else {
            null
        }
        return fetchParsedSource(httpClient, request, bucketKey) { body ->
            val parsed = WikipediaParser.parseSearch(
                body = body,
                query = slice.query,
                kind = slice.kind,
                group = slice.group,
                today = today,
            )
            AdapterPage(
                parsed = parsed,
                nextCursor = nextCursor,
                hasMore = nextCursor != null,
            )
        }
    }

    companion object {
        /** Exact WIKIPEDIA_QUERIES list from scripts/generate_entity_seed.py. */
        val DEFAULT_QUERIES: List<WikipediaQuerySpec> = listOf(
            WikipediaQuerySpec("history", EntityKinds.HISTORY, "History"),
            WikipediaQuerySpec("ancient history", EntityKinds.HISTORY, "History"),
            WikipediaQuerySpec("medieval history", EntityKinds.HISTORY, "History"),
            WikipediaQuerySpec("world war", EntityKinds.HISTORY, "History"),
            WikipediaQuerySpec("archaeology", EntityKinds.HISTORY, "History"),
            WikipediaQuerySpec("physics", EntityKinds.SCIENCE, "Science"),
            WikipediaQuerySpec("chemistry", EntityKinds.SCIENCE, "Science"),
            WikipediaQuerySpec("biology", EntityKinds.SCIENCE, "Science"),
            WikipediaQuerySpec("astronomy", EntityKinds.SCIENCE, "Science"),
            WikipediaQuerySpec("mathematics", EntityKinds.SCIENCE, "Science"),
            WikipediaQuerySpec("neuroscience", EntityKinds.SCIENCE, "Science"),
            WikipediaQuerySpec("computer science", EntityKinds.TECH, "Tech"),
            WikipediaQuerySpec("software engineering", EntityKinds.TECH, "Tech"),
            WikipediaQuerySpec("artificial intelligence", EntityKinds.TECH, "Tech"),
            WikipediaQuerySpec("cryptography", EntityKinds.TECH, "Tech"),
            WikipediaQuerySpec("robotics", EntityKinds.TECH, "Tech"),
            WikipediaQuerySpec("philosophy", EntityKinds.HISTORY, "Philosophy"),
            WikipediaQuerySpec("geography", EntityKinds.PLACE, "Geography"),
            WikipediaQuerySpec("economics", EntityKinds.HISTORY, "Economics"),
            WikipediaQuerySpec("linguistics", EntityKinds.SCIENCE, "Linguistics"),
        )
    }
}
