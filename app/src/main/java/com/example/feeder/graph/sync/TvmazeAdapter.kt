package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityKinds
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.time.LocalDate
import kotlin.math.max
import kotlin.math.min

/** Pure TVmaze `/shows?page=N` + `/updates/shows` parser matching the 2.3 seed formulas. */
object TvmazeParser {
    private val WEIGHT_ANCHORS: List<Pair<Double, Double>> = listOf(
        0.0 to 0.04,
        5.0 to 0.20,
        20.0 to 0.40,
        50.0 to 0.65,
        100.0 to 0.88,
        200.0 to 0.98,
    )

    fun parseShows(body: String, today: LocalDate = currentUtcDate()): ParsedSourceBatch {
        val root = parseSourceJson(body)
        val array = root as? JsonArray
            ?: throw EntityParseException("TVmaze shows response is not a JSON array")
        return parseShowArray(array, today)
    }

    fun parseShow(body: String, today: LocalDate = currentUtcDate()): ParsedSourceBatch {
        val root = parseSourceJson(body)
        val obj = root as? JsonObject
            ?: throw EntityParseException("TVmaze show response is not a JSON object")
        return parseShowArray(JsonArray(listOf(obj)), today)
    }

    fun parseUpdateIds(body: String): List<Long> {
        val root = parseSourceJson(body)
        val array = root as? JsonArray
            ?: throw EntityParseException("TVmaze updates response is not a JSON array")
        return array.mapNotNull { element ->
            element.sourceString()?.trim()?.toLongOrNull()
        }.distinct()
    }

    private fun parseShowArray(array: JsonArray, today: LocalDate): ParsedSourceBatch {
        val rawCount = array.size
        if (rawCount == 0) {
            return ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0)
        }
        val builder = EntityBatchBuilder(today)
        var skipped = 0

        for (element in array) {
            val show = element as? JsonObject
            if (show == null) {
                skipped += 1
                continue
            }
            val name = cleanSourceText(show.sourceString("name"))
            val showId = show.sourceString("id")?.trim().orEmpty()
            if (name.isEmpty() || showId.isEmpty()) {
                skipped += 1
                continue
            }
            val genres = (show.sourceArray("genres") ?: JsonArray(emptyList()))
                .mapNotNull { cleanSourceText(it.sourceString()).ifBlank { null } }
            val weight = show.sourceString("weight")?.trim()?.toDoubleOrNull() ?: 0.0
            val ratingAverage = show.sourceObject("rating")
                ?.sourceString("average")
                ?.trim()
                ?.toDoubleOrNull()
            var popularity = logScore(weight, WEIGHT_ANCHORS)
            if (ratingAverage != null && ratingAverage != 0.0) {
                popularity = max(popularity, min(0.95, ratingAverage / 10.0 * 0.7))
            }
            val premieredRaw = show.sourceString("premiered")
            val premiered = parseSourceDateIso(premieredRaw) ?: premieredRaw?.trim().orEmpty()
            val releaseYear = parseSourceYear(premiered.ifBlank { null })
            val releaseDate = parseSourceDateIso(premieredRaw)
            val status = cleanSourceText(show.sourceString("status"), 40)
            val network = firstNetworkName(show)
            val externalType = cleanSourceText(show.sourceString("type"))
            val language = cleanSourceText(show.sourceString("language"))
            val aliases = ArrayList<String>()
            val imdb = show.sourceObject("externals")?.sourceString("imdb")
            if (!imdb.isNullOrBlank()) aliases += imdb

            val key = builder.add(
                source = SOURCE_ID,
                sourceId = showId,
                nameRaw = name,
                kindRaw = EntityKinds.TV_SHOW,
                categories = listOf("TV", "Shows") + genres,
                tags = genres + listOfNotNull(
                    externalType.ifBlank { null },
                    language.ifBlank { null },
                ),
                aliases = aliases,
                popularity = popularity,
                releaseYear = releaseYear,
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
                    categories = listOf("Genre", "TV"),
                    popularity = 0.22,
                )
                builder.relate(key, "genre", genreKey, 0.75)
            }
            if (network.isNotEmpty()) {
                val networkKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = relatedSourceId(network),
                    name = network,
                    kind = EntityKinds.CREATOR,
                    categories = listOf("Creator", "Network", "TV"),
                    popularity = 0.28,
                )
                builder.relate(key, "network", networkKey, 0.85)
            }
        }
        return builder.build(skippedCount = skipped, rawCount = rawCount)
    }

    private fun firstNetworkName(show: JsonObject): String {
        for (field in listOf("network", "webChannel")) {
            val obj = show.sourceObject(field) ?: continue
            val name = cleanSourceText(obj.sourceString("name"))
            if (name.isNotEmpty()) return name
        }
        return ""
    }

    private const val SOURCE_ID = "tvmaze"
}

