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
import java.time.LocalDate

private val MEDIA_FIXED_TODAY: LocalDate = LocalDate.of(2026, 12, 28)

class MediaSourceAdaptersTest {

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

    private fun ParsedSourceBatch.bySourceId(id: String): EntityRecord =
        entities.single { it.sourceId == id }

    private fun ParsedSourceBatch.relationsFor(
        entityKey: EntityKey,
        predicate: String,
    ): List<Pair<EntityRecord, EntityRelationDraft>> =
        entities.relationsFor(relations, entityKey, predicate)

    private fun EntitySyncResult.Batch.relationsFor(
        entityKey: EntityKey,
        predicate: String,
    ): List<Pair<EntityRecord, EntityRelationDraft>> =
        entities.relationsFor(relations, entityKey, predicate)

    private fun List<EntityRecord>.relationsFor(
        allRelations: List<EntityRelationDraft>,
        entityKey: EntityKey,
        predicate: String,
    ): List<Pair<EntityRecord, EntityRelationDraft>> =
        allRelations.filter { it.subjectKey == entityKey && it.predicate == predicate }
            .mapNotNull { relation ->
                val obj = firstOrNull { EntityKey.of(it) == relation.objectKey }
                if (obj == null) null else obj to relation
            }

    private fun mbArtistPage(count: Int, offset: Int, vararg ids: String): String {
        val rows = ids.joinToString(",") { id ->
            """{"id":"$id","name":"Artist $id","tags":[],"aliases":[],"isnis":[]}"""
        }
        return """{"count":$count,"offset":$offset,"artists":[$rows]}"""
    }

    // ------------------------------------------------------------------
    // MusicBrainz
    // ------------------------------------------------------------------

    @Test
    fun `musicbrainz parses artists with seed scoring tags aliases areas and relations`() {
        val batch = MusicBrainzParser.parseArtists(
            fixture("musicbrainz_artist_search.json"),
            tagSlice = "post-rock",
            today = MEDIA_FIXED_TODAY,
        )
        assertEquals(3, batch.rawCount)
        assertEquals(0, batch.skippedCount)

        val bruce = batch.entities.single {
            it.kind == EntityKinds.MUSIC_ARTIST && it.sourceId == "70248960-cb53-4ea4-943a-edb18f7d336f"
        }
        assertEquals("musicbrainz", bruce.source)
        assertEquals("Bruce Springsteen", bruce.name)
        assertEquals(1949, bruce.startYear)
        assertNull(bruce.releaseYear)
        assertEquals(0.4194333333333334, bruce.popularity, 1e-9)
        assertTrue(bruce.categories.containsAll(listOf("Music", "Artist", "Person", "US")))
        assertTrue(bruce.tags.containsAll(listOf("rock", "folk", "post-rock", "US")))
        assertTrue(bruce.aliases.contains("The Boss"))
        assertTrue(bruce.extra.contains("musicbrainz"))

        val bruceKey = EntityKey.of(bruce)
        val fromArea = batch.relationsFor(bruceKey, "from_area").single()
        assertEquals("United States", fromArea.first.name)
        assertEquals(EntityKinds.PLACE, fromArea.first.kind)
        assertEquals(listOf("Music", "Place"), fromArea.first.categories)
        assertEquals(0.65, fromArea.second.weight, 1e-9)

        val beginArea = batch.relationsFor(bruceKey, "begin_area").single()
        assertEquals("Long Branch", beginArea.first.name)
        assertEquals(0.55, beginArea.second.weight, 1e-9)

        val country = batch.relationsFor(bruceKey, "country").single()
        assertEquals("US", country.first.name)
        assertEquals(listOf("Country", "Place"), country.first.categories)
        assertEquals(0.55, country.second.weight, 1e-9)

        val genres = batch.relationsFor(bruceKey, "genre")
        assertEquals(6, genres.size)
        assertTrue(genres.any { it.first.name == "rock" })
        assertTrue(genres.all { it.first.kind == EntityKinds.TOPIC && it.second.weight == 0.7 })
        assertTrue(genres.all { it.first.categories == listOf("Genre", "Music") })

        val beatles = batch.entities.single {
            it.kind == EntityKinds.MUSIC_ARTIST && it.sourceId == "b10bbbfc-cf9e-42e0-be17-e2c3e1d2600d"
        }
        assertEquals(1960, beatles.startYear)
        assertEquals(0.42, beatles.popularity, 1e-9)
        assertTrue("disambiguation should be preserved: ${beatles.extra}", beatles.extra.contains("UK rock band"))
        assertTrue(beatles.aliases.contains("ビートルズ"))
        assertTrue(batch.entities.any { it.kind == EntityKinds.PLACE && it.name == "Liverpool" })

        val adapter = MusicBrainzAdapter(today = MEDIA_FIXED_TODAY)
        assertTrue(adapter.enabledByDefault)
        assertEquals("musicbrainz", adapter.sourceId)
        assertEquals(EntityRatePolicies.MUSICBRAINZ, adapter.bucketKey)
        assertNotNull(adapter.attributionNote)
        assertTrue(adapter.attributionNote.orEmpty().contains("MusicBrainz"))
        assertTrue(adapter.attributionNote.orEmpty().contains("CC0"))
        assertEquals(42, MusicBrainzAdapter.DEFAULT_ARTIST_TAG_SLICES.size)
    }

