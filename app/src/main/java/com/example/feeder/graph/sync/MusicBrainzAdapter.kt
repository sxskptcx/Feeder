package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityKinds
import com.example.feeder.graph.EntityTextPolicy
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.net.URLEncoder
import java.time.LocalDate
import kotlin.math.max
import kotlin.math.min

internal data class MusicBrainzPageMeta(
    val count: Int?,
    val offset: Int?,
)

/** Pure MusicBrainz `ws/2` artist + release parser matching the 2.3 seed formulas. */
object MusicBrainzParser {

    internal fun parsePageMeta(body: String): MusicBrainzPageMeta {
        val root = parseSourceJson(body) as? JsonObject
            ?: throw EntityParseException("MusicBrainz response is not a JSON object")
        return MusicBrainzPageMeta(
            count = root.sourceString("count")?.trim()?.toIntOrNull(),
            offset = root.sourceString("offset")?.trim()?.toIntOrNull(),
        )
    }

    fun parseArtists(
        body: String,
        tagSlice: String? = null,
        today: LocalDate = currentUtcDate(),
    ): ParsedSourceBatch {
        val root = parseSourceJson(body) as? JsonObject
            ?: throw EntityParseException("MusicBrainz artist response is not a JSON object")
        val artists = root.sourceArray("artists") ?: JsonArray(emptyList())
        val rawCount = artists.size
        if (rawCount == 0) {
            return ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0)
        }
        val builder = EntityBatchBuilder(today)
        val sliceTag = cleanSourceText(tagSlice, 80)
        var skipped = 0

