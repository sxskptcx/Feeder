package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityKinds
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URLEncoder
import java.time.LocalDate

data class WikidataSpec(
    val kind: String,
    val pattern: String,
    val dateProperty: String,
    val yearTarget: String,
    val domain: String,
)

data class WikidataRelationSpec(
    val originKind: String,
    val pattern: String,
    val property: String,
    val predicate: String,
    val objectKind: String,
    val objectCategories: List<String>,
)

sealed class WikidataSlice {
    abstract val id: String
    abstract val sparql: String

    data class Entity(
        override val id: String,
        val kind: String,
        val pattern: String,
        val dateProperty: String,
        val yearTarget: String,
        val domain: String,
        val filterClause: String?,
        val limit: Int,
        private val sparqlOverride: String? = null,
    ) : WikidataSlice() {
        override val sparql: String
            get() = sparqlOverride ?: buildEntitySparql(
                pattern = pattern,
                dateProperty = dateProperty,
                filterClause = filterClause,
                limit = limit,
            )

        private fun buildEntitySparql(
            pattern: String,
            dateProperty: String,
            filterClause: String?,
            limit: Int,
        ): String {
            val langFilter = if (filterClause.isNullOrBlank()) {
                "FILTER(LANG(?label) = \"en\")"
            } else {
                "FILTER(LANG(?label) = \"en\" && $filterClause)"
            }
            return """
                SELECT ?item ?label ?description ?sitelinks ?date WHERE {
                  $pattern;
                  wikibase:sitelinks ?sitelinks;
                  rdfs:label ?label.
                  $langFilter
                  OPTIONAL { ?item wdt:$dateProperty ?date }
                  OPTIONAL {
                    ?item schema:description ?description.
                    FILTER(LANG(?description) = "en")
                  }
                } LIMIT $limit
            """.trimIndent()
        }
    }

    data class Relation(
        override val id: String,
        val originKind: String,
        val pattern: String,
        val property: String,
        val predicate: String,
        val objectKind: String,
        val objectCategories: List<String>,
        val dateProperty: String,
        val yearTarget: String,
        val domain: String,
        val limit: Int,
    ) : WikidataSlice() {
        override val sparql: String
            get() = """
                SELECT ?item ?itemLabel ?itemSitelinks ?date ?rel ?relLabel WHERE {
                  $pattern;
                  wdt:$property ?rel.
                  ?item rdfs:label ?itemLabel;
                        wikibase:sitelinks ?itemSitelinks.
                  OPTIONAL { ?item wdt:$dateProperty ?date }
                  ?rel rdfs:label ?relLabel.
                  FILTER(LANG(?itemLabel) = "en" && LANG(?relLabel) = "en")
                } LIMIT $limit
            """.trimIndent()
    }
}

/** Pure Wikidata SPARQL JSON bindings parser mirroring collect_wikidata in generate_entity_seed.py. */
object WikidataParser {
    internal val SITELINK_ANCHORS: List<Pair<Double, Double>> = listOf(
        0.0 to 0.03,
        1.0 to 0.12,
        5.0 to 0.22,
        20.0 to 0.38,
        100.0 to 0.65,
        250.0 to 0.85,
        400.0 to 0.98,
    )

