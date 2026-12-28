package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityKinds
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.net.URLEncoder
import java.time.LocalDate
import kotlin.math.max
import kotlin.math.min

data class OpenLibraryParsedPage(
    val batch: ParsedSourceBatch,
    val numFound: Int? = null,
    val start: Int? = null,
)

/** Pure Open Library `search.json` parser matching collect_open_library in generate_entity_seed.py. */
object OpenLibraryParser {
    internal val EDITION_ANCHORS: List<Pair<Double, Double>> = listOf(
        1.0 to 0.05,
        3.0 to 0.15,
        10.0 to 0.28,
        50.0 to 0.48,
        200.0 to 0.70,
        1_000.0 to 0.95,
    )

    fun parseSearch(
        body: String,
        subject: String = "",
        today: LocalDate = currentUtcDate(),
    ): ParsedSourceBatch = parsePage(body, subject, today).batch

    fun parsePage(
        body: String,
        subject: String = "",
        today: LocalDate = currentUtcDate(),
    ): OpenLibraryParsedPage {
        val root = parseSourceJson(body) as? JsonObject
            ?: throw EntityParseException("Open Library response is not a JSON object")
        val docs = root.sourceArray("docs") ?: JsonArray(emptyList())
        val numFound = intOrNull(root.sourceString("numFound"))
        val start = intOrNull(root.sourceString("start"))
        val rawCount = docs.size
        if (rawCount == 0) {
            return OpenLibraryParsedPage(
                batch = ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0),
                numFound = numFound,
                start = start,
            )
        }
        val builder = EntityBatchBuilder(today)
        val cleanSubject = cleanSourceText(subject)
        var skipped = 0
        for (element in docs) {
            val doc = element as? JsonObject
            if (doc == null) {
                skipped += 1
                continue
            }
            val name = cleanSourceText(doc.sourceString("title"))
            val workKey = doc.sourceString("key")?.trim().orEmpty()
            if (name.isEmpty() || workKey.isEmpty()) {
                skipped += 1
                continue
            }
            val docSubjects = (doc.sourceArray("subject") ?: JsonArray(emptyList()))
                .mapNotNull { cleanSourceText(it.sourceString()).ifBlank { null } }
            val authors = (doc.sourceArray("author_name") ?: JsonArray(emptyList()))
                .map { cleanSourceText(it.sourceString()) }
            val authorKeys = (doc.sourceArray("author_key") ?: JsonArray(emptyList()))
                .map { it.sourceString()?.trim().orEmpty() }
            val langs = (doc.sourceArray("language") ?: JsonArray(emptyList()))
                .mapNotNull { cleanSourceText(it.sourceString()).ifBlank { null } }
            val editionCount = doc.sourceString("edition_count")?.trim()?.toDoubleOrNull() ?: 0.0
            val popularity = logScore(editionCount, EDITION_ANCHORS)

            val categories = ArrayList<String>()
            categories += listOf("Books", "Literature")
            if (cleanSubject.isNotEmpty()) categories += cleanSubject
            categories += docSubjects.take(4)
            val tags = ArrayList<String>()
            tags += docSubjects.take(10)
            tags += langs.take(3)

            val key = builder.add(
                source = "open_library",
                sourceId = workKey,
                nameRaw = name,
                kindRaw = EntityKinds.BOOK,
                categories = categories,
                tags = tags,
                aliases = emptyList(),
                popularity = popularity,
                releaseYear = parseSourceYear(doc.sourceString("first_publish_year")),
            )
            if (key == null) {
                skipped += 1
                continue
            }
            for (idx in 0 until min(4, authors.size)) {
                val author = cleanSourceText(authors[idx])
                if (author.isEmpty()) continue
                val aid = authorKeys.getOrNull(idx)?.takeIf { it.isNotEmpty() }
                    ?: relatedSourceId(author)
                val authorKey = builder.addRelated(
                    source = "open_library",
                    sourceId = aid,
                    name = author,
                    kind = EntityKinds.CREATOR,
                    categories = listOf("Creator", "Author", "Books"),
                    popularity = min(0.8, max(0.15, popularity * 0.8)),
                )
                builder.relate(key, "author", authorKey, 0.9)
            }
            for (sub in docSubjects.take(3)) {
                if (sub.length < 2 || sub.none { it.isLetter() }) continue
                val subjectKey = builder.addRelated(
                    source = "open_library",
                    sourceId = relatedSourceId(sub),
                    name = sub,
                    kind = EntityKinds.TOPIC,
                    categories = listOf("Subject", "Books"),
                    popularity = 0.16,
                )
                builder.relate(key, "subject", subjectKey, 0.5)
            }
        }
        return OpenLibraryParsedPage(
            batch = builder.build(skippedCount = skipped, rawCount = rawCount),
            numFound = numFound,
            start = start,
        )
    }

    private fun intOrNull(raw: String?): Int? =
        raw?.trim()?.toIntOrNull() ?: raw?.trim()?.toDoubleOrNull()?.toInt()
}

