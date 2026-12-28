package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityKinds
import kotlinx.serialization.json.JsonObject
import java.time.LocalDate

/** Pure Steam Store `api/appdetails` parser; skips `success:false` entries cleanly. */
object SteamStoreParser {
    fun parseAppDetails(body: String, today: LocalDate = currentUtcDate()): ParsedSourceBatch {
        val root = parseSourceJson(body)
        val objectRoot = root as? JsonObject
            ?: throw EntityParseException("Steam Store response is not an appid-keyed object")
        val rawCount = objectRoot.size
        if (rawCount == 0) {
            return ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0)
        }
        val builder = EntityBatchBuilder(today)
        var skipped = 0
        for (appidKey in objectRoot.keys.sorted()) {
            val entry = objectRoot[appidKey] as? JsonObject
            if (entry == null || !entry.sourceBoolean("success")) {
                skipped += 1
                continue
            }
            val data = entry.sourceObject("data")
            if (data == null) {
                skipped += 1
                continue
            }
            val name = cleanSourceText(data.sourceString("name"))
            if (name.isEmpty()) {
                skipped += 1
                continue
            }
            val appid = cleanSourceText(appidKey, 40)
                .ifBlank { cleanSourceText(data.sourceString("steam_appid"), 40) }
            if (appid.isEmpty()) {
                skipped += 1
                continue
            }

            val genres = data.sourceArray("genres")
                ?.mapNotNull { element ->
                    val obj = element as? JsonObject ?: return@mapNotNull null
                    cleanSourceText(obj.sourceString("description")).ifBlank { null }
                }
                .orEmpty()
            val developers = data.sourceArray("developers")
                ?.mapNotNull { cleanSourceText(it.sourceString()).ifBlank { null } }
                .orEmpty()
            val publishers = data.sourceArray("publishers")
                ?.mapNotNull { cleanSourceText(it.sourceString()).ifBlank { null } }
                .orEmpty()
            val steamCategories = data.sourceArray("categories")
                ?.mapNotNull { element ->
                    val obj = element as? JsonObject ?: return@mapNotNull null
                    cleanSourceText(obj.sourceString("description")).ifBlank { null }
                }
                .orEmpty()

            val releaseDateObj = data.sourceObject("release_date")
            val dateRaw = releaseDateObj?.sourceString("date")
            val comingSoon = releaseDateObj?.sourceBoolean("coming_soon") == true
            val releaseYear = parseSourceYear(dateRaw)
            val releaseIso = parseSourceDateIso(dateRaw)

            val gameKey = builder.add(
                source = SOURCE_ID,
                sourceId = appid,
                nameRaw = name,
                kindRaw = EntityKinds.GAME,
                categories = listOf("Games", "Steam") + genres,
                tags = developers + publishers + genres + steamCategories,
                aliases = emptyList(),
                popularity = 0.55,
                releaseYear = releaseYear,
                releaseDate = releaseIso,
                status = if (comingSoon) "upcoming" else null,
                comingSoon = comingSoon,
            )
            if (gameKey == null) {
                skipped += 1
                continue
            }
            for (genre in genres) {
                val genreKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = relatedSourceId(genre),
                    name = genre,
                    kind = EntityKinds.TOPIC,
                    categories = listOf("Genre", "Games"),
                    popularity = 0.25,
                )
                builder.relate(gameKey, "genre", genreKey, 0.7)
            }
            for (developer in developers) {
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
            for (publisher in publishers) {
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
        }
        return builder.build(skippedCount = skipped, rawCount = rawCount)
    }

    private const val SOURCE_ID = "steam_store"
}

/** Steam Store appdetails enrichment adapter; feeds configured or cursor-supplied app IDs. */
class SteamStoreAdapter(
    appIds: List<String> = emptyList(),
    private val batchSize: Int = 20,
    private val today: LocalDate = currentUtcDate(),
) : EntitySourceAdapter {
    private val configuredAppIds: List<String> = appIds
        .map { cleanSourceText(it, 40) }
        .filter { it.isNotEmpty() }

    override val sourceId: String = "steam_store"
    override val bucketKey: String = EntityRatePolicies.STEAM_STORE
    override val defaultCadenceMs: Long = 3_600_000L // cache-control: public,max-age=3600
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "Data from the Steam Store API (https://store.steampowered.com/); Steam is a trademark of Valve Corporation."

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        val token = cursor?.cursor?.trim().orEmpty()
        val requestedIds: List<String>
        val pageNextCursor: SyncCursor?

        if (configuredAppIds.isNotEmpty()) {
            val start = if (token.isEmpty()) {
                0
            } else {
                (token.toIntOrNull() ?: 0).coerceIn(0, configuredAppIds.size)
            }
            val pageSize = batchSize.coerceAtLeast(1)
            requestedIds = configuredAppIds.drop(start).take(pageSize)
            if (requestedIds.isEmpty()) {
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
            val nextIndex = start + requestedIds.size
            pageNextCursor = if (nextIndex < configuredAppIds.size) {
                SyncCursor(cursor = nextIndex.toString())
            } else {
                null
            }
        } else {
            if (token.isEmpty()) {
                return EntitySyncResult.Unavailable(
                    "Steam Store enrichment requires configured app IDs or an appid cursor",
                )
            }
            requestedIds = token.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            pageNextCursor = null
        }

        val safeIds = requestedIds.filter { id -> id.isNotEmpty() && id.all { it.isDigit() } }
        if (safeIds.isEmpty()) {
            return EntitySyncResult.Failed("Invalid Steam app ID", retryable = false)
        }
        val request = EntityHttpRequest(
            url = "https://store.steampowered.com/api/appdetails?appids=${safeIds.joinToString(",")}&l=english",
            bucket = bucketKey,
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            requireJsonResponse = true,
        )
        return fetchParsedSource(httpClient, request, bucketKey) { body ->
            val parsed = SteamStoreParser.parseAppDetails(body, today)
            AdapterPage(
                parsed = parsed,
                nextCursor = pageNextCursor,
                hasMore = pageNextCursor != null,
            )
        }
    }
}