    fun parseEntities(
        body: String,
        kind: String,
        domain: String,
        yearTarget: String = "release",
        today: LocalDate = currentUtcDate(),
    ): ParsedSourceBatch {
        val bindings = extractBindings(body)
        val rawCount = bindings.size
        if (rawCount == 0) {
            return ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0)
        }
        val builder = EntityBatchBuilder(today)
        var skipped = 0
        for (element in bindings) {
            val binding = element as? JsonObject
            if (binding == null) {
                skipped += 1
                continue
            }
            val qid = entityId(cellValue(binding, "item"))
            val label = cleanSourceText(cellValue(binding, "label"))
            if (qid.isEmpty() || label.isEmpty()) {
                skipped += 1
                continue
            }
            val sitelinks = parseSitelinks(cellValue(binding, "sitelinks"))
            val dateRaw = cellValue(binding, "date")
            val year = parseSourceYear(dateRaw)
            val isoDate = parseSourceDateIso(dateRaw)
            val popularity = logScore(sitelinks.toDouble(), SITELINK_ANCHORS)
            val description = cleanSourceText(cellValue(binding, "description"), 120)
            val aliases = extractAliases(binding)
            val extraFields = if (description.isNotEmpty()) mapOf("description" to description) else emptyMap()

            val key = builder.add(
                source = "wikidata",
                sourceId = qid,
                nameRaw = label,
                kindRaw = kind,
                categories = listOf(domain, "Wikidata"),
                tags = emptyList(),
                aliases = aliases,
                popularity = popularity,
                releaseYear = if (yearTarget == "release") year else null,
                startYear = if (yearTarget == "start") year else null,
                releaseDate = if (yearTarget == "release") isoDate else null,
                extraFields = extraFields,
            )
            if (key == null) skipped += 1
        }
        return builder.build(skippedCount = skipped, rawCount = rawCount)
    }

    fun parseRelations(
        body: String,
        originKind: String,
        predicate: String,
        objectKind: String,
        objectCategories: List<String>,
        domain: String,
        yearTarget: String = "release",
        today: LocalDate = currentUtcDate(),
    ): ParsedSourceBatch {
        val bindings = extractBindings(body)
        val rawCount = bindings.size
        if (rawCount == 0) {
            return ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0)
        }
        val builder = EntityBatchBuilder(today)
        var skipped = 0
        for (element in bindings) {
            val binding = element as? JsonObject
            if (binding == null) {
                skipped += 1
                continue
            }
            val itemQid = entityId(cellValue(binding, "item"))
            val itemLabel = cleanSourceText(cellValue(binding, "itemLabel"))
            val relQid = entityId(cellValue(binding, "rel"))
            val relLabel = cleanSourceText(cellValue(binding, "relLabel"))
            if (itemQid.isEmpty() || itemLabel.isEmpty() || relLabel.isEmpty()) {
                skipped += 1
                continue
            }
            val sitelinks = parseSitelinks(cellValue(binding, "itemSitelinks"))
            val dateRaw = cellValue(binding, "date")
            val subjectKey = builder.add(
                source = "wikidata",
                sourceId = itemQid,
                nameRaw = itemLabel,
                kindRaw = originKind,
                categories = listOf(domain, "Wikidata"),
                tags = emptyList(),
                aliases = emptyList(),
                popularity = logScore(sitelinks.toDouble(), SITELINK_ANCHORS),
                releaseYear = if (yearTarget == "release") parseSourceYear(dateRaw) else null,
                startYear = if (yearTarget == "start") parseSourceYear(dateRaw) else null,
                releaseDate = if (yearTarget == "release") parseSourceDateIso(dateRaw) else null,
            )
            if (subjectKey == null) {
                skipped += 1
                continue
            }
            val objectSourceId = relQid.ifBlank { relatedSourceId(relLabel) }
            val objectKey = builder.addRelated(
                source = "wikidata",
                sourceId = objectSourceId,
                name = relLabel,
                kind = objectKind,
                categories = objectCategories,
                popularity = 0.18,
            )
            builder.relate(subjectKey, predicate, objectKey, 0.8)
        }
        return builder.build(skippedCount = skipped, rawCount = rawCount)
    }

    private fun extractBindings(body: String): JsonArray {
        val root = parseSourceJson(body) as? JsonObject
            ?: throw EntityParseException("Wikidata response is not a JSON object")
        val results = root.sourceObject("results")
            ?: throw EntityParseException("Wikidata response is missing results")
        return results.sourceArray("bindings")
            ?: throw EntityParseException("Wikidata response is missing results.bindings")
    }

    private fun cellValue(binding: JsonObject, key: String): String? {
        val cell = binding[key] ?: return null
        if (cell is JsonNull) return null
        val obj = cell as? JsonObject
        if (obj != null) return obj.sourceString("value")
        return cell.sourceString()
    }

    private fun entityId(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ""
        return text.trimEnd('/').substringAfterLast('/').trim()
    }

    private fun parseSitelinks(raw: String?): Int {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return 0
        return text.toIntOrNull() ?: text.toDoubleOrNull()?.toInt() ?: 0
    }

    private fun extractAliases(binding: JsonObject): List<String> {
        val out = ArrayList<String>()
        for (field in listOf("alias", "aliases")) {
            val raw = cellValue(binding, field)?.trim().orEmpty()
            if (raw.isEmpty()) continue
            if (raw.startsWith("[")) {
                try {
                    val array = parseSourceJson(raw) as? JsonArray
                    if (array != null) {
                        for (item in array) {
                            val text = item.sourceString()
                            if (text != null) out += text
                        }
                    }
                } catch (_: Exception) {
                    // Tolerate malformed optional alias arrays.
                }
            } else {
                out += raw
            }
        }
        return out
    }
}