/** Open Library subject-slice + offset cursor adapter over the existing OPEN_LIBRARY bucket. */
class OpenLibraryAdapter(
    private val subjects: List<String> = DEFAULT_SUBJECTS,
    private val limit: Int = 100,
    private val today: LocalDate = currentUtcDate(),
) : EntitySourceAdapter {
    private val cleanSubjects: List<String> = subjects
        .map { cleanSourceText(it, 120) }
        .filter { it.isNotEmpty() }

    override val sourceId: String = "open_library"
    override val bucketKey: String = EntityRatePolicies.OPEN_LIBRARY
    override val defaultCadenceMs: Long = 86_400_000L
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "Book metadata from Open Library (https://openlibrary.org/) by the Internet Archive."

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        if (cleanSubjects.isEmpty()) {
            return EntitySyncResult.Unavailable("Open Library adapter has no configured subject slices")
        }
        val (sliceIndex, offset) = parseCursor(cursor?.cursor)
            ?: return EntitySyncResult.Failed("Invalid Open Library cursor: ${cursor?.cursor}", retryable = false)
        if (sliceIndex >= cleanSubjects.size) {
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
        val pageSize = limit.coerceIn(1, 100)
        val subject = cleanSubjects[sliceIndex]
        val fields = "key,title,author_name,author_key,first_publish_year,edition_count,subject,cover_i,language,ia"
        val q = URLEncoder.encode("subject:\"$subject\"", "UTF-8")
        val encodedFields = URLEncoder.encode(fields, "UTF-8")
        val url = "https://openlibrary.org/search.json?q=$q&limit=$pageSize&offset=$offset&fields=$encodedFields"
        val request = EntityHttpRequest(
            url = url,
            bucket = bucketKey,
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            readTimeoutMs = 30_000,
            allowRetries = false,
            requireJsonResponse = true,
        )
        return fetchParsedSource(httpClient, request, bucketKey) { body ->
            val page = OpenLibraryParser.parsePage(body, subject, today)
            val rawCount = page.batch.rawCount
            val responseOffset = page.start ?: offset
            val hasMoreInSlice = rawCount > 0 && when {
                page.numFound != null -> responseOffset + rawCount < page.numFound
                else -> rawCount >= pageSize
            }
            val adapterPage = when {
                hasMoreInSlice -> AdapterPage(
                    parsed = page.batch,
                    nextCursor = SyncCursor(cursor = "$sliceIndex:${responseOffset + rawCount}"),
                    hasMore = true,
                )
                sliceIndex + 1 < cleanSubjects.size -> AdapterPage(
                    parsed = page.batch,
                    nextCursor = SyncCursor(cursor = "${sliceIndex + 1}:0"),
                    hasMore = true,
                )
                else -> AdapterPage(
                    parsed = page.batch,
                    nextCursor = null,
                    hasMore = false,
                )
            }
            adapterPage
        }
    }

    companion object {
        /** Exact subject list from collect_open_library in scripts/generate_entity_seed.py. */
        val DEFAULT_SUBJECTS: List<String> = listOf(
            "science fiction", "fantasy", "mystery", "romance", "horror", "thriller",
            "historical fiction", "biography", "philosophy", "poetry", "science",
            "mathematics", "physics", "computer science", "history", "classic literature",
            "young adult", "comics", "art", "music", "cooking", "travel", "politics",
            "economics", "psychology",
        )

        internal fun parseCursor(raw: String?): Pair<Int, Int>? {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return 0 to 0
            val parts = text.split(':', limit = 2)
            val sliceIndex = parts.getOrNull(0)?.trim()?.toIntOrNull()
                ?: return null
            val offset = if (parts.size > 1) {
                parts[1].trim().toIntOrNull() ?: return null
            } else {
                0
            }
            if (sliceIndex < 0 || offset < 0) return null
            return sliceIndex to offset
        }
    }
}
