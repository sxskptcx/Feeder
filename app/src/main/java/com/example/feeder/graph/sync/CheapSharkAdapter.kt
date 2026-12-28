package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityKinds
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.LocalDate
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Pure CheapShark deals parser matching the Phase 2.2 probe shape. */
object CheapSharkParser {
    private val RATING_COUNT_ANCHORS: List<Pair<Double, Double>> = listOf(
        0.0 to 0.05,
        100.0 to 0.18,
        1_000.0 to 0.35,
        10_000.0 to 0.55,
        100_000.0 to 0.75,
        1_000_000.0 to 0.95,
    )

    fun parse(body: String, today: LocalDate = currentUtcDate()): ParsedSourceBatch =
        parseDeals(body, today)

    fun parseDeals(body: String, today: LocalDate = currentUtcDate()): ParsedSourceBatch {
        val root = parseSourceJson(body)
        val array = root as? JsonArray
            ?: throw EntityParseException("CheapShark response is not a JSON array")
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
            val gameId = row.sourceString("gameID")?.trim().orEmpty()
            if (name.isEmpty() || gameId.isEmpty()) {
                skipped += 1
                continue
            }

            val ratingCountRaw = (row.sourceString("steamRatingCount") ?: "0")
                .replace(",", "")
                .trim()
                .ifEmpty { "0" }
            val ratingCount = ratingCountRaw.toLongOrNull() ?: 0L
            var popularity = logScore(ratingCount.toDouble(), RATING_COUNT_ANCHORS)
            if (row["metacriticScore"].sourceTruthy()) {
                val rawScore = row.sourceString("metacriticScore")?.trim()
                val score = rawScore?.toIntOrNull()
                    ?: if (row["metacriticScore"] is JsonPrimitive &&
                        !(row["metacriticScore"] as JsonPrimitive).isString
                    ) {
                        rawScore?.toDoubleOrNull()?.toInt()
                    } else {
                        null
                    }
                if (score != null) {
                    popularity = max(popularity, min(0.95, score / 100.0 * 0.75))
                }
            }

            val releaseDate = epochToSourceDate(row.sourceString("releaseDate"))
            val releaseYear = parseSourceYear(releaseDate)

            val internalName = cleanSourceText(row.sourceString("internalName"))
            val ratingText = cleanSourceText(row.sourceString("steamRatingText"))
            val tags = ArrayList<String>()
            if (internalName.isNotEmpty()) tags += internalName
            if (ratingText.isNotEmpty()) tags += ratingText

            val savingsRaw = row.sourceString("savings")?.trim()
            val savings = savingsRaw?.toDoubleOrNull()?.takeIf { it.isFinite() }
            val isOnSale = row.sourceBoolean("isOnSale") ||
                row.sourceString("isOnSale")?.trim()?.let { it == "1" || it.equals("true", ignoreCase = true) } == true ||
                (savings != null && savings > 0.0)
            if (isOnSale) tags += "deal"
            if (savings != null && savings > 0.0) {
                tags += "savings:${savings.roundToInt()}%"
            }

            val steamAppId = parseSteamAppId(row.sourceString("steamAppID"))
            val aliases = ArrayList<String>()
            if (internalName.isNotEmpty()) aliases += internalName
            val extraFields = LinkedHashMap<String, String>()
            if (steamAppId != null) {
                aliases += "steam:$steamAppId"
                tags += "steam:$steamAppId"
                extraFields["steam_appid"] = steamAppId
            }

            val gameKey = builder.add(
                source = SOURCE_ID,
                sourceId = gameId,
                nameRaw = name,
                kindRaw = EntityKinds.GAME,
                categories = listOf("Games", "Deals", "CheapShark"),
                tags = tags,
                aliases = aliases,
                popularity = popularity,
                releaseYear = releaseYear,
                releaseDate = releaseDate,
                extraFields = extraFields,
            )
            if (gameKey == null) {
                skipped += 1
            }
        }
        return builder.build(skippedCount = skipped, rawCount = rawCount)
    }

    private fun parseSteamAppId(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) return null
        if (!trimmed.all { it.isDigit() }) return null
        val numeric = trimmed.toLongOrNull() ?: return null
        return if (numeric == 0L) null else trimmed
    }

    private const val SOURCE_ID = "cheapshark"
}

/** CheapShark deals listing adapter with page-number cursor pagination. */
class CheapSharkAdapter(
    private val pageSize: Int = 60,
    private val today: LocalDate = currentUtcDate(),
) : EntitySourceAdapter {
    override val sourceId: String = "cheapshark"
    override val bucketKey: String = EntityRatePolicies.CHEAPSHARK
    override val defaultCadenceMs: Long = 1_800_000L // cache-control: public,max-age=1800
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "Deal data from CheapShark (https://www.cheapshark.com/)."

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        val page = cursor?.cursor?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val size = pageSize.coerceIn(1, 200)
        val request = EntityHttpRequest(
            url = "https://www.cheapshark.com/api/1.0/deals?pageSize=$size&pageNumber=$page",
            bucket = bucketKey,
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            requireJsonResponse = true,
        )
        return fetchParsedSource(httpClient, request, bucketKey) { body ->
            val parsed = CheapSharkParser.parseDeals(body, today)
            val hasMore = parsed.rawCount > 0
            AdapterPage(
                parsed = parsed,
                nextCursor = if (hasMore) SyncCursor(cursor = (page + 1).toString()) else null,
                hasMore = hasMore,
            )
        }
    }
}
