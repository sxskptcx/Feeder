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

private val FIXED_TODAY: LocalDate = LocalDate.of(2026, 12, 28)

class GamingSourceAdaptersTest {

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

    private fun jsonResponse(
        hop: EntityHttpHop,
        body: String,
        status: Int = 200,
        etag: String? = null,
        lastModified: String? = null,
    ): EntityHttpHopResponse = EntityHttpHopResponse(
        status = status,
        body = body,
        errorSnippet = "",
        contentType = "application/json",
        etag = etag,
        lastModified = lastModified,
        retryAfter = null,
        location = null,
        finalUrl = hop.url,
    )

    private fun ParsedSourceBatch.bySourceId(id: String) = entities.single { it.sourceId == id }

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
    // SteamSpy
    // ------------------------------------------------------------------

    @Test
    fun `steamspy parses appid keyed object into seed compatible entities and relations`() {
        val batch = SteamSpyParser.parseAll(fixture("steamspy_all_page_0.json"), FIXED_TODAY)
        assertEquals(5, batch.rawCount)
        assertEquals(0, batch.skippedCount)
        assertEquals(5, batch.entities.count { it.kind == EntityKinds.GAME })

        val apex = batch.bySourceId("1172470")
        assertEquals("steamspy", apex.source)
        assertEquals("Apex Legends", apex.name)
        assertEquals(EntityKinds.GAME, apex.kind)
        assertEquals(listOf("Games", "Steam"), apex.categories)
        assertEquals(0.9607938730045132, apex.popularity, 1e-9)
        assertTrue("free game should carry free tag: ${apex.tags}", apex.tags.contains("free"))
        assertTrue(apex.tags.contains("steamspy"))

        val terraria = batch.bySourceId("105600")
        assertEquals("Terraria", terraria.name)
        assertEquals(0.8636365104822369, terraria.popularity, 1e-9)
        assertFalse("paid game must not carry free tag", terraria.tags.contains("free"))

        val apexKey = EntityKey.of(apex)
        val devRelations = batch.relationsFor(apexKey, "developer")
        assertEquals(1, devRelations.size)
        val (developer, devRelation) = devRelations.single()
        assertEquals("Respawn", developer.name)
        assertEquals(EntityKinds.CREATOR, developer.kind)
        assertEquals(listOf("Creator", "Developer", "Games"), developer.categories)
        assertEquals(0.85, devRelation.weight, 1e-9)

        val pubRelations = batch.relationsFor(apexKey, "publisher")
        assertEquals("Electronic Arts", pubRelations.single().first.name)
        assertEquals(0.75, pubRelations.single().second.weight, 1e-9)
    }

    @Test
    fun `steamspy owner brackets map low owners low and high owners high monotonically`() {
        val body = """
            {
              "1001": {"appid": 1001, "name": "Tiny Obscure Game", "developer": "Small Dev",
                       "owners": "0 .. 10,000", "price": "499"},
              "1002": {"appid": 1002, "name": "Mid Owners Game", "developer": "Mid Dev",
                       "owners": "100,000 .. 200,000", "price": "499"},
              "1003": {"appid": 1003, "name": "Huge Owners Game", "developer": "Big Dev",
                       "owners": "50,000,000 .. 100,000,000", "price": "0"}
            }
        """.trimIndent()
        val batch = SteamSpyParser.parseAll(body, FIXED_TODAY)
        val tiny = batch.bySourceId("1001")
        val mid = batch.bySourceId("1002")
        val huge = batch.bySourceId("1003")
        assertTrue("low owners (<10k) should be obscure: ${tiny.popularity}", tiny.popularity < 0.25)
        assertTrue("high owners (>10M) should be mainstream: ${huge.popularity}", huge.popularity > 0.75)
        assertTrue("obscurity score must rise monotonically", tiny.popularity < mid.popularity)
        assertTrue("obscurity score must rise monotonically", mid.popularity < huge.popularity)
        assertTrue("default missing numeric fields stay finite", tiny.popularity.isFinite())
    }

