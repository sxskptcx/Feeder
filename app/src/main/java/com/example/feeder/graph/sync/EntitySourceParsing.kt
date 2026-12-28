package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityKinds
import com.example.feeder.graph.EntityRecord
import com.example.feeder.graph.EntityTextPolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import java.math.BigInteger
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

internal const val MAX_SOURCE_NAME_CHARS: Int = 160
internal const val MAX_SOURCE_CATEGORIES: Int = 10
internal const val MAX_SOURCE_TAGS: Int = 20
internal const val MAX_SOURCE_ALIASES: Int = 12
internal const val MAX_SOURCE_EXTRA_CHARS: Int = 512

private val SOURCE_WHITESPACE = Regex("\\s+")
private val SOURCE_YEAR = Regex("(\\d{4})")
private val SOURCE_ISO_DATE = Regex("(\\d{4}-\\d{2}-\\d{2})")
private val SOURCE_NUMERIC_TOKEN = Regex("[\\d,]+")

private val SOURCE_KINDS: Set<String> = setOf(
    EntityKinds.GAME,
    EntityKinds.MUSIC_ARTIST,
    EntityKinds.ALBUM,
    EntityKinds.FILM,
    EntityKinds.TV_SHOW,
    EntityKinds.ANIME,
    EntityKinds.BOOK,
    EntityKinds.ATHLETE,
    EntityKinds.TEAM,
    EntityKinds.CREATOR,
    EntityKinds.TECH,
    EntityKinds.SCIENCE,
    EntityKinds.HISTORY,
    EntityKinds.PLACE,
    EntityKinds.TOPIC,
    EntityKinds.OTHER,
)

/** Mirrors SOURCE_PRIORITY in scripts/generate_entity_seed.py for deterministic primary refs. */
private val SOURCE_PRIORITY: List<String> = listOf(
    "wikidata", "wikipedia", "steamspy", "steam_store", "freetogame",
    "cheapshark", "musicbrainz", "itunes_rss", "tvmaze", "anilist",
    "open_library", "thesportsdb", "openf1", "jolpica", "nhl", "mlb",
    "openligadb", "hn_firebase", "hn_algolia", "arxiv",
)

internal fun currentUtcDate(): LocalDate = LocalDate.now(ZoneOffset.UTC)

internal fun cleanSourceText(raw: String?, limit: Int = MAX_SOURCE_NAME_CHARS): String {
    if (raw == null) return ""
    val cleaned = raw
        .replace('\n', ' ')
        .replace('\r', ' ')
        .replace('\u001f', ' ')
        .replace(SOURCE_WHITESPACE, " ")
        .trim()
    return cleaned.take(limit)
}

internal fun cleanSourceList(values: Collection<String?>, limit: Int): List<String> {
    val out = ArrayList<String>()
    val seen = HashSet<String>()
    for (raw in values) {
        val value = cleanSourceText(raw)
        if (value.isEmpty()) continue
        val key = EntityTextPolicy.normalizeName(value)
        if (key.isEmpty() || !seen.add(key)) continue
        out.add(value)
        if (out.size >= limit) break
    }
    return out
}

/** Python's log_score: log10 interpolation over positive (value, score) anchors. */
internal fun logScore(value: Double, anchors: List<Pair<Double, Double>>): Double {
    val v = (if (value.isFinite()) value else 0.0).coerceAtLeast(0.0)
    if (anchors.isEmpty()) return 0.0
    if (v <= anchors.first().first) return anchors.first().second
    for (index in 0 until anchors.size - 1) {
        val (v0, s0) = anchors[index]
        val (v1, s1) = anchors[index + 1]
        if (v <= v1) {
            val lv0 = log10(max(v0, 1e-9))
            val lv1 = log10(max(v1, 1e-9))
            val lv = log10(max(v, 1e-9))
            val t = if (lv1 > lv0) (lv - lv0) / (lv1 - lv0) else 0.0
            return (s0 + (s1 - s0) * t).coerceIn(0.0, 1.0)
        }
    }
    return anchors.last().second
}

/** SHA-256 first 8 bytes big-endian / (2^64 - 1), matching the seed builder. */
internal fun stableHash01(text: String): Double {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    val numerator = BigInteger(1, digest.copyOfRange(0, 8)).toDouble()
    val denominator = BigInteger("FFFFFFFFFFFFFFFF", 16).toDouble()
    return numerator / denominator
}

internal fun parseSourceYear(raw: String?): Int? {
    if (raw == null) return null
    val match = SOURCE_YEAR.find(raw) ?: return null
    val year = match.groupValues[1].toIntOrNull() ?: return null
    return if (year in 1000..2100) year else null
}