        for (element in artists) {
            val artist = element as? JsonObject
            if (artist == null) {
                skipped += 1
                continue
            }
            val name = cleanSourceText(artist.sourceString("name"))
            val mbid = artist.sourceString("id")?.trim().orEmpty()
            if (name.isEmpty() || mbid.isEmpty()) {
                skipped += 1
                continue
            }
            val tagsList = tagAndGenreNames(artist)
            val aliases = (artist.sourceArray("aliases") ?: JsonArray(emptyList()))
                .mapNotNull { aliasElement ->
                    val alias = aliasElement as? JsonObject ?: return@mapNotNull null
                    cleanSourceText(alias.sourceString("name")).ifBlank { null }
                }
            val area = artist.sourceObject("area")
            val areaName = cleanSourceText(area?.sourceString("name"))
            val beginArea = artist.sourceObject("begin-area")
            val beginAreaName = cleanSourceText(beginArea?.sourceString("name"))
            val country = cleanSourceText(artist.sourceString("country"))
            val lifeSpan = artist.sourceObject("life-span")
            val beginYear = parseSourceYear(lifeSpan?.sourceString("begin"))
            val artistType = cleanSourceText(artist.sourceString("type"))
            val disambiguation = cleanSourceText(artist.sourceString("disambiguation"))
            val popularity = richnessPopularity(artist)

            val categories = ArrayList<String>()
            categories += listOf("Music", "Artist")
            if (artistType.isNotEmpty()) categories += artistType
            if (country.isNotEmpty()) categories += country

            val tags = ArrayList<String>()
            tags += tagsList
            if (sliceTag.isNotEmpty()) tags += sliceTag
            if (country.isNotEmpty()) tags += country

            val extraFields = LinkedHashMap<String, String>()
            if (disambiguation.isNotEmpty()) extraFields["disambiguation"] = disambiguation

            val key = builder.add(
                source = SOURCE_ID,
                sourceId = mbid,
                nameRaw = name,
                kindRaw = EntityKinds.MUSIC_ARTIST,
                categories = categories,
                tags = tags,
                aliases = aliases,
                popularity = popularity,
                startYear = beginYear,
                extraFields = extraFields,
            )
            if (key == null) {
                skipped += 1
                continue
            }
            if (tagsList.isNotEmpty()) {
                for (tag in tagsList.take(6)) {
                    val tagKey = builder.addRelated(
                        source = SOURCE_ID,
                        sourceId = relatedSourceId(tag),
                        name = tag,
                        kind = EntityKinds.TOPIC,
                        categories = listOf("Genre", "Music"),
                        popularity = 0.20,
                    )
                    builder.relate(key, "genre", tagKey, 0.7)
                }
            }
            if (areaName.isNotEmpty()) {
                val areaKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = relatedSourceId(areaName),
                    name = areaName,
                    kind = EntityKinds.PLACE,
                    categories = listOf("Place", "Music"),
                    popularity = 0.18,
                )
                builder.relate(key, "from_area", areaKey, 0.65)
            }
            if (beginAreaName.isNotEmpty()) {
                val beginAreaKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = relatedSourceId(beginAreaName),
                    name = beginAreaName,
                    kind = EntityKinds.PLACE,
                    categories = listOf("Place", "Music"),
                    popularity = 0.15,
                )
                builder.relate(key, "begin_area", beginAreaKey, 0.55)
            }
            if (country.isNotEmpty()) {
                val countryKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = relatedSourceId(country),
                    name = country,
                    kind = EntityKinds.PLACE,
                    categories = listOf("Place", "Country"),
                    popularity = 0.20,
                )
                builder.relate(key, "country", countryKey, 0.55)
            }
        }
        return builder.build(skippedCount = skipped, rawCount = rawCount)
    }

    fun parseReleases(
        body: String,
        today: LocalDate = currentUtcDate(),
    ): ParsedSourceBatch {
        val root = parseSourceJson(body) as? JsonObject
            ?: throw EntityParseException("MusicBrainz release response is not a JSON object")
        val releases = root.sourceArray("releases")
            ?: root.sourceArray("release-groups")
            ?: throw EntityParseException("MusicBrainz response is missing releases")
        val rawCount = releases.size
        if (rawCount == 0) {
            return ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0)
        }
        val builder = EntityBatchBuilder(today)
        var skipped = 0

        for (element in releases) {
            val release = element as? JsonObject
            if (release == null) {
                skipped += 1
                continue
            }
            val title = cleanSourceText(release.sourceString("title"))
            val releaseId = release.sourceString("id")?.trim().orEmpty()
            if (title.isEmpty() || releaseId.isEmpty()) {
                skipped += 1
                continue
            }
            val primaryType = cleanSourceText(release.sourceString("primary-type"))
            val secondaryTypes = (release.sourceArray("secondary-types") ?: JsonArray(emptyList()))
                .mapNotNull { cleanSourceText(it.sourceString()).ifBlank { null } }
            val tagsList = tagAndGenreNames(release)
            val releaseDateRaw = release.sourceString("first-release-date")
                ?.takeIf { it.isNotBlank() }
                ?: release.sourceString("date")
            val releaseDate = parseSourceDateIso(releaseDateRaw)
            val releaseYear = parseSourceYear(releaseDate ?: releaseDateRaw)
            val disambiguation = cleanSourceText(release.sourceString("disambiguation"))
            val popularity = 0.16 + 0.22 * stableHash01("musicbrainz:release:$releaseId:$title")

            val categories = ArrayList<String>()
            categories += listOf("Music", "Album")
            if (primaryType.isNotEmpty()) categories += primaryType
            categories += secondaryTypes

            val tags = ArrayList<String>()
            tags += tagsList
            if (primaryType.isNotEmpty()) tags += primaryType
            tags += secondaryTypes
            if (!release.sourceString("status").isNullOrBlank()) {
                tags += cleanSourceText(release.sourceString("status"))
            }

            val extraFields = LinkedHashMap<String, String>()
            if (disambiguation.isNotEmpty()) extraFields["disambiguation"] = disambiguation

            val key = builder.add(
                source = SOURCE_ID,
                sourceId = releaseId,
                nameRaw = title,
                kindRaw = EntityKinds.ALBUM,
                categories = categories,
                tags = tags,
                aliases = emptyList(),
                popularity = popularity,
                releaseYear = releaseYear,
                releaseDate = releaseDate,
                extraFields = extraFields,
            )
            if (key == null) {
                skipped += 1
                continue
            }

            val artistCredits = release.sourceArray("artist-credit") ?: JsonArray(emptyList())
            for (creditElement in artistCredits) {
                val credit = creditElement as? JsonObject ?: continue
                val artistObj = credit.sourceObject("artist")
                val artistName = cleanSourceText(
                    artistObj?.sourceString("name") ?: credit.sourceString("name"),
                )
                if (artistName.isEmpty()) continue
                val artistId = artistObj?.sourceString("id")?.trim().orEmpty()
                val artistKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = artistId.ifBlank { relatedSourceId(artistName) },
                    name = artistName,
                    kind = EntityKinds.MUSIC_ARTIST,
                    categories = listOf("Music", "Artist"),
                    popularity = min(0.9, max(0.15, popularity * 0.85)),
                )
                builder.relate(key, "artist", artistKey, 0.9)
            }

            val labelInfos = release.sourceArray("label-info") ?: JsonArray(emptyList())
            for (labelInfoElement in labelInfos) {
                val labelInfo = labelInfoElement as? JsonObject ?: continue
                val label = labelInfo.sourceObject("label")
                val labelName = cleanSourceText(
                    label?.sourceString("name") ?: labelInfo.sourceString("label"),
                )
                if (labelName.isEmpty()) continue
                val labelId = label?.sourceString("id")?.trim().orEmpty()
                val labelKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = labelId.ifBlank { relatedSourceId(labelName) },
                    name = labelName,
                    kind = EntityKinds.CREATOR,
                    categories = listOf("Creator", "Label", "Music"),
                    popularity = 0.22,
                )
                builder.relate(key, "label", labelKey, 0.75)
            }

            for (tag in tagsList.take(6)) {
                val tagKey = builder.addRelated(
                    source = SOURCE_ID,
                    sourceId = relatedSourceId(tag),
                    name = tag,
                    kind = EntityKinds.TOPIC,
                    categories = listOf("Genre", "Music"),
                    popularity = 0.20,
                )
                builder.relate(key, "genre", tagKey, 0.7)
            }
        }
        return builder.build(skippedCount = skipped, rawCount = rawCount)
    }

    /** Mirrors `_mb_richness_popularity` in scripts/generate_entity_seed.py. */
    internal fun richnessPopularity(artist: JsonObject): Double {
        val tagCount = artist.sourceArray("tags")?.size ?: 0
        val aliasCount = artist.sourceArray("aliases")?.size ?: 0
        val isnisCount = artist.sourceArray("isnis")?.size ?: 0
        val areaName = cleanSourceText(artist.sourceObject("area")?.sourceString("name"))
        val lifeBegin = artist.sourceObject("life-span")?.sourceString("begin")
        val richness = min(
            1.0,
            tagCount / 10.0 * 0.45 +
                aliasCount / 6.0 * 0.25 +
                isnisCount / 2.0 * 0.10 +
                (if (areaName.isNotEmpty()) 0.12 else 0.0) +
                (if (!lifeBegin.isNullOrBlank()) 0.08 else 0.0),
        )
        return max(0.05, min(0.42, 0.08 + 0.34 * richness))
    }

    private fun tagAndGenreNames(row: JsonObject): List<String> {
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        for (field in listOf("tags", "genres")) {
            val array = row.sourceArray(field) ?: continue
            for (element in array) {
                val obj = element as? JsonObject ?: continue
                val name = cleanSourceText(obj.sourceString("name"))
                if (name.isEmpty()) continue
                val key = EntityTextPolicy.normalizeName(name)
                if (seen.add(key)) out += name
            }
        }
        return out
    }

    private const val SOURCE_ID = "musicbrainz"
}