    @Test
    fun `steamspy splits genres and maps tag keys into seed compatible values and relations`() {
        val body = """
            {
              "440": {"appid": 440, "name": "Team Fortress 2", "developer": "Valve",
                      "publisher": "Valve", "genre": "Action, Free to Play, Shooter",
                      "owners": "100,000,000 .. 200,000,000", "price": "0",
                      "tags": {"Multiplayer": 100, "FPS": 90, "Free to Play": 80}}
            }
        """.trimIndent()
        val batch = SteamSpyParser.parseAll(body, FIXED_TODAY)
        val game = batch.bySourceId("440")
        assertTrue(game.categories.containsAll(listOf("Games", "Steam", "Action", "Free to Play", "Shooter")))
        assertTrue(game.tags.containsAll(listOf("steamspy", "free", "Multiplayer", "FPS")))
        val key = EntityKey.of(game)
        val genres = batch.relationsFor(key, "genre")
        assertEquals(setOf("Action", "Free to Play", "Shooter"), genres.map { it.first.name }.toSet())
        assertTrue(genres.all { it.first.kind == EntityKinds.TOPIC && it.second.weight == 0.7 })
    }

    @Test
    fun `steamspy skips malformed rows and tolerates missing numeric fields`() {
        val body = """
            {
              "440": {"appid": 440, "name": "Team Fortress 2", "developer": "Valve",
                      "publisher": "Valve", "owners": "100,000,000 .. 200,000,000",
                      "price": "0", "is_free": true},
              "bad-object": "not a row",
              "bad-name": {"appid": 2002, "owners": "0 .. 20,000"},
              "bad-appid": {"name": "No Appid Game", "owners": "0 .. 20,000"},
              "bad-owners": {"appid": 2003, "name": "Broken Owners Game", "owners": "lots",
                             "developer": "N/A", "publisher": "Unknown", "price": null}
            }
        """.trimIndent()
        val batch = SteamSpyParser.parseAll(body, FIXED_TODAY)
        assertEquals(5, batch.rawCount)
        assertEquals(3, batch.skippedCount)
        assertEquals(2, batch.entities.count { it.kind == EntityKinds.GAME })

        val tf2 = batch.bySourceId("440")
        assertTrue(tf2.popularity > 0.9)
        assertTrue(tf2.tags.contains("free"))
        val broken = batch.bySourceId("2003")
        assertTrue("missing/malformed owners falls back to default finite score", broken.popularity.isFinite())
        assertTrue(broken.popularity in 0.0..1.0)
        assertTrue(batch.relations.none { it.subjectKey == EntityKey.of(broken) })
    }