internal fun parseSourceDateIso(raw: String?): String? {
    if (raw == null) return null
    val match = SOURCE_ISO_DATE.find(raw) ?: return null
    val candidate = match.groupValues[1]
    return try {
        LocalDate.parse(candidate).toString()
    } catch (_: Exception) {
        null
    }
}

/** Epoch seconds (or milliseconds when > 1e11) to UTC ISO date, matching epoch_to_date. */
internal fun epochToSourceDate(raw: String?): String? {
    if (raw == null) return null
    val parsed = raw.trim().toDoubleOrNull() ?: return null
    if (!parsed.isFinite()) return null
    if (parsed > Long.MAX_VALUE.toDouble() || parsed < Long.MIN_VALUE.toDouble()) return null
    var value = parsed.toLong()
    if (value <= 0L) return null
    if (value > 100_000_000_000L) value /= 1_000L
    return try {
        Instant.ofEpochSecond(value).atZone(ZoneOffset.UTC).toLocalDate().toString()
    } catch (_: Exception) {
        null
    }
}

internal fun relatedSourceId(name: String?): String {
    val normalized = EntityTextPolicy.normalizeName(cleanSourceText(name))
    return if (normalized.isEmpty()) "" else "d:" + normalized.take(60)
}

internal fun parseSourceJson(body: String): JsonElement {
    val cleaned = body.removePrefix("\uFEFF")
    return try {
        Json.parseToJsonElement(cleaned)
    } catch (error: Exception) {
        throw EntityParseException("Invalid JSON: ${error.message?.take(120) ?: "parse error"}")
    }
}

internal fun JsonElement?.asSourceObject(): JsonObject? = this as? JsonObject
internal fun JsonElement?.asSourceArray(): JsonArray? = this as? JsonArray

/** String/number/bool primitive content; null for JsonNull or missing values. */
internal fun JsonElement?.sourceString(): String? {
    if (this == null || this is JsonNull) return null
    val primitive = this as? JsonPrimitive ?: return null
    return primitive.content
}

internal fun JsonObject.sourceString(key: String): String? = this[key].sourceString()

internal fun JsonObject.sourceObject(key: String): JsonObject? = this[key] as? JsonObject
internal fun JsonObject.sourceArray(key: String): JsonArray? = this[key] as? JsonArray

internal fun JsonObject.sourceBoolean(key: String): Boolean {
    val element = this[key] ?: return false
    if (element is JsonNull) return false
    val primitive = element as? JsonPrimitive ?: return false
    return primitive.booleanOrNull ?: primitive.content.equals("true", ignoreCase = true)
}

/** Python truthiness for JSON values (used for metacriticScore). */
internal fun JsonElement?.sourceTruthy(): Boolean {
    if (this == null || this is JsonNull) return false
    val primitive = this as? JsonPrimitive ?: return false
    if (!primitive.isString) {
        primitive.booleanOrNull?.let { return it }
        primitive.doubleOrNull?.let { return it != 0.0 }
        return primitive.content.isNotEmpty()
    }
    return primitive.content.isNotEmpty()
}

/** Parses SteamSpy owners string such as "100,000,000 .. 200,000,000" to a midpoint proxy. */
internal fun parseOwnersProxy(raw: String?): Long {
    if (raw == null) return DEFAULT_OWNERS_PROXY
    val numbers = SOURCE_NUMERIC_TOKEN.findAll(raw)
        .mapNotNull { match ->
            val digits = match.value.replace(",", "")
            if (digits.isNotEmpty() && digits.all { it.isDigit() }) digits.toLongOrNull() else null
        }
        .take(2)
        .toList()
    if (numbers.size >= 2) {
        val sum = numbers[0] + numbers[1]
        return max(1L, sum / 2L)
    }
    if (numbers.isNotEmpty()) return max(1L, numbers[0])
    return DEFAULT_OWNERS_PROXY
}

internal const val DEFAULT_OWNERS_PROXY: Long = 5_000L

data class ParsedSourceBatch(
    val entities: List<EntityRecord>,
    val relations: List<EntityRelationDraft>,
    val skippedCount: Int,
    val rawCount: Int,
)

/**
 * Per-batch mirror of EntityBuilder in scripts/generate_entity_seed.py:
 * (kind, normalized_name) identity, per-source field cleaning/sorting rules,
 * max-merged popularity and max-merged relation weights, seed-compatible extra JSON.
 */
