package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityKinds
import com.example.feeder.graph.EntityTextPolicy
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.net.URLEncoder
import java.time.LocalDate
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** Pure Apple iTunes Marketing Tools RSS chart parser matching the 2.3 seed rules. */
object ItunesRssParser {
    fun parseTopAlbums(
        body: String,
        country: String = "us",
        today: LocalDate = currentUtcDate(),
    ): ParsedSourceBatch {
        val root = parseSourceJson(body) as? JsonObject
            ?: throw EntityParseException("iTunes RSS response is not a JSON object")
        val feed = root.sourceObject("feed")
        val entriesElement = feed?.get("entry")
        val entries: List<Any?> = when (entriesElement) {
            is JsonArray -> entriesElement.toList()
            is JsonObject -> listOf(entriesElement)
            else -> emptyList()
        }
        val rawCount = entries.size
        if (rawCount == 0) {
            return ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0)
        }
        val builder = EntityBatchBuilder(today)
        val cleanCountry = cleanSourceText(country, 8).lowercase()
        var skipped = 0

        for ((index, element) in entries.withIndex()) {
            val entry = element as? JsonObject
            if (entry == null) {
                skipped += 1
                continue
            }
            val name = cleanSourceText(entry.sourceObject("im:name")?.sourceString("label"))
            if (name.isEmpty()) {
                skipped += 1
                continue
            }
            val artistObj = entry.sourceObject("im:artist")
            val artist = cleanSourceText(artistObj?.sourceString("label"))
            val artistId = artistObj?.sourceObject("attributes")
                ?.sourceString("im:id")
                ?.trim()
                .orEmpty()
            val idObj = entry.sourceObject("id")
            val albumId = idObj?.sourceObject("attributes")
                ?.sourceString("im:id")
                ?.trim()
                .orEmpty()
                .ifBlank {
                    val normalizedArtist = EntityTextPolicy.normalizeName(artist)
                    val normalizedName = EntityTextPolicy.normalizeName(name)
                    "$cleanCountry:$normalizedArtist:$normalizedName".take(120)
                }
            val category = cleanSourceText(
                entry.sourceObject("category")?.sourceObject("attributes")?.sourceString("label"),
            )
            val releaseRaw = entry.sourceObject("im:releaseDate")?.sourceString("label")
            val releaseDate = parseSourceDateIso(releaseRaw)
            val rank = index + 1
            val rankScore = 1.0 - (rank - 1) / max(1.0, entries.size.toDouble())
            val popularity = max(0.10, min(0.92, 0.16 + 0.76 * rankScore.pow(1.5)))

            val categories = ArrayList<String>()
            categories += listOf("Music", "Album")
            if (category.isNotEmpty()) categories += category
            val tags = listOf(artist, category, cleanCountry).filter { it.isNotEmpty() }

            val key = builder.add(
                source = SOURCE_ID,
                sourceId = albumId,
                nameRaw = name,
                kindRaw = EntityKinds.ALBUM,
                categories = categories,
                tags = tags,
                aliases = emptyList(),
                popularity = popularity,
                releaseYear = parseSourceYear(releaseDate),
                releaseDate = releaseDate,
            )
            if (key == null) {
                skipped += 1
                continue
            }
            if (artist.isNotEmpty()) {
                val artistKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = artistId.ifBlank { relatedSourceId(artist) },
                    name = artist,
                    kind = EntityKinds.MUSIC_ARTIST,
                    categories = listOf("Music", "Artist"),
                    popularity = min(0.9, max(0.15, popularity * 0.85)),
                )
                builder.relate(key, "artist", artistKey, 0.9)
            }
            if (category.isNotEmpty()) {
                val genreKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = relatedSourceId(category),
                    name = category,
                    kind = EntityKinds.TOPIC,
                    categories = listOf("Genre", "Music"),
                    popularity = 0.22,
                )
                builder.relate(key, "genre", genreKey, 0.7)
            }
        }
        return builder.build(skippedCount = skipped, rawCount = rawCount)
    }

    private const val SOURCE_ID = "itunes_rss"
}

