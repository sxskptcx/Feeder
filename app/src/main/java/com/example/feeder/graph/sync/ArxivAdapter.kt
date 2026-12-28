package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityKinds
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.net.URLEncoder
import java.time.LocalDate
import javax.xml.parsers.DocumentBuilderFactory

data class ArxivParsedPage(
    val batch: ParsedSourceBatch,
    val totalResults: Int? = null,
)

/**
 * Pure arXiv Atom XML parser using standard JDK `javax.xml.parsers` with XXE/external
 * entities disabled (works on host JVM tests and Android with zero new dependencies).
 */
object ArxivParser {
    private const val ATOM_NS = "http://www.w3.org/2005/Atom"
    private const val ARXIV_NS = "http://arxiv.org/schemas/atom"
    private const val OPENSEARCH_NS = "http://a9.com/-/spec/opensearch/1.1/"

    fun parse(
        body: String,
        category: String = "",
        today: LocalDate = currentUtcDate(),
    ): ParsedSourceBatch = parseFeed(body, category, today).batch

    fun parseFeed(
        body: String,
        category: String = "",
        today: LocalDate = currentUtcDate(),
    ): ArxivParsedPage {
        val document = parseAtomDocument(body)
        val totalResults = document.getElementsByTagNameNS(OPENSEARCH_NS, "totalResults")
            .item(0)
            ?.textContent
            ?.trim()
            ?.toIntOrNull()
        val entries = document.getElementsByTagNameNS(ATOM_NS, "entry")
        val rawCount = entries.length
        if (rawCount == 0) {
            return ArxivParsedPage(
                batch = ParsedSourceBatch(emptyList(), emptyList(), skippedCount = 0, rawCount = 0),
                totalResults = totalResults,
            )
        }
        val builder = EntityBatchBuilder(today)
        val cleanCategory = cleanSourceText(category, 80)
        var skipped = 0
        for (index in 0 until rawCount) {
            val entry = entries.item(index) as? Element
            if (entry == null) {
                skipped += 1
                continue
            }
            val idText = childText(entry, ATOM_NS, "id").trim()
            val title = cleanSourceText(childText(entry, ATOM_NS, "title"), 180)
            if (idText.isEmpty() || title.isEmpty()) {
                skipped += 1
                continue
            }
            val arxivId = idText.trimEnd('/').substringAfterLast('/').trim()
            if (arxivId.isEmpty()) {
                skipped += 1
                continue
            }
            val published = childText(entry, ATOM_NS, "published")
            val releaseDate = parseSourceDateIso(published)
            val primaryElement = entry.getElementsByTagNameNS(ARXIV_NS, "primary_category").item(0) as? Element
            val primaryTerm = primaryElement?.getAttribute("term")?.trim().orEmpty()
            val secondaryTerms = ArrayList<String>()
            val atomCategories = entry.getElementsByTagNameNS(ATOM_NS, "category")
            for (catIdx in 0 until atomCategories.length) {
                val term = (atomCategories.item(catIdx) as? Element)?.getAttribute("term")?.trim().orEmpty()
                if (term.isNotEmpty() && term != primaryTerm) {
                    val normalized = com.example.feeder.graph.EntityTextPolicy.normalizeName(term)
                    if (normalized.isNotEmpty() && secondaryTerms.none {
                            com.example.feeder.graph.EntityTextPolicy.normalizeName(it) == normalized
                        }
                    ) {
                        secondaryTerms += term
                    }
                }
            }
            val effectivePrimary = primaryTerm.ifEmpty { secondaryTerms.removeFirstOrNull().orEmpty() }
            val authors = ArrayList<String>()
            val authorNodes = entry.getElementsByTagNameNS(ATOM_NS, "author")
            for (authorIdx in 0 until authorNodes.length) {
                val authorElement = authorNodes.item(authorIdx) as? Element ?: continue
                val name = cleanSourceText(childText(authorElement, ATOM_NS, "name"), 120)
                if (name.isNotEmpty()) authors += name
            }
            val popularity = 0.06 + 0.14 * stableHash01("arxiv:$arxivId")
            val categories = ArrayList<String>()
            categories += listOf("Science", "arXiv")
            if (cleanCategory.isNotEmpty()) categories += cleanCategory
            if (effectivePrimary.isNotEmpty()) categories += effectivePrimary
            val tags = listOf(cleanCategory, effectivePrimary, "paper").filter { it.isNotEmpty() }
            val aliases = if (idText != arxivId) listOf(idText) else emptyList()

            val key = builder.add(
                source = "arxiv",
                sourceId = arxivId,
                nameRaw = title,
                kindRaw = EntityKinds.SCIENCE,
                categories = categories,
                tags = tags,
                aliases = aliases,
                popularity = popularity,
                releaseYear = parseSourceYear(releaseDate),
                releaseDate = releaseDate,
            )
            if (key == null) {
                skipped += 1
                continue
            }
            for (author in authors.take(4)) {
                val authorKey = builder.addRelated(
                    source = "arxiv",
                    sourceId = relatedSourceId(author),
                    name = author,
                    kind = EntityKinds.CREATOR,
                    categories = listOf("Creator", "Researcher", "Science"),
                    popularity = 0.12,
                )
                builder.relate(key, "author", authorKey, 0.75)
            }
            if (effectivePrimary.isNotEmpty()) {
                val primaryKey = builder.addRelated(
                    source = "arxiv",
                    sourceId = relatedSourceId(effectivePrimary),
                    name = effectivePrimary,
                    kind = EntityKinds.TOPIC,
                    categories = listOf("Topic", "Science", "arXiv"),
                    popularity = 0.15,
                )
                builder.relate(key, "field", primaryKey, 0.65)
            }
            for (secondary in secondaryTerms.take(4)) {
                val secondaryKey = builder.addRelated(
                    source = "arxiv",
                    sourceId = relatedSourceId(secondary),
                    name = secondary,
                    kind = EntityKinds.TOPIC,
                    categories = listOf("Topic", "Science", "arXiv"),
                    popularity = 0.15,
                )
                builder.relate(key, "field", secondaryKey, 0.5)
            }
        }
        return ArxivParsedPage(
            batch = builder.build(skippedCount = skipped, rawCount = rawCount),
            totalResults = totalResults,
        )
    }