internal class EntityBatchBuilder(private val today: LocalDate) {
    private data class MutableEntity(
        var name: String,
        val kind: String,
        val normalizedName: String,
        val refs: LinkedHashSet<Pair<String, String>> = LinkedHashSet(),
        val categories: LinkedHashSet<String> = LinkedHashSet(),
        val tags: LinkedHashSet<String> = LinkedHashSet(),
        val aliases: LinkedHashSet<String> = LinkedHashSet(),
        var popularity: Double = 0.0,
        var releaseYear: Int? = null,
        var startYear: Int? = null,
        var releaseDate: String? = null,
        var status: String? = null,
        var comingSoon: Boolean = false,
        val extraFields: LinkedHashMap<String, String> = LinkedHashMap(),
    )

    private val entities = LinkedHashMap<EntityKey, MutableEntity>()
    private val relations = LinkedHashMap<Triple<EntityKey, String, EntityKey>, Double>()

    fun add(
        source: String,
        sourceId: String?,
        nameRaw: String?,
        kindRaw: String,
        categories: Collection<String?> = emptyList(),
        tags: Collection<String?> = emptyList(),
        aliases: Collection<String?> = emptyList(),
        popularity: Double = 0.5,
        releaseYear: Int? = null,
        startYear: Int? = null,
        releaseDate: String? = null,
        status: String? = null,
        comingSoon: Boolean = false,
        extraFields: Map<String, String> = emptyMap(),
    ): EntityKey? {
        val name = cleanSourceText(nameRaw)
        val kind = cleanSourceText(kindRaw, 40).lowercase(Locale.ROOT).ifBlank { EntityKinds.OTHER }
        if (name.isEmpty() || kind !in SOURCE_KINDS) return null
        val normalized = EntityTextPolicy.normalizeName(name)
        if (normalized.isEmpty()) return null
        val key = EntityKey(kind, normalized)
        val record = entities.getOrPut(key) {
            MutableEntity(
                name = name,
                kind = kind,
                normalizedName = normalized,
            )
        }
        val newName = cleanSourceText(nameRaw)
        if (newName.isNotEmpty() &&
            (record.name.isEmpty() || (record.name == record.name.lowercase(Locale.ROOT) && newName != newName.lowercase(Locale.ROOT)))
        ) {
            record.name = newName
        }
        val cleanSource = cleanSourceText(source, 80)
        val cleanSourceId = cleanSourceText(sourceId, 120).ifBlank { normalized.take(120) }
        record.refs += cleanSource to cleanSourceId
        for (value in cleanSourceList(categories, MAX_SOURCE_CATEGORIES)) record.categories += value
        for (value in cleanSourceList(tags, MAX_SOURCE_TAGS)) record.tags += value
        for (value in cleanSourceList(aliases, MAX_SOURCE_ALIASES)) record.aliases += value
        val boundedPopularity = if (popularity.isFinite()) popularity.coerceIn(0.0, 1.0) else 0.5
        record.popularity = max(record.popularity, boundedPopularity)
        if (releaseYear != null) {
            val year = parseSourceYear(releaseYear.toString())
            if (year != null) record.releaseYear = record.releaseYear?.let { min(it, year) } ?: year
        }
        if (startYear != null) {
            val year = parseSourceYear(startYear.toString())
            if (year != null) record.startYear = record.startYear?.let { min(it, year) } ?: year
        }
        val isoDate = parseSourceDateIso(releaseDate)
        if (isoDate != null) {
            record.releaseDate = record.releaseDate?.let { if (isoDate < it) isoDate else it } ?: isoDate
        }
        val cleanStatus = cleanSourceText(status, 40).lowercase(Locale.ROOT)
        if (cleanStatus.isNotEmpty()) record.status = cleanStatus
        if (comingSoon) record.comingSoon = true
        for ((field, value) in extraFields) {
            val cleanKey = cleanSourceText(field, 40)
            val cleanValue = cleanSourceText(value, 120)
            if (cleanKey.isNotEmpty() && cleanValue.isNotEmpty()) record.extraFields[cleanKey] = cleanValue
        }
        return key
    }

    fun addRelated(
        source: String,
        sourceId: String?,
        name: String?,
        kind: String,
        categories: Collection<String?> = emptyList(),
        tags: Collection<String?> = emptyList(),
        aliases: Collection<String?> = emptyList(),
        popularity: Double = 0.18,
        releaseYear: Int? = null,
        startYear: Int? = null,
    ): EntityKey? {
        val cleaned = cleanSourceText(name)
        val id = cleanSourceText(sourceId, 120).ifBlank { relatedSourceId(cleaned) }
        return add(
            source = source,
            sourceId = id,
            nameRaw = cleaned,
            kindRaw = kind,
            categories = categories,
            tags = tags,
            aliases = aliases,
            popularity = popularity,
            releaseYear = releaseYear,
            startYear = startYear,
        )
    }

