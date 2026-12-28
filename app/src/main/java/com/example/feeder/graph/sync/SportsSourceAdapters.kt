package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityKinds
import com.example.feeder.graph.EntityTextPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import java.net.URLEncoder
import java.time.LocalDate
import java.util.Locale

private fun sportsCodePoints(raw: String): String =
    URLEncoder.encode(raw, "UTF-8").replace("+", "%20")

private suspend fun sportsFailureToSyncResult(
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

private fun emptySyncBatch(
    etag: String? = null,
    lastModified: String? = null,
): EntitySyncResult.Batch = EntitySyncResult.Batch(
    entities = emptyList(),
    relations = emptyList(),
    nextCursor = null,
    hasMore = false,
    etag = etag,
    lastModified = lastModified,
    skippedCount = 0,
    rawCount = 0,
)

private fun parseSafeLong(raw: String?): Long? {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return null
    return text.toLongOrNull() ?: text.toDoubleOrNull()?.toLong()
}

// ---------------------------------------------------------------------------
// TheSportsDB (strictly free public key 123, never key 3)
// ---------------------------------------------------------------------------

data class TheSportsDBLeague(
    val id: String,
    val name: String,
    val sport: String = "",
    val alternate: String? = null,
)

/** Pure TheSportsDB parsers matching collect_thesportsdb in generate_entity_seed.py. */
object TheSportsDBParser {
    /** The only allowed TheSportsDB API key for Feeder. Never use key 3. */
    const val FREE_KEY: String = "123"

    internal val LOVED_ANCHORS: List<Pair<Double, Double>> = listOf(
        0.0 to 0.08,
        2.0 to 0.20,
        5.0 to 0.35,
        10.0 to 0.55,
        20.0 to 0.75,
    )

    fun parseAllLeagues(body: String): List<TheSportsDBLeague> {
        val element = parseSourceJson(body)
        val rows: List<JsonElement> = when (element) {
            is JsonObject -> {
                (element.sourceArray("leagues") ?: element.sourceArray("all") ?: JsonArray(emptyList())).toList()
            }
            is JsonArray -> element.toList()
            else -> throw EntityParseException("TheSportsDB leagues response is not a JSON object or array")
        }
        val leagues = ArrayList<TheSportsDBLeague>()
        for (row in rows) {
            val obj = row as? JsonObject ?: continue
            val id = obj.sourceString("idLeague")?.trim().orEmpty()
            val name = cleanSourceText(obj.sourceString("strLeague"))
            if (id.isEmpty() || name.isEmpty()) continue
            val sport = cleanSourceText(obj.sourceString("strSport"))
            val alternate = cleanSourceText(obj.sourceString("strLeagueAlternate"))
            leagues += TheSportsDBLeague(
                id = id,
                name = name,
                sport = sport,
                alternate = alternate.ifEmpty { null },
            )
        }
        return leagues
    }

    /**
     * Parses a lookup_all_teams/searchteams-style payload. `"teams": null` and
     * unrelated `"player": null` fields are tolerated without throwing.
     */
    fun parseTeams(
        body: String,
        league: TheSportsDBLeague,
        today: LocalDate = currentUtcDate(),
    ): ParsedSourceBatch {
        val root = parseSourceJson(body) as? JsonObject
            ?: throw EntityParseException("TheSportsDB teams response is not a JSON object")
        val leagueId = league.id.trim()
        val leagueName = cleanSourceText(league.name)
        val leagueSport = cleanSourceText(league.sport)
        val leagueAlternate = cleanSourceText(league.alternate)
        val builder = EntityBatchBuilder(today)
        val leagueKey = if (leagueId.isNotEmpty() && leagueName.isNotEmpty()) {
            builder.add(
                source = "thesportsdb",
                sourceId = leagueId,
                nameRaw = leagueName,
                kindRaw = EntityKinds.TOPIC,
                categories = listOfNotNull("League", "Sports", leagueSport.takeIf { it.isNotEmpty() }),
                tags = listOfNotNull(leagueSport.takeIf { it.isNotEmpty() }, leagueAlternate.takeIf { it.isNotEmpty() }),
                aliases = listOfNotNull(leagueAlternate.takeIf { it.isNotEmpty() }),
                popularity = 0.30,
            )
        } else {
            null
        }
        val teams = root.sourceArray("teams") ?: JsonArray(emptyList())
        val rawCount = teams.size
        var skipped = 0
        for (element in teams) {
            val team = element as? JsonObject
            if (team == null) {
                skipped += 1
                continue
            }
            val name = cleanSourceText(team.sourceString("strTeam"))
            val teamId = team.sourceString("idTeam")?.trim().orEmpty()
            if (name.isEmpty() || teamId.isEmpty()) {
                skipped += 1
                continue
            }
            val sportName = cleanSourceText(team.sourceString("strSport")).ifEmpty { leagueSport }
            val selectedLeague = cleanSourceText(team.sourceString("strLeague"))
            val formed = parseSourceYear(team.sourceString("intFormedYear"))
            val loved = parseSafeLong(team.sourceString("intLoved"))?.toDouble() ?: 0.0
            val aliases = ArrayList<String>()
            val altRaw = cleanSourceText(team.sourceString("strTeamAlternate"))
            if (altRaw.isNotEmpty()) {
                for (part in altRaw.split(Regex("[,;]"))) {
                    val cleaned = part.trim()
                    if (cleaned.isNotEmpty()) aliases += cleaned
                }
            }
            val shortName = cleanSourceText(team.sourceString("strTeamShort"))
            if (shortName.isNotEmpty()) aliases += shortName

            val key = builder.add(
                source = "thesportsdb",
                sourceId = teamId,
                nameRaw = name,
                kindRaw = EntityKinds.TEAM,
                categories = listOf("Team", "Sports") +
                    listOfNotNull(sportName.takeIf { it.isNotEmpty() }, selectedLeague.takeIf { it.isNotEmpty() }),
                tags = listOfNotNull(
                    sportName.takeIf { it.isNotEmpty() },
                    selectedLeague.takeIf { it.isNotEmpty() },
                    cleanSourceText(team.sourceString("strStadium")).takeIf { it.isNotEmpty() },
                    cleanSourceText(team.sourceString("strStadiumLocation")).takeIf { it.isNotEmpty() },
                    cleanSourceText(team.sourceString("strCountry")).takeIf { it.isNotEmpty() },
                ),
                aliases = aliases,
                popularity = logScore(loved, LOVED_ANCHORS),
                releaseYear = formed,
                startYear = formed,
            )
            if (key == null) {
                skipped += 1
                continue
            }
            if (leagueKey != null) {
                builder.relate(key, "league", leagueKey, 0.9)
            }
            if (sportName.isNotEmpty()) {
                val sportKey = builder.addRelated(
                    source = "thesportsdb",
                    sourceId = relatedSourceId(sportName),
                    name = sportName,
                    kind = EntityKinds.TOPIC,
                    categories = listOf("Sport", "Sports"),
                    popularity = 0.24,
                )
                builder.relate(key, "sport", sportKey, 0.7)
            }
            if (selectedLeague.isNotEmpty() &&
                !selectedLeague.equals(leagueName, ignoreCase = true)
            ) {
                val selectedKey = builder.addRelated(
                    source = "thesportsdb",
                    sourceId = relatedSourceId(selectedLeague),
                    name = selectedLeague,
                    kind = EntityKinds.TOPIC,
                    categories = listOf("League", "Sports"),
                    popularity = 0.25,
                )
                builder.relate(key, "league", selectedKey, 0.7)
            }
        }
        return builder.build(skippedCount = skipped, rawCount = rawCount)
    }
}

/**
 * TheSportsDB adapter over the existing `thesportsdb` bucket (30 req/min).
 *
 * Fetches `all_leagues.php` and processes one bounded league slice at a time
 * through `lookup_all_teams.php` (seed bounded at 20 leagues).
 */
class TheSportsDBAdapter(
    private val maxLeagues: Int = 20,
    private val today: LocalDate = currentUtcDate(),
) : EntitySourceAdapter {
    override val sourceId: String = "thesportsdb"
    override val bucketKey: String = EntityRatePolicies.THESPORTSDB
    override val defaultCadenceMs: Long = 14_400_000L
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "Team and league metadata from TheSportsDB (https://www.thesportsdb.com/) using the free public API key 123."

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        val rawCursor = cursor?.cursor?.trim().orEmpty()
        val leagueIndex = if (rawCursor.isEmpty()) {
            0
        } else {
            val parsed = rawCursor.toIntOrNull()
                ?: return EntitySyncResult.Failed("Invalid TheSportsDB cursor: $rawCursor", retryable = false)
            if (parsed < 0) {
                return EntitySyncResult.Failed("Invalid TheSportsDB cursor: $rawCursor", retryable = false)
            }
            parsed
        }
        val leaguesUrl = "https://www.thesportsdb.com/api/v1/json/${TheSportsDBParser.FREE_KEY}/all_leagues.php"
        val leaguesRequest = EntityHttpRequest(
            url = leaguesUrl,
            bucket = bucketKey,
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            allowRetries = false,
            requireJsonResponse = true,
        )
        val leaguesResult = try {
            httpClient.execute(leaguesRequest)
        } catch (cancelled: CancellationException) {
            throw cancelled
        }
        val leagues = when (leaguesResult) {
            is EntityHttpResult.NotModified -> return EntitySyncResult.NotModified(
                etag = leaguesResult.etag,
                lastModified = leaguesResult.lastModified,
            )
            is EntityHttpResult.Failure -> return sportsFailureToSyncResult(leaguesResult, httpClient, bucketKey)
            is EntityHttpResult.Success -> {
                try {
                    TheSportsDBParser.parseAllLeagues(leaguesResult.body)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val detail = error.message?.replace(Regex("\\s+"), " ")?.trim()?.take(160)
                    return EntitySyncResult.Failed(
                        reason = if (detail.isNullOrBlank()) "Invalid TheSportsDB leagues response" else detail,
                        retryable = false,
                    )
                }
            }
        }
        val limit = maxLeagues.coerceIn(1, 50)
        val boundedLeagues = leagues.take(limit)
        if (leagueIndex >= boundedLeagues.size) {
            return emptySyncBatch(
                etag = leaguesResult.etag,
                lastModified = leaguesResult.lastModified,
            )
        }
        val league = boundedLeagues[leagueIndex]
        val teamsUrl = "https://www.thesportsdb.com/api/v1/json/${TheSportsDBParser.FREE_KEY}" +
            "/lookup_all_teams.php?id=${sportsCodePoints(league.id)}"
        val teamsRequest = EntityHttpRequest(
            url = teamsUrl,
            bucket = bucketKey,
            allowRetries = false,
            requireJsonResponse = true,
        )
        val teamsResult = try {
            httpClient.execute(teamsRequest)
        } catch (cancelled: CancellationException) {
            throw cancelled
        }
        return when (teamsResult) {
            is EntityHttpResult.NotModified -> EntitySyncResult.NotModified(
                etag = teamsResult.etag,
                lastModified = teamsResult.lastModified,
            )
            is EntityHttpResult.Failure -> sportsFailureToSyncResult(teamsResult, httpClient, bucketKey)
            is EntityHttpResult.Success -> {
                val page = try {
                    AdapterPage(
                        parsed = TheSportsDBParser.parseTeams(teamsResult.body, league, today),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val detail = error.message?.replace(Regex("\\s+"), " ")?.trim()?.take(160)
                    return EntitySyncResult.Failed(
                        reason = if (detail.isNullOrBlank()) "Invalid TheSportsDB teams response" else detail,
                        retryable = false,
                    )
                }
                val nextIndex = leagueIndex + 1
                val nextCursor = if (nextIndex < boundedLeagues.size) {
                    SyncCursor(cursor = nextIndex.toString())
                } else {
                    null
                }
                EntitySyncResult.Batch(
                    entities = page.parsed.entities,
                    relations = page.parsed.relations,
                    nextCursor = nextCursor,
                    hasMore = nextCursor != null,
                    etag = leaguesResult.etag,
                    lastModified = leaguesResult.lastModified,
                    skippedCount = page.parsed.skippedCount,
                    rawCount = page.parsed.rawCount,
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// OpenF1
// ---------------------------------------------------------------------------

/** Pure OpenF1 driver parser matching collect_openf1 in generate_entity_seed.py. */
object OpenF1Parser {
    fun parseDrivers(
        body: String,
        today: LocalDate = currentUtcDate(),
    ): ParsedSourceBatch {
        val root = parseSourceJson(body) as? JsonArray
            ?: throw EntityParseException("OpenF1 drivers response is not a JSON array")
        val rawCount = root.size
        if (rawCount == 0) {
            return ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0)
        }
        val builder = EntityBatchBuilder(today)
        var skipped = 0
        for (element in root) {
            val driver = element as? JsonObject
            if (driver == null) {
                skipped += 1
                continue
            }
            val fullName = driver.sourceString("full_name")
            val rawName = if (!fullName.isNullOrEmpty()) {
                fullName
            } else {
                "${driver.sourceString("first_name").orEmpty()} ${driver.sourceString("last_name").orEmpty()}"
            }
            val name = cleanSourceText(rawName)
            if (name.isEmpty()) {
                skipped += 1
                continue
            }
            val number = driver.sourceString("driver_number")?.trim().orEmpty()
            if (number.isEmpty()) {
                skipped += 1
                continue
            }
            val team = cleanSourceText(driver.sourceString("team_name"))
            val popularity = 0.36 + 0.18 * stableHash01("openf1:$number:$name")
            val key = builder.add(
                source = "openf1",
                sourceId = number,
                nameRaw = name,
                kindRaw = EntityKinds.ATHLETE,
                categories = listOf("Sports", "Motorsport", "Formula 1", "Driver"),
                tags = listOfNotNull(
                    team.takeIf { it.isNotEmpty() },
                    cleanSourceText(driver.sourceString("name_acronym")).takeIf { it.isNotEmpty() },
                    cleanSourceText(driver.sourceString("country_code")).takeIf { it.isNotEmpty() },
                ),
                aliases = listOfNotNull(
                    cleanSourceText(driver.sourceString("broadcast_name")).takeIf { it.isNotEmpty() },
                    cleanSourceText(driver.sourceString("name_acronym")).takeIf { it.isNotEmpty() },
                ),
                popularity = popularity,
            )
            if (key == null) {
                skipped += 1
                continue
            }
            if (team.isNotEmpty()) {
                val teamKey = builder.addRelated(
                    source = "openf1",
                    sourceId = relatedSourceId(team),
                    name = team,
                    kind = EntityKinds.TEAM,
                    categories = listOf("Team", "Motorsport", "Formula 1"),
                    popularity = 0.35,
                )
                builder.relate(key, "team", teamKey, 0.9)
            }
        }
        return builder.build(skippedCount = skipped, rawCount = rawCount)
    }
}

/** OpenF1 driver adapter over the existing `openf1` bucket (30 req/min). */
class OpenF1Adapter(
    private val sessionKey: String = "latest",
    private val today: LocalDate = currentUtcDate(),
) : EntitySourceAdapter {
    override val sourceId: String = "openf1"
    override val bucketKey: String = EntityRatePolicies.OPENF1
    override val defaultCadenceMs: Long = 3_600_000L
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "Formula 1 driver data from OpenF1 (https://openf1.org/)."

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        val effectiveSession = cursor?.cursor?.trim()?.takeIf { it.isNotEmpty() }
            ?: cleanSourceText(sessionKey, 80).ifEmpty { "latest" }
        val url = "https://api.openf1.org/v1/drivers?session_key=${sportsCodePoints(effectiveSession)}"
        val request = EntityHttpRequest(
            url = url,
            bucket = bucketKey,
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            allowRetries = false,
            requireJsonResponse = true,
        )
        return fetchParsedSource(httpClient, request, bucketKey) { body ->
            AdapterPage(
                parsed = OpenF1Parser.parseDrivers(body, today),
                nextCursor = null,
                hasMore = false,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Jolpica F1 (Ergast-compatible)
// ---------------------------------------------------------------------------

data class JolpicaParsedPage(
    val batch: ParsedSourceBatch,
    val limit: Int = 0,
    val offset: Int = 0,
    val total: Int = 0,
)

/** Pure Jolpica/Ergast parser matching collect_jolpica in generate_entity_seed.py. */
object JolpicaParser {
    fun parseDrivers(
        body: String,
        season: Int,
        today: LocalDate = currentUtcDate(),
    ): ParsedSourceBatch = parseDriversPage(body, season, today).batch

    fun parseDriversPage(
        body: String,
        season: Int,
        today: LocalDate = currentUtcDate(),
    ): JolpicaParsedPage = parsePage(
        body = body,
        season = season,
        tableKey = "DriverTable",
        rowsKey = "Drivers",
        parseRow = row@ { builder, row ->
            val name = cleanSourceText(
                "${row.sourceString("givenName").orEmpty()} ${row.sourceString("familyName").orEmpty()}",
            )
            val driverId = row.sourceString("driverId")?.trim().orEmpty()
            if (name.isEmpty() || driverId.isEmpty()) return@row false
            val nationality = cleanSourceText(row.sourceString("nationality"))
            val code = cleanSourceText(row.sourceString("code"))
            val permanentNumber = cleanSourceText(row.sourceString("permanentNumber"))
            val popularity = 0.38 + 0.16 * stableHash01("jolpica:$driverId")
            val key = builder.add(
                source = "jolpica",
                sourceId = driverId,
                nameRaw = name,
                kindRaw = EntityKinds.ATHLETE,
                categories = listOf("Sports", "Motorsport", "Formula 1", "Driver"),
                tags = listOfNotNull(
                    nationality.takeIf { it.isNotEmpty() },
                    code.takeIf { it.isNotEmpty() },
                    permanentNumber.takeIf { it.isNotEmpty() },
                ),
                aliases = listOfNotNull(
                    code.takeIf { it.isNotEmpty() },
                    permanentNumber.takeIf { it.isNotEmpty() },
                ),
                popularity = popularity,
                startYear = season,
            ) ?: return@row false
            if (nationality.isNotEmpty()) {
                val nationalityKey = builder.addRelated(
                    source = "jolpica",
                    sourceId = relatedSourceId(nationality),
                    name = nationality,
                    kind = EntityKinds.PLACE,
                    categories = listOf("Place", "Nationality", "Sports"),
                    popularity = 0.2,
                )
                builder.relate(key, "nationality", nationalityKey, 0.6)
            }
            true
        },
        today = today,
    )

    fun parseConstructors(
        body: String,
        season: Int,
        today: LocalDate = currentUtcDate(),
    ): ParsedSourceBatch = parseConstructorsPage(body, season, today).batch

    fun parseConstructorsPage(
        body: String,
        season: Int,
        today: LocalDate = currentUtcDate(),
    ): JolpicaParsedPage = parsePage(
        body = body,
        season = season,
        tableKey = "ConstructorTable",
        rowsKey = "Constructors",
        parseRow = row@ { builder, row ->
            val name = cleanSourceText(row.sourceString("name"))
            val constructorId = row.sourceString("constructorId")?.trim().orEmpty()
            if (name.isEmpty() || constructorId.isEmpty()) return@row false
            val nationality = cleanSourceText(row.sourceString("nationality"))
            val popularity = 0.38 + 0.16 * stableHash01("jolpica:constructor:$constructorId")
            val key = builder.add(
                source = "jolpica",
                sourceId = constructorId,
                nameRaw = name,
                kindRaw = EntityKinds.TEAM,
                categories = listOf("Team", "Sports", "Motorsport", "Formula 1"),
                tags = listOfNotNull(nationality.takeIf { it.isNotEmpty() }),
                aliases = emptyList(),
                popularity = popularity,
                startYear = season,
            ) ?: return@row false
            val sportKey = builder.addRelated(
                source = "jolpica",
                sourceId = relatedSourceId("Formula 1"),
                name = "Formula 1",
                kind = EntityKinds.TOPIC,
                categories = listOf("Sport", "Sports"),
                popularity = 0.22,
            )
            builder.relate(key, "sport", sportKey, 0.7)
            if (nationality.isNotEmpty()) {
                val nationalityKey = builder.addRelated(
                    source = "jolpica",
                    sourceId = relatedSourceId(nationality),
                    name = nationality,
                    kind = EntityKinds.PLACE,
                    categories = listOf("Place", "Nationality", "Sports"),
                    popularity = 0.2,
                )
                builder.relate(key, "nationality", nationalityKey, 0.6)
            }
            true
        },
        today = today,
    )

    private fun parsePage(
        body: String,
        season: Int,
        tableKey: String,
        rowsKey: String,
        parseRow: (EntityBatchBuilder, JsonObject) -> Boolean,
        today: LocalDate,
    ): JolpicaParsedPage {
        val root = parseSourceJson(body) as? JsonObject
            ?: throw EntityParseException("Jolpica response is not a JSON object")
        val mrData = root.sourceObject("MRData") ?: JsonObject(emptyMap())
        val limit = mrData.sourceString("limit")?.trim()?.toIntOrNull() ?: 0
        val offset = mrData.sourceString("offset")?.trim()?.toIntOrNull() ?: 0
        val total = mrData.sourceString("total")?.trim()?.toIntOrNull() ?: 0
        val table = mrData.sourceObject(tableKey) ?: JsonObject(emptyMap())
        val rows = table.sourceArray(rowsKey) ?: JsonArray(emptyList())
        val rawCount = rows.size
        if (rawCount == 0) {
            return JolpicaParsedPage(
                batch = ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0),
                limit = limit,
                offset = offset,
                total = total,
            )
        }
        val builder = EntityBatchBuilder(today)
        var skipped = 0
        for (element in rows) {
            val row = element as? JsonObject
            if (row == null) {
                skipped += 1
                continue
            }
            if (!parseRow(builder, row)) skipped += 1
        }
        return JolpicaParsedPage(
            batch = builder.build(skippedCount = skipped, rawCount = rawCount),
            limit = limit,
            offset = offset,
            total = total,
        )
    }
}

/**
 * Jolpica adapter covering seed seasons 2020-2026 with driver/constructor
 * slices and an offset pagination cursor over the existing `jolpica` bucket.
 */
class JolpicaAdapter(
    private val seasons: List<Int> = DEFAULT_SEASONS,
    private val pageSize: Int = 100,
    private val today: LocalDate = currentUtcDate(),
) : EntitySourceAdapter {
    private val cleanSeasons: List<Int> = seasons.distinct()

    override val sourceId: String = "jolpica"
    override val bucketKey: String = EntityRatePolicies.JOLPICA
    override val defaultCadenceMs: Long = 21_600_000L
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "Formula 1 data from Jolpica (https://github.com/jolpica/jolpica-f1), an Ergast-compatible API."

    internal data class CursorState(
        val mode: String,
        val season: Int,
        val offset: Int,
    ) {
        fun encode(): String = "$mode:$season:$offset"
    }

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        if (cleanSeasons.isEmpty()) {
            return EntitySyncResult.Unavailable("Jolpica adapter has no configured seasons")
        }
        val state = parseCursor(cursor?.cursor, cleanSeasons)
            ?: return EntitySyncResult.Failed("Invalid Jolpica cursor: ${cursor?.cursor}", retryable = false)
        val limit = pageSize.coerceIn(1, 1_000)
        val url = "https://api.jolpi.ca/ergast/f1/${state.season}/${state.mode}.json" +
            "?limit=$limit&offset=${state.offset}"
        val request = EntityHttpRequest(
            url = url,
            bucket = bucketKey,
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            allowRetries = false,
            requireJsonResponse = true,
        )
        val requestState = state
        return fetchParsedSource(httpClient, request, bucketKey) { body ->
            val page = if (requestState.mode == MODE_CONSTRUCTORS) {
                JolpicaParser.parseConstructorsPage(body, requestState.season, today)
            } else {
                JolpicaParser.parseDriversPage(body, requestState.season, today)
            }
            val rawCount = page.batch.rawCount
            val responseOffset = page.offset.takeIf { it > 0 } ?: requestState.offset
            val nextOffset = responseOffset + rawCount
            val hasMoreInSlice = rawCount > 0 && when {
                page.total > 0 -> nextOffset < page.total
                else -> rawCount >= limit
            }
            val nextState = when {
                hasMoreInSlice -> CursorState(
                    mode = requestState.mode,
                    season = requestState.season,
                    offset = nextOffset,
                )
                requestState.mode == MODE_DRIVERS -> CursorState(
                    mode = MODE_CONSTRUCTORS,
                    season = requestState.season,
                    offset = 0,
                )
                else -> {
                    val seasonIndex = cleanSeasons.indexOf(requestState.season)
                    val nextSeason = if (seasonIndex >= 0) cleanSeasons.getOrNull(seasonIndex + 1) else null
                    if (nextSeason == null) {
                        null
                    } else {
                        CursorState(mode = MODE_DRIVERS, season = nextSeason, offset = 0)
                    }
                }
            }
            AdapterPage(
                parsed = page.batch,
                nextCursor = nextState?.let { SyncCursor(cursor = it.encode()) },
                hasMore = nextState != null,
            )
        }
    }

    companion object {
        const val MODE_DRIVERS: String = "drivers"
        const val MODE_CONSTRUCTORS: String = "constructors"

        /** Exact season range from collect_jolpica: range(2020, 2027). */
        val DEFAULT_SEASONS: List<Int> = (2020..2026).toList()

        internal fun parseCursor(raw: String?, seasons: List<Int>): CursorState? {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) {
                val firstSeason = seasons.firstOrNull() ?: return null
                return CursorState(MODE_DRIVERS, firstSeason, 0)
            }
            val parts = text.split(':')
            if (parts.size != 3) return null
            val mode = parts[0].trim().lowercase(Locale.ROOT)
            if (mode != MODE_DRIVERS && mode != MODE_CONSTRUCTORS) return null
            val season = parts[1].trim().toIntOrNull() ?: return null
            val offset = parts[2].trim().toIntOrNull() ?: return null
            if (season !in seasons || offset < 0) return null
            return CursorState(mode, season, offset)
        }
    }
}

// ---------------------------------------------------------------------------
// NHL
// ---------------------------------------------------------------------------

/** Pure NHL standings parser matching collect_nhl in generate_entity_seed.py. */
object NhlParser {
    fun parseStandings(
        body: String,
        today: LocalDate = currentUtcDate(),
    ): ParsedSourceBatch {
        val root = parseSourceJson(body) as? JsonObject
            ?: throw EntityParseException("NHL standings response is not a JSON object")
        val standings = root.sourceArray("standings") ?: JsonArray(emptyList())
        val rawCount = standings.size
        if (rawCount == 0) {
            return ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0)
        }
        val builder = EntityBatchBuilder(today)
        var skipped = 0
        for (element in standings) {
            val row = element as? JsonObject
            if (row == null) {
                skipped += 1
                continue
            }
            val name = textValue(row["teamName"]).ifEmpty { textValue(row["teamCommonName"]) }
            if (name.isEmpty()) {
                skipped += 1
                continue
            }
            val abbrev = textValue(row["teamAbbrev"])
            val sourceId = abbrev.ifEmpty { EntityTextPolicy.normalizeName(name).take(60) }
            val aliases = listOf(
                textValue(row["teamCommonName"]),
                textValue(row["placeName"]),
                abbrev,
            ).filter { it.isNotEmpty() && it != name }
            val conference = textValue(row["conferenceName"])
            val division = textValue(row["divisionName"])
            val key = builder.add(
                source = "nhl",
                sourceId = sourceId,
                nameRaw = name,
                kindRaw = EntityKinds.TEAM,
                categories = listOf("Team", "Sports", "Ice Hockey", "NHL") +
                    listOfNotNull(conference.takeIf { it.isNotEmpty() }, division.takeIf { it.isNotEmpty() }),
                tags = listOfNotNull(
                    abbrev.takeIf { it.isNotEmpty() },
                    conference.takeIf { it.isNotEmpty() },
                    division.takeIf { it.isNotEmpty() },
                ),
                aliases = aliases,
                popularity = 0.48,
            )
            if (key == null) {
                skipped += 1
                continue
            }
            val sportKey = builder.addRelated(
                source = "nhl",
                sourceId = relatedSourceId("Ice Hockey"),
                name = "Ice Hockey",
                kind = EntityKinds.TOPIC,
                categories = listOf("Sport", "Sports"),
                popularity = 0.22,
            )
            builder.relate(key, "sport", sportKey, 0.7)
            val leagueKey = builder.addRelated(
                source = "nhl",
                sourceId = "d:national_hockey_league",
                name = "National Hockey League",
                kind = EntityKinds.TOPIC,
                categories = listOf("League", "Sports", "Ice Hockey"),
                popularity = 0.45,
            )
            builder.relate(key, "league", leagueKey, 0.9)
            if (division.isNotEmpty()) {
                val divisionKey = builder.addRelated(
                    source = "nhl",
                    sourceId = relatedSourceId(division),
                    name = division,
                    kind = EntityKinds.TOPIC,
                    categories = listOf("Division", "Sports", "Ice Hockey"),
                    popularity = 0.25,
                )
                builder.relate(key, "division", divisionKey, 0.65)
            }
        }
        return builder.build(skippedCount = skipped, rawCount = rawCount)
    }

    private fun textValue(element: JsonElement?): String {
        if (element == null || element is JsonNull) return ""
        if (element is JsonObject) {
            val preferred = element.sourceString("default")
            if (!preferred.isNullOrEmpty()) return cleanSourceText(preferred)
            return cleanSourceText(element.values.firstOrNull()?.sourceString())
        }
        return cleanSourceText(element.sourceString())
    }
}

/**
 * NHL adapter over the existing `nhl` bucket (2s spacing). `standings/now`
 * returns HTTP 307 to a dated URL; [EntityHttpClient] follows it safely.
 */
class NhlAdapter(
    private val today: LocalDate = currentUtcDate(),
) : EntitySourceAdapter {
    override val sourceId: String = "nhl"
    override val bucketKey: String = EntityRatePolicies.NHL
    override val defaultCadenceMs: Long = 3_600_000L
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "NHL team and standings data from the official NHL API (https://api-web.nhle.com/)."

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        val request = EntityHttpRequest(
            url = "https://api-web.nhle.com/v1/standings/now",
            bucket = bucketKey,
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            allowRetries = false,
            requireJsonResponse = true,
        )
        return fetchParsedSource(httpClient, request, bucketKey) { body ->
            AdapterPage(
                parsed = NhlParser.parseStandings(body, today),
                nextCursor = null,
                hasMore = false,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// MLB Stats API
// ---------------------------------------------------------------------------

/** Pure MLB Stats API teams parser matching collect_mlb in generate_entity_seed.py. */
object MlbParser {
    fun parseTeams(
        body: String,
        today: LocalDate = currentUtcDate(),
    ): ParsedSourceBatch {
        val root = parseSourceJson(body) as? JsonObject
            ?: throw EntityParseException("MLB teams response is not a JSON object")
        val teams = root.sourceArray("teams") ?: JsonArray(emptyList())
        val rawCount = teams.size
        if (rawCount == 0) {
            return ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0)
        }
        val builder = EntityBatchBuilder(today)
        var skipped = 0
        for (element in teams) {
            val team = element as? JsonObject
            if (team == null) {
                skipped += 1
                continue
            }
            val name = cleanSourceText(team.sourceString("name"))
            val teamId = team.sourceString("id")?.trim().orEmpty()
            if (name.isEmpty() || teamId.isEmpty()) {
                skipped += 1
                continue
            }
            val league = team.sourceObject("league")
            val division = team.sourceObject("division")
            val venue = team.sourceObject("venue")
            val leagueName = cleanSourceText(league?.sourceString("name"))
            val divisionName = cleanSourceText(division?.sourceString("name"))
            val formed = parseSourceYear(team.sourceString("firstYearOfPlay"))
            val aliases = listOfNotNull(
                team.sourceString("abbreviation")?.takeIf { it.isNotEmpty() },
                team.sourceString("teamCode")?.takeIf { it.isNotEmpty() },
                team.sourceString("fileCode")?.takeIf { it.isNotEmpty() },
                team.sourceString("shortName")?.takeIf { it.isNotEmpty() },
                team.sourceString("franchiseName")?.takeIf { it.isNotEmpty() },
                team.sourceString("clubName")?.takeIf { it.isNotEmpty() },
            )
            val key = builder.add(
                source = "mlb",
                sourceId = teamId,
                nameRaw = name,
                kindRaw = EntityKinds.TEAM,
                categories = listOf("Team", "Sports", "Baseball", "MLB") +
                    listOfNotNull(leagueName.takeIf { it.isNotEmpty() }, divisionName.takeIf { it.isNotEmpty() }),
                tags = listOfNotNull(
                    leagueName.takeIf { it.isNotEmpty() },
                    divisionName.takeIf { it.isNotEmpty() },
                    cleanSourceText(team.sourceString("locationName")).takeIf { it.isNotEmpty() },
                    cleanSourceText(venue?.sourceString("name")).takeIf { it.isNotEmpty() },
                    cleanSourceText(team.sourceString("firstYearOfPlay")).takeIf { it.isNotEmpty() },
                ),
                aliases = aliases,
                popularity = 0.46,
                releaseYear = formed,
                startYear = formed,
            )
            if (key == null) {
                skipped += 1
                continue
            }
            if (leagueName.isNotEmpty()) {
                val leagueKey = builder.addRelated(
                    source = "mlb",
                    sourceId = relatedSourceId(leagueName),
                    name = leagueName,
                    kind = EntityKinds.TOPIC,
                    categories = listOf("League", "Sports", "Baseball"),
                    popularity = 0.30,
                )
                builder.relate(key, "league", leagueKey, 0.9)
            }
            val sportKey = builder.addRelated(
                source = "mlb",
                sourceId = "d:baseball",
                name = "Baseball",
                kind = EntityKinds.TOPIC,
                categories = listOf("Sport", "Sports"),
                popularity = 0.35,
            )
            builder.relate(key, "sport", sportKey, 0.7)
            if (divisionName.isNotEmpty()) {
                val divisionKey = builder.addRelated(
                    source = "mlb",
                    sourceId = relatedSourceId(divisionName),
                    name = divisionName,
                    kind = EntityKinds.TOPIC,
                    categories = listOf("Division", "Sports", "Baseball"),
                    popularity = 0.25,
                )
                builder.relate(key, "division", divisionKey, 0.65)
            }
        }
        return builder.build(skippedCount = skipped, rawCount = rawCount)
    }
}

/** MLB Stats API adapter over the existing `mlb` bucket (2s spacing). */
class MlbAdapter(
    private val sportId: Int = 1,
    private val today: LocalDate = currentUtcDate(),
) : EntitySourceAdapter {
    override val sourceId: String = "mlb"
    override val bucketKey: String = EntityRatePolicies.MLB
    override val defaultCadenceMs: Long = 86_400_000L
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "MLB team metadata from the official MLB Stats API (https://statsapi.mlb.com/)."

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        val request = EntityHttpRequest(
            url = "https://statsapi.mlb.com/api/v1/teams?sportId=${sportId.coerceAtLeast(1)}",
            bucket = bucketKey,
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            allowRetries = false,
            requireJsonResponse = true,
        )
        return fetchParsedSource(httpClient, request, bucketKey) { body ->
            AdapterPage(
                parsed = MlbParser.parseTeams(body, today),
                nextCursor = null,
                hasMore = false,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// OpenLigaDB
// ---------------------------------------------------------------------------

data class OpenLigaDBParsedPage(
    val batch: ParsedSourceBatch,
    val totalLatest: Int = 0,
    val offset: Int = 0,
    val nextOffset: Int? = null,
)

data class OpenLigaDBTeamLeague(
    val shortcut: String,
    val season: String,
    val leagueName: String = "",
    val sportName: String = "",
    val leagueSourceId: String? = null,
)

/** Pure OpenLigaDB parsers matching collect_openligadb in generate_entity_seed.py. */
object OpenLigaDBParser {
    /**
     * Parses `getavailableleagues` with the seed's latest-season-per-shortcut
     * dedupe and returns a bounded league slice for cursor paging.
     */
    fun parseLeaguePage(
        body: String,
        today: LocalDate = currentUtcDate(),
        offset: Int = 0,
        limit: Int = Int.MAX_VALUE,
    ): OpenLigaDBParsedPage {
        val rows = parseSourceJson(body) as? JsonArray
            ?: throw EntityParseException("OpenLigaDB leagues response is not a JSON array")
        val latest = LinkedHashMap<String, Pair<JsonObject, Int?>>()
        var malformed = 0
        for (element in rows) {
            val row = element as? JsonObject
            if (row == null) {
                malformed += 1
                continue
            }
            val shortcut = cleanSourceText(row.sourceString("leagueShortcut"))
            val idElement = row["leagueId"]
            val leagueIdRaw = row.sourceString("leagueId")?.trim().orEmpty()
            if (shortcut.isEmpty() && (idElement == null || idElement is JsonNull)) {
                malformed += 1
                continue
            }
            val ident = shortcut.ifEmpty { leagueIdRaw }
            if (ident.isEmpty()) {
                malformed += 1
                continue
            }
            val season = parseSourceYear(row.sourceString("leagueSeason"))
                ?: parseSourceYear(row.sourceString("leagueName"))
            val old = latest[ident]
            if (old == null || (season ?: 0) >= (old.second ?: 0)) {
                latest[ident] = row to season
            }
        }
        val entries = latest.values.toList()
        val safeOffset = offset.coerceAtLeast(0)
        val max = if (limit < 0) 0 else limit
        val selected = if (safeOffset >= entries.size) {
            emptyList()
        } else {
            entries.drop(safeOffset).take(max)
        }
        val builder = EntityBatchBuilder(today)
        var skipped = malformed
        for ((row, prefetchedSeason) in selected) {
            val name = cleanSourceText(row.sourceString("leagueName"))
            val leagueId = row.sourceString("leagueId")?.trim().orEmpty()
            if (name.isEmpty() || leagueId.isEmpty()) {
                skipped += 1
                continue
            }
            val sport = row.sourceObject("sport")
            val sportName = cleanSourceText(sport?.sourceString("sportName"))
            val season = parseSourceYear(row.sourceString("leagueSeason"))
                ?: parseSourceYear(row.sourceString("leagueName"))
                ?: prefetchedSeason
            val key = builder.add(
                source = "openligadb",
                sourceId = leagueId,
                nameRaw = name,
                kindRaw = EntityKinds.TOPIC,
                categories = listOf("League", "Sports") +
                    listOfNotNull(sportName.takeIf { it.isNotEmpty() }),
                tags = listOfNotNull(
                    cleanSourceText(row.sourceString("leagueShortcut")).takeIf { it.isNotEmpty() },
                    sportName.takeIf { it.isNotEmpty() },
                    cleanSourceText(row.sourceString("leagueSeason")).takeIf { it.isNotEmpty() },
                ),
                aliases = emptyList(),
                popularity = 0.24,
                releaseYear = season,
            )
            if (key == null) {
                skipped += 1
                continue
            }
            if (sportName.isNotEmpty()) {
                val sportKey = builder.addRelated(
                    source = "openligadb",
                    sourceId = relatedSourceId(sportName),
                    name = sportName,
                    kind = EntityKinds.TOPIC,
                    categories = listOf("Sport", "Sports"),
                    popularity = 0.22,
                )
                builder.relate(key, "sport", sportKey, 0.7)
            }
        }
        val nextOffset = (safeOffset + selected.size).takeIf { it < entries.size }
        return OpenLigaDBParsedPage(
            batch = builder.build(skippedCount = skipped, rawCount = rows.size),
            totalLatest = entries.size,
            offset = safeOffset,
            nextOffset = nextOffset,
        )
    }

    fun parseLeagues(
        body: String,
        today: LocalDate = currentUtcDate(),
    ): ParsedSourceBatch = parseLeaguePage(body, today).batch

    /**
     * Parses `getavailableteams/{leagueShortcut}/{leagueSeason}` rows
     * (`teamId`, `teamName`, `shortName`) and links teams to their league/sport.
     */
    fun parseTeams(
        body: String,
        league: OpenLigaDBTeamLeague,
        today: LocalDate = currentUtcDate(),
    ): ParsedSourceBatch {
        val rows = parseSourceJson(body) as? JsonArray
            ?: throw EntityParseException("OpenLigaDB teams response is not a JSON array")
        val rawCount = rows.size
        if (rawCount == 0) {
            return ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0)
        }
        val shortcut = cleanSourceText(league.shortcut, 80)
        val season = cleanSourceText(league.season, 40)
        val leagueName = cleanSourceText(league.leagueName)
        val sportName = cleanSourceText(league.sportName)
        val builder = EntityBatchBuilder(today)
        var skipped = 0
        for (element in rows) {
            val row = element as? JsonObject
            if (row == null) {
                skipped += 1
                continue
            }
            val name = cleanSourceText(row.sourceString("teamName"))
            val teamId = row.sourceString("teamId")?.trim().orEmpty()
            if (name.isEmpty() || teamId.isEmpty()) {
                skipped += 1
                continue
            }
            val shortName = cleanSourceText(row.sourceString("shortName"))
            val key = builder.add(
                source = "openligadb",
                sourceId = teamId,
                nameRaw = name,
                kindRaw = EntityKinds.TEAM,
                categories = listOf("Team", "Sports") +
                    listOfNotNull(sportName.takeIf { it.isNotEmpty() }, leagueName.takeIf { it.isNotEmpty() }),
                tags = listOfNotNull(
                    shortName.takeIf { it.isNotEmpty() },
                    leagueName.takeIf { it.isNotEmpty() },
                    season.takeIf { it.isNotEmpty() },
                    sportName.takeIf { it.isNotEmpty() },
                ),
                aliases = listOfNotNull(shortName.takeIf { it.isNotEmpty() }),
                popularity = 0.26,
            )
            if (key == null) {
                skipped += 1
                continue
            }
            if (leagueName.isNotEmpty()) {
                val leagueKey = builder.addRelated(
                    source = "openligadb",
                    sourceId = league.leagueSourceId?.takeIf { it.isNotBlank() } ?: relatedSourceId(leagueName),
                    name = leagueName,
                    kind = EntityKinds.TOPIC,
                    categories = listOf("League", "Sports") +
                        listOfNotNull(sportName.takeIf { it.isNotEmpty() }),
                    popularity = 0.24,
                )
                builder.relate(key, "league", leagueKey, 0.9)
            }
            if (sportName.isNotEmpty()) {
                val sportKey = builder.addRelated(
                    source = "openligadb",
                    sourceId = relatedSourceId(sportName),
                    name = sportName,
                    kind = EntityKinds.TOPIC,
                    categories = listOf("Sport", "Sports"),
                    popularity = 0.22,
                )
                builder.relate(key, "sport", sportKey, 0.7)
            }
        }
        return builder.build(skippedCount = skipped, rawCount = rawCount)
    }
}

/**
 * OpenLigaDB adapter over the existing `openligadb` bucket (2s spacing).
 *
 * Leagues are paged from the single probed `getavailableleagues` endpoint with
 * a bounded offset cursor. Optional [teamSlices] enable subsequent bounded
 * `getavailableteams/{leagueShortcut}/{leagueSeason}` pages.
 */
class OpenLigaDBAdapter(
    private val teamSlices: List<OpenLigaDBTeamLeague> = emptyList(),
    private val pageSize: Int = 250,
    private val today: LocalDate = currentUtcDate(),
) : EntitySourceAdapter {
    private val cleanTeamSlices: List<OpenLigaDBTeamLeague> = teamSlices.filter {
        it.shortcut.isNotBlank() && it.season.isNotBlank()
    }

    override val sourceId: String = "openligadb"
    override val bucketKey: String = EntityRatePolicies.OPENLIGADB
    override val defaultCadenceMs: Long = 86_400_000L
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "League and team data from OpenLigaDB (https://www.openligadb.de/)."

    private sealed class CursorState {
        data class Leagues(val offset: Int) : CursorState()
        data class Teams(val index: Int) : CursorState()
    }

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        val state = parseCursor(cursor?.cursor)
            ?: return EntitySyncResult.Failed("Invalid OpenLigaDB cursor: ${cursor?.cursor}", retryable = false)
        return when (state) {
            is CursorState.Leagues -> fetchLeaguesPage(state, cursor, httpClient)
            is CursorState.Teams -> fetchTeamsPage(state, cursor, httpClient)
        }
    }

    private suspend fun fetchLeaguesPage(
        state: CursorState.Leagues,
        cursor: SyncCursor?,
        httpClient: EntityHttpClient,
    ): EntitySyncResult {
        val request = EntityHttpRequest(
            url = "https://api.openligadb.de/getavailableleagues",
            bucket = bucketKey,
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            allowRetries = false,
            requireJsonResponse = true,
        )
        val pageSize = this.pageSize.coerceIn(1, 1_000)
        return fetchParsedSource(httpClient, request, bucketKey) { body ->
            val page = OpenLigaDBParser.parseLeaguePage(body, today, state.offset, pageSize)
            val nextCursor = when {
                page.nextOffset != null -> SyncCursor(cursor = "leagues:${page.nextOffset}")
                cleanTeamSlices.isNotEmpty() -> SyncCursor(cursor = "teams:0")
                else -> null
            }
            AdapterPage(
                parsed = page.batch,
                nextCursor = nextCursor,
                hasMore = nextCursor != null,
            )
        }
    }

    private suspend fun fetchTeamsPage(
        state: CursorState.Teams,
        cursor: SyncCursor?,
        httpClient: EntityHttpClient,
    ): EntitySyncResult {
        if (state.index >= cleanTeamSlices.size) {
            return emptySyncBatch(etag = cursor?.etag, lastModified = cursor?.lastModified)
        }
        val slice = cleanTeamSlices[state.index]
        val url = "https://api.openligadb.de/getavailableteams/" +
            "${sportsCodePoints(slice.shortcut)}/${sportsCodePoints(slice.season)}"
        val request = EntityHttpRequest(
            url = url,
            bucket = bucketKey,
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            allowRetries = false,
            requireJsonResponse = true,
        )
        return fetchParsedSource(httpClient, request, bucketKey) { body ->
            val parsed = OpenLigaDBParser.parseTeams(body, slice, today)
            val nextIndex = state.index + 1
            val nextCursor = if (nextIndex < cleanTeamSlices.size) {
                SyncCursor(cursor = "teams:$nextIndex")
            } else {
                null
            }
            AdapterPage(
                parsed = parsed,
                nextCursor = nextCursor,
                hasMore = nextCursor != null,
            )
        }
    }

    private fun parseCursor(raw: String?): CursorState? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return CursorState.Leagues(0)
        if (text.contains(':')) {
            val parts = text.split(':', limit = 2)
            val prefix = parts[0].trim().lowercase(Locale.ROOT)
            val value = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: return null
            if (value < 0) return null
            return when (prefix) {
                "leagues" -> CursorState.Leagues(value)
                "teams" -> if (cleanTeamSlices.isEmpty() && value > 0) null else CursorState.Teams(value)
                else -> null
            }
        }
        val offset = text.toIntOrNull() ?: return null
        if (offset < 0) return null
        return CursorState.Leagues(offset)
    }
}
