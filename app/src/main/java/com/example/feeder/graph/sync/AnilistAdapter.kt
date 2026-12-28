package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityKinds
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.LocalDate
import kotlin.math.max
import kotlin.math.min

data class AnilistParsedPage(
    val batch: ParsedSourceBatch,
    val hasNextPage: Boolean,
    val currentPage: Int? = null,
)

/** Pure AniList GraphQL `Page.media` parser matching the 2.3 seed keying/scoring. */
object AnilistParser {
    private val POPULARITY_ANCHORS: List<Pair<Double, Double>> = listOf(
        1.0 to 0.03,
        5_000.0 to 0.24,
        50_000.0 to 0.50,
        500_000.0 to 0.85,
        1_000_000.0 to 0.98,
    )
    private val FAVOURITE_ANCHORS: List<Pair<Double, Double>> = listOf(
        0.0 to 0.05,
        100.0 to 0.3,
        1_000.0 to 0.55,
        10_000.0 to 0.85,
    )

    fun parsePage(body: String, today: LocalDate = currentUtcDate()): AnilistParsedPage {
        val root = parseSourceJson(body) as? JsonObject
            ?: throw EntityParseException("AniList response is not a JSON object")
        val data = root.sourceObject("data")
        val page = data?.sourceObject("Page")
        if (page == null) {
            val errors = root.sourceArray("errors")
            val message = errors
                ?.firstOrNull()
                ?.let { (it as? JsonObject)?.sourceString("message") }
                ?.takeIf { it.isNotBlank() }
            throw EntityParseException(
                message ?: "AniList response is missing data.Page",
            )
        }
        val pageInfo = page.sourceObject("pageInfo")
        val hasNextPage = pageInfo?.sourceBoolean("hasNextPage") == true
        val currentPage = pageInfo?.sourceString("currentPage")?.trim()?.toIntOrNull()
        val mediaArray = page.sourceArray("media") ?: JsonArray(emptyList())
        val rawCount = mediaArray.size
        if (rawCount == 0) {
            return AnilistParsedPage(
                batch = ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0),
                hasNextPage = hasNextPage,
                currentPage = currentPage,
            )
        }
        val builder = EntityBatchBuilder(today)
        var skipped = 0

