package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntityKinds
import com.example.feeder.graph.EntityRecord
import com.example.feeder.graph.JdbcSqlDriver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.SocketTimeoutException
import java.time.LocalDate

private val KNOWLEDGE_FIXED_TODAY: LocalDate = LocalDate.of(2026, 12, 28)

class KnowledgeSourceAdaptersTest {

    private class FakeTime(startMs: Long = 1_800_000_000_000L) {
        var nowMs: Long = startMs
        val sleeps = ArrayList<Long>()
        val clock = RateClock { nowMs }
        val sleeper = RateSleeper { ms ->
            sleeps += ms
            nowMs += ms
        }
    }

    private class TestEnv : AutoCloseable {
        val driver = JdbcSqlDriver.inMemory()
        val core = EntityGraphCore(driver).also { it.initialize() }
        val time = FakeTime()
        val limiter = HostRateLimiter(core, time.clock, time.sleeper)

        fun client(
            transport: EntityHttpTransport,
            policy: EntityHttpPolicy = EntityHttpPolicy(),
        ): EntityHttpClient = EntityHttpClient(limiter, policy, time.clock, transport)

        override fun close() = driver.close()
    }

    private class FakeTransport(
        private val responder: (EntityHttpHop) -> EntityHttpHopResponse,
    ) : EntityHttpTransport {
        val hops = ArrayList<EntityHttpHop>()

        override suspend fun send(hop: EntityHttpHop): EntityHttpHopResponse {
            hops += hop
            return responder(hop)
        }
    }

    private fun fixture(name: String): String =
        checkNotNull(javaClass.getResourceAsStream("/graph/fixtures/$name")) {
            "Missing test fixture $name"
        }.bufferedReader(Charsets.UTF_8).use { it.readText() }

    private fun response(
        hop: EntityHttpHop,
        body: String,
        status: Int = 200,
        contentType: String = "application/json",
        etag: String? = null,
        lastModified: String? = null,
        retryAfter: String? = null,
        errorSnippet: String = "",
    ): EntityHttpHopResponse = EntityHttpHopResponse(
        status = status,
        body = body,
        errorSnippet = errorSnippet,
        contentType = contentType,
        etag = etag,
        lastModified = lastModified,
        retryAfter = retryAfter,
        location = null,
        finalUrl = hop.url,
    )

    private fun ParsedSourceBatch.relationsFor(
        entityKey: EntityKey,
        predicate: String,
    ): List<Pair<EntityRecord, EntityRelationDraft>> =
        relations.filter { it.subjectKey == entityKey && it.predicate == predicate }
            .mapNotNull { relation ->
                val obj = entities.firstOrNull { EntityKey.of(it) == relation.objectKey }
                if (obj == null) null else obj to relation
            }

    // ------------------------------------------------------------------
    // Wikidata
    // ------------------------------------------------------------------

    @Test
    fun `wikidata sparql bindings parse labels dates sitelinks scoring and skip malformed`() {
        val start = WikidataParser.parseEntities(
            body = fixture("wikidata_sparql_entities.json"),
            kind = EntityKinds.GAME,
            domain = "Games",
            yearTarget = "release",
            today = KNOWLEDGE_FIXED_TODAY,
        )
        assertEquals(5, start.rawCount)
        assertEquals(3, start.skippedCount)
        assertEquals(2, start.entities.size)

        val hollow = start.entities.single { it.sourceId == "Q1234" }
        assertEquals("wikidata", hollow.source)
        assertEquals("Hollow Knight", hollow.name)
        assertEquals(EntityKinds.GAME, hollow.kind)
        assertEquals(2017, hollow.releaseYear)
        assertNull(hollow.startYear)
        assertEquals(0.5268690138708483, hollow.popularity, 1e-9)
        assertTrue(hollow.categories.containsAll(listOf("Games", "Wikidata")))
        assertTrue(hollow.extra.contains("\"description\":\"2017 action-adventure video game\""))
        assertTrue(hollow.extra.contains("\"date\":\"2017-02-24\""))

        val dwarf = start.entities.single { it.sourceId == "Q5678" }
        assertEquals("Dwarf Fortress", dwarf.name)
        assertNull(dwarf.releaseYear)
        assertNull(dwarf.startYear)
        assertEquals(0.3210427524667035, dwarf.popularity, 1e-9)
        assertFalse(dwarf.extra.contains("\"date\""))

        val startYearBody = """
            {
              "results": {
                "bindings": [
                  {
                    "item": {"type": "uri", "value": "http://www.wikidata.org/entity/Q44190"},
                    "label": {"type": "literal", "value": "Radiohead"},
                    "sitelinks": {"type": "literal", "value": "250"},
                    "date": {"type": "literal", "value": "1985-10-07T00:00:00Z"},
                    "alias": {"type": "literal", "value": "Radio Head"}
                  }
                ]
              }
            }
        """.trimIndent()
        val startYear = WikidataParser.parseEntities(
            body = startYearBody,
            kind = EntityKinds.MUSIC_ARTIST,
            domain = "Music",
            yearTarget = "start",
            today = KNOWLEDGE_FIXED_TODAY,
        )
        val band = startYear.entities.single()
        assertEquals(1985, band.startYear)
        assertNull(band.releaseYear)
        assertEquals(0.85, band.popularity, 1e-9)
        assertTrue(band.aliases.contains("Radio Head"))
    }