    @Test
    fun `steamspy adapter advances page cursor and terminates on empty object`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                if (hop.url.contains("page=0")) {
                    jsonResponse(hop, fixture("steamspy_all_page_0.json"), lastModified = "Mon, 28 Dec 2026 00:00:00 GMT")
                } else {
                    jsonResponse(hop, fixture("steamspy_all_page_empty.json"))
                }
            }
            val client = env.client(transport)
            val adapter = SteamSpyAdapter(FIXED_TODAY)

            val first = adapter.fetchBatch(null, client)
            assertTrue("expected first Batch, got $first", first is EntitySyncResult.Batch)
            val firstBatch = first as EntitySyncResult.Batch
            assertEquals(5, firstBatch.entities.count { it.kind == EntityKinds.GAME })
            assertEquals(5, firstBatch.rawCount)
            assertTrue(firstBatch.hasMore)
            assertEquals("1", firstBatch.nextCursor?.cursor)
            assertEquals("Mon, 28 Dec 2026 00:00:00 GMT", firstBatch.lastModified)
            assertTrue(transport.hops.first().url.contains("request=all&page=0"))

            val second = adapter.fetchBatch(firstBatch.nextCursor, client)
            assertTrue("expected empty terminal Batch, got $second", second is EntitySyncResult.Batch)
            val secondBatch = second as EntitySyncResult.Batch
            assertTrue(secondBatch.entities.isEmpty())
            assertEquals(0, secondBatch.rawCount)
            assertFalse(secondBatch.hasMore)
            assertNull(secondBatch.nextCursor)
            assertTrue(transport.hops.last().url.contains("request=all&page=1"))
            assertEquals(2, transport.hops.size)
            assertTrue(env.time.sleeps.any { it >= 60_000L })
        }
    }

    // ------------------------------------------------------------------
    // Steam Store
    // ------------------------------------------------------------------

    @Test
    fun `steam store parses released and upcoming payloads skips failure and tolerates invalid dates`() {
        val batch = SteamStoreParser.parseAppDetails(fixture("steam_store_appdetails.json"), FIXED_TODAY)
        assertEquals(5, batch.rawCount)
        assertEquals(1, batch.skippedCount)
        assertEquals(4, batch.entities.count { it.kind == EntityKinds.GAME })
        assertTrue(batch.entities.any { it.kind == EntityKinds.CREATOR && it.name == "Valve" })

        val counterStrike = batch.bySourceId("10")
        assertEquals("Counter-Strike", counterStrike.name)
        assertEquals("steam_store", counterStrike.source)
        assertEquals(EntityKinds.GAME, counterStrike.kind)
        assertEquals(2000, counterStrike.releaseYear)
        assertEquals(0.55, counterStrike.popularity, 1e-9)
        assertTrue(counterStrike.categories.containsAll(listOf("Games", "Steam", "Action")))
        assertTrue(counterStrike.tags.containsAll(listOf("Valve", "Action", "Multi-player")))
        assertFalse(counterStrike.extra.contains("upcoming"))

        val terraria = batch.bySourceId("105600")
        assertEquals(2011, terraria.releaseYear)
        assertTrue(terraria.categories.containsAll(listOf("Action", "Adventure", "Indie", "RPG")))
        val terrariaKey = EntityKey.of(terraria)
        assertTrue(batch.relationsFor(terrariaKey, "genre").map { it.first.name }
            .containsAll(listOf("Action", "Adventure", "Indie", "RPG")))
        assertEquals("Re-Logic", batch.relationsFor(terrariaKey, "developer").single().first.name)
        assertEquals("Re-Logic", batch.relationsFor(terrariaKey, "publisher").single().first.name)
        assertEquals(0.85, batch.relationsFor(terrariaKey, "developer").single().second.weight, 1e-9)
        assertEquals(0.75, batch.relationsFor(terrariaKey, "publisher").single().second.weight, 1e-9)
        assertEquals(0.7, batch.relationsFor(terrariaKey, "genre").first().second.weight, 1e-9)

        val upcoming = batch.bySourceId("999999")
        assertEquals("Future Test Game", upcoming.name)
        assertNull(upcoming.releaseYear)
        assertTrue("upcoming signal missing: ${upcoming.extra}", upcoming.extra.contains("\"upcoming\""))
        assertTrue("coming_soon signal missing: ${upcoming.extra}", upcoming.extra.contains("coming_soon"))
        assertTrue(upcoming.categories.containsAll(listOf("Action", "Adventure")))
        assertEquals(
            setOf("Future Studio", "Future Publishing"),
            batch.relationsFor(EntityKey.of(upcoming), "developer")
                .map { it.first.name }
                .plus(batch.relationsFor(EntityKey.of(upcoming), "publisher").map { it.first.name })
                .toSet(),
        )

        val invalidDate = batch.bySourceId("777777")
        assertEquals("TBD Date Game", invalidDate.name)
        assertNull(invalidDate.releaseYear)
        assertFalse(invalidDate.extra.contains("date"))

        assertTrue(batch.entities.none { it.sourceId == "888888" })
        assertTrue(batch.entities.none { it.name == "Future Test Game" && it.source != "steam_store" })
    }

    @Test
    fun `steam store adapter batches configured app ids and supports cursor app id list`() = runBlocking {
        TestEnv().use { env ->
            val payload = """{"10":{"success":true,"data":{"name":"Counter-Strike","release_date":{"coming_soon":false,"date":"1 Nov, 2000"}}}}"""
            val transport = FakeTransport { hop -> jsonResponse(hop, payload) }
            val client = env.client(transport)
            val adapter = SteamStoreAdapter(appIds = listOf("10", "105600"), batchSize = 1, today = FIXED_TODAY)

            val first = adapter.fetchBatch(null, client) as EntitySyncResult.Batch
            assertEquals("10", first.entities.single().sourceId)
            assertEquals("1", first.nextCursor?.cursor)
            assertTrue(first.hasMore)
            assertTrue(transport.hops.last().url.contains("appids=10&l=english"))

            val second = adapter.fetchBatch(first.nextCursor, client) as EntitySyncResult.Batch
            assertEquals("10", second.entities.single().sourceId)
            assertNull(second.nextCursor)
            assertFalse(second.hasMore)
            assertTrue(transport.hops.last().url.contains("appids=105600&l=english"))

            val direct = SteamStoreAdapter(today = FIXED_TODAY)
            direct.fetchBatch(SyncCursor(cursor = "10,105600"), client)
            assertTrue(transport.hops.last().url.contains("appids=10,105600&l=english"))
        }
    }

    // ------------------------------------------------------------------
    // FreeToGame
    // ------------------------------------------------------------------

    @Test
    fun `freetogame parses release dates relations and preserves attribution metadata`() {
        val batch = FreeToGameParser.parseGames(fixture("freetogame_games.json"), FIXED_TODAY)
        assertEquals(3, batch.rawCount)
        assertEquals(0, batch.skippedCount)
        assertEquals(3, batch.entities.count { it.kind == EntityKinds.GAME })

        val overwatch = batch.bySourceId("540")
        assertEquals("Overwatch", overwatch.name)
        assertEquals("freetogame", overwatch.source)
        assertEquals(EntityKinds.GAME, overwatch.kind)
        assertEquals(2022, overwatch.releaseYear)
        assertTrue(overwatch.extra.contains("\"date\":\"2022-10-04\""))
        assertEquals(0.2455908668112423, overwatch.popularity, 1e-9)
        assertTrue(overwatch.categories.containsAll(listOf("Games", "FreeToGame", "Shooter", "PC (Windows)")))
        assertTrue(overwatch.tags.containsAll(listOf("Shooter", "PC (Windows)", "Activision Blizzard", "Blizzard Entertainment")))

        val key = EntityKey.of(overwatch)
        val genre = batch.relationsFor(key, "genre").single()
        assertEquals("Shooter", genre.first.name)
        assertEquals(EntityKinds.TOPIC, genre.first.kind)
        assertEquals(listOf("Games", "Genre"), genre.first.categories)
        assertEquals(0.75, genre.second.weight, 1e-9)
        val developer = batch.relationsFor(key, "developer").single()
        assertEquals("Blizzard Entertainment", developer.first.name)
        assertEquals(0.85, developer.second.weight, 1e-9)
        val publisher = batch.relationsFor(key, "publisher").single()
        assertEquals("Activision Blizzard", publisher.first.name)
        assertEquals(0.75, publisher.second.weight, 1e-9)
        val platform = batch.relationsFor(key, "platform").single()
        assertEquals("PC (Windows)", platform.first.name)
        assertEquals(0.6, platform.second.weight, 1e-9)

        val adapter = FreeToGameAdapter(FIXED_TODAY)
        assertTrue(adapter.enabledByDefault)
        assertEquals("freetogame", adapter.bucketKey)
        assertEquals(86_400_000L, adapter.defaultCadenceMs)
        assertNotNull(adapter.attributionNote)
        val attribution = checkNotNull(adapter.attributionNote)
        assertTrue(attribution.contains("FreeToGame"))
        assertTrue(attribution.contains("attribution", ignoreCase = true))
        assertNull(adapter.disabledReason)
    }

    @Test
    fun `freetogame tolerates missing optional fields without skipping row`() {
        val body = """[{"id": 9001, "title": "Minimal Free Game"}]"""
        val batch = FreeToGameParser.parseGames(body, FIXED_TODAY)
        assertEquals(1, batch.rawCount)
        assertEquals(0, batch.skippedCount)
        val game = batch.bySourceId("9001")
        assertEquals("Minimal Free Game", game.name)
        assertNull(game.releaseYear)
        assertFalse(game.extra.contains("date"))
        assertEquals(listOf("FreeToGame", "Games"), game.categories)
        assertTrue(game.tags.isEmpty())
        assertTrue(batch.relations.isEmpty())
        assertTrue(game.popularity in 0.16..0.38)
    }

    // ------------------------------------------------------------------
    // CheapShark
    // ------------------------------------------------------------------

    @Test
    fun `cheapshark parses deals with steam links release dates and deal tags`() {
        val batch = CheapSharkParser.parseDeals(fixture("cheapshark_deals.json"), FIXED_TODAY)
        assertEquals(5, batch.rawCount)
        assertEquals(0, batch.skippedCount)
        assertEquals(5, batch.entities.size)

        val suicideSquad = batch.bySourceId("273928")
        assertEquals("Suicide Squad: Kill the Justice League", suicideSquad.name)
        assertEquals("cheapshark", suicideSquad.source)
        assertEquals(2024, suicideSquad.releaseYear)
        assertTrue(suicideSquad.extra.contains("\"date\":\"2024-02-02\""))
        assertTrue(suicideSquad.extra.contains("\"steam_appid\":\"315210\""))
        assertTrue(suicideSquad.aliases.contains("SUICIDESQUADKILLTHEJUSTICELEAGUE"))
        assertTrue(suicideSquad.aliases.contains("steam:315210"))
        assertTrue(suicideSquad.tags.containsAll(listOf("deal", "savings:96%", "steam:315210", "Mixed")))
        assertEquals(0.5292611414932162, suicideSquad.popularity, 1e-9)
        assertFalse("price text must not leak into entity name", suicideSquad.name.contains("$"))

        val noSteam = batch.bySourceId("247685")
        assertEquals("Marvels Midnight Suns Digital Edition", noSteam.name)
        assertNull(noSteam.releaseYear)
        assertFalse(noSteam.extra.contains("steam_appid"))
        assertFalse(noSteam.aliases.any { it.startsWith("steam:") })
        assertTrue(noSteam.tags.contains("deal"))
        assertTrue(noSteam.tags.contains("savings:92%"))

        val zeroAppId = batch.bySourceId("900001")
        assertEquals("Zero AppId Game", zeroAppId.name)
        assertNull(zeroAppId.releaseYear)
        assertFalse(zeroAppId.extra.contains("steam_appid"))
        assertFalse(zeroAppId.tags.any { it.startsWith("steam:") })
        assertTrue(zeroAppId.tags.contains("deal"))
        assertTrue(zeroAppId.tags.contains("savings:75%"))

        val weirdNumbers = batch.bySourceId("900002")
        assertEquals("Weird Numbers Game", weirdNumbers.name)
        assertNull(weirdNumbers.releaseYear)
        assertEquals(0.66, weirdNumbers.popularity, 1e-9)
        assertFalse(weirdNumbers.tags.contains("deal"))
        assertFalse(weirdNumbers.tags.any { it.startsWith("savings:") })
        assertFalse(weirdNumbers.extra.contains("steam_appid"))

        val millisRelease = batch.bySourceId("900003")
        assertEquals(2024, millisRelease.releaseYear)
        assertTrue(millisRelease.extra.contains("\"date\":\"2024-02-02\""))
        assertTrue(millisRelease.aliases.contains("steam:315210"))
        assertFalse(millisRelease.tags.contains("deal"))
    }

    @Test
    fun `cheapshark tolerates numeric strings commas nulls and invalid rows`() {
        val body = """
            [
              {"gameID": "1", "title": "Comma Rating Game", "steamRatingCount": " 7,876 ",
               "metacriticScore": "0", "releaseDate": "1706832000", "savings": "0", "isOnSale": "0"},
              {"gameID": 2, "title": "Numeric Fields Game", "steamRatingCount": 0,
               "metacriticScore": 0, "releaseDate": 0, "savings": "NaN", "isOnSale": "1",
               "steamAppID": 0},
              {"gameID": "3", "steamRatingCount": "10"},
              "not a row"
            ]
        """.trimIndent()
        val batch = CheapSharkParser.parseDeals(body, FIXED_TODAY)
        assertEquals(4, batch.rawCount)
        assertEquals(2, batch.skippedCount)
        val comma = batch.bySourceId("1")
        assertEquals(0.5292611414932162, comma.popularity, 1e-9)
        assertEquals(2024, comma.releaseYear)
        assertFalse(comma.tags.contains("deal"))
        val numeric = batch.bySourceId("2")
        assertEquals(0.05, numeric.popularity, 1e-9)
        assertNull(numeric.releaseYear)
        assertTrue(numeric.tags.contains("deal"))
        assertFalse(numeric.tags.any { it.startsWith("savings:") })
        assertFalse(numeric.extra.contains("steam_appid"))
    }

    // ------------------------------------------------------------------
    // itch.io blocked stub
    // ------------------------------------------------------------------

    @Test
    fun `itchio is disabled by default and returns Unavailable with zero HTTP calls`() = runBlocking {
        TestEnv().use { env ->
            var calls = 0
            val transport = object : EntityHttpTransport {
                override suspend fun send(hop: EntityHttpHop): EntityHttpHopResponse {
                    calls += 1
                    error("itch.io stub must not issue HTTP requests")
                }
            }
            val client = env.client(transport)
            val adapter = ItchIoAdapter()
            assertFalse(adapter.enabledByDefault)
            assertEquals("itchio", adapter.sourceId)
            assertEquals(EntityRatePolicies.ITCH, adapter.bucketKey)
            assertNotNull(adapter.disabledReason)
            assertEquals(ItchIoAdapter.BLOCKED_REASON, adapter.disabledReason)

            val result = adapter.fetchBatch(SyncCursor(cursor = "1"), client)
            assertTrue("expected Unavailable, got $result", result is EntitySyncResult.Unavailable)
            val unavailable = result as EntitySyncResult.Unavailable
            assertEquals(
                "Blocked: RSS endpoints returned HTTP 404 HTML in Phase 2.2 probes; official feed required",
                unavailable.reason,
            )
            assertEquals(0, calls)
        }
    }

    // ------------------------------------------------------------------
    // Shared wrapper: 304, 429/503 cooldown, cancellation, parse failures
    // ------------------------------------------------------------------

    @Test
    fun `adapter wrapper forwards conditional validators and propagates 304 Not Modified`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                EntityHttpHopResponse(
                    status = 304,
                    body = "",
                    errorSnippet = "",
                    contentType = "application/json",
                    etag = "\"v1\"",
                    lastModified = "Mon, 28 Dec 2026 12:00:00 GMT",
                    retryAfter = null,
                    location = null,
                    finalUrl = hop.url,
                )
            }
            val client = env.client(transport)
            val cursor = SyncCursor(
                cursor = "",
                etag = "\"v1\"",
                lastModified = "Mon, 28 Dec 2026 12:00:00 GMT",
            )
            val result = FreeToGameAdapter(FIXED_TODAY).fetchBatch(cursor, client)
            assertTrue("expected NotModified, got $result", result is EntitySyncResult.NotModified)
            val notModified = result as EntitySyncResult.NotModified
            assertEquals("\"v1\"", notModified.etag)
            assertEquals("Mon, 28 Dec 2026 12:00:00 GMT", notModified.lastModified)
            val hop = transport.hops.single()
            assertEquals("\"v1\"", hop.headers["If-None-Match"])
            assertEquals("Mon, 28 Dec 2026 12:00:00 GMT", hop.headers["If-Modified-Since"])
            assertTrue(hop.url.contains("freetogame.com/api/games?sort-by=release-date"))
        }
    }

    @Test
    fun `adapter wrapper reports RateLimited and persists 429 cooldown`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                EntityHttpHopResponse(
                    status = 429,
                    body = "",
                    errorSnippet = "rate limited",
                    contentType = "application/json",
                    etag = null,
                    lastModified = null,
                    retryAfter = "2",
                    location = null,
                    finalUrl = hop.url,
                )
            }
            val policy = EntityHttpPolicy(retryPolicy = RetryPolicy.noRetry())
            val client = env.client(transport, policy)
            val result = FreeToGameAdapter(FIXED_TODAY).fetchBatch(null, client)
            assertTrue("expected RateLimited, got $result", result is EntitySyncResult.RateLimited)
            assertEquals(2_000L, (result as EntitySyncResult.RateLimited).retryAfterMs)
            assertEquals(1, transport.hops.size)
            assertTrue(env.time.sleeps.isEmpty())
            val expectedUntil = env.time.nowMs + 2_000L
            assertEquals(expectedUntil, env.limiter.backoffUntil(EntityRatePolicies.FREETOGAME))
            assertEquals(
                expectedUntil,
                env.core.loadQuota(EntityRatePolicies.FREETOGAME, HostRateLimiter.WINDOW_BACKOFF)?.resetAt,
            )
        }
    }

    @Test
    fun `adapter wrapper reports RateLimited and persisted backoff for 503`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                EntityHttpHopResponse(
                    status = 503,
                    body = "",
                    errorSnippet = "busy",
                    contentType = "application/json",
                    etag = null,
                    lastModified = null,
                    retryAfter = null,
                    location = null,
                    finalUrl = hop.url,
                )
            }
            val policy = EntityHttpPolicy(retryPolicy = RetryPolicy.noRetry())
            val client = env.client(transport, policy)
            val adapter = SteamStoreAdapter(appIds = listOf("10"), today = FIXED_TODAY)
            val result = adapter.fetchBatch(null, client)
            assertTrue("expected RateLimited, got $result", result is EntitySyncResult.RateLimited)
            val rateLimited = result as EntitySyncResult.RateLimited
            assertTrue("expected positive persisted cooldown, got ${rateLimited.retryAfterMs}", rateLimited.retryAfterMs > 0L)
            assertEquals(500L, rateLimited.retryAfterMs)
            val expectedUntil = env.time.nowMs + 500L
            assertEquals(expectedUntil, env.limiter.backoffUntil(EntityRatePolicies.STEAM_STORE))
            assertEquals(
                expectedUntil,
                env.core.loadQuota(EntityRatePolicies.STEAM_STORE, HostRateLimiter.WINDOW_BACKOFF)?.resetAt,
            )
        }
    }

    @Test
    fun `adapter wrapper maps non-retryable failures and malformed JSON payloads to Failed`() = runBlocking {
        TestEnv().use { env ->
            val failingTransport = FakeTransport { hop ->
                EntityHttpHopResponse(
                    status = 404,
                    body = "",
                    errorSnippet = "not found",
                    contentType = "application/json",
                    etag = null,
                    lastModified = null,
                    retryAfter = null,
                    location = null,
                    finalUrl = hop.url,
                )
            }
            val client = env.client(failingTransport, EntityHttpPolicy(retryPolicy = RetryPolicy.noRetry()))
            val notFound = CheapSharkAdapter(today = FIXED_TODAY).fetchBatch(null, client)
            assertTrue("expected Failed, got $notFound", notFound is EntitySyncResult.Failed)
            assertFalse((notFound as EntitySyncResult.Failed).retryable)
            assertTrue(notFound.reason.contains("404"))

            val malformedTransport = FakeTransport { hop -> jsonResponse(hop, "<html>not json</html>") }
            val malformed = SteamSpyAdapter(FIXED_TODAY).fetchBatch(null, env.client(malformedTransport))
            assertTrue("expected Failed, got $malformed", malformed is EntitySyncResult.Failed)
            assertFalse((malformed as EntitySyncResult.Failed).retryable)
        }
    }

    @Test
    fun `adapter wrapper propagates CancellationException without retrying or swallowing`() = runBlocking {
        TestEnv().use { env ->
            val transport = object : EntityHttpTransport {
                var calls = 0
                override suspend fun send(hop: EntityHttpHop): EntityHttpHopResponse {
                    calls += 1
                    throw CancellationException("cancelled by caller")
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
                FreeToGameAdapter(FIXED_TODAY).fetchBatch(null, client)
                fail("expected CancellationException")
            } catch (cancelled: CancellationException) {
                assertEquals("cancelled by caller", cancelled.message)
            }
            assertEquals(1, transport.calls)
            assertTrue(env.time.sleeps.isEmpty())
        }
    }
}