/** Apple iTunes Marketing Tools RSS top-albums chart adapter (storefront cursor). */
class ItunesRssAdapter(
    countries: List<String> = DEFAULT_COUNTRIES,
    private val today: LocalDate = currentUtcDate(),
) : EntitySourceAdapter {
    private val storefronts: List<String> = countries
        .map { cleanSourceText(it, 8).lowercase() }
        .filter { it.isNotEmpty() }
        .distinct()

    override val sourceId: String = "itunes_rss"
    override val bucketKey: String = EntityRatePolicies.ITUNES
    override val defaultCadenceMs: Long = 86_400_000L
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "Data from Apple iTunes / Apple Music Marketing Tools RSS feeds (https://itunes.apple.com/); Apple and iTunes are trademarks of Apple Inc."

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        if (storefronts.isEmpty()) {
            return EntitySyncResult.Unavailable("iTunes RSS requires at least one storefront country")
        }
        val token = cursor?.cursor?.trim()?.lowercase().orEmpty()
        val index = if (token.isEmpty()) {
            0
        } else {
            val found = storefronts.indexOf(token)
            if (found < 0) return EntitySyncResult.Failed("Unknown iTunes RSS storefront cursor: $token", false)
            found
        }
        val country = storefronts[index]
        val nextCursor = if (index + 1 < storefronts.size) {
            SyncCursor(cursor = storefronts[index + 1])
        } else {
            null
        }
        val request = EntityHttpRequest(
            url = "https://itunes.apple.com/$country/rss/topalbums/limit=100/json",
            bucket = bucketKey,
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            requireJsonResponse = true,
        )
        return fetchParsedSource(httpClient, request, bucketKey) { body ->
            val parsed = ItunesRssParser.parseTopAlbums(body, country, today)
            AdapterPage(
                parsed = parsed,
                nextCursor = nextCursor,
                hasMore = nextCursor != null,
            )
        }
    }

    companion object {
        /** Exact storefront list from collect_itunes_rss in scripts/generate_entity_seed.py. */
        val DEFAULT_COUNTRIES: List<String> = listOf(
            "us", "gb", "de", "fr", "jp", "kr", "br", "ca", "au", "se", "nl", "it", "es", "mx",
        )
    }
}

/** Pure Apple iTunes Search / Lookup JSON parser (`results[]` shape). */
object ItunesSearchParser {
    fun parseResults(body: String, today: LocalDate = currentUtcDate()): ParsedSourceBatch {
        val root = parseSourceJson(body) as? JsonObject
            ?: throw EntityParseException("iTunes Search response is not a JSON object")
        val results = root.sourceArray("results")
            ?: throw EntityParseException("iTunes Search response is missing results")
        val rawCount = results.size
        if (rawCount == 0) {
            return ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0)
        }
        val builder = EntityBatchBuilder(today)
        var skipped = 0