    @Test
    fun `wikidata relation bindings include subject entity object entity and exact seed predicate`() {
        val batch = WikidataParser.parseRelations(
            body = fixture("wikidata_sparql_relations.json"),
            originKind = EntityKinds.GAME,
            predicate = "genre",
            objectKind = EntityKinds.TOPIC,
            objectCategories = listOf("Genre", "Games"),
            domain = "Games",
            yearTarget = "release",
            today = KNOWLEDGE_FIXED_TODAY,
        )
        assertEquals(3, batch.rawCount)
        assertEquals(1, batch.skippedCount)

        val hollow = batch.entities.single { it.sourceId == "Q1234" && it.kind == EntityKinds.GAME }
        assertEquals("Hollow Knight", hollow.name)
        assertEquals(2017, hollow.releaseYear)
        assertEquals(0.5268690138708483, hollow.popularity, 1e-9)
        assertTrue(hollow.categories.containsAll(listOf("Games", "Wikidata")))

        val genre = batch.relationsFor(EntityKey.of(hollow), "genre").single()
        assertEquals("Metroidvania", genre.first.name)
        assertEquals("Q12345", genre.first.sourceId)
        assertEquals(EntityKinds.TOPIC, genre.first.kind)
        assertEquals(listOf("Games", "Genre"), genre.first.categories)
        assertEquals(0.18, genre.first.popularity, 1e-9)
        assertEquals(0.8, genre.second.weight, 1e-9)

        val dwarfGenre = batch.relationsFor(
            EntityKey.of(batch.entities.single { it.sourceId == "Q5678" }),
            "genre",
        ).single()
        assertEquals("Construction and management simulation", dwarfGenre.first.name)
        assertEquals("d:construction and management simulation", dwarfGenre.first.sourceId)
    }