/** Wikidata SPARQL adapter routed strictly through the `wikidata:sparql` bucket (no auto-retries). */
class WikidataAdapter(
    private val slices: List<WikidataSlice> = defaultSlices(),
    private val today: LocalDate = currentUtcDate(),
) : EntitySourceAdapter {
    override val sourceId: String = "wikidata"
    override val bucketKey: String = EntityRatePolicies.WIKIDATA_SPARQL
    override val defaultCadenceMs: Long = 86_400_000L
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "Knowledge graph data from Wikidata (https://www.wikidata.org/) — CC0 1.0 public domain."

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        if (slices.isEmpty()) {
            return EntitySyncResult.Unavailable("Wikidata adapter has no configured query slices")
        }
        val rawCursor = cursor?.cursor?.trim().orEmpty()
        val index = if (rawCursor.isEmpty()) {
            0
        } else {
            val parsed = rawCursor.toIntOrNull()
                ?: return EntitySyncResult.Failed("Invalid Wikidata cursor: $rawCursor", retryable = false)
            if (parsed < 0) {
                return EntitySyncResult.Failed("Invalid Wikidata cursor: $rawCursor", retryable = false)
            }
            parsed
        }
        if (index >= slices.size) {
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
        val slice = slices[index]
        val url = "https://query.wikidata.org/sparql?format=json&query=" +
            URLEncoder.encode(slice.sparql, "UTF-8")
        val readTimeoutMs = when {
            slice.id.startsWith("extra_") -> 35_000
            slice is WikidataSlice.Relation -> 25_000
            else -> 30_000
        }
        val request = EntityHttpRequest(
            url = url,
            bucket = bucketKey,
            accept = "application/sparql-results+json",
            headers = mapOf("Accept" to "application/sparql-results+json"),
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            readTimeoutMs = readTimeoutMs,
            allowRetries = false,
            requireJsonResponse = true,
        )
        val nextIndex = index + 1
        val nextCursor = if (nextIndex < slices.size) {
            SyncCursor(cursor = nextIndex.toString())
        } else {
            null
        }
        return fetchParsedSource(httpClient, request, bucketKey) { body ->
            val parsed = when (slice) {
                is WikidataSlice.Entity -> WikidataParser.parseEntities(
                    body = body,
                    kind = slice.kind,
                    domain = slice.domain,
                    yearTarget = slice.yearTarget,
                    today = today,
                )
                is WikidataSlice.Relation -> WikidataParser.parseRelations(
                    body = body,
                    originKind = slice.originKind,
                    predicate = slice.predicate,
                    objectKind = slice.objectKind,
                    objectCategories = slice.objectCategories,
                    domain = slice.domain,
                    yearTarget = slice.yearTarget,
                    today = today,
                )
            }
            AdapterPage(
                parsed = parsed,
                nextCursor = nextCursor,
                hasMore = nextCursor != null,
            )
        }
    }

    companion object {
        /** Exact entity class specs from WIKIDATA_SPECS in scripts/generate_entity_seed.py. */
        val SPECS: List<WikidataSpec> = listOf(
            WikidataSpec(EntityKinds.GAME, "?item wdt:P31 wd:Q7889", "P577", "release", "Games"),
            WikidataSpec(EntityKinds.FILM, "?item wdt:P31 wd:Q11424", "P577", "release", "Movies"),
            WikidataSpec(EntityKinds.TV_SHOW, "?item wdt:P31 wd:Q5398426", "P577", "release", "TV"),
            WikidataSpec(EntityKinds.ALBUM, "?item wdt:P31 wd:Q482994", "P577", "release", "Music"),
            WikidataSpec(EntityKinds.BOOK, "?item wdt:P31 wd:Q571", "P577", "release", "Books"),
            WikidataSpec(EntityKinds.MUSIC_ARTIST, "?item wdt:P31 wd:Q215380", "P571", "start", "Music"),
            WikidataSpec(EntityKinds.MUSIC_ARTIST, "?item wdt:P106 wd:Q177220", "P569", "start", "Music"),
            WikidataSpec(EntityKinds.ATHLETE, "?item wdt:P106 wd:Q2066131", "P569", "start", "Sports"),
            WikidataSpec(EntityKinds.TEAM, "?item wdt:P31 wd:Q476028", "P571", "release", "Sports"),
        )

        /** Exact relation specs from WIKIDATA_REL_QUERIES in scripts/generate_entity_seed.py. */
        val RELATION_SPECS: List<WikidataRelationSpec> = listOf(
            WikidataRelationSpec(EntityKinds.GAME, "?item wdt:P31 wd:Q7889", "P136", "genre", EntityKinds.TOPIC, listOf("Genre", "Games")),
            WikidataRelationSpec(EntityKinds.GAME, "?item wdt:P31 wd:Q7889", "P178", "developer", EntityKinds.CREATOR, listOf("Creator", "Developer", "Games")),
            WikidataRelationSpec(EntityKinds.GAME, "?item wdt:P31 wd:Q7889", "P179", "series", EntityKinds.TOPIC, listOf("Series", "Games")),
            WikidataRelationSpec(EntityKinds.FILM, "?item wdt:P31 wd:Q11424", "P136", "genre", EntityKinds.TOPIC, listOf("Genre", "Movies")),
            WikidataRelationSpec(EntityKinds.FILM, "?item wdt:P31 wd:Q11424", "P57", "director", EntityKinds.CREATOR, listOf("Creator", "Director", "Movies")),
            WikidataRelationSpec(EntityKinds.TV_SHOW, "?item wdt:P31 wd:Q5398426", "P136", "genre", EntityKinds.TOPIC, listOf("Genre", "TV")),
            WikidataRelationSpec(EntityKinds.ALBUM, "?item wdt:P31 wd:Q482994", "P136", "genre", EntityKinds.TOPIC, listOf("Genre", "Music")),
            WikidataRelationSpec(EntityKinds.ALBUM, "?item wdt:P31 wd:Q482994", "P175", "artist", EntityKinds.MUSIC_ARTIST, listOf("Music", "Artist")),
            WikidataRelationSpec(EntityKinds.ALBUM, "?item wdt:P31 wd:Q482994", "P264", "label", EntityKinds.CREATOR, listOf("Creator", "Label", "Music")),
            WikidataRelationSpec(EntityKinds.BOOK, "?item wdt:P31 wd:Q571", "P50", "author", EntityKinds.CREATOR, listOf("Creator", "Author", "Books")),
            WikidataRelationSpec(EntityKinds.MUSIC_ARTIST, "?item wdt:P31 wd:Q215380", "P136", "genre", EntityKinds.TOPIC, listOf("Genre", "Music")),
            WikidataRelationSpec(EntityKinds.ATHLETE, "?item wdt:P106 wd:Q2066131", "P641", "sport", EntityKinds.TOPIC, listOf("Sport", "Sports")),
            WikidataRelationSpec(EntityKinds.ATHLETE, "?item wdt:P106 wd:Q2066131", "P54", "team", EntityKinds.TEAM, listOf("Team", "Sports")),
            WikidataRelationSpec(EntityKinds.TEAM, "?item wdt:P31 wd:Q476028", "P118", "league", EntityKinds.TOPIC, listOf("League", "Sports")),
        )

        private val RECENT_FILMS_SPARQL: String = """
            SELECT ?item ?label ?sitelinks ?date WHERE {
              ?item wdt:P31 wd:Q11424; wdt:P577 ?date;
                    wikibase:sitelinks ?sitelinks; rdfs:label ?label.
              FILTER(LANG(?label) = "en")
              FILTER(?date >= "2015-01-01"^^xsd:dateTime)
            } LIMIT 1000
        """.trimIndent()

        fun defaultSlices(sliceLimit: Int = 1500): List<WikidataSlice> {
            val boundedLimit = sliceLimit.coerceIn(1, 5000)
            val slices = ArrayList<WikidataSlice>()
            for ((idx, spec) in SPECS.withIndex()) {
                for ((mode, filter) in listOf("notable" to "?sitelinks >= 8", "obscure" to "?sitelinks <= 5")) {
                    slices += WikidataSlice.Entity(
                        id = "spec_${idx}_$mode",
                        kind = spec.kind,
                        pattern = spec.pattern,
                        dateProperty = spec.dateProperty,
                        yearTarget = spec.yearTarget,
                        domain = spec.domain,
                        filterClause = filter,
                        limit = boundedLimit,
                    )
                }
            }
            slices += WikidataSlice.Entity(
                id = "extra_recent_films",
                kind = EntityKinds.FILM,
                pattern = "",
                dateProperty = "P577",
                yearTarget = "release",
                domain = "Movies",
                filterClause = null,
                limit = 1000,
                sparqlOverride = RECENT_FILMS_SPARQL,
            )
            for ((ridx, rel) in RELATION_SPECS.withIndex()) {
                val spec = SPECS.firstOrNull { it.pattern == rel.pattern }
                    ?: SPECS.first { it.kind == rel.originKind }
                slices += WikidataSlice.Relation(
                    id = "rel_${ridx}_${rel.originKind}_${rel.property}",
                    originKind = rel.originKind,
                    pattern = rel.pattern,
                    property = rel.property,
                    predicate = rel.predicate,
                    objectKind = rel.objectKind,
                    objectCategories = rel.objectCategories,
                    dateProperty = spec.dateProperty,
                    yearTarget = spec.yearTarget,
                    domain = spec.domain,
                    limit = 1200,
                )
            }
            return slices
        }
    }
}