    private fun parseAtomDocument(body: String): org.w3c.dom.Document {
        if (body.isBlank()) {
            throw EntityParseException("arXiv response body is empty")
        }
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = true
        trySetFeature(factory, "http://apache.org/xml/features/disallow-doctype-decl", true)
        trySetFeature(factory, "http://xml.org/sax/features/external-general-entities", false)
        trySetFeature(factory, "http://xml.org/sax/features/external-parameter-entities", false)
        trySetFeature(factory, "http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        try {
            factory.isXIncludeAware = false
        } catch (_: Exception) {
        }
        try {
            factory.isExpandEntityReferences = false
        } catch (_: Exception) {
        }
        val builder = factory.newDocumentBuilder()
        try {
            builder.setEntityResolver { _, _ -> InputSource(StringReader("")) }
        } catch (_: Exception) {
        }
        return try {
            builder.parse(InputSource(StringReader(body)))
        } catch (error: Exception) {
            val detail = error.message?.replace(Regex("\\s+"), " ")?.trim()?.take(120)
            throw EntityParseException(
                if (detail.isNullOrBlank()) "Invalid arXiv Atom XML" else "Invalid arXiv Atom XML: $detail",
            )
        }
    }

    private fun trySetFeature(
        factory: DocumentBuilderFactory,
        feature: String,
        value: Boolean,
    ) {
        try {
            factory.setFeature(feature, value)
        } catch (_: Exception) {
        }
    }