/** MusicBrainz adapter with strict 1 req/s bucket, serial connection and offset slices. */
class MusicBrainzAdapter(
    private val tagSlices: List<String> = DEFAULT_ARTIST_TAG_SLICES,
    private val resource: Resource = Resource.ARTIST,
    private val perPage: Int = 100,
    private val today: LocalDate = currentUtcDate(),
) : EntitySourceAdapter {
    enum class Resource(val path: String) {
        ARTIST("artist"),
        RELEASE_GROUP("release-group"),
    }

    override val sourceId: String = "musicbrainz"
    override val bucketKey: String = EntityRatePolicies.MUSICBRAINZ
    override val defaultCadenceMs: Long = 86_400_000L
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "Music metadata from MusicBrainz (https://musicbrainz.org/) — CC0 1.0 public domain data."

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        val slices = tagSlices.map { cleanSourceText(it, 80) }.filter { it.isNotEmpty() }
        if (slices.isEmpty()) {
            return EntitySyncResult.Unavailable("MusicBrainz requires a tag/query slice")
        }
        val (sliceIndex, offset) = parseCursor(cursor?.cursor)
        if (sliceIndex !in slices.indices) {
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
        val tag = slices[sliceIndex]
        val limit = perPage.coerceIn(1, 100)
        val query = URLEncoder.encode("tag:$tag", "UTF-8")
        val url = "https://musicbrainz.org/ws/2/${resource.path}" +
            "?query=$query&fmt=json&limit=$limit&offset=$offset"
        val request = EntityHttpRequest(
            url = url,
            bucket = bucketKey,
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            requireJsonResponse = true,
        )
        return fetchParsedSource(httpClient, request, bucketKey) { body ->
            val meta = MusicBrainzParser.parsePageMeta(body)
            val parsed = when (resource) {
                Resource.ARTIST -> MusicBrainzParser.parseArtists(body, tag, today)
                Resource.RELEASE_GROUP -> MusicBrainzParser.parseReleases(body, today)
            }
            val responseOffset = meta.offset ?: offset
            val totalCount = meta.count ?: (responseOffset + parsed.rawCount)
            val hasMoreInSlice = parsed.rawCount > 0 &&
                responseOffset + parsed.rawCount < totalCount
            val page = when {
                hasMoreInSlice -> {
                    val nextOffset = responseOffset + parsed.rawCount
                    AdapterPage(
                        parsed = parsed,
                        nextCursor = SyncCursor(cursor = "$sliceIndex:$nextOffset"),
                        hasMore = true,
                    )
                }
                sliceIndex + 1 < slices.size -> AdapterPage(
                    parsed = parsed,
                    nextCursor = SyncCursor(cursor = "${sliceIndex + 1}:0"),
                    hasMore = true,
                )
                else -> AdapterPage(
                    parsed = parsed,
                    nextCursor = null,
                    hasMore = false,
                )
            }
            page
        }
    }

    companion object {
        /** Exact tag list from collect_musicbrainz in scripts/generate_entity_seed.py. */
        val DEFAULT_ARTIST_TAG_SLICES: List<String> = listOf(
            "experimental", "noise", "ambient", "electronic", "indie", "punk", "metal",
            "jazz", "hip hop", "classical", "folk", "techno", "house", "idm", "shoegaze",
            "post-punk", "synthwave", "lo-fi", "drone", "industrial", "psychedelic",
            "soul", "funk", "reggae", "blues", "country", "pop", "rock", "rap",
            "black metal", "death metal", "hardcore", "vaporwave", "hyperpop", "dk",
            "minimal", "breaks", "dub", "garage", "emo", "math rock", "post-rock",
        )

        internal fun parseCursor(raw: String?): Pair<Int, Int> {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return 0 to 0
            val parts = text.split(':', limit = 2)
            val sliceIndex = parts.getOrNull(0)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val offset = parts.getOrNull(1)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            return sliceIndex to offset
        }
    }
}