    fun relate(
        subjectKey: EntityKey?,
        predicateRaw: String,
        objectKey: EntityKey?,
        weight: Double = 0.8,
    ) {
        if (subjectKey == null || objectKey == null || subjectKey == objectKey) return
        val predicate = cleanSourceText(predicateRaw, 40).lowercase(Locale.ROOT)
        if (predicate.isEmpty()) return
        val boundedWeight = weight.coerceIn(0.0, 1.0)
        val relationKey = Triple(subjectKey, predicate, objectKey)
        val existing = relations[relationKey]
        if (existing == null || boundedWeight > existing) relations[relationKey] = boundedWeight
    }

    fun build(skippedCount: Int, rawCount: Int): ParsedSourceBatch {
        val entityRecords = entities.map { (key, record) ->
            val sortedRefs = record.refs.sortedWith(PRIMARY_REF_COMPARATOR)
            val primary = sortedRefs.firstOrNull() ?: (key.normalizedName to key.normalizedName)
            EntityRecord(
                source = primary.first,
                sourceId = primary.second,
                name = record.name,
                normalizedName = record.normalizedName,
                kind = record.kind,
                categories = record.categories.sortedWith(VALUE_COMPARATOR),
                tags = record.tags.sortedWith(VALUE_COMPARATOR),
                aliases = record.aliases.sortedWith(VALUE_COMPARATOR),
                popularity = record.popularity.coerceIn(0.0, 1.0),
                releaseYear = record.releaseYear,
                startYear = record.startYear,
                extra = buildExtra(record, sortedRefs),
                lastSynced = 0L,
            )
        }.sortedWith(compareBy({ it.kind }, { it.normalizedName }))

        val relationDrafts = relations.entries
            .map { (key, weight) ->
                EntityRelationDraft(
                    subjectKey = key.first,
                    predicate = key.second,
                    objectKey = key.third,
                    weight = weight,
                )
            }
            .sortedWith(
                compareBy(
                    { it.subjectKey.kind },
                    { it.subjectKey.normalizedName },
                    { it.predicate },
                    { it.objectKey.kind },
                    { it.objectKey.normalizedName },
                ),
            )
        return ParsedSourceBatch(
            entities = entityRecords,
            relations = relationDrafts,
            skippedCount = skippedCount.coerceAtLeast(0),
            rawCount = rawCount.coerceAtLeast(0),
        )
    }

    private fun buildExtra(
        record: MutableEntity,
        sortedRefs: List<Pair<String, String>>,
    ): String {
        fun encode(refs: List<Pair<String, String>>): String {
            val map = sortedMapOf<String, JsonElement>()
            if (record.comingSoon) map["coming_soon"] = JsonPrimitive(true)
            record.releaseDate?.let { map["date"] = JsonPrimitive(it) }
            map["refs"] = JsonArray(
                refs.map { (source, sourceId) ->
                    JsonArray(listOf(JsonPrimitive(source), JsonPrimitive(sourceId)))
                },
            )
            val derivedStatus = record.status ?: when {
                record.releaseDate != null && record.releaseDate!! > today.toString() -> "upcoming"
                record.releaseYear != null && record.releaseYear!! > today.year -> "upcoming"
                else -> null
            }
            if (derivedStatus != null) map["status"] = JsonPrimitive(derivedStatus)
            for ((field, value) in record.extraFields.toSortedMap()) {
                map[field] = JsonPrimitive(value)
            }
            return JsonObject(map).toString()
        }

        var refs = sortedRefs
        var encoded = encode(refs)
        while (encoded.length > MAX_SOURCE_EXTRA_CHARS && refs.size > 1) {
            refs = refs.dropLast(1)
            encoded = encode(refs)
        }
        if (encoded.length > MAX_SOURCE_EXTRA_CHARS) encoded = encoded.take(MAX_SOURCE_EXTRA_CHARS)
        return encoded
    }

    private companion object {
        val VALUE_COMPARATOR: Comparator<String> =
            compareBy({ EntityTextPolicy.normalizeName(it) }, { it })

        val PRIMARY_REF_COMPARATOR: Comparator<Pair<String, String>> = Comparator { a, b ->
            val priorityA = SOURCE_PRIORITY.indexOf(a.first).let { if (it < 0) SOURCE_PRIORITY.size + 1 else it }
            val priorityB = SOURCE_PRIORITY.indexOf(b.first).let { if (it < 0) SOURCE_PRIORITY.size + 1 else it }
            var result = priorityA.compareTo(priorityB)
            if (result == 0) result = a.first.compareTo(b.first)
            if (result == 0) result = a.second.compareTo(b.second)
            result
        }
    }
}
