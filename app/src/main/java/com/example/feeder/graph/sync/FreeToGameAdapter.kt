package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityKinds
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.time.LocalDate

/** Pure FreeToGame `/api/games` array parser. */
object FreeToGameParser {
    fun parseGames(body: String, today: LocalDate = currentUtcDate()): ParsedSourceBatch {
        val root = parseSourceJson(body)
        val array = root as? JsonArray
            ?: throw EntityParseException("FreeToGame response is not a JSON array")
        val rawCount = array.size
        if (rawCount == 0) {
            return ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0)
        }
        val builder = EntityBatchBuilder(today)
        var skipped = 0
        for (element in array) {
            val row = element as? JsonObject
            if (row == null) {
                skipped += 1
                continue
            }
            val name = cleanSourceText(row.sourceString("title"))
            val gameId = row.sourceString("id")?.trim().orEmpty()
            if (name.isEmpty() || gameId.isEmpty()) {
                skipped += 1
                continue
            }
            val genre = cleanSourceText(row.sourceString("genre"))
            val developer = cleanSourceText(row.sourceString("developer"))
            val publisher = cleanSourceText(row.sourceString("publisher"))
            val platform = cleanSourceText(row.sourceString("platform"))
            val releaseDateRaw = row.sourceString("release_date")
            val popularity = 0.16 + 0.22 * stableHash01("freetogame:$gameId:$name")

            val categories = ArrayList<String>()
            categories += listOf("Games", "FreeToGame")
            if (genre.isNotEmpty()) categories += genre
            if (platform.isNotEmpty()) categories += platform
            val tags = listOf(genre, platform, developer, publisher).filter { it.isNotEmpty() }

            val gameKey = builder.add(
                source = SOURCE_ID,
                sourceId = gameId,
                nameRaw = name,
                kindRaw = EntityKinds.GAME,
                categories = categories,
                tags = tags,
                aliases = emptyList(),
                popularity = popularity,
                releaseYear = parseSourceYear(releaseDateRaw),
                releaseDate = parseSourceDateIso(releaseDateRaw),
            )
            if (gameKey == null) {
                skipped += 1
                continue
            }
            if (genre.isNotEmpty()) {
                val genreKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = relatedSourceId(genre),
                    name = genre,
                    kind = EntityKinds.TOPIC,
                    categories = listOf("Genre", "Games"),
                    popularity = 0.22,
                )
                builder.relate(gameKey, "genre", genreKey, 0.75)
            }
            if (developer.isNotEmpty() && !SteamSpyParser.isUnknownCreator(developer)) {
                val developerKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = relatedSourceId(developer),
                    name = developer,
                    kind = EntityKinds.CREATOR,
                    categories = listOf("Creator", "Developer", "Games"),
                    popularity = 0.25,
                )
                builder.relate(gameKey, "developer", developerKey, 0.85)
            }
            if (publisher.isNotEmpty() && !SteamSpyParser.isUnknownCreator(publisher)) {
                val publisherKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = relatedSourceId(publisher),
                    name = publisher,
                    kind = EntityKinds.CREATOR,
                    categories = listOf("Creator", "Publisher", "Games"),
                    popularity = 0.25,
                )
                builder.relate(gameKey, "publisher", publisherKey, 0.75)
            }
            if (platform.isNotEmpty()) {
                val platformKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = relatedSourceId(platform),
                    name = platform,
                    kind = EntityKinds.TOPIC,
                    categories = listOf("Platform", "Games"),
                    popularity = 0.22,
                )
                builder.relate(gameKey, "platform", platformKey, 0.6)
            }
        }
        return builder.build(skippedCount = skipped, rawCount = rawCount)
    }

    private const val SOURCE_ID = "freetogame"
}

/** FreeToGame release-date listing adapter (attribution required in UI/docs). */
class FreeToGameAdapter(
    private val today: LocalDate = currentUtcDate(),
) : EntitySourceAdapter {
    override val sourceId: String = "freetogame"
    override val bucketKey: String = EntityRatePolicies.FREETOGAME
    override val defaultCadenceMs: Long = 86_400_000L // cache-control: max-age=86400
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "Game data provided by FreeToGame (https://www.freetogame.com/) — attribution required."

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        val request = EntityHttpRequest(
            url = "https://www.freetogame.com/api/games?sort-by=release-date",
            bucket = bucketKey,
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            requireJsonResponse = true,
        )
        return fetchParsedSource(httpClient, request, bucketKey) { body ->
            val parsed = FreeToGameParser.parseGames(body, today)
            AdapterPage(
                parsed = parsed,
                nextCursor = null,
                hasMore = false,
            )
        }
    }
}