    private fun childText(parent: Element, namespace: String, localName: String): String {
        val nodes = parent.getElementsByTagNameNS(namespace, localName)
        return nodes.item(0)?.textContent.orEmpty()
    }
}

/** arXiv Atom API adapter routed strictly through the serial `arxiv` (1 req / 3 s) bucket. */
class ArxivAdapter(
    private val categories: List<String> = DEFAULT_CATEGORIES,
    private val maxResults: Int = 100,
    private val maxPagesPerCategory: Int = 5,
    private val today: LocalDate = currentUtcDate(),
) : EntitySourceAdapter {
    private val cleanCategories: List<String> = categories
        .map { cleanSourceText(it, 80) }
        .filter { it.isNotEmpty() }

    override val sourceId: String = "arxiv"
    override val bucketKey: String = EntityRatePolicies.ARXIV
    override val defaultCadenceMs: Long = 3_600_000L
    override val enabledByDefault: Boolean = true
    override val attributionNote: String? =
        "Metadata from arXiv (https://arxiv.org/), operated by Cornell University; Atom API results subject to arXiv terms of use."

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult {
        if (cleanCategories.isEmpty()) {
            return EntitySyncResult.Unavailable("arXiv adapter has no configured category slices")
        }
        val (sliceIndex, offset) = parseCursor(cursor?.cursor)
            ?: return EntitySyncResult.Failed("Invalid arXiv cursor: ${cursor?.cursor}", retryable = false)
        if (sliceIndex >= cleanCategories.size) {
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
        val pageSize = maxResults.coerceIn(1, 2_000)
        val category = cleanCategories[sliceIndex]
        val encodedQuery = URLEncoder.encode("cat:$category", "UTF-8")
        val url = "https://export.arxiv.org/api/query?search_query=$encodedQuery" +
            "&start=$offset&max_results=$pageSize&sortBy=submittedDate&sortOrder=descending"
        val request = EntityHttpRequest(
            url = url,
            bucket = bucketKey,
            accept = "application/atom+xml, application/xml;q=0.9, */*;q=0.1",
            headers = mapOf("Accept" to "application/atom+xml, application/xml;q=0.9, */*;q=0.1"),
            ifNoneMatch = cursor?.etag,
            ifModifiedSince = cursor?.lastModified,
            readTimeoutMs = 45_000,
            allowRetries = false,
            requireJsonResponse = false,
        )
        return fetchParsedSource(httpClient, request, bucketKey) { body ->
            val page = ArxivParser.parseFeed(body, category, today)
            val rawCount = page.batch.rawCount
            val fullPage = rawCount >= pageSize
            val exhaustedByTotal = page.totalResults != null && offset + rawCount >= page.totalResults
            val pagesFetched = offset / pageSize + 1
            val canPageWithinSlice = rawCount > 0 &&
                fullPage &&
                !exhaustedByTotal &&
                pagesFetched < maxPagesPerCategory.coerceAtLeast(1)
            val nextCursor = when {
                canPageWithinSlice -> SyncCursor(cursor = "$sliceIndex:${offset + rawCount}")
                sliceIndex + 1 < cleanCategories.size -> SyncCursor(cursor = "${sliceIndex + 1}:0")
                else -> null
            }
            AdapterPage(
                parsed = page.batch,
                nextCursor = nextCursor,
                hasMore = nextCursor != null,
            )
        }
    }

    companion object {
        /** Exact category list from collect_arxiv in scripts/generate_entity_seed.py. */
        val DEFAULT_CATEGORIES: List<String> = listOf(
            "cs.AI", "cs.LG", "cs.CL", "cs.CV", "cs.DC", "math.CO", "q-bio.NC", "physics.gen-ph",
        )

        internal fun parseCursor(raw: String?): Pair<Int, Int>? {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return 0 to 0
            val parts = text.split(':', limit = 2)
            val sliceIndex = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: return null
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