    @Test
    fun `musicbrainz skips malformed artist rows and tolerates missing optional fields`() {
        val body = """
            {
              "count": 5,
              "offset": 0,
              "artists": [
                {"id": "mb-1", "name": "Minimal Artist"},
                "not-an-object",
                {"id": "", "name": "No Id"},
                {"id": "mb-2", "name": "   "},
                {"id": "mb-3", "name": "Second Minimal"}
              ]
            }
        """.trimIndent()
        val batch = MusicBrainzParser.parseArtists(body, tagSlice = "ambient", today = MEDIA_FIXED_TODAY)
        assertEquals(5, batch.rawCount)
        assertEquals(3, batch.skippedCount)
        assertEquals(2, batch.entities.count { it.kind == EntityKinds.MUSIC_ARTIST })
        val minimal = batch.bySourceId("mb-1")
        assertEquals("Minimal Artist", minimal.name)
        assertEquals(0.08, minimal.popularity, 1e-9)
        assertNull(minimal.startYear)
        assertTrue(minimal.tags.contains("ambient"))
        assertTrue(minimal.categories.containsAll(listOf("Music", "Artist")))
        assertTrue(batch.relations.isEmpty())
    }

    @Test
    fun `musicbrainz parses genres when tags are absent`() {
        val body = """
            {
              "count": 1,
              "offset": 0,
              "artists": [
                {
                  "id": "mb-genres",
                  "name": "Genre Only Artist",
                  "tags": [],
                  "genres": [{"name": "ambient"}, {"name": "drone"}]
                }
              ]
            }
        """.trimIndent()
        val batch = MusicBrainzParser.parseArtists(body, tagSlice = "post-rock", today = MEDIA_FIXED_TODAY)
        val artist = batch.bySourceId("mb-genres")
        assertTrue(artist.tags.containsAll(listOf("ambient", "drone", "post-rock")))
        assertEquals(0.08, artist.popularity, 1e-9)
        val genreRelations = batch.relationsFor(EntityKey.of(artist), "genre")
        assertEquals(setOf("ambient", "drone"), genreRelations.map { it.first.name }.toSet())
        assertTrue(genreRelations.all { it.second.weight == 0.7 })
    }

    @Test
    fun `musicbrainz parses releases with year artist label and genre relations`() {
        val batch = MusicBrainzParser.parseReleases(
            fixture("musicbrainz_release_search.json"),
            today = MEDIA_FIXED_TODAY,
        )
        assertEquals(2, batch.rawCount)
        assertEquals(0, batch.skippedCount)

        val okComputer = batch.entities.single {
            it.kind == EntityKinds.ALBUM && it.name == "OK Computer"
        }
        assertEquals("musicbrainz", okComputer.source)
        assertEquals("b1392450-e666-3926-a536-22c65f834433", okComputer.sourceId)
        assertEquals(1997, okComputer.releaseYear)
        assertTrue(okComputer.extra.contains("\"date\":\"1997-05-21\""))
        assertEquals(0.29726509145905866, okComputer.popularity, 1e-9)
        assertTrue(okComputer.categories.containsAll(listOf("Music", "Album")))
        assertTrue(okComputer.tags.containsAll(listOf("alternative rock", "art rock", "Official")))

        val albumKey = EntityKey.of(okComputer)
        val artists = batch.relationsFor(albumKey, "artist")
        assertEquals(1, artists.size)
        assertEquals("Radiohead", artists.single().first.name)
        assertEquals(EntityKinds.MUSIC_ARTIST, artists.single().first.kind)
        assertEquals("a74b1b7f-71a5-4011-9441-d0b5e4122711", artists.single().first.sourceId)
        assertEquals(0.9, artists.single().second.weight, 1e-9)

        val labels = batch.relationsFor(albumKey, "label")
        assertEquals(setOf("Parlophone", "Capitol Records"), labels.map { it.first.name }.toSet())
        assertTrue(labels.all { it.first.kind == EntityKinds.CREATOR })
        assertTrue(labels.all { it.first.categories == listOf("Creator", "Label", "Music") })
        assertTrue(labels.all { it.second.weight == 0.75 })

        val genres = batch.relationsFor(albumKey, "genre")
        assertEquals(setOf("alternative rock", "art rock"), genres.map { it.first.name }.toSet())
        assertTrue(genres.all { it.second.weight == 0.7 })

        val kidA = batch.entities.single {
            it.kind == EntityKinds.ALBUM && it.name == "Kid A"
        }
        assertEquals(2000, kidA.releaseYear)
        assertTrue(kidA.extra.contains("UK pressing"))
    }

    @Test
    fun `musicbrainz release parser skips malformed rows`() {
        val body = """
            {
              "count": 4,
              "releases": [
                {"id": "rel-1", "title": "Good Release"},
                "broken",
                {"id": "", "title": "Missing Id"},
                {"id": "rel-2", "title": "  "}
              ]
            }
        """.trimIndent()
        val batch = MusicBrainzParser.parseReleases(body, MEDIA_FIXED_TODAY)
        assertEquals(4, batch.rawCount)
        assertEquals(3, batch.skippedCount)
        assertEquals(listOf("rel-1"), batch.entities.map { it.sourceId })
    }