/** TVmaze shows / update-feed adapter using the existing 20 req/10s bucket. */
class TvmazeAdapter(
    private val today: LocalDate = currentUtcDate(),
    private val updateBatchSize: Int = 20,
) : EntitySourceAdapter {
    override val sourceId: String = "tvmaze"
    override val bucketKey: String = EntityRatePolicies.TVMAZE
    override val defaultCadenceMs: Long = 3_600_000L
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "TV data from TVmaze (https://www.tvmaze.com/) — licensed under CC BY-SA 4.0."

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        val token = cursor?.cursor?.trim().orEmpty()
        if (token.startsWith(UPDATE_PREFIX)) {
            return fetchUpdateBatch(token, cursor, httpClient)
        }
        val page = token.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val request = EntityHttpRequest(
            url = "https://api.tvmaze.com/shows?page=$page",
            bucket = bucketKey,
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            requireJsonResponse = true,
        )
        return fetchParsedSource(
            httpClient = httpClient,
            request = request,
            bucketKey = bucketKey,
            notFoundResult = {
                EntitySyncResult.Batch(
                    entities = emptyList(),
                    relations = emptyList(),
                    nextCursor = null,
                    hasMore = false,
                    etag = cursor?.etag,
                    lastModified = cursor?.lastModified,
                    skippedCount = 0,
                    rawCount = 0,
                )
            },
        ) { body ->
            val parsed = TvmazeParser.parseShows(body, today)
            val hasMore = parsed.rawCount > 0
            AdapterPage(
                parsed = parsed,
                nextCursor = if (hasMore) SyncCursor(cursor = (page + 1).toString()) else null,
                hasMore = hasMore,
            )
        }
    }

    private suspend fun fetchUpdateBatch(
        token: String,
        cursor: SyncCursor?,
        httpClient: EntityHttpClient,
    ): EntitySyncResult {
        val parts = token.split(':')
        val since = parts.getOrNull(1)?.trim()?.lowercase().orEmpty().ifBlank { "day" }
        if (since !in UPDATE_WINDOWS) {
            return EntitySyncResult.Failed("Unsupported TVmaze update window: $since", retryable = false)
        }
        val offset = parts.getOrNull(2)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val feedRequest = EntityHttpRequest(
            url = "https://api.tvmaze.com/updates/shows?since=$since",
            bucket = bucketKey,
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            requireJsonResponse = true,
        )
        val feedResult = httpClient.execute(feedRequest)
        val ids: List<Long> = when (feedResult) {
            is EntityHttpResult.NotModified -> return EntitySyncResult.NotModified(
                etag = feedResult.etag,
                lastModified = feedResult.lastModified,
            )
            is EntityHttpResult.Failure -> return failureResult(feedResult, httpClient)
            is EntityHttpResult.Success -> {
                try {
                    TvmazeParser.parseUpdateIds(feedResult.body)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val detail = error.message?.replace(Regex("\\s+"), " ")?.trim()?.take(160)
                    return EntitySyncResult.Failed(
                        reason = detail?.ifBlank { "Invalid TVmaze updates payload" }
                            ?: "Invalid TVmaze updates payload",
                        retryable = false,
                    )
                }
            }
        }
        val slice = ids.drop(offset).take(updateBatchSize.coerceIn(1, 100))
        if (slice.isEmpty()) {
            return EntitySyncResult.Batch(
                entities = emptyList(),
                relations = emptyList(),
                nextCursor = null,
                hasMore = false,
                skippedCount = 0,
                rawCount = 0,
            )
        }
        val showObjects = ArrayList<JsonObject>()
        var skippedDetails = 0
        for (showId in slice) {
            val detailRequest = EntityHttpRequest(
                url = "https://api.tvmaze.com/shows/$showId",
                bucket = bucketKey,
                requireJsonResponse = true,
            )
            val detailResult = httpClient.execute(detailRequest)
            when (detailResult) {
                is EntityHttpResult.NotModified -> skippedDetails += 1
                is EntityHttpResult.Failure -> {
                    if (detailResult.status == 404) {
                        skippedDetails += 1
                    } else {
                        return failureResult(detailResult, httpClient)
                    }
                }
                is EntityHttpResult.Success -> {
                    val parsed = try {
                        parseSourceJson(detailResult.body) as? JsonObject
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    if (parsed == null) skippedDetails += 1 else showObjects += parsed
                }
            }
        }
        val parsed = if (showObjects.isEmpty()) {
            ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0)
        } else {
            TvmazeParser.parseShows(JsonArray(showObjects).toString(), today)
        }
        val merged = parsed.copy(
            skippedCount = parsed.skippedCount + skippedDetails,
            rawCount = slice.size,
        )
        val nextOffset = offset + slice.size
        val hasMore = nextOffset < ids.size
        return EntitySyncResult.Batch(
            entities = merged.entities,
            relations = merged.relations,
            nextCursor = if (hasMore) {
                SyncCursor(cursor = "$UPDATE_PREFIX$since:$nextOffset")
            } else {
                null
            },
            hasMore = hasMore,
            skippedCount = merged.skippedCount,
            rawCount = merged.rawCount,
        )
    }

    private suspend fun failureResult(
        failure: EntityHttpResult.Failure,
        httpClient: EntityHttpClient,
    ): EntitySyncResult {
        return if (failure.status == 429 || failure.status == 503) {
            EntitySyncResult.RateLimited(
                maxOf(failure.retryAfterMs, httpClient.cooldownRemainingMs(bucketKey)),
            )
        } else {
            EntitySyncResult.Failed(reason = failure.error, retryable = failure.retryable)
        }
    }

    companion object {
        private const val UPDATE_PREFIX = "updates:"
        private val UPDATE_WINDOWS = setOf("day", "week", "month")
    }
}