    @Test
    fun `wikidata adapter uses sparql bucket explicit limit and resumable slice cursor`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                response(hop, fixture("wikidata_sparql_entities.json"), contentType = "application/sparql-results+json;charset=utf-8")
            }
            val client = env.client(transport)
            val adapter = WikidataAdapter(today = KNOWLEDGE_FIXED_TODAY)
            assertEquals("wikidata", adapter.sourceId)
            assertEquals(EntityRatePolicies.WIKIDATA_SPARQL, adapter.bucketKey)
            assertEquals(33, WikidataAdapter.defaultSlices().size)
            assertEquals(9, WikidataAdapter.SPECS.size)
            assertEquals(14, WikidataAdapter.RELATION_SPECS.size)

            val first = adapter.fetchBatch(null, client)
            assertTrue("expected Batch, got $first", first is EntitySyncResult.Batch)
            val firstBatch = first as EntitySyncResult.Batch
            assertEquals(1, firstBatch.entities.count { it.kind == EntityKinds.GAME && it.sourceId == "Q1234" })
            assertTrue(firstBatch.hasMore)
            assertEquals("1", firstBatch.nextCursor?.cursor)
            val hop = transport.hops.single()
            assertTrue(hop.url.startsWith("https://query.wikidata.org/sparql?"))
            assertTrue(hop.url.contains("format=json"))
            val decoded = java.net.URLDecoder.decode(hop.url, "UTF-8")
            assertTrue(decoded.contains("LIMIT 1500"))
            assertTrue(decoded.contains("wikibase:sitelinks"))
            assertTrue(decoded.contains("?sitelinks >= 8"))
            assertTrue(decoded.contains("wdt:P577"))
            assertEquals("application/sparql-results+json", hop.headers["Accept"])

            val invalid = adapter.fetchBatch(SyncCursor(cursor = "not-a-number"), client)
            assertTrue(invalid is EntitySyncResult.Failed)
            assertFalse((invalid as EntitySyncResult.Failed).retryable)
            assertEquals(1, transport.hops.size)
        }
    }

    @Test
    fun `wikidata sparql timeout and 429 are never retried inside client`() = runBlocking {
        TestEnv().use { env ->
            val timeoutTransport = FakeTransport { _ ->
                throw SocketTimeoutException("Read timed out")
            }
            // Default HTTP policy would retry transient failures 3x; wikidata:sparql must not.
            val timeoutClient = env.client(timeoutTransport, EntityHttpPolicy())
            val timeoutResult = WikidataAdapter(today = KNOWLEDGE_FIXED_TODAY).fetchBatch(null, timeoutClient)
            assertTrue("expected Failed, got $timeoutResult", timeoutResult is EntitySyncResult.Failed)
            val failed = timeoutResult as EntitySyncResult.Failed
            assertEquals("Request timed out", failed.reason)
            assertTrue(failed.retryable)
            assertEquals(1, timeoutTransport.hops.size)
            assertTrue(env.time.sleeps.isEmpty())
        }

        TestEnv().use { env ->
            val rateTransport = FakeTransport { hop ->
                response(
                    hop = hop,
                    body = "",
                    status = 429,
                    retryAfter = "2",
                    errorSnippet = "Too Many Requests",
                )
            }
            val rateClient = env.client(rateTransport, EntityHttpPolicy())
            val rateResult = WikidataAdapter(today = KNOWLEDGE_FIXED_TODAY).fetchBatch(null, rateClient)
            assertTrue("expected RateLimited, got $rateResult", rateResult is EntitySyncResult.RateLimited)
            assertEquals(2_000L, (rateResult as EntitySyncResult.RateLimited).retryAfterMs)
            assertEquals(1, rateTransport.hops.size)
            assertTrue(env.time.sleeps.isEmpty())
            assertEquals(
                env.time.nowMs + 2_000L,
                env.core.loadQuota(EntityRatePolicies.WIKIDATA_SPARQL, HostRateLimiter.WINDOW_BACKOFF)?.resetAt,
            )
        }
    }

    // ------------------------------------------------------------------
    // Wikipedia
    // ------------------------------------------------------------------

    @Test
    fun `wikipedia search json parses titles wordcount scoring redirects and skips missing fields`() {
        val batch = WikipediaParser.parseSearch(
            body = fixture("wikipedia_search.json"),
            query = "history",
            kind = EntityKinds.HISTORY,
            group = "History",
            today = KNOWLEDGE_FIXED_TODAY,
        )
        assertEquals(6, batch.rawCount)
        assertEquals(3, batch.skippedCount)
        assertEquals(3, batch.entities.size)

        val radiohead = batch.entities.single { it.sourceId == "44190" }
        assertEquals("wikipedia", radiohead.source)
        assertEquals("Radiohead", radiohead.name)
        assertEquals(EntityKinds.HISTORY, radiohead.kind)
        assertEquals(0.5726565505118758, radiohead.popularity, 1e-9)
        assertTrue(radiohead.categories.containsAll(listOf("History", "Wikipedia")))
        assertTrue(radiohead.tags.containsAll(listOf("history", "wikipedia")))
        assertTrue(radiohead.aliases.contains("Radio Head"))
        assertNull(radiohead.releaseYear)

        val okComputer = batch.entities.single { it.sourceId == "44195" }
        assertEquals(0.3999730329643377, okComputer.popularity, 1e-9)

        val kidA = batch.entities.single { it.sourceId == "44198" }
        assertEquals(0.04, kidA.popularity, 1e-9)
        assertFalse(batch.entities.any { it.name.startsWith("List of ") })
        assertFalse(batch.entities.any { it.name.contains("(disambiguation)") })
    }

    @Test
    fun `wikipedia adapter paginates query slices with cursor and forwards 304 validators`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                response(hop, fixture("wikipedia_search.json"))
            }
            val client = env.client(transport)
            val adapter = WikipediaAdapter(
                queries = listOf(
                    WikipediaQuerySpec("history", EntityKinds.HISTORY, "History"),
                    WikipediaQuerySpec("physics", EntityKinds.SCIENCE, "Science"),
                ),
                today = KNOWLEDGE_FIXED_TODAY,
            )
            assertEquals("wikipedia", adapter.sourceId)
            assertEquals(EntityRatePolicies.WIKIPEDIA, adapter.bucketKey)
            assertEquals(20, WikipediaAdapter.DEFAULT_QUERIES.size)
            assertNotNull(adapter.attributionNote)

            val first = adapter.fetchBatch(null, client) as EntitySyncResult.Batch
            assertTrue(first.hasMore)
            assertEquals("1", first.nextCursor?.cursor)
            val firstUrl = transport.hops[0].url
            assertTrue(firstUrl.startsWith("https://en.wikipedia.org/w/api.php?"))
            assertTrue(firstUrl.contains("action=query"))
            assertTrue(firstUrl.contains("list=search"))
            assertTrue(firstUrl.contains("srsearch=history"))
            assertTrue(firstUrl.contains("srlimit=500"))
            assertTrue(firstUrl.contains("srprop=size%7Cwordcount%7Ctimestamp"))

            val second = adapter.fetchBatch(first.nextCursor, client) as EntitySyncResult.Batch
            assertFalse(second.hasMore)
            assertNull(second.nextCursor)
            assertTrue(transport.hops[1].url.contains("srsearch=physics"))

            val invalid = adapter.fetchBatch(SyncCursor(cursor = "bad"), client)
            assertTrue(invalid is EntitySyncResult.Failed)
            assertFalse((invalid as EntitySyncResult.Failed).retryable)
        }
    }

    // ------------------------------------------------------------------
    // Open Library
    // ------------------------------------------------------------------

    @Test
    fun `open library parses works authors subjects and edition count scoring`() {
        val batch = OpenLibraryParser.parseSearch(
            body = fixture("openlibrary_search.json"),
            subject = "science fiction",
            today = KNOWLEDGE_FIXED_TODAY,
        )
        assertEquals(4, batch.rawCount)
        assertEquals(2, batch.skippedCount)
        assertEquals(2, batch.entities.count { it.kind == EntityKinds.BOOK })

        val dune = batch.entities.single { it.sourceId == "/works/OL45804W" }
        assertEquals("open_library", dune.source)
        assertEquals("Dune", dune.name)
        assertEquals(EntityKinds.BOOK, dune.kind)
        assertEquals(1965, dune.releaseYear)
        assertEquals(0.7346617209633034, dune.popularity, 1e-9)
        assertTrue(dune.categories.containsAll(listOf("Books", "Literature", "science fiction", "Dune (Imaginary place)", "Fiction", "Classics")))
        assertTrue(dune.tags.containsAll(listOf("Science fiction", "Dune (Imaginary place)", "Fiction", "Classics", "eng", "fre", "ger")))
        assertFalse(dune.tags.contains("spa"))

        val duneKey = EntityKey.of(dune)
        val authors = batch.relationsFor(duneKey, "author")
        assertEquals(2, authors.size)
        val frank = authors.single { it.first.name == "Frank Herbert" }
        assertEquals("OL79034A", frank.first.sourceId)
        assertEquals(EntityKinds.CREATOR, frank.first.kind)
        assertTrue(frank.first.categories.containsAll(listOf("Creator", "Author", "Books")))
        assertEquals(0.7346617209633034 * 0.8, frank.first.popularity, 1e-9)
        assertEquals(0.9, frank.second.weight, 1e-9)
        val brian = authors.single { it.first.name == "Brian Herbert" }
        assertEquals("d:brian herbert", brian.first.sourceId)

        val subjects = batch.relationsFor(duneKey, "subject")
        assertEquals(
            setOf("Science fiction", "Dune (Imaginary place)", "Fiction"),
            subjects.map { it.first.name }.toSet(),
        )
        assertTrue(subjects.all { it.first.kind == EntityKinds.TOPIC && it.second.weight == 0.5 })
        assertTrue(subjects.all { it.first.categories.containsAll(listOf("Subject", "Books")) })

        val minimal = batch.entities.single { it.sourceId == "/works/OL999W" }
        assertEquals(2001, minimal.releaseYear)
        assertEquals(0.05, minimal.popularity, 1e-9)
        val minimalAuthors = batch.relationsFor(EntityKey.of(minimal), "author").single()
        assertEquals("Anonymous", minimalAuthors.first.name)
        assertEquals("d:anonymous", minimalAuthors.first.sourceId)
        val minimalSubjects = batch.relationsFor(EntityKey.of(minimal), "subject")
        assertEquals(listOf("OK"), minimalSubjects.map { it.first.name })
    }

    @Test
    fun `open library adapter paginates subject slice offsets and maps 503 retry-after to RateLimited`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                when {
                    hop.url.contains("subject%3A%22science+fiction%22") && hop.url.contains("offset=0") ->
                        response(hop, fixture("openlibrary_search_page1.json"))
                    hop.url.contains("subject%3A%22science+fiction%22") && hop.url.contains("offset=2") ->
                        response(hop, fixture("openlibrary_search_page2.json"))
                    hop.url.contains("subject%3A%22fantasy%22") ->
                        response(hop, """{"numFound":0,"start":0,"docs":[]}""")
                    else -> error("unexpected URL ${hop.url}")
                }
            }
            val client = env.client(transport)
            val adapter = OpenLibraryAdapter(
                subjects = listOf("science fiction", "fantasy"),
                limit = 2,
                today = KNOWLEDGE_FIXED_TODAY,
            )
            assertEquals("open_library", adapter.sourceId)
            assertEquals(EntityRatePolicies.OPEN_LIBRARY, adapter.bucketKey)
            assertEquals(25, OpenLibraryAdapter.DEFAULT_SUBJECTS.size)
            assertNotNull(adapter.attributionNote)

            val first = adapter.fetchBatch(null, client) as EntitySyncResult.Batch
            assertEquals(2, first.entities.count { it.kind == EntityKinds.BOOK })
            assertTrue(first.hasMore)
            assertEquals("0:2", first.nextCursor?.cursor)
            assertTrue(transport.hops[0].url.startsWith("https://openlibrary.org/search.json?"))
            assertTrue(transport.hops[0].url.contains("limit=2"))
            assertTrue(transport.hops[0].url.contains("offset=0"))
            assertTrue(transport.hops[0].url.contains("fields="))

            val second = adapter.fetchBatch(first.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(listOf("/works/OL3W"), second.entities.filter { it.kind == EntityKinds.BOOK }.map { it.sourceId })
            assertTrue(second.hasMore)
            assertEquals("1:0", second.nextCursor?.cursor)
            assertTrue(transport.hops[1].url.contains("offset=2"))

            val third = adapter.fetchBatch(second.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(0, third.rawCount)
            assertFalse(third.hasMore)
            assertNull(third.nextCursor)
            assertTrue(transport.hops[2].url.contains("subject%3A%22fantasy%22"))
            assertTrue(transport.hops[2].url.contains("offset=0"))

            val invalid = adapter.fetchBatch(SyncCursor(cursor = "bad"), client)
            assertTrue(invalid is EntitySyncResult.Failed)
            assertFalse((invalid as EntitySyncResult.Failed).retryable)
        }

        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                response(
                    hop = hop,
                    body = "",
                    status = 503,
                    retryAfter = "5",
                    errorSnippet = "Service Unavailable",
                )
            }
            val client = env.client(transport)
            val result = OpenLibraryAdapter(today = KNOWLEDGE_FIXED_TODAY).fetchBatch(null, client)
            assertTrue("expected RateLimited, got $result", result is EntitySyncResult.RateLimited)
            assertEquals(5_000L, (result as EntitySyncResult.RateLimited).retryAfterMs)
            assertEquals(1, transport.hops.size)
            assertTrue(env.time.sleeps.isEmpty())
            assertEquals(
                env.time.nowMs + 5_000L,
                env.core.loadQuota(EntityRatePolicies.OPEN_LIBRARY, HostRateLimiter.WINDOW_BACKOFF)?.resetAt,
            )
        }
    }

    // ------------------------------------------------------------------
    // Hacker News Firebase / Algolia
    // ------------------------------------------------------------------

    @Test
    fun `hn firebase items parse epoch dates host tags relations and skip deleted dead null`() {
        val rawItems = listOf(
            fixture("hn_firebase_item_8863.json"),
            fixture("hn_firebase_item_8864.json"),
            fixture("hn_firebase_item_deleted.json"),
            fixture("hn_firebase_item_dead.json"),
            "null",
            "not-json",
            """{"id": 8867, "type": "story", "title": "Hi"}""",
        )
        val batch = HackerNewsParser.parseFirebaseItems(
            rawItems = rawItems,
            requestedIds = listOf("8863", "8864", "8865", "8866", "9991", "9992", "8867"),
            today = KNOWLEDGE_FIXED_TODAY,
        )
        assertEquals(7, batch.rawCount)
        assertEquals(5, batch.skippedCount)
        assertEquals(2, batch.entities.count { it.sourceId in setOf("8863", "8864") })

        val dropbox = batch.entities.single { it.sourceId == "8863" && it.kind == EntityKinds.TOPIC }
        assertEquals("hn_firebase", dropbox.source)
        assertEquals("My YC app: Dropbox - Throw away your USB drive", dropbox.name)
        assertEquals(2007, dropbox.releaseYear)
        assertTrue(dropbox.extra.contains("\"date\":\"2007-04-04\""))
        assertEquals(0.4350559676575382, dropbox.popularity, 1e-9)
        assertTrue(dropbox.categories.containsAll(listOf("Hacker News")))
        assertFalse(dropbox.categories.contains("Topics"))
        assertTrue(dropbox.tags.containsAll(listOf("getdropbox.com", "hacker news", "hn", "hn:hn_firebase")))

        val dropboxKey = EntityKey.of(dropbox)
        val author = batch.relationsFor(dropboxKey, "author").single()
        assertEquals("dhouston", author.first.name)
        assertEquals(EntityKinds.CREATOR, author.first.kind)
        assertEquals(0.12, author.first.popularity, 1e-9)
        assertEquals(0.6, author.second.weight, 1e-9)
        val host = batch.relationsFor(dropboxKey, "source_host").single()
        assertEquals("getdropbox.com", host.first.name)
        assertEquals(EntityKinds.TOPIC, host.first.kind)
        assertEquals(0.15, host.first.popularity, 1e-9)
        assertEquals(0.45, host.second.weight, 1e-9)

        val sqlite = batch.entities.single { it.sourceId == "8864" && it.kind == EntityKinds.TECH }
        assertEquals("SQLite rewritten in Rust", sqlite.name)
        assertEquals(2023, sqlite.releaseYear)
        assertEquals(0.3048335409451414, sqlite.popularity, 1e-9)
        assertTrue(sqlite.tags.contains("sqlite.org"))
        assertTrue(batch.relationsFor(EntityKey.of(sqlite), "source_host").any { it.first.name == "sqlite.org" })
    }

    @Test
    fun `hn firebase adapter caps item fan-out per batch and resumes via cursor`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                when {
                    hop.url.endsWith("/topstories.json") -> response(hop, fixture("hn_firebase_topstories.json"))
                    hop.url.endsWith("/newstories.json") -> response(hop, "[]")
                    hop.url.endsWith("/item/8863.json") -> response(hop, fixture("hn_firebase_item_8863.json"))
                    hop.url.endsWith("/item/8864.json") -> response(hop, fixture("hn_firebase_item_8864.json"))
                    hop.url.endsWith("/item/8865.json") -> response(hop, fixture("hn_firebase_item_deleted.json"))
                    hop.url.endsWith("/item/8866.json") -> response(hop, fixture("hn_firebase_item_dead.json"))
                    else -> error("unexpected URL ${hop.url}")
                }
            }
            val client = env.client(transport)
            val adapter = HackerNewsFirebaseAdapter(itemsPerBatch = 2, today = KNOWLEDGE_FIXED_TODAY)
            assertEquals("hn_firebase", adapter.sourceId)
            assertEquals(EntityRatePolicies.HN_FIREBASE, adapter.bucketKey)
            assertNotNull(adapter.attributionNote)

            val first = adapter.fetchBatch(null, client) as EntitySyncResult.Batch
            assertEquals(2, first.rawCount)
            assertEquals(0, first.skippedCount)
            assertEquals(2, first.entities.count { it.sourceId in setOf("8863", "8864") })
            assertTrue(first.hasMore)
            assertEquals("0:2", first.nextCursor?.cursor)
            assertEquals(3, transport.hops.size)
            assertTrue(transport.hops[0].url.endsWith("/topstories.json"))
            assertTrue(transport.hops[1].url.endsWith("/item/8863.json"))
            assertTrue(transport.hops[2].url.endsWith("/item/8864.json"))

            val second = adapter.fetchBatch(first.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(2, second.rawCount)
            assertEquals(2, second.skippedCount)
            assertTrue(second.entities.isEmpty())
            assertEquals(0, second.relations.size)
            assertTrue(second.hasMore)
            assertEquals("1:0", second.nextCursor?.cursor)
            assertEquals(6, transport.hops.size)
            assertTrue(transport.hops[4].url.endsWith("/item/8865.json"))
            assertTrue(transport.hops[5].url.endsWith("/item/8866.json"))

            val third = adapter.fetchBatch(second.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(0, third.rawCount)
            assertFalse(third.hasMore)
            assertNull(third.nextCursor)
            assertEquals(7, transport.hops.size)
            assertTrue(transport.hops.last().url.endsWith("/newstories.json"))

            val invalid = adapter.fetchBatch(SyncCursor(cursor = "bad"), client)
            assertTrue(invalid is EntitySyncResult.Failed)
            assertFalse((invalid as EntitySyncResult.Failed).retryable)
        }
    }

    @Test
    fun `hn algolia search parses story fields and tolerates missing url and points`() {
        val parsed = HackerNewsParser.parseAlgoliaSearch(
            fixture("hn_algolia_search.json"),
            KNOWLEDGE_FIXED_TODAY,
        )
        assertEquals(2, parsed.nbHits)
        assertEquals(1, parsed.nbPages)
        assertEquals(1662000000L, parsed.oldestCreatedAtI)
        val batch = parsed.batch
        assertEquals(2, batch.rawCount)
        assertEquals(0, batch.skippedCount)

        val sqlite = batch.entities.single { it.sourceId == "12345" && it.kind == EntityKinds.TECH }
        assertEquals("hn_algolia", sqlite.source)
        assertEquals("SQLite: Past, Present, and Future", sqlite.name)
        assertEquals(2022, sqlite.releaseYear)
        assertTrue(sqlite.extra.contains("\"date\":\"2022-09-01\""))
        assertEquals(0.5999730329643378, sqlite.popularity, 1e-9)
        assertTrue(sqlite.categories.containsAll(listOf("Hacker News", "Tech")))
        assertTrue(sqlite.tags.containsAll(listOf("sqlite.org", "hacker news", "hn", "hn:hn_algolia")))
        val sqliteKey = EntityKey.of(sqlite)
        val author = batch.relationsFor(sqliteKey, "author").single()
        assertEquals("pg", author.first.name)
        assertEquals(0.12, author.first.popularity, 1e-9)
        assertEquals(0.6, author.second.weight, 1e-9)
        val host = batch.relationsFor(sqliteKey, "source_host").single()
        assertEquals("sqlite.org", host.first.name)
        assertEquals(0.45, host.second.weight, 1e-9)

        val rome = batch.entities.single { it.sourceId == "12346" && it.kind == EntityKinds.HISTORY }
        assertEquals("A history of ancient Rome", rome.name)
        assertEquals(2022, rome.releaseYear)
        assertEquals(0.05, rome.popularity, 1e-9)
        assertTrue(rome.tags.none { it.contains(".") })
        assertTrue(batch.relationsFor(EntityKey.of(rome), "source_host").isEmpty())

        val malformed = HackerNewsParser.parseAlgoliaSearch(
            """
                {
                  "nbHits": 4,
                  "nbPages": 1,
                  "page": 0,
                  "hits": [
                    "broken",
                    {"objectID": "1", "title": "Hi"},
                    {"objectID": "2", "title": "Valid story title", "points": 20, "created_at_i": "abc"},
                    {"objectID": "3", "title": null}
                  ]
                }
            """.trimIndent(),
            KNOWLEDGE_FIXED_TODAY,
        ).batch
        assertEquals(4, malformed.rawCount)
        assertEquals(3, malformed.skippedCount)
        assertEquals(1, malformed.entities.count { it.sourceId == "2" })
    }

    @Test
    fun `hn algolia adapter paginates pages then slides bounded date window across keywords`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                val url = hop.url
                when {
                    url.contains("query=sqlite") && url.contains("page=0") && !url.contains("numericFilters") -> response(
                        hop,
                        """
                            {"nbHits":6,"nbPages":3,"page":0,"hits":[
                              {"objectID":"1","title":"SQLite story one","points":10,"created_at_i":1662033600},
                              {"objectID":"2","title":"SQLite story two","points":20,"created_at_i":1662000000}
                            ]}
                        """.trimIndent(),
                    )
                    url.contains("query=sqlite") && url.contains("page=1") && !url.contains("numericFilters") -> response(
                        hop,
                        """
                            {"nbHits":6,"nbPages":3,"page":1,"hits":[
                              {"objectID":"3","title":"SQLite story three","points":30,"created_at_i":1661000000},
                              {"objectID":"4","title":"SQLite story four","points":40,"created_at_i":1659000000}
                            ]}
                        """.trimIndent(),
                    )
                    url.contains("query=sqlite") && url.contains("page=0") && url.contains("numericFilters=created_at_i%3C1659000000") -> response(
                        hop,
                        """
                            {"nbHits":1,"nbPages":1,"page":0,"hits":[
                              {"objectID":"5","title":"Older Rust SQLite story","points":50,"created_at_i":1600000000}
                            ]}
                        """.trimIndent(),
                    )
                    url.contains("query=rust") && url.contains("page=0") && !url.contains("numericFilters") -> response(
                        hop,
                        """{"nbHits":0,"nbPages":0,"page":0,"hits":[]}""",
                    )
                    else -> error("unexpected URL $url")
                }
            }
            val client = env.client(transport)
            val adapter = HackerNewsAlgoliaAdapter(
                keywords = listOf("sqlite", "rust"),
                hitsPerPage = 2,
                maxPagesPerWindow = 2,
                maxDateWindows = 2,
                today = KNOWLEDGE_FIXED_TODAY,
            )
            assertEquals("hn_algolia", adapter.sourceId)
            assertEquals(EntityRatePolicies.HN_ALGOLIA, adapter.bucketKey)
            assertEquals(14, HackerNewsAlgoliaAdapter.DEFAULT_KEYWORDS.size)
            assertNotNull(adapter.attributionNote)

            val first = adapter.fetchBatch(null, client) as EntitySyncResult.Batch
            assertEquals(2, first.rawCount)
            assertTrue(first.hasMore)
            assertEquals("0:0:1", first.nextCursor?.cursor)
            val firstUrl = transport.hops[0].url
            assertTrue(firstUrl.startsWith("https://hn.algolia.com/api/v1/search?"))
            assertTrue(firstUrl.contains("query=sqlite"))
            assertTrue(firstUrl.contains("tags=story"))
            assertTrue(firstUrl.contains("hitsPerPage=2"))
            assertTrue(firstUrl.contains("page=0"))
            assertFalse(firstUrl.contains("numericFilters"))

            val second = adapter.fetchBatch(first.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(2, second.rawCount)
            assertTrue(second.hasMore)
            assertEquals("0:1:0:1659000000", second.nextCursor?.cursor)
            assertTrue(transport.hops[1].url.contains("page=1"))

            val third = adapter.fetchBatch(second.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(1, third.rawCount)
            assertTrue(third.hasMore)
            assertEquals("1:0:0", third.nextCursor?.cursor)
            assertTrue(transport.hops[2].url.contains("page=0"))
            assertTrue(transport.hops[2].url.contains("numericFilters=created_at_i%3C1659000000"))

            val fourth = adapter.fetchBatch(third.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(0, fourth.rawCount)
            assertFalse(fourth.hasMore)
            assertNull(fourth.nextCursor)
            assertTrue(transport.hops[3].url.contains("query=rust"))
            assertFalse(transport.hops[3].url.contains("numericFilters"))

            val invalid = adapter.fetchBatch(SyncCursor(cursor = "bad"), client)
            assertTrue(invalid is EntitySyncResult.Failed)
            assertFalse((invalid as EntitySyncResult.Failed).retryable)
        }
    }

    // ------------------------------------------------------------------
    // arXiv
    // ------------------------------------------------------------------

    @Test
    fun `arxiv atom parser cleans whitespace maps categories authors and skips malformed entry`() {
        val parsed = ArxivParser.parseFeed(fixture("arxiv_cs_ai.xml"), category = "cs.AI", today = KNOWLEDGE_FIXED_TODAY)
        assertEquals(10, parsed.totalResults)
        val batch = parsed.batch
        assertEquals(3, batch.rawCount)
        assertEquals(1, batch.skippedCount)

        val attention = batch.entities.single {
            it.sourceId == "1706.03762v7" && it.kind == EntityKinds.SCIENCE
        }
        assertEquals("arxiv", attention.source)
        assertEquals("Attention Is All You Need", attention.name)
        assertEquals(2017, attention.releaseYear)
        assertTrue(attention.extra.contains("\"date\":\"2017-06-12\""))
        assertEquals(0.12288522314151454, attention.popularity, 1e-9)
        assertTrue(attention.categories.containsAll(listOf("Science", "arXiv", "cs.AI", "cs.CL")))
        assertTrue(attention.tags.containsAll(listOf("cs.AI", "cs.CL", "paper")))
        assertTrue(attention.aliases.contains("http://arxiv.org/abs/1706.03762v7"))

        val attentionKey = EntityKey.of(attention)
        val authors = batch.relationsFor(attentionKey, "author")
        assertEquals(4, authors.size)
        assertEquals(
            listOf("Ashish Vaswani", "Noam Shazeer", "Niki Parmar", "Jakob Uszkoreit"),
            authors.map { it.first.name }.sortedBy { listOf("Ashish Vaswani", "Noam Shazeer", "Niki Parmar", "Jakob Uszkoreit").indexOf(it) },
        )
        assertFalse(authors.any { it.first.name == "Llion Jones" })
        assertTrue(authors.all { it.first.kind == EntityKinds.CREATOR && it.second.weight == 0.75 })
        assertTrue(authors.all { it.first.categories.containsAll(listOf("Creator", "Researcher", "Science")) })

        val fields = batch.relationsFor(attentionKey, "field").associate { it.first.name to it.second.weight }
        assertEquals(0.65, fields["cs.CL"]!!, 1e-9)
        assertEquals(0.5, fields["cs.AI"]!!, 1e-9)
        assertEquals(0.5, fields["cs.LG"]!!, 1e-9)

        val tiny = batch.entities.single { it.sourceId == "2401.12345v1" && it.kind == EntityKinds.SCIENCE }
        assertEquals("A Tiny Paper on ArXiv", tiny.name)
        assertEquals(2024, tiny.releaseYear)
        assertEquals(0.0867090537906936, tiny.popularity, 1e-9)
        assertEquals(1, batch.relationsFor(EntityKey.of(tiny), "field").size)
        assertEquals("cs.AI", batch.relationsFor(EntityKey.of(tiny), "field").single().first.name)

        val empty = ArxivParser.parseFeed(fixture("arxiv_empty.xml"), category = "cs.AI", today = KNOWLEDGE_FIXED_TODAY)
        assertEquals(0, empty.totalResults)
        assertEquals(0, empty.batch.rawCount)
        assertTrue(empty.batch.entities.isEmpty())
    }

    @Test
    fun `arxiv adapter paginates start offset then empty feed terminates and malformed feed fails cleanly`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                when {
                    hop.url.contains("start=0") && hop.url.contains("search_query=cat%3Acs.AI") ->
                        response(hop, fixture("arxiv_cs_ai.xml"), contentType = "application/atom+xml; charset=utf-8")
                    hop.url.contains("start=3") && hop.url.contains("search_query=cat%3Acs.AI") ->
                        response(hop, fixture("arxiv_empty.xml"), contentType = "application/atom+xml; charset=utf-8")
                    hop.url.contains("search_query=cat%3Acs.LG") ->
                        response(hop, fixture("arxiv_empty.xml"), contentType = "application/atom+xml; charset=utf-8")
                    else -> error("unexpected URL ${hop.url}")
                }
            }
            val client = env.client(transport)
            val adapter = ArxivAdapter(
                categories = listOf("cs.AI", "cs.LG"),
                maxResults = 3,
                maxPagesPerCategory = 2,
                today = KNOWLEDGE_FIXED_TODAY,
            )
            assertEquals("arxiv", adapter.sourceId)
            assertEquals(EntityRatePolicies.ARXIV, adapter.bucketKey)
            assertEquals(8, ArxivAdapter.DEFAULT_CATEGORIES.size)
            val arxivPolicy = EntityRatePolicies.BUCKETS[EntityRatePolicies.ARXIV]
            assertNotNull(arxivPolicy)
            assertTrue(arxivPolicy!!.serialConnections)
            assertEquals(1, arxivPolicy.maxRequests)
            assertEquals(3_000L, arxivPolicy.windowMs)
            assertNotNull(adapter.attributionNote)

            val first = adapter.fetchBatch(null, client) as EntitySyncResult.Batch
            assertEquals(3, first.rawCount)
            assertEquals(1, first.skippedCount)
            assertTrue(first.hasMore)
            assertEquals("0:3", first.nextCursor?.cursor)
            val firstUrl = transport.hops[0].url
            assertTrue(firstUrl.startsWith("https://export.arxiv.org/api/query?"))
            assertTrue(firstUrl.contains("search_query=cat%3Acs.AI"))
            assertTrue(firstUrl.contains("start=0"))
            assertTrue(firstUrl.contains("max_results=3"))
            assertTrue(firstUrl.contains("sortBy=submittedDate"))

            val second = adapter.fetchBatch(first.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(0, second.rawCount)
            assertTrue(second.hasMore)
            assertEquals("1:0", second.nextCursor?.cursor)
            assertTrue(transport.hops[1].url.contains("start=3"))

            val third = adapter.fetchBatch(second.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(0, third.rawCount)
            assertFalse(third.hasMore)
            assertNull(third.nextCursor)
            assertTrue(transport.hops[2].url.contains("search_query=cat%3Acs.LG"))
            assertTrue(transport.hops[2].url.contains("start=0"))

            val invalid = adapter.fetchBatch(SyncCursor(cursor = "bad"), client)
            assertTrue(invalid is EntitySyncResult.Failed)
            assertFalse((invalid as EntitySyncResult.Failed).retryable)
        }

        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                response(hop, "<feed><entry>", contentType = "application/atom+xml")
            }
            val client = env.client(transport)
            val result = ArxivAdapter(today = KNOWLEDGE_FIXED_TODAY).fetchBatch(null, client)
            assertTrue("expected Failed, got $result", result is EntitySyncResult.Failed)
            assertFalse((result as EntitySyncResult.Failed).retryable)
            assertEquals(1, transport.hops.size)
        }
    }

    // ------------------------------------------------------------------
    // Shared wrapper: 304, cancellation
    // ------------------------------------------------------------------

    @Test
    fun `knowledge adapters forward conditional validators and return NotModified on 304`() = runBlocking {
        val cases: List<Pair<EntitySourceAdapter, String>> = listOf(
            WikidataAdapter(today = KNOWLEDGE_FIXED_TODAY) to "0",
            WikipediaAdapter(today = KNOWLEDGE_FIXED_TODAY) to "0",
            OpenLibraryAdapter(today = KNOWLEDGE_FIXED_TODAY) to "0:0",
            HackerNewsAlgoliaAdapter(today = KNOWLEDGE_FIXED_TODAY) to "0:0:0",
            ArxivAdapter(today = KNOWLEDGE_FIXED_TODAY) to "0:0",
        )
        for ((adapter, cursorValue) in cases) {
            TestEnv().use { env ->
                val transport = FakeTransport { hop ->
                    response(
                        hop = hop,
                        body = "",
                        status = 304,
                        etag = "\"v1\"",
                        lastModified = "Mon, 28 Dec 2026 12:00:00 GMT",
                    )
                }
                val client = env.client(transport)
                val cursor = SyncCursor(
                    cursor = cursorValue,
                    etag = "\"v1\"",
                    lastModified = "Mon, 28 Dec 2026 12:00:00 GMT",
                )
                val result = adapter.fetchBatch(cursor, client)
                assertTrue("expected NotModified for ${adapter.sourceId}, got $result", result is EntitySyncResult.NotModified)
                val notModified = result as EntitySyncResult.NotModified
                assertEquals("\"v1\"", notModified.etag)
                assertEquals("Mon, 28 Dec 2026 12:00:00 GMT", notModified.lastModified)
                val hop = transport.hops.single()
                assertEquals("\"v1\"", hop.headers["If-None-Match"])
                assertEquals("Mon, 28 Dec 2026 12:00:00 GMT", hop.headers["If-Modified-Since"])
            }
        }
    }

    @Test
    fun `knowledge adapters propagate CancellationException without retrying or swallowing`() = runBlocking {
        val adapters: List<EntitySourceAdapter> = listOf(
            WikidataAdapter(today = KNOWLEDGE_FIXED_TODAY),
            WikipediaAdapter(today = KNOWLEDGE_FIXED_TODAY),
            OpenLibraryAdapter(today = KNOWLEDGE_FIXED_TODAY),
            HackerNewsFirebaseAdapter(today = KNOWLEDGE_FIXED_TODAY),
            HackerNewsAlgoliaAdapter(today = KNOWLEDGE_FIXED_TODAY),
            ArxivAdapter(today = KNOWLEDGE_FIXED_TODAY),
        )
        TestEnv().use { env ->
            val policy = EntityHttpPolicy(
                retryPolicy = RetryPolicy(
                    maxAttempts = 3,
                    baseDelayMs = 100L,
                    maxDelayMs = 500L,
                    jitter = { _, _ -> 0L },
                ),
            )
            for (adapter in adapters) {
                var calls = 0
                val transport = object : EntityHttpTransport {
                    override suspend fun send(hop: EntityHttpHop): EntityHttpHopResponse {
                        calls += 1
                        throw CancellationException("cancelled 2.6c1 sync")
                    }
                }
                val client = env.client(transport, policy)
                try {
                    adapter.fetchBatch(null, client)
                    fail("expected CancellationException for ${adapter.sourceId}")
                } catch (cancelled: CancellationException) {
                    assertEquals("cancelled 2.6c1 sync", cancelled.message)
                }
                assertEquals(1, calls)
            }
            assertTrue(env.time.sleeps.isEmpty())
        }
    }
}
