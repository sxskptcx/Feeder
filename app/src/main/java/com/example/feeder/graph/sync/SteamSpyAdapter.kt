package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityKinds
import kotlinx.serialization.json.JsonObject
import java.time.LocalDate

/** Pure SteamSpy `request=all` parser (appid-keyed JSON object, matching Phase 2.2 probes). */
object SteamSpyParser {
    private val OWNER_ANCHORS: List<Pair<Double, Double>> = listOf(
        100.0 to 0.03,
        10_000.0 to 0.22,
        100_000.0 to 0.42,
        1_000_000.0 to 0.60,
        10_000_000.0 to 0.78,
        200_000_000.0 to 0.98,
    )

    fun parseAll(body: String, today: LocalDate = currentUtcDate()): ParsedSourceBatch {
        val root = parseSourceJson(body)
        val objectRoot = root as? JsonObject
            ?: throw EntityParseException("SteamSpy response is not an appid-keyed JSON object")
        val rawCount = objectRoot.size
        if (rawCount == 0) {
            return ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0)
        }
        val builder = EntityBatchBuilder(today)
        var skipped = 0

        // Mirror sorted(data.values(), key=lambda row: str(row.get("appid", ""))).
        val entries = objectRoot.values.sortedBy { element ->
            (element as? JsonObject)?.sourceString("appid")?.trim().orEmpty()
        }
        for (element in entries) {
            val row = element as? JsonObject
            if (row == null) {
                skipped += 1
                continue
            }
            val appid = row.sourceString("appid")?.trim().orEmpty()
            val name = cleanSourceText(row.sourceString("name"))
            if (appid.isEmpty() || name.isEmpty()) {
                skipped += 1
                continue
            }
            val ownersProxy = parseOwnersProxy(row.sourceString("owners"))
            val popularity = logScore(ownersProxy.toDouble(), OWNER_ANCHORS)
            val developer = cleanSourceText(row.sourceString("developer"))
            val publisher = cleanSourceText(row.sourceString("publisher"))
            val genre = cleanSourceText(row.sourceString("genre"))
            val releaseYear = parseSourceYear(row.sourceString("release_date"))

            val categories = ArrayList<String>()
            categories += listOf("Games", "Steam")
            if (genre.isNotEmpty()) {
                categories += genre.split(",").map { cleanSourceText(it) }.filter { it.isNotEmpty() }.take(4)
            }
            val tags = ArrayList<String>()
            tags += "steamspy"
            (row["tags"] as? JsonObject)?.keys?.take(8)?.forEach { tag ->
                val cleanTag = cleanSourceText(tag)
                if (cleanTag.isNotEmpty()) tags += cleanTag
            }
            val isFree = row.sourceBoolean("is_free") || row.sourceString("price") == "0"
            if (isFree) tags += "free"

            val gameKey = builder.add(
                source = SOURCE_ID,
                sourceId = appid,
                nameRaw = name,
                kindRaw = EntityKinds.GAME,
                categories = categories,
                tags = tags,
                aliases = emptyList(),
                popularity = popularity,
                releaseYear = releaseYear,
            )
            if (gameKey == null) {
                skipped += 1
                continue
            }
            if (developer.isNotEmpty() && !isUnknownCreator(developer)) {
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
            if (publisher.isNotEmpty() && !isUnknownCreator(publisher)) {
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
            if (genre.isNotEmpty()) {
                for (part in genre.split(",").take(4)) {
                    val cleanGenre = cleanSourceText(part)
                    if (cleanGenre.isEmpty()) continue
                    val genreKey = builder.addRelated(
                        source = SOURCE_ID,
                        sourceId = relatedSourceId(cleanGenre),
                        name = cleanGenre,
                        kind = EntityKinds.TOPIC,
                        categories = listOf("Genre", "Games"),
                        popularity = 0.25,
                    )
                    builder.relate(gameKey, "genre", genreKey, 0.7)
                }
            }
        }
        return builder.build(skippedCount = skipped, rawCount = rawCount)
    }

    internal fun isUnknownCreator(value: String): Boolean {
        val lower = value.trim().lowercase()
        return lower == "n/a" || lower == "unknown"
    }

    private const val SOURCE_ID = "steamspy"
}

/** SteamSpy adapter using the `steamspy:all` 1 req/60s bucket. */
class SteamSpyAdapter(
    private val today: LocalDate = currentUtcDate(),
) : EntitySourceAdapter {
    override val sourceId: String = "steamspy"
    override val bucketKey: String = EntityRatePolicies.STEAMSPY_ALL
    override val defaultCadenceMs: Long = 86_400_000L // cache-control: max-age=86400
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "Data from SteamSpy (https://steamspy.com/), based on public Steam information."

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        val page = cursor?.cursor?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val request = EntityHttpRequest(
            url = "https://steamspy.com/api.php?request=all&page=$page",
            bucket = bucketKey,
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            requireJsonResponse = true,
        )
        return fetchParsedSource(httpClient, request, bucketKey) { body ->
            val parsed = SteamSpyParser.parseAll(body, today)
            val hasMore = parsed.rawCount > 0
            AdapterPage(
                parsed = parsed,
                nextCursor = if (hasMore) SyncCursor(cursor = (page + 1).toString()) else null,
                hasMore = hasMore,
            )
        }
    }
}