    @Test
    fun `musicbrainz adapter paginates offset then advances bounded tag slice`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                when {
                    hop.url.contains("query=tag%3Aambient") && hop.url.contains("offset=0") ->
                        response(hop, mbArtistPage(3, 0, "amb1", "amb2"))
                    hop.url.contains("query=tag%3Aambient") && hop.url.contains("offset=2") ->
                        response(hop, mbArtistPage(3, 2, "amb3"))
                    hop.url.contains("query=tag%3Arock") && hop.url.contains("offset=0") ->
                        response(hop, mbArtistPage(1, 0, "rock1"))
                    else -> error("unexpected URL ${hop.url}")
                }
            }
            val client = env.client(transport)
            val adapter = MusicBrainzAdapter(
                tagSlices = listOf("ambient", "rock"),
                perPage = 2,
                today = MEDIA_FIXED_TODAY,
            )

            val first = adapter.fetchBatch(null, client)
            assertTrue("expected Batch, got $first", first is EntitySyncResult.Batch)
            val firstBatch = first as EntitySyncResult.Batch
            assertEquals(setOf("amb1", "amb2"), firstBatch.entities.map { it.sourceId }.toSet())
            assertEquals(2, firstBatch.rawCount)
            assertTrue(firstBatch.hasMore)
            assertEquals("0:2", firstBatch.nextCursor?.cursor)
            val firstUrl = transport.hops.first().url
            assertTrue(firstUrl.contains("musicbrainz.org/ws/2/artist"))
            assertTrue(firstUrl.contains("query=tag%3Aambient"))
            assertTrue(firstUrl.contains("limit=2"))
            assertTrue(firstUrl.contains("offset=0"))

            val second = adapter.fetchBatch(firstBatch.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(listOf("amb3"), second.entities.map { it.sourceId })
            assertTrue(second.hasMore)
            assertEquals("1:0", second.nextCursor?.cursor)
            assertTrue(transport.hops.last().url.contains("offset=2"))

            val third = adapter.fetchBatch(second.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(listOf("rock1"), third.entities.map { it.sourceId })
            assertFalse(third.hasMore)
            assertNull(third.nextCursor)
            assertTrue(transport.hops.last().url.contains("query=tag%3Arock"))
            assertEquals(3, transport.hops.size)
        }
    }

    @Test
    fun `musicbrainz adapter maps 503 retry-after to RateLimited with persisted cooldown`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                response(
                    hop = hop,
                    body = "",
                    status = 503,
                    retryAfter = "2",
                    errorSnippet = "The MusicBrainz web server is currently busy.",
                )
            }
            val policy = EntityHttpPolicy(retryPolicy = RetryPolicy.noRetry())
            val client = env.client(transport, policy)
            val adapter = MusicBrainzAdapter(today = MEDIA_FIXED_TODAY)

            val result = adapter.fetchBatch(SyncCursor(cursor = "0:100"), client)
            assertTrue("expected RateLimited, got $result", result is EntitySyncResult.RateLimited)
            assertEquals(2_000L, (result as EntitySyncResult.RateLimited).retryAfterMs)
            assertEquals(1, transport.hops.size)
            assertTrue(transport.hops.single().url.contains("offset=100"))
            assertTrue(env.time.sleeps.isEmpty())
            assertEquals(
                env.time.nowMs + 2_000L,
                env.core.loadQuota(EntityRatePolicies.MUSICBRAINZ, HostRateLimiter.WINDOW_BACKOFF)?.resetAt,
            )
        }
    }

    @Test
    fun `musicbrainz release adapter uses release-group endpoint`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                val body = """
                    {
                      "count": 1,
                      "offset": 0,
                      "release-groups": [
                        {"id": "rg-1", "title": "Release Group Only", "first-release-date": "2020-01-01"}
                      ]
                    }
                """.trimIndent()
                response(hop, body)
            }
            val client = env.client(transport)
            val adapter = MusicBrainzAdapter(
                tagSlices = listOf("ambient"),
                resource = MusicBrainzAdapter.Resource.RELEASE_GROUP,
                today = MEDIA_FIXED_TODAY,
            )
            val result = adapter.fetchBatch(null, client) as EntitySyncResult.Batch
            assertEquals(1, result.entities.count { it.kind == EntityKinds.ALBUM })
            assertTrue(transport.hops.single().url.contains("/ws/2/release-group?"))
            assertTrue(transport.hops.single().url.contains("query=tag%3Aambient"))
        }
    }

    // ------------------------------------------------------------------
    // TVmaze
    // ------------------------------------------------------------------

    @Test
    fun `tvmaze parses shows with weight score network webChannel and seed relations`() {
        val batch = TvmazeParser.parseShows(
            fixture("tvmaze_shows_page_0.json"),
            MEDIA_FIXED_TODAY,
        )
        assertEquals(2, batch.rawCount)
        assertEquals(0, batch.skippedCount)

        val underDome = batch.entities.single {
            it.kind == EntityKinds.TV_SHOW && it.sourceId == "1"
        }
        assertEquals("Under the Dome", underDome.name)
        assertEquals("tvmaze", underDome.source)
        assertEquals(2013, underDome.releaseYear)
        assertTrue(underDome.extra.contains("\"date\":\"2013-06-24\""))
        assertTrue(underDome.extra.contains("\"status\":\"ended\""))
        assertEquals(0.8766650989701235, underDome.popularity, 1e-9)
        assertTrue(underDome.categories.containsAll(listOf("TV", "Shows", "Drama", "Science-Fiction", "Thriller")))
        assertTrue(underDome.tags.containsAll(listOf("Drama", "Science-Fiction", "Thriller", "Scripted", "English")))
        assertTrue(underDome.aliases.contains("tt1553656"))

        val underKey = EntityKey.of(underDome)
        val networks = batch.relationsFor(underKey, "network")
        assertEquals(1, networks.size)
        assertEquals("CBS", networks.single().first.name)
        assertEquals(EntityKinds.CREATOR, networks.single().first.kind)
        assertEquals(listOf("Creator", "Network", "TV"), networks.single().first.categories)
        assertEquals(0.85, networks.single().second.weight, 1e-9)
        val genres = batch.relationsFor(underKey, "genre")
        assertEquals(setOf("Drama", "Science-Fiction", "Thriller"), genres.map { it.first.name }.toSet())
        assertTrue(genres.all { it.first.kind == EntityKinds.TOPIC })
        assertTrue(genres.all { it.first.categories == listOf("Genre", "TV") })
        assertTrue(genres.all { it.second.weight == 0.75 })

        val glee = batch.entities.single {
            it.kind == EntityKinds.TV_SHOW && it.sourceId == "8"
        }
        assertEquals(2009, glee.releaseYear)
        assertEquals(0.8698930300548526, glee.popularity, 1e-9)
        val gleeNetwork = batch.relationsFor(EntityKey.of(glee), "network").single()
        assertEquals("Disney+", gleeNetwork.first.name)

        val adapter = TvmazeAdapter(today = MEDIA_FIXED_TODAY)
        assertTrue(adapter.enabledByDefault)
        assertEquals(EntityRatePolicies.TVMAZE, adapter.bucketKey)
        assertNotNull(adapter.attributionNote)
        assertTrue(adapter.attributionNote.orEmpty().contains("TVmaze"))
        assertTrue(adapter.attributionNote.orEmpty().contains("CC BY-SA 4.0"))
    }

    @Test
    fun `tvmaze skips malformed rows cleanly`() {
        val body = """
            [
              {"id": 10, "name": "Good Show", "weight": 50},
              "broken",
              {"id": 11, "name": ""},
              {"name": "Missing Id"}
            ]
        """.trimIndent()
        val batch = TvmazeParser.parseShows(body, MEDIA_FIXED_TODAY)
        assertEquals(4, batch.rawCount)
        assertEquals(3, batch.skippedCount)
        assertEquals(listOf("10"), batch.entities.filter { it.kind == EntityKinds.TV_SHOW }.map { it.sourceId })
        assertEquals(0.65, batch.bySourceId("10").popularity, 1e-9)
    }

    @Test
    fun `tvmaze adapter paginates shows and treats 404 as clean end-of-index`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                when {
                    hop.url.endsWith("/shows?page=0") ->
                        response(hop, fixture("tvmaze_shows_page_0.json"))
                    hop.url.endsWith("/shows?page=1") -> response(
                        hop = hop,
                        body = "",
                        status = 404,
                        errorSnippet = "Not Found",
                    )
                    else -> error("unexpected URL ${hop.url}")
                }
            }
            val policy = EntityHttpPolicy(retryPolicy = RetryPolicy.noRetry())
            val client = env.client(transport, policy)
            val adapter = TvmazeAdapter(today = MEDIA_FIXED_TODAY)

            val first = adapter.fetchBatch(null, client)
            assertTrue("expected Batch, got $first", first is EntitySyncResult.Batch)
            val firstBatch = first as EntitySyncResult.Batch
            assertEquals(2, firstBatch.entities.count { it.kind == EntityKinds.TV_SHOW })
            assertTrue(firstBatch.hasMore)
            assertEquals("1", firstBatch.nextCursor?.cursor)

            val second = adapter.fetchBatch(firstBatch.nextCursor, client)
            assertTrue("expected clean terminal Batch on 404, got $second", second is EntitySyncResult.Batch)
            val secondBatch = second as EntitySyncResult.Batch
            assertTrue(secondBatch.entities.isEmpty())
            assertTrue(secondBatch.relations.isEmpty())
            assertEquals(0, secondBatch.rawCount)
            assertEquals(0, secondBatch.skippedCount)
            assertFalse(secondBatch.hasMore)
            assertNull(secondBatch.nextCursor)
            assertEquals(2, transport.hops.size)
            assertTrue(transport.hops[1].url.endsWith("/shows?page=1"))
        }
    }

    @Test
    fun `tvmaze update feed cursor fetches lightweight show deltas and advances offset`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                when {
                    hop.url.endsWith("/updates/shows?since=day") ->
                        response(hop, fixture("tvmaze_updates_day.json"))
                    hop.url.endsWith("/shows/1") -> response(hop, fixture("tvmaze_show_1.json"))
                    hop.url.endsWith("/shows/8") -> response(hop, fixture("tvmaze_show_8.json"))
                    else -> error("unexpected URL ${hop.url}")
                }
            }
            val client = env.client(transport)
            val adapter = TvmazeAdapter(today = MEDIA_FIXED_TODAY, updateBatchSize = 1)
            assertEquals(listOf(1L, 8L), TvmazeParser.parseUpdateIds(fixture("tvmaze_updates_day.json")))

            val first = adapter.fetchBatch(SyncCursor(cursor = "updates:day"), client)
            assertTrue("expected update Batch, got $first", first is EntitySyncResult.Batch)
            val firstBatch = first as EntitySyncResult.Batch
            assertEquals(listOf("Under the Dome"), firstBatch.entities.filter { it.kind == EntityKinds.TV_SHOW }.map { it.name })
            assertTrue(firstBatch.hasMore)
            assertEquals("updates:day:1", firstBatch.nextCursor?.cursor)
            assertEquals(2, transport.hops.size)
            assertTrue(transport.hops[0].url.endsWith("/updates/shows?since=day"))
            assertTrue(transport.hops[1].url.endsWith("/shows/1"))

            val second = adapter.fetchBatch(firstBatch.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(listOf("Glee"), second.entities.filter { it.kind == EntityKinds.TV_SHOW }.map { it.name })
            assertFalse(second.hasMore)
            assertNull(second.nextCursor)
            assertTrue(transport.hops.last().url.endsWith("/shows/8"))

            val invalidWindow = adapter.fetchBatch(SyncCursor(cursor = "updates:year:0"), client)
            assertTrue(invalidWindow is EntitySyncResult.Failed)
            assertFalse((invalidWindow as EntitySyncResult.Failed).retryable)
        }
    }

    // ------------------------------------------------------------------
    // AniList / Jikan
    // ------------------------------------------------------------------

    @Test
    fun `anilist parses 50 item page with seed scoring aliases tags and studios`() {
        val parsed = AnilistParser.parsePage(
            fixture("anilist_popular_page_1.json"),
            MEDIA_FIXED_TODAY,
        )
        assertTrue(parsed.hasNextPage)
        assertEquals(1, parsed.currentPage)
        val batch = parsed.batch
        assertEquals(50, batch.rawCount)
        assertEquals(0, batch.skippedCount)
        assertEquals(50, batch.entities.count { it.kind == EntityKinds.ANIME })

        val attack = batch.entities.single {
            it.kind == EntityKinds.ANIME && it.sourceId == "16498"
        }
        assertEquals("Attack on Titan", attack.name)
        assertEquals("anilist", attack.source)
        assertEquals(2013, attack.releaseYear)
        assertTrue(attack.extra.contains("\"date\":\"2013-04-07\""))
        assertTrue(attack.extra.contains("\"status\":\"finished\""))
        assertEquals(0.98, attack.popularity, 1e-9)
        assertTrue(attack.aliases.containsAll(listOf("Shingeki no Kyojin", "進撃の巨人")))
        assertTrue(attack.categories.containsAll(listOf("Anime", "Media", "Action", "Drama", "Fantasy", "Mystery")))
        assertTrue(attack.tags.containsAll(listOf("Action", "Revenge", "Kaiju", "TV")))

        val attackKey = EntityKey.of(attack)
        val genres = batch.relationsFor(attackKey, "genre")
        assertEquals(setOf("Action", "Drama", "Fantasy", "Mystery"), genres.map { it.first.name }.toSet())
        assertTrue(genres.all { it.first.kind == EntityKinds.TOPIC })
        assertTrue(genres.all { it.first.categories == listOf("Anime", "Genre") })
        assertTrue(genres.all { it.second.weight == 0.78 })

        val studios = batch.relationsFor(attackKey, "studio")
        assertEquals(setOf("WIT STUDIO", "Pony Canyon", "Kodansha", "Production I.G"), studios.map { it.first.name }.toSet())
        val wit = studios.first { it.first.name == "WIT STUDIO" }
        assertEquals(EntityKinds.CREATOR, wit.first.kind)
        assertEquals("858", wit.first.sourceId)
        assertEquals(listOf("Anime", "Creator", "Studio"), wit.first.categories)
        assertTrue(studios.all { it.second.weight == 0.85 })

        val tags = batch.relationsFor(attackKey, "tag")
        assertEquals(setOf("Revenge", "Kaiju", "Henshin"), tags.map { it.first.name }.toSet())
        assertTrue(tags.all { it.first.kind == EntityKinds.TOPIC })
        assertTrue(tags.all { it.second.weight == 0.55 })
    }

    @Test
    fun `anilist page 2 parses not yet released and releasing statuses with hasNextPage false`() {
        val parsed = AnilistParser.parsePage(
            fixture("anilist_popular_page_2.json"),
            MEDIA_FIXED_TODAY,
        )
        assertFalse(parsed.hasNextPage)
        assertEquals(2, parsed.currentPage)
        val batch = parsed.batch
        assertEquals(2, batch.rawCount)

        val upcoming = batch.entities.single {
            it.kind == EntityKinds.ANIME && it.sourceId == "221728"
        }
        assertEquals("NEXT GRIDMAN PROJECT (Provisional Title)", upcoming.name)
        assertNull(upcoming.releaseYear)
        assertEquals(0.03, upcoming.popularity, 1e-9)
        assertTrue(upcoming.extra.contains("\"status\":\"not_yet_released\""))
        assertTrue(upcoming.aliases.contains("NEXT グリッドマン"))

        val releasing = batch.entities.single {
            it.kind == EntityKinds.ANIME && it.sourceId == "216620"
        }
        assertEquals("Spiritual Realm Walker", releasing.name)
        assertEquals(2026, releasing.releaseYear)
        assertTrue(releasing.extra.contains("\"date\":\"2026-09-03\""))
        assertTrue(releasing.extra.contains("\"status\":\"releasing\""))
        assertEquals(0.27507022697708966, releasing.popularity, 1e-9)
        assertTrue(releasing.tags.contains("ONA"))

        val adapter = AnilistAdapter(today = MEDIA_FIXED_TODAY)
        assertTrue(adapter.enabledByDefault)
        assertEquals("anilist", adapter.sourceId)
        assertEquals(EntityRatePolicies.ANILIST, adapter.bucketKey)
        assertNotNull(adapter.attributionNote)
    }

    @Test
    fun `anilist adapter posts perPage 50 graphql and stops when hasNextPage false`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                val body = if (hop.body?.contains("\"page\":1") == true) {
                    fixture("anilist_popular_page_1.json")
                } else {
                    fixture("anilist_popular_page_2.json")
                }
                response(hop, body)
            }
            val client = env.client(transport)
            val adapter = AnilistAdapter(today = MEDIA_FIXED_TODAY)

            val first = adapter.fetchBatch(null, client)
            assertTrue("expected Batch, got $first", first is EntitySyncResult.Batch)
            val firstBatch = first as EntitySyncResult.Batch
            assertEquals(50, firstBatch.rawCount)
            assertEquals(50, firstBatch.entities.count { it.kind == EntityKinds.ANIME })
            assertTrue(firstBatch.hasMore)
            assertEquals("2", firstBatch.nextCursor?.cursor)
            val firstHop = transport.hops.first()
            assertEquals("POST", firstHop.method)
            assertEquals("https://graphql.anilist.co", firstHop.url)
            assertEquals("application/json; charset=UTF-8", firstHop.headers["Content-Type"])
            val firstBody = firstHop.body.orEmpty()
            assertTrue(firstBody.contains("\"perPage\":50"))
            assertTrue(firstBody.contains("hasNextPage"))
            assertTrue(firstBody.contains("\"page\":1"))

            val second = adapter.fetchBatch(firstBatch.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(2, second.rawCount)
            assertFalse(second.hasMore)
            assertNull(second.nextCursor)
            assertTrue(transport.hops.last().body!!.contains("\"page\":2"))
            assertEquals(2, transport.hops.size)
        }
    }

    @Test
    fun `anilist adapter maps 429 retry-after to RateLimited and persists cooldown`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                response(
                    hop = hop,
                    body = "",
                    status = 429,
                    retryAfter = "3",
                    errorSnippet = "Too Many Requests",
                )
            }
            val policy = EntityHttpPolicy(retryPolicy = RetryPolicy.noRetry())
            val client = env.client(transport, policy)
            val result = AnilistAdapter(today = MEDIA_FIXED_TODAY).fetchBatch(null, client)
            assertTrue("expected RateLimited, got $result", result is EntitySyncResult.RateLimited)
            assertEquals(3_000L, (result as EntitySyncResult.RateLimited).retryAfterMs)
            assertEquals(1, transport.hops.size)
            assertTrue(env.time.sleeps.isEmpty())
            assertEquals(
                env.time.nowMs + 3_000L,
                env.core.loadQuota(EntityRatePolicies.ANILIST, HostRateLimiter.WINDOW_BACKOFF)?.resetAt,
            )
        }
    }

    @Test
    fun `jikan disabled stub returns Unavailable with zero HTTP calls`() = runBlocking {
        TestEnv().use { env ->
            var calls = 0
            val transport = object : EntityHttpTransport {
                override suspend fun send(hop: EntityHttpHop): EntityHttpHopResponse {
                    calls += 1
                    error("Jikan stub must not issue HTTP requests")
                }
            }
            val client = env.client(transport)
            val adapter = JikanAdapter()
            assertFalse(adapter.enabledByDefault)
            assertEquals("jikan", adapter.sourceId)
            assertEquals(EntityRatePolicies.JIKAN, adapter.bucketKey)
            assertEquals(JikanAdapter.DISABLED_REASON, adapter.disabledReason)
            assertEquals(
                "Disabled by default: Jikan timed out twice at 15 s in Phase 2.2 probes; AniList is primary",
                adapter.disabledReason,
            )

            val result = adapter.fetchBatch(SyncCursor(cursor = "1"), client)
            assertTrue("expected Unavailable, got $result", result is EntitySyncResult.Unavailable)
            assertEquals(
                "Disabled by default: Jikan timed out twice at 15 s in Phase 2.2 probes; AniList is primary",
                (result as EntitySyncResult.Unavailable).reason,
            )
            assertEquals(0, calls)
        }
    }

    // ------------------------------------------------------------------
    // Apple iTunes RSS / Search
    // ------------------------------------------------------------------

    @Test
    fun `itunes rss parses top albums with seed rank scoring and relations`() {
        val batch = ItunesRssParser.parseTopAlbums(
            fixture("itunes_rss_topalbums_us.json"),
            country = "us",
            today = MEDIA_FIXED_TODAY,
        )
        assertEquals(2, batch.rawCount)
        assertEquals(0, batch.skippedCount)

        val charlie = batch.entities.single {
            it.kind == EntityKinds.ALBUM && it.sourceId == "6788115676"
        }
        assertEquals("A Charlie Brown Christmas (Remastered 2026)", charlie.name)
        assertEquals("itunes_rss", charlie.source)
        assertEquals(2026, charlie.releaseYear)
        assertTrue(charlie.extra.contains("\"date\":\"2026-10-09\""))
        assertEquals(0.92, charlie.popularity, 1e-9)
        assertTrue(charlie.categories.containsAll(listOf("Music", "Album", "Jazz")))
        assertTrue(charlie.tags.containsAll(listOf("Vince Guaraldi Trio", "Jazz", "us")))

        val charlieKey = EntityKey.of(charlie)
        val artist = batch.relationsFor(charlieKey, "artist").single()
        assertEquals("Vince Guaraldi Trio", artist.first.name)
        assertEquals(EntityKinds.MUSIC_ARTIST, artist.first.kind)
        assertEquals("d:vince guaraldi trio", artist.first.sourceId)
        assertEquals(0.782, artist.first.popularity, 1e-9)
        assertEquals(0.9, artist.second.weight, 1e-9)
        val genre = batch.relationsFor(charlieKey, "genre").single()
        assertEquals("Jazz", genre.first.name)
        assertEquals(EntityKinds.TOPIC, genre.first.kind)
        assertEquals(listOf("Genre", "Music"), genre.first.categories)
        assertEquals(0.7, genre.second.weight, 1e-9)

        val dandelion = batch.entities.single {
            it.kind == EntityKinds.ALBUM && it.sourceId == "1895159736"
        }
        assertEquals("Dandelion", dandelion.name)
        assertEquals(0.42870057685088814, dandelion.popularity, 1e-9)
        assertEquals(2026, dandelion.releaseYear)

        val adapter = ItunesRssAdapter(today = MEDIA_FIXED_TODAY)
        assertTrue(adapter.enabledByDefault)
        assertEquals(EntityRatePolicies.ITUNES, adapter.bucketKey)
        assertEquals(14, ItunesRssAdapter.DEFAULT_COUNTRIES.size)
        assertNotNull(adapter.attributionNote)
        assertTrue(adapter.attributionNote.orEmpty().contains("iTunes"))
    }

    @Test
    fun `itunes rss adapter paginates storefronts with cursor`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                response(
                    hop = hop,
                    body = fixture("itunes_rss_topalbums_us.json"),
                    contentType = "text/javascript; charset=UTF-8",
                )
            }
            val client = env.client(transport)
            val adapter = ItunesRssAdapter(countries = listOf("us", "gb"), today = MEDIA_FIXED_TODAY)

            val first = adapter.fetchBatch(null, client) as EntitySyncResult.Batch
            assertTrue(first.hasMore)
            assertEquals("gb", first.nextCursor?.cursor)
            assertTrue(transport.hops[0].url.endsWith("/us/rss/topalbums/limit=100/json"))

            val second = adapter.fetchBatch(first.nextCursor, client) as EntitySyncResult.Batch
            assertFalse(second.hasMore)
            assertNull(second.nextCursor)
            assertTrue(transport.hops[1].url.endsWith("/gb/rss/topalbums/limit=100/json"))

            val unknown = adapter.fetchBatch(SyncCursor(cursor = "zz"), client)
            assertTrue(unknown is EntitySyncResult.Failed)
            assertFalse((unknown as EntitySyncResult.Failed).retryable)
        }
    }

    @Test
    fun `itunes search accepts text javascript content and parses album metadata relations`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                response(
                    hop = hop,
                    body = fixture("itunes_search_album.json"),
                    contentType = "text/javascript; charset=utf-8",
                )
            }
            val client = env.client(transport)
            val adapter = ItunesSearchAdapter(
                terms = listOf("radiohead"),
                entity = "album",
                limit = 50,
                today = MEDIA_FIXED_TODAY,
            )

            val result = adapter.fetchBatch(null, client)
            assertTrue("expected text/javascript success, got $result", result is EntitySyncResult.Batch)
            val batch = result as EntitySyncResult.Batch
            assertEquals(2, batch.rawCount)
            assertEquals(0, batch.skippedCount)

            val okComputer = batch.entities.single {
                it.kind == EntityKinds.ALBUM && it.sourceId == "1097861387"
            }
            assertEquals("OK Computer", okComputer.name)
            assertEquals("itunes_search", okComputer.source)
            assertEquals(1997, okComputer.releaseYear)
            assertTrue(okComputer.extra.contains("\"date\":\"1997-06-17\""))
            assertEquals(0.19622663703856014, okComputer.popularity, 1e-9)
            assertTrue(okComputer.categories.containsAll(listOf("Music", "Album", "Alternative")))
            assertTrue(okComputer.tags.containsAll(listOf("Radiohead", "Alternative", "USA")))

            val key = EntityKey.of(okComputer)
            val artist = batch.relationsFor(key, "artist").single()
            assertEquals("Radiohead", artist.first.name)
            assertEquals(EntityKinds.MUSIC_ARTIST, artist.first.kind)
            assertEquals("657515", artist.first.sourceId)
            assertEquals(0.9, artist.second.weight, 1e-9)
            val genre = batch.relationsFor(key, "genre").single()
            assertEquals("Alternative", genre.first.name)
            assertEquals(EntityKinds.TOPIC, genre.first.kind)
            assertEquals(listOf("Genre", "Music"), genre.first.categories)
            assertEquals(0.7, genre.second.weight, 1e-9)

            val inRainbows = batch.entities.single {
                it.kind == EntityKinds.ALBUM && it.sourceId == "1097861390"
            }
            assertEquals(2007, inRainbows.releaseYear)

            val hop = transport.hops.single()
            assertTrue(hop.url.contains("itunes.apple.com/search?term=radiohead"))
            assertTrue(hop.url.contains("entity=album"))
            assertTrue(hop.url.contains("limit=50"))
            assertTrue(hop.headers["Accept"].orEmpty().contains("text/javascript"))
            assertNotNull(adapter.attributionNote)
            assertEquals("itunes_search", adapter.sourceId)
            assertEquals(EntityRatePolicies.ITUNES, adapter.bucketKey)
        }
    }

    @Test
    fun `itunes search parser tolerates missing optional fields and skips unknown rows`() {
        val body = """
            {
              "resultCount": 4,
              "results": [
                {"wrapperType": "collection", "collectionType": "Album", "collectionName": "Bare Album"},
                {"wrapperType": "artist", "artistName": "Bare Artist"},
                {"wrapperType": "collection", "collectionType": "Podcast", "collectionName": "Bare Podcast",
                 "artistName": "Host", "collectionId": "999"},
                {"wrapperType": "unknown", "collectionName": "Ignored"}
              ]
            }
        """.trimIndent()
        val batch = ItunesSearchParser.parseResults(body, MEDIA_FIXED_TODAY)
        assertEquals(4, batch.rawCount)
        assertEquals(1, batch.skippedCount)

        val bareAlbum = batch.bySourceId("d:bare album")
        assertEquals("Bare Album", bareAlbum.name)
        assertEquals(EntityKinds.ALBUM, bareAlbum.kind)
        assertNull(bareAlbum.releaseYear)
        assertTrue(bareAlbum.popularity in 0.16..0.38)
        assertTrue(bareAlbum.tags.isEmpty())
        val bareArtist = batch.bySourceId("d:bare artist")
        assertEquals(EntityKinds.MUSIC_ARTIST, bareArtist.kind)
        assertTrue(bareArtist.categories.containsAll(listOf("Music", "Artist")))

        val podcast = batch.bySourceId("999")
        assertEquals("Bare Podcast", podcast.name)
        assertEquals(EntityKinds.OTHER, podcast.kind)
        assertTrue(podcast.categories.containsAll(listOf("Audio", "Podcast")))
        val creator = batch.relationsFor(EntityKey.of(podcast), "creator").single()
        assertEquals("Host", creator.first.name)
        assertEquals(EntityKinds.CREATOR, creator.first.kind)
        assertEquals(0.8, creator.second.weight, 1e-9)
    }

    @Test
    fun `itunes search supports term pagination and lookup cursors`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                response(
                    hop = hop,
                    body = fixture("itunes_search_album.json"),
                    contentType = "text/javascript; charset=utf-8",
                )
            }
            val client = env.client(transport)
            val paged = ItunesSearchAdapter(terms = listOf("radiohead", "portishead"), today = MEDIA_FIXED_TODAY)

            val first = paged.fetchBatch(null, client) as EntitySyncResult.Batch
            assertTrue(first.hasMore)
            assertEquals("1", first.nextCursor?.cursor)
            assertTrue(transport.hops.last().url.contains("term=radiohead"))

            val second = paged.fetchBatch(first.nextCursor, client) as EntitySyncResult.Batch
            assertFalse(second.hasMore)
            assertNull(second.nextCursor)
            assertTrue(transport.hops.last().url.contains("term=portishead"))

            val rawAdapter = ItunesSearchAdapter(today = MEDIA_FIXED_TODAY)
            val lookup = rawAdapter.fetchBatch(SyncCursor(cursor = "lookup:1097861387"), client)
            assertTrue("expected lookup Batch, got $lookup", lookup is EntitySyncResult.Batch)
            assertTrue(transport.hops.last().url.contains("itunes.apple.com/lookup?id=1097861387"))

            val termCursor = rawAdapter.fetchBatch(SyncCursor(cursor = "radiohead"), client)
            assertTrue(termCursor is EntitySyncResult.Batch)
            assertTrue(transport.hops.last().url.contains("search?term=radiohead"))

            val noTerm = rawAdapter.fetchBatch(null, client)
            assertTrue(noTerm is EntitySyncResult.Unavailable)
            val invalidLookup = rawAdapter.fetchBatch(SyncCursor(cursor = "lookup:not-a-number"), client)
            assertTrue(invalidLookup is EntitySyncResult.Failed)
            assertFalse((invalidLookup as EntitySyncResult.Failed).retryable)
        }
    }

    // ------------------------------------------------------------------
    // Shared wrapper: 304, cancellation
    // ------------------------------------------------------------------

    @Test
    fun `media adapter forwards conditional validators and returns NotModified on 304`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                response(
                    hop = hop,
                    body = "",
                    status = 304,
                    etag = "\"mb-v1\"",
                    lastModified = "Mon, 28 Dec 2026 12:00:00 GMT",
                )
            }
            val client = env.client(transport)
            val cursor = SyncCursor(
                cursor = "0:100",
                etag = "\"mb-v1\"",
                lastModified = "Mon, 28 Dec 2026 12:00:00 GMT",
            )
            val result = MusicBrainzAdapter(today = MEDIA_FIXED_TODAY).fetchBatch(cursor, client)
            assertTrue("expected NotModified, got $result", result is EntitySyncResult.NotModified)
            val notModified = result as EntitySyncResult.NotModified
            assertEquals("\"mb-v1\"", notModified.etag)
            assertEquals("Mon, 28 Dec 2026 12:00:00 GMT", notModified.lastModified)
            val hop = transport.hops.single()
            assertEquals("\"mb-v1\"", hop.headers["If-None-Match"])
            assertEquals("Mon, 28 Dec 2026 12:00:00 GMT", hop.headers["If-Modified-Since"])
            assertTrue(hop.url.contains("offset=100"))
        }
    }

    @Test
    fun `media adapters propagate CancellationException without retrying or swallowing`() = runBlocking {
        TestEnv().use { env ->
            val transport = object : EntityHttpTransport {
                var calls = 0
                override suspend fun send(hop: EntityHttpHop): EntityHttpHopResponse {
                    calls += 1
                    throw CancellationException("cancelled media sync")
                }
            }
            val policy = EntityHttpPolicy(
                retryPolicy = RetryPolicy(
                    maxAttempts = 3,
                    baseDelayMs = 100L,
                    maxDelayMs = 500L,
                    jitter = { _, _ -> 0L },
                ),
            )
            val client = env.client(transport, policy)
            try {
                AnilistAdapter(today = MEDIA_FIXED_TODAY).fetchBatch(null, client)
                fail("expected CancellationException")
            } catch (cancelled: CancellationException) {
                assertEquals("cancelled media sync", cancelled.message)
            }
            assertEquals(1, transport.calls)
            assertTrue(env.time.sleeps.isEmpty())
        }
    }
}