        for (element in results) {
            val row = element as? JsonObject
            if (row == null) {
                skipped += 1
                continue
            }
            val wrapper = row.sourceString("wrapperType")?.trim()?.lowercase().orEmpty()
            val kindRaw = row.sourceString("kind")?.trim()?.lowercase().orEmpty()
            val collectionType = row.sourceString("collectionType")?.trim()?.lowercase().orEmpty()
            val isArtist = wrapper == "artist" || wrapper == "musicartist" || kindRaw == "musicartist"
            val isCollection = wrapper == "collection"
            val isTrack = wrapper == "track" || wrapper == "ebook" || wrapper == "audiobook"
            val isEbook = wrapper == "ebook" || wrapper == "audiobook" || kindRaw == "ebook" ||
                collectionType == "book" || collectionType == "ebook" || collectionType == "audiobook"
            val isPodcast = collectionType == "podcast" || kindRaw == "podcast"
            val isSoftware = wrapper == "software" || kindRaw == "software"
            val isSong = isTrack && !isEbook && !isPodcast && (kindRaw == "song" || kindRaw.isEmpty())
            val isAlbum = isCollection && !isEbook && !isPodcast &&
                (collectionType == "album" || collectionType.isEmpty())
            val isTv = isCollection && collectionType == "tv season"

            val entityKind: String
            val categories: List<String>
            when {
                isArtist -> {
                    entityKind = EntityKinds.MUSIC_ARTIST
                    categories = listOf("Music", "Artist")
                }
                isEbook -> {
                    entityKind = EntityKinds.BOOK
                    categories = listOf("Books", "Book")
                }
                isPodcast -> {
                    entityKind = EntityKinds.OTHER
                    categories = listOf("Audio", "Podcast")
                }
                isAlbum -> {
                    entityKind = EntityKinds.ALBUM
                    categories = listOf("Music", "Album")
                }
                isSong -> {
                    entityKind = EntityKinds.OTHER
                    categories = listOf("Music", "Song")
                }
                isTv -> {
                    entityKind = EntityKinds.TV_SHOW
                    categories = listOf("Shows", "TV")
                }
                isSoftware -> {
                    entityKind = EntityKinds.TECH
                    categories = listOf("Apps", "Tech")
                }
                else -> {
                    skipped += 1
                    continue
                }
            }

            val artistName = cleanSourceText(row.sourceString("artistName"))
            val collectionName = cleanSourceText(row.sourceString("collectionName"))
            val trackName = cleanSourceText(row.sourceString("trackName"))
            val name = when (entityKind) {
                EntityKinds.MUSIC_ARTIST -> firstNonBlank(artistName, collectionName, trackName)
                EntityKinds.ALBUM -> firstNonBlank(collectionName, trackName)
                EntityKinds.BOOK -> if (isTrack) {
                    firstNonBlank(trackName, collectionName)
                } else {
                    firstNonBlank(collectionName, trackName)
                }
                EntityKinds.OTHER -> if (isSong) {
                    firstNonBlank(trackName, collectionName)
                } else {
                    firstNonBlank(collectionName, trackName, artistName)
                }
                EntityKinds.TECH -> firstNonBlank(trackName, collectionName)
                EntityKinds.TV_SHOW -> firstNonBlank(collectionName, trackName)
                else -> firstNonBlank(collectionName, trackName, artistName)
            }
            if (name.isEmpty()) {
                skipped += 1
                continue
            }

            val artistId = row.sourceString("artistId")?.trim().orEmpty()
            val collectionId = row.sourceString("collectionId")?.trim().orEmpty()
            val trackId = row.sourceString("trackId")?.trim().orEmpty()
            val rawId = when (entityKind) {
                EntityKinds.MUSIC_ARTIST -> artistId
                EntityKinds.ALBUM -> collectionId
                EntityKinds.BOOK -> if (isTrack) {
                    trackId.ifBlank { collectionId }
                } else {
                    collectionId.ifBlank { trackId }
                }
                EntityKinds.OTHER -> if (isSong) {
                    trackId.ifBlank { collectionId }
                } else {
                    collectionId.ifBlank { trackId }
                }
                EntityKinds.TECH -> trackId.ifBlank { collectionId }
                EntityKinds.TV_SHOW -> collectionId
                else -> collectionId.ifBlank { trackId }.ifBlank { artistId }
            }
            val sourceId = rawId.ifBlank { relatedSourceId(name) }
            if (sourceId.isBlank()) {
                skipped += 1
                continue
            }

            val releaseRaw = row.sourceString("releaseDate")
            val releaseDate = parseSourceDateIso(releaseRaw)
            val releaseYear = parseSourceYear(releaseDate ?: releaseRaw)
            val genre = cleanSourceText(row.sourceString("primaryGenreName")).ifBlank {
                row.sourceArray("genres")
                    ?.firstNotNullOfOrNull { cleanSourceText(it.sourceString()).ifBlank { null } }
                    .orEmpty()
            }
            val country = cleanSourceText(row.sourceString("country"))
            val popularity = 0.16 + 0.22 * stableHash01("itunes_search:$sourceId:$name")

            val tagList = ArrayList<String>()
            if (artistName.isNotEmpty() && entityKind != EntityKinds.MUSIC_ARTIST) tagList += artistName
            if (genre.isNotEmpty()) tagList += genre
            if ((isSong || entityKind == EntityKinds.BOOK) && collectionName.isNotEmpty()) {
                tagList += collectionName
            }
            if (country.isNotEmpty()) tagList += country

            val key = builder.add(
                source = SOURCE_ID,
                sourceId = sourceId,
                nameRaw = name,
                kindRaw = entityKind,
                categories = if (genre.isNotEmpty()) categories + genre else categories,
                tags = tagList,
                aliases = emptyList(),
                popularity = popularity,
                releaseYear = releaseYear,
                releaseDate = releaseDate,
            )
            if (key == null) {
                skipped += 1
                continue
            }

            if (entityKind == EntityKinds.ALBUM || entityKind == EntityKinds.OTHER || entityKind == EntityKinds.TV_SHOW) {
                if (artistName.isNotEmpty() && entityKind == EntityKinds.ALBUM) {
                    val artistKey = builder.addRelated(
                        source = SOURCE_ID,
                        sourceId = artistId.ifBlank { relatedSourceId(artistName) },
                        name = artistName,
                        kind = EntityKinds.MUSIC_ARTIST,
                        categories = listOf("Music", "Artist"),
                        popularity = min(0.9, max(0.15, popularity * 0.85)),
                    )
                    builder.relate(key, "artist", artistKey, 0.9)
                } else if (artistName.isNotEmpty() && isSong) {
                    val artistKey = builder.addRelated(
                        source = SOURCE_ID,
                        sourceId = artistId.ifBlank { relatedSourceId(artistName) },
                        name = artistName,
                        kind = EntityKinds.MUSIC_ARTIST,
                        categories = listOf("Music", "Artist"),
                        popularity = min(0.9, max(0.15, popularity * 0.85)),
                    )
                    builder.relate(key, "artist", artistKey, 0.85)
                }
            }
            if (isSong && collectionName.isNotEmpty()) {
                val albumKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = collectionId.ifBlank { relatedSourceId(collectionName) },
                    name = collectionName,
                    kind = EntityKinds.ALBUM,
                    categories = listOf("Music", "Album"),
                    popularity = min(0.9, max(0.15, popularity * 0.85)),
                )
                builder.relate(key, "album", albumKey, 0.8)
            }
            if (entityKind == EntityKinds.BOOK && artistName.isNotEmpty()) {
                val authorKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = artistId.ifBlank { relatedSourceId(artistName) },
                    name = artistName,
                    kind = EntityKinds.CREATOR,
                    categories = listOf("Books", "Creator"),
                    popularity = 0.25,
                )
                builder.relate(key, "author", authorKey, 0.85)
            }
            if (entityKind == EntityKinds.TECH && artistName.isNotEmpty()) {
                val developerKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = artistId.ifBlank { relatedSourceId(artistName) },
                    name = artistName,
                    kind = EntityKinds.CREATOR,
                    categories = listOf("Apps", "Creator", "Developer"),
                    popularity = 0.25,
                )
                builder.relate(key, "developer", developerKey, 0.85)
            }
            if (isPodcast && artistName.isNotEmpty()) {
                val creatorKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = artistId.ifBlank { relatedSourceId(artistName) },
                    name = artistName,
                    kind = EntityKinds.CREATOR,
                    categories = listOf("Creator", "Podcast"),
                    popularity = 0.22,
                )
                builder.relate(key, "creator", creatorKey, 0.8)
            }
            if (genre.isNotEmpty()) {
                val genreCategory = when (entityKind) {
                    EntityKinds.BOOK -> listOf("Genre", "Books")
                    EntityKinds.TECH -> listOf("Genre", "Apps")
                    EntityKinds.OTHER -> if (isPodcast) listOf("Genre", "Podcast") else listOf("Genre", "Music")
                    EntityKinds.TV_SHOW -> listOf("Genre", "TV")
                    else -> listOf("Genre", "Music")
                }
                val genreKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = relatedSourceId(genre),
                    name = genre,
                    kind = EntityKinds.TOPIC,
                    categories = genreCategory,
                    popularity = 0.22,
                )
                builder.relate(key, "genre", genreKey, 0.7)
            }
        }
        return builder.build(skippedCount = skipped, rawCount = rawCount)
    }

    private fun firstNonBlank(vararg values: String?): String {
        for (value in values) {
            val cleaned = cleanSourceText(value)
            if (cleaned.isNotEmpty()) return cleaned
        }
        return ""
    }

    private const val SOURCE_ID = "itunes_search"
}