        for (element in mediaArray) {
            val media = element as? JsonObject
            if (media == null) {
                skipped += 1
                continue
            }
            val title = media.sourceObject("title")
            val name = firstNonBlank(
                title?.sourceString("english"),
                title?.sourceString("romaji"),
                title?.sourceString("native"),
            )
            val animeId = media.sourceString("id")?.trim().orEmpty()
            if (name.isEmpty() || animeId.isEmpty()) {
                skipped += 1
                continue
            }
            val aliases = ArrayList<String>()
            listOfNotNull(title?.sourceString("romaji"), title?.sourceString("native"))
                .map { cleanSourceText(it) }
                .filterTo(aliases) { it.isNotEmpty() }
            media.sourceArray("synonyms")?.forEach { synonym ->
                val clean = cleanSourceText(synonym.sourceString())
                if (clean.isNotEmpty()) aliases += clean
            }
            val genres = (media.sourceArray("genres") ?: JsonArray(emptyList()))
                .mapNotNull { cleanSourceText(it.sourceString()).ifBlank { null } }
            val tagNames = (media.sourceArray("tags") ?: JsonArray(emptyList()))
                .mapNotNull { tagElement ->
                    val tag = tagElement as? JsonObject ?: return@mapNotNull null
                    cleanSourceText(tag.sourceString("name")).ifBlank { null }
                }
            val startDate = media.sourceObject("startDate")
            val yearRaw = startDate?.sourceString("year")?.takeIf { it.isNotBlank() }
                ?: media.sourceString("seasonYear")?.takeIf { it.isNotBlank() }
            val year = yearRaw?.trim()?.toIntOrNull()
            val month = startDate?.sourceString("month")?.trim()?.toIntOrNull()
            val day = startDate?.sourceString("day")?.trim()?.toIntOrNull()
            val releaseDate = if (year != null && month != null && day != null) {
                try {
                    LocalDate.of(year, month, day).toString()
                } catch (_: java.time.DateTimeException) {
                    null
                }
            } else {
                null
            }
            val popularityRaw = media.sourceString("popularity")?.trim()?.toDoubleOrNull() ?: 0.0
            var popularity = logScore(popularityRaw, POPULARITY_ANCHORS)
            val favourites = media.sourceString("favourites")?.trim()?.toDoubleOrNull()
            if (favourites != null && favourites > 0.0) {
                popularity = max(
                    popularity,
                    min(0.98, logScore(favourites, FAVOURITE_ANCHORS)),
                )
            }
            val status = cleanSourceText(media.sourceString("status"), 40)
            val format = cleanSourceText(media.sourceString("format"))

            val categories = ArrayList<String>()
            categories += listOf("Anime", "Media")
            categories += genres
            val tags = ArrayList<String>()
            tags += genres
            tags += tagNames.take(8)
            if (format.isNotEmpty()) tags += format

            val key = builder.add(
                source = SOURCE_ID,
                sourceId = animeId,
                nameRaw = name,
                kindRaw = EntityKinds.ANIME,
                categories = categories,
                tags = tags,
                aliases = aliases,
                popularity = popularity,
                releaseYear = year,
                releaseDate = releaseDate,
                status = status.ifBlank { null },
            )
            if (key == null) {
                skipped += 1
                continue
            }
            for (genre in genres.take(6)) {
                val genreKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = relatedSourceId(genre),
                    name = genre,
                    kind = EntityKinds.TOPIC,
                    categories = listOf("Genre", "Anime"),
                    popularity = 0.24,
                )
                builder.relate(key, "genre", genreKey, 0.78)
            }
            val studios = media.sourceObject("studios")
                ?.sourceArray("nodes")
                ?: JsonArray(emptyList())
            for (studioElement in studios.take(4)) {
                val studio = studioElement as? JsonObject ?: continue
                val studioName = cleanSourceText(studio.sourceString("name"))
                if (studioName.isEmpty()) continue
                val studioId = studio.sourceString("id")?.trim().orEmpty()
                val studioKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = studioId.ifBlank { relatedSourceId(studioName) },
                    name = studioName,
                    kind = EntityKinds.CREATOR,
                    categories = listOf("Creator", "Studio", "Anime"),
                    popularity = 0.28,
                )
                builder.relate(key, "studio", studioKey, 0.85)
            }
            for (tag in tagNames.take(3)) {
                val tagKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = relatedSourceId(tag),
                    name = tag,
                    kind = EntityKinds.TOPIC,
                    categories = listOf("Tag", "Anime"),
                    popularity = 0.18,
                )
                builder.relate(key, "tag", tagKey, 0.55)
            }
        }
        return AnilistParsedPage(
            batch = builder.build(skippedCount = skipped, rawCount = rawCount),
            hasNextPage = hasNextPage,
            currentPage = currentPage,
        )
    }

    private fun firstNonBlank(vararg values: String?): String {
        for (value in values) {
            val cleaned = cleanSourceText(value)
            if (cleaned.isNotEmpty()) return cleaned
        }
        return ""
    }

    private const val SOURCE_ID = "anilist"
}

/** AniList GraphQL POST adapter using the existing 30 req/min bucket. */
class AnilistAdapter(
    private val perPage: Int = 50,
    private val today: LocalDate = currentUtcDate(),
) : EntitySourceAdapter {
    override val sourceId: String = "anilist"
    override val bucketKey: String = EntityRatePolicies.ANILIST
    override val defaultCadenceMs: Long = 3_600_000L
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "Anime metadata from AniList (https://anilist.co/) GraphQL API."

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        val page = cursor?.cursor?.trim()?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val pageSize = perPage.coerceIn(1, 50)
        val payload = buildJsonObject {
            put("query", JsonPrimitive(GRAPHQL_QUERY))
            put(
                "variables",
                buildJsonObject {
                    put("page", JsonPrimitive(page))
                    put("perPage", JsonPrimitive(pageSize))
                },
            )
        }.toString()
        val request = EntityHttpRequest(
            url = "https://graphql.anilist.co",
            method = "POST",
            body = payload,
            bucket = bucketKey,
            contentType = "application/json; charset=UTF-8",
            requireJsonResponse = true,
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
        )
        return fetchParsedSource(httpClient, request, bucketKey) { body ->
            val parsed = AnilistParser.parsePage(body, today)
            val hasMore = parsed.hasNextPage && parsed.batch.rawCount > 0
            AdapterPage(
                parsed = parsed.batch,
                nextCursor = if (hasMore) SyncCursor(cursor = (page + 1).toString()) else null,
                hasMore = hasMore,
            )
        }
    }

    companion object {
        private val GRAPHQL_QUERY = """
            query (${'$'}page: Int, ${'$'}perPage: Int) {
              Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                pageInfo { hasNextPage currentPage }
                media(type: ANIME, sort: POPULARITY_DESC) {
                  id
                  title { romaji english native }
                  synonyms
                  format
                  episodes
                  status
                  startDate { year month day }
                  seasonYear
                  popularity
                  favourites
                  averageScore
                  genres
                  tags { name rank }
                  studios { nodes { id name } }
                }
              }
            }
        """.trimIndent()
    }
}