/** Apple iTunes Search/Lookup metadata enrichment adapter on the `itunes` bucket. */
class ItunesSearchAdapter(
    terms: List<String> = emptyList(),
    private val entity: String = "album",
    private val limit: Int = 50,
    private val today: LocalDate = currentUtcDate(),
) : EntitySourceAdapter {
    private val configuredTerms: List<String> = terms
        .map { cleanSourceText(it, 120) }
        .filter { it.isNotEmpty() }

    override val sourceId: String = "itunes_search"
    override val bucketKey: String = EntityRatePolicies.ITUNES
    override val defaultCadenceMs: Long = 86_400_000L
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "Metadata from the Apple iTunes Search/Lookup API (https://itunes.apple.com/); Apple and iTunes are trademarks of Apple Inc."

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        val token = cursor?.cursor?.trim().orEmpty()
        val requestUrl: String
        val nextCursor: SyncCursor?

        if (token.startsWith(LOOKUP_PREFIX)) {
            val ids = token.removePrefix(LOOKUP_PREFIX)
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() && it.all { ch -> ch.isDigit() } }
            if (ids.isEmpty()) {
                return EntitySyncResult.Failed("Invalid iTunes lookup cursor", retryable = false)
            }
            requestUrl = "https://itunes.apple.com/lookup?id=${ids.joinToString(",")}"
            nextCursor = null
        } else {
            val term: String
            if (configuredTerms.isNotEmpty()) {
                val start = if (token.isEmpty()) {
                    0
                } else {
                    token.toIntOrNull()?.coerceIn(0, configuredTerms.size)
                        ?: return EntitySyncResult.Failed("Invalid iTunes search cursor", retryable = false)
                }
                if (start >= configuredTerms.size) {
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
                term = configuredTerms[start]
                val nextIndex = start + 1
                nextCursor = if (nextIndex < configuredTerms.size) {
                    SyncCursor(cursor = nextIndex.toString())
                } else {
                    null
                }
            } else {
                if (token.isEmpty()) {
                    return EntitySyncResult.Unavailable(
                        "iTunes Search requires configured terms, a term cursor, or a lookup: cursor",
                    )
                }
                term = token
                nextCursor = null
            }
            val encodedTerm = URLEncoder.encode(term, "UTF-8")
            val encodedEntity = URLEncoder.encode(entity.trim().ifBlank { "album" }, "UTF-8")
            requestUrl = "https://itunes.apple.com/search?term=$encodedTerm" +
                "&entity=$encodedEntity&limit=${limit.coerceIn(1, 200)}"
        }

        val request = EntityHttpRequest(
            url = requestUrl,
            bucket = bucketKey,
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            requireJsonResponse = true,
        )
        return fetchParsedSource(httpClient, request, bucketKey) { body ->
            val parsed = ItunesSearchParser.parseResults(body, today)
            AdapterPage(
                parsed = parsed,
                nextCursor = nextCursor,
                hasMore = nextCursor != null,
            )
        }
    }

    companion object {
        private const val LOOKUP_PREFIX = "lookup:"
    }
}
