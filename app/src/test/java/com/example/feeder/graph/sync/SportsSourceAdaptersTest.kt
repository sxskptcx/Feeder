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

private val SPORTS_FIXED_TODAY: LocalDate = LocalDate.of(2026, 12, 28)

class SportsSourceAdaptersTest {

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
        location: String? = null,
        errorSnippet: String = "",
    ): EntityHttpHopResponse = EntityHttpHopResponse(
        status = status,
        body = body,
        errorSnippet = errorSnippet,
        contentType = contentType,
        etag = etag,
        lastModified = lastModified,
        retryAfter = retryAfter,
        location = location,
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

    // ------------------------------------------------------------------
    // TheSportsDB
    // ------------------------------------------------------------------

    @Test
    fun `thesportsdb parses leagues teams scoring aliases relations and tolerates null arrays`() {
        val leagues = TheSportsDBParser.parseAllLeagues(fixture("thesportsdb_all_leagues.json"))
        assertEquals(10, leagues.size)
        assertEquals("4328", leagues.first().id)
        assertEquals("English Premier League", leagues.first().name)
        assertEquals("Soccer", leagues.first().sport)

        val league = leagues.first()
        val batch = TheSportsDBParser.parseTeams(
            fixture("thesportsdb_teams_4328.json"),
            league,
            SPORTS_FIXED_TODAY,
        )
        assertEquals(3, batch.rawCount)
        assertEquals(0, batch.skippedCount)

        val leagueEntity = batch.bySourceId("4328")
        assertEquals("thesportsdb", leagueEntity.source)
        assertEquals("English Premier League", leagueEntity.name)
        assertEquals(EntityKinds.TOPIC, leagueEntity.kind)
        assertEquals(0.30, leagueEntity.popularity, 1e-9)
        assertEquals(listOf("League", "Soccer", "Sports"), leagueEntity.categories)
        assertEquals(listOf("Soccer"), leagueEntity.tags)

        val wigan = batch.bySourceId("133607")
        assertEquals("thesportsdb", wigan.source)
        assertEquals("Wigan Athletic", wigan.name)
        assertEquals(EntityKinds.TEAM, wigan.kind)
        assertEquals(1932, wigan.releaseYear)
        assertEquals(1932, wigan.startYear)
        assertEquals(0.08, wigan.popularity, 1e-9)
        assertEquals(listOf("English League 1", "Soccer", "Sports", "Team"), wigan.categories)
        assertTrue(
            wigan.tags.containsAll(
                listOf("Soccer", "English League 1", "The Brick Community Stadium", "England"),
            ),
        )
        assertTrue(!wigan.tags.any { it.contains("Wigan, Lancashire") })
        assertTrue(wigan.aliases.containsAll(listOf("Wigan Athletic Football Club", "WAFC", "WIG")))
        assertTrue(wigan.extra.contains("[\"thesportsdb\",\"133607\"]"))

        val wiganKey = EntityKey.of(wigan)
        val leagueRelations = batch.relationsFor(wiganKey, "league")
        assertEquals(2, leagueRelations.size)
        val primaryLeague = leagueRelations.single { it.first.sourceId == "4328" }
        assertEquals("English Premier League", primaryLeague.first.name)
        assertEquals(EntityKinds.TOPIC, primaryLeague.first.kind)
        assertEquals(0.9, primaryLeague.second.weight, 1e-9)
        val selectedLeague = leagueRelations.single { it.first.name == "English League 1" }
        assertEquals("d:english league 1", selectedLeague.first.sourceId)
        assertEquals(listOf("League", "Sports"), selectedLeague.first.categories)
        assertEquals(0.25, selectedLeague.first.popularity, 1e-9)
        assertEquals(0.7, selectedLeague.second.weight, 1e-9)

        val sportRelation = batch.relationsFor(wiganKey, "sport").single()
        assertEquals("Soccer", sportRelation.first.name)
        assertEquals(EntityKinds.TOPIC, sportRelation.first.kind)
        assertEquals(listOf("Sport", "Sports"), sportRelation.first.categories)
        assertEquals(0.24, sportRelation.first.popularity, 1e-9)
        assertEquals(0.7, sportRelation.second.weight, 1e-9)

        val nullTeams = TheSportsDBParser.parseTeams(
            """{"teams": null, "player": null}""",
            league,
            SPORTS_FIXED_TODAY,
        )
        assertEquals(0, nullTeams.rawCount)
        assertEquals(0, nullTeams.skippedCount)
        assertEquals(listOf("4328"), nullTeams.entities.map { it.sourceId })

        assertTrue(TheSportsDBParser.parseAllLeagues("""{"leagues": null, "player": null}""").isEmpty())
        assertTrue(TheSportsDBParser.parseAllLeagues("""{"sports": null}""").isEmpty())

        val lovedBody = """
            {
              "teams": [
                {
                  "idTeam": "42",
                  "strTeam": "Loved Club",
                  "strSport": "Soccer",
                  "strLeague": "English Premier League",
                  "intLoved": "12",
                  "intFormedYear": "1899"
                },
                "malformed"
              ]
            }
        """.trimIndent()
        val lovedBatch = TheSportsDBParser.parseTeams(lovedBody, league, SPORTS_FIXED_TODAY)
        assertEquals(2, lovedBatch.rawCount)
        assertEquals(1, lovedBatch.skippedCount)
        val loved = lovedBatch.bySourceId("42")
        assertTrue(loved.popularity > 0.55 && loved.popularity < 0.75)
        val dates = lovedBatch.relationsFor(EntityKey.of(loved), "league")
        // selected league equals league name (case-insensitive), so only the primary league relation is added.
        assertEquals(1, dates.size)

        val adapter = TheSportsDBAdapter(today = SPORTS_FIXED_TODAY)
        assertEquals("thesportsdb", adapter.sourceId)
        assertEquals(EntityRatePolicies.THESPORTSDB, adapter.bucketKey)
        assertTrue(adapter.enabledByDefault)
        assertNotNull(adapter.attributionNote)
        val policy = EntityRatePolicies.BUCKETS[EntityRatePolicies.THESPORTSDB]
        assertNotNull(policy)
        assertEquals(30, policy!!.maxRequests)
        assertEquals(60_000L, policy.windowMs)
    }

    @Test
    fun `thesportsdb adapter uses key 123 bounded league cursor and null safe teams`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                when {
                    hop.url.endsWith("/all_leagues.php") ->
                        response(hop, fixture("thesportsdb_all_leagues.json"))
                    hop.url.contains("lookup_all_teams.php?id=4328") ->
                        response(hop, fixture("thesportsdb_teams_4328.json"))
                    hop.url.contains("lookup_all_teams.php?id=4329") ->
                        response(hop, """{"teams": null, "player": null}""")
                    else -> error("unexpected URL ${hop.url}")
                }
            }
            val client = env.client(transport)
            val adapter = TheSportsDBAdapter(maxLeagues = 2, today = SPORTS_FIXED_TODAY)

            val first = adapter.fetchBatch(null, client)
            assertTrue("expected Batch, got $first", first is EntitySyncResult.Batch)
            val firstBatch = first as EntitySyncResult.Batch
            assertEquals(3, firstBatch.entities.count { it.kind == EntityKinds.TEAM })
            assertEquals(1, firstBatch.entities.count { it.kind == EntityKinds.TOPIC && it.sourceId == "4328" })
            assertTrue(firstBatch.hasMore)
            assertEquals("1", firstBatch.nextCursor?.cursor)
            assertEquals(2, transport.hops.size)
            assertTrue(transport.hops[0].url == "https://www.thesportsdb.com/api/v1/json/123/all_leagues.php")
            assertTrue(transport.hops[1].url == "https://www.thesportsdb.com/api/v1/json/123/lookup_all_teams.php?id=4328")
            for (hop in transport.hops) {
                assertTrue("must use free key 123: ${hop.url}", hop.url.contains("/api/v1/json/123/"))
                assertFalse("must never use key 3: ${hop.url}", hop.url.contains("/api/v1/json/3/"))
            }

            val second = adapter.fetchBatch(firstBatch.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(1, second.entities.count { it.kind == EntityKinds.TOPIC && it.sourceId == "4329" })
            assertEquals(0, second.entities.count { it.kind == EntityKinds.TEAM })
            assertFalse(second.hasMore)
            assertNull(second.nextCursor)
            assertEquals(4, transport.hops.size)
            assertTrue(transport.hops[3].url.endsWith("lookup_all_teams.php?id=4329"))

            val exhausted = adapter.fetchBatch(SyncCursor(cursor = "2"), client) as EntitySyncResult.Batch
            assertTrue(exhausted.entities.isEmpty())
            assertFalse(exhausted.hasMore)
            // Only all_leagues is re-fetched to resolve the bounded league list.
            assertEquals(5, transport.hops.size)

            val invalid = adapter.fetchBatch(SyncCursor(cursor = "not-a-number"), client)
            assertTrue(invalid is EntitySyncResult.Failed)
            assertFalse((invalid as EntitySyncResult.Failed).retryable)
        }
    }

    // ------------------------------------------------------------------
    // OpenF1
    // ------------------------------------------------------------------

    @Test
    fun `openf1 parses drivers tolerates missing optional fields and empty arrays`() = runBlocking {
        val batch = OpenF1Parser.parseDrivers(
            fixture("openf1_drivers_latest.json"),
            SPORTS_FIXED_TODAY,
        )
        assertEquals(4, batch.rawCount)
        assertEquals(1, batch.skippedCount)
        assertEquals(3, batch.entities.count { it.kind == EntityKinds.ATHLETE })
        assertEquals(1, batch.entities.count { it.kind == EntityKinds.TEAM })

        val lando = batch.bySourceId("1")
        assertEquals("openf1", lando.source)
        assertEquals("Lando NORRIS", lando.name)
        assertEquals(EntityKinds.ATHLETE, lando.kind)
        assertEquals(listOf("Driver", "Formula 1", "Motorsport", "Sports"), lando.categories)
        assertTrue(lando.tags.containsAll(listOf("McLaren", "NOR")))
        assertTrue(lando.aliases.containsAll(listOf("L NORRIS", "NOR")))
        assertEquals(0.4304003189577317, lando.popularity, 1e-9)
        val team = batch.relationsFor(EntityKey.of(lando), "team").single()
        assertEquals("McLaren", team.first.name)
        assertEquals(EntityKinds.TEAM, team.first.kind)
        assertEquals(listOf("Formula 1", "Motorsport", "Team"), team.first.categories)
        assertEquals(0.35, team.first.popularity, 1e-9)
        assertEquals(0.9, team.second.weight, 1e-9)

        val fallback = batch.bySourceId("99")
        assertEquals("Fallback Driver", fallback.name)
        assertEquals(0.5209239751866702, fallback.popularity, 1e-9)
        assertTrue(fallback.aliases.contains("FAL"))
        assertTrue(batch.relationsFor(EntityKey.of(fallback), "team").isEmpty())

        val missingOptional = batch.bySourceId("7")
        assertEquals("Missing Optional", missingOptional.name)
        assertEquals(0.41561343466663997, missingOptional.popularity, 1e-9)
        assertTrue(missingOptional.tags.contains("MIS"))
        assertTrue(batch.relationsFor(EntityKey.of(missingOptional), "team").isEmpty())
        assertFalse(batch.entities.any { it.name == "No Number" })

        val empty = OpenF1Parser.parseDrivers("[]", SPORTS_FIXED_TODAY)
        assertEquals(0, empty.rawCount)
        assertTrue(empty.entities.isEmpty())
        assertTrue(empty.relations.isEmpty())

        val malformed = OpenF1Parser.parseDrivers(
            """
                [
                  "broken",
                  {"full_name": "No Number", "team_name": "X"},
                  {"driver_number": 5, "full_name": "  "}
                ]
            """.trimIndent(),
            SPORTS_FIXED_TODAY,
        )
        assertEquals(3, malformed.rawCount)
        assertEquals(3, malformed.skippedCount)
        assertTrue(malformed.entities.isEmpty())

        TestEnv().use { env ->
            val transport = FakeTransport { hop -> response(hop, fixture("openf1_drivers_latest.json")) }
            val client = env.client(transport)
            val adapter = OpenF1Adapter(today = SPORTS_FIXED_TODAY)
            assertEquals("openf1", adapter.sourceId)
            assertEquals(EntityRatePolicies.OPENF1, adapter.bucketKey)
            assertTrue(adapter.enabledByDefault)
            assertNotNull(adapter.attributionNote)
            val policy = EntityRatePolicies.BUCKETS[EntityRatePolicies.OPENF1]
            assertNotNull(policy)
            assertEquals(30, policy!!.maxRequests)

            val result = adapter.fetchBatch(null, client) as EntitySyncResult.Batch
            assertEquals(3, result.entities.count { it.kind == EntityKinds.ATHLETE })
            assertFalse(result.hasMore)
            assertNull(result.nextCursor)
            assertEquals(1, transport.hops.size)
            assertEquals(
                "https://api.openf1.org/v1/drivers?session_key=latest",
                transport.hops.single().url,
            )
        }
    }

    // ------------------------------------------------------------------
    // Jolpica F1
    // ------------------------------------------------------------------

    @Test
    fun `jolpica parses drivers constructors pagination metadata and safe missing fields`() {
        val page1 = JolpicaParser.parseDriversPage(
            fixture("jolpica_drivers_2025_page1.json"),
            season = 2025,
            today = SPORTS_FIXED_TODAY,
        )
        assertEquals(2, page1.limit)
        assertEquals(0, page1.offset)
        assertEquals(3, page1.total)
        assertEquals(2, page1.batch.rawCount)
        assertEquals(0, page1.batch.skippedCount)

        val albon = page1.batch.bySourceId("albon")
        assertEquals("jolpica", albon.source)
        assertEquals("Alexander Albon", albon.name)
        assertEquals(EntityKinds.ATHLETE, albon.kind)
        assertEquals(2025, albon.startYear)
        assertNull(albon.releaseYear)
        assertEquals(0.41562931582260665, albon.popularity, 1e-9)
        assertEquals(listOf("Driver", "Formula 1", "Motorsport", "Sports"), albon.categories)
        assertTrue(albon.tags.containsAll(listOf("Thai", "ALB", "23")))
        assertTrue(albon.aliases.containsAll(listOf("ALB", "23")))
        val nationality = page1.batch.relationsFor(EntityKey.of(albon), "nationality").single()
        assertEquals("Thai", nationality.first.name)
        assertEquals(EntityKinds.PLACE, nationality.first.kind)
        assertEquals(listOf("Nationality", "Place", "Sports"), nationality.first.categories)
        assertEquals(0.2, nationality.first.popularity, 1e-9)
        assertEquals(0.6, nationality.second.weight, 1e-9)

        val constructors = JolpicaParser.parseConstructorsPage(
            fixture("jolpica_constructors_2025.json"),
            season = 2025,
            today = SPORTS_FIXED_TODAY,
        )
        assertEquals(2, constructors.batch.rawCount)
        val mclaren = constructors.batch.bySourceId("mclaren")
        assertEquals("McLaren", mclaren.name)
        assertEquals(EntityKinds.TEAM, mclaren.kind)
        assertEquals(2025, mclaren.startYear)
        assertEquals(0.4238736453615468, mclaren.popularity, 1e-9)
        assertEquals(listOf("Formula 1", "Motorsport", "Sports", "Team"), mclaren.categories)
        assertEquals(listOf("British"), mclaren.tags)
        val sport = constructors.batch.relationsFor(EntityKey.of(mclaren), "sport").single()
        assertEquals("Formula 1", sport.first.name)
        assertEquals(EntityKinds.TOPIC, sport.first.kind)
        assertEquals(listOf("Sport", "Sports"), sport.first.categories)
        assertEquals(0.22, sport.first.popularity, 1e-9)
        assertEquals(0.7, sport.second.weight, 1e-9)
        val constructorNationality = constructors.batch
            .relationsFor(EntityKey.of(mclaren), "nationality").single()
        assertEquals("British", constructorNationality.first.name)
        assertEquals(0.6, constructorNationality.second.weight, 1e-9)

        val malformedDrivers = JolpicaParser.parseDriversPage(
            """
                {
                  "MRData": {
                    "limit": "30", "offset": "0", "total": "5",
                    "DriverTable": {
                      "season": "2025",
                      "Drivers": [
                        {"driverId": "good", "givenName": "Good", "familyName": "Driver"},
                        {"driverId": "good-no-nat", "givenName": "No", "familyName": "Nationality"},
                        "broken",
                        {"driverId": "", "givenName": "No", "familyName": "Id"},
                        {"driverId": "no-name"}
                      ]
                    }
                  }
                }
            """.trimIndent(),
            season = 2025,
            today = SPORTS_FIXED_TODAY,
        )
        assertEquals(5, malformedDrivers.batch.rawCount)
        assertEquals(3, malformedDrivers.batch.skippedCount)
        assertEquals(setOf("good", "good-no-nat"), malformedDrivers.batch.entities.map { it.sourceId }.toSet())
        assertEquals(0.4980196278421811, malformedDrivers.batch.bySourceId("good").popularity, 1e-9)
        assertTrue(malformedDrivers.batch.relations.isEmpty())

        val malformedConstructors = JolpicaParser.parseConstructorsPage(
            """{"MRData":{"ConstructorTable":{"Constructors":[{"constructorId":"minimal","name":"Minimal Team"}]}}}""",
            season = 2025,
            today = SPORTS_FIXED_TODAY,
        )
        val minimal = malformedConstructors.batch.bySourceId("minimal")
        assertEquals(EntityKinds.TEAM, minimal.kind)
        assertTrue(minimal.tags.isEmpty())
        assertEquals(1, malformedConstructors.batch.relationsFor(EntityKey.of(minimal), "sport").size)
    }

    @Test
    fun `jolpica adapter paginates driver offsets then constructors and advances seasons`() = runBlocking {
        TestEnv().use { env ->
            val transport = FakeTransport { hop ->
                val url = hop.url
                when {
                    url.contains("/ergast/f1/2025/drivers.json") && url.contains("offset=0") ->
                        response(hop, fixture("jolpica_drivers_2025_page1.json"))
                    url.contains("/ergast/f1/2025/drivers.json") && url.contains("offset=2") ->
                        response(hop, fixture("jolpica_drivers_2025_page2.json"))
                    url.contains("/ergast/f1/2025/constructors.json") ->
                        response(hop, fixture("jolpica_constructors_2025.json"))
                    url.contains("/ergast/f1/2026/drivers.json") ->
                        response(hop, """{"MRData":{"limit":"100","offset":"0","total":"0","DriverTable":{"season":"2026","Drivers":[]}}}""")
                    url.contains("/ergast/f1/2026/constructors.json") ->
                        response(hop, """{"MRData":{"limit":"100","offset":"0","total":"0","ConstructorTable":{"season":"2026","Constructors":[]}}}""")
                    else -> error("unexpected URL $url")
                }
            }
            val client = env.client(transport)
            val adapter = JolpicaAdapter(
                seasons = listOf(2025, 2026),
                pageSize = 2,
                today = SPORTS_FIXED_TODAY,
            )
            assertEquals("jolpica", adapter.sourceId)
            assertEquals(EntityRatePolicies.JOLPICA, adapter.bucketKey)
            assertTrue(adapter.enabledByDefault)
            assertNotNull(adapter.attributionNote)
            assertEquals((2020..2026).toList(), JolpicaAdapter.DEFAULT_SEASONS)

            val first = adapter.fetchBatch(null, client) as EntitySyncResult.Batch
            assertEquals(2, first.rawCount)
            assertEquals(setOf("albon", "alonso"), first.entities.filter { it.kind == EntityKinds.ATHLETE }.map { it.sourceId }.toSet())
            assertTrue(first.hasMore)
            assertEquals("drivers:2025:2", first.nextCursor?.cursor)
            val firstUrl = transport.hops[0].url
            assertTrue(firstUrl.startsWith("https://api.jolpi.ca/ergast/f1/2025/drivers.json"))
            assertTrue(firstUrl.contains("limit=2"))
            assertTrue(firstUrl.contains("offset=0"))

            val second = adapter.fetchBatch(first.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(listOf("norris"), second.entities.filter { it.kind == EntityKinds.ATHLETE }.map { it.sourceId })
            assertTrue(second.hasMore)
            assertEquals("constructors:2025:0", second.nextCursor?.cursor)
            assertTrue(transport.hops[1].url.contains("offset=2"))

            val third = adapter.fetchBatch(second.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(setOf("mclaren", "ferrari"), third.entities.filter { it.kind == EntityKinds.TEAM }.map { it.sourceId }.toSet())
            assertTrue(third.hasMore)
            assertEquals("drivers:2026:0", third.nextCursor?.cursor)
            assertTrue(transport.hops[2].url.contains("/2025/constructors.json"))

            val fourth = adapter.fetchBatch(third.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(0, fourth.rawCount)
            assertTrue(fourth.hasMore)
            assertEquals("constructors:2026:0", fourth.nextCursor?.cursor)

            val fifth = adapter.fetchBatch(fourth.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(0, fifth.rawCount)
            assertFalse(fifth.hasMore)
            assertNull(fifth.nextCursor)
            assertEquals(5, transport.hops.size)

            val invalid = adapter.fetchBatch(SyncCursor(cursor = "bad:2025:0"), client)
            assertTrue(invalid is EntitySyncResult.Failed)
            assertFalse((invalid as EntitySyncResult.Failed).retryable)
        }
    }

    // ------------------------------------------------------------------
    // NHL
    // ------------------------------------------------------------------

    @Test
    fun `nhl parses standings teams divisions relations and skips malformed rows`() {
        val batch = NhlParser.parseStandings(fixture("nhl_standings.json"), SPORTS_FIXED_TODAY)
        assertEquals(2, batch.rawCount)
        assertEquals(0, batch.skippedCount)

        val edmonton = batch.bySourceId("EDM")
        assertEquals("nhl", edmonton.source)
        assertEquals("Edmonton Oilers", edmonton.name)
        assertEquals(EntityKinds.TEAM, edmonton.kind)
        assertEquals(0.48, edmonton.popularity, 1e-9)
        assertNull(edmonton.releaseYear)
        assertNull(edmonton.startYear)
        assertEquals(
            listOf("Ice Hockey", "NHL", "Pacific", "Sports", "Team", "Western"),
            edmonton.categories,
        )
        assertEquals(listOf("EDM", "Pacific", "Western"), edmonton.tags)
        assertTrue(edmonton.aliases.containsAll(listOf("EDM", "Edmonton", "Oilers")))

        val edmontonKey = EntityKey.of(edmonton)
        val league = batch.relationsFor(edmontonKey, "league").single()
        assertEquals("National Hockey League", league.first.name)
        assertEquals(EntityKinds.TOPIC, league.first.kind)
        assertEquals(listOf("Ice Hockey", "League", "Sports"), league.first.categories)
        assertEquals(0.45, league.first.popularity, 1e-9)
        assertEquals(0.9, league.second.weight, 1e-9)
        val division = batch.relationsFor(edmontonKey, "division").single()
        assertEquals("Pacific", division.first.name)
        assertEquals(EntityKinds.TOPIC, division.first.kind)
        assertEquals(listOf("Division", "Ice Hockey", "Sports"), division.first.categories)
        assertEquals(0.25, division.first.popularity, 1e-9)
        assertEquals(0.65, division.second.weight, 1e-9)
        val sport = batch.relationsFor(edmontonKey, "sport").single()
        assertEquals("Ice Hockey", sport.first.name)
        assertEquals(listOf("Sport", "Sports"), sport.first.categories)
        assertEquals(0.22, sport.first.popularity, 1e-9)
        assertEquals(0.7, sport.second.weight, 1e-9)

        val boston = batch.bySourceId("BOS")
        assertEquals("Boston Bruins", boston.name)
        assertEquals(listOf("Atlantic", "BOS", "Eastern"), boston.tags)
        assertTrue(batch.relationsFor(EntityKey.of(boston), "division").any { it.first.name == "Atlantic" })

        val malformed = NhlParser.parseStandings(
            """
                {
                  "standings": [
                    "broken",
                    {"teamAbbrev": {"default": "XXX"}},
                    {"teamName": {"default": "Minimal Club"}},
                    {"teamAbbrev": {"default": "MIN"}, "teamName": {"default": "Minimal Club"}}
                  ]
                }
            """.trimIndent(),
            SPORTS_FIXED_TODAY,
        )
        assertEquals(4, malformed.rawCount)
        assertEquals(2, malformed.skippedCount)
        assertEquals(listOf("MIN"), malformed.entities.filter { it.kind == EntityKinds.TEAM }.map { it.sourceId })
    }

    @Test
    fun `nhl adapter follows 307 redirect to dated standings url through entity http client`() = runBlocking {
        TestEnv().use { env ->
            val datedUrl = "https://api-web.nhle.com/v1/standings/2026-12-27"
            val transport = FakeTransport { hop ->
                when (hop.url) {
                    "https://api-web.nhle.com/v1/standings/now" -> response(
                        hop = hop,
                        body = "",
                        status = 307,
                        etag = "\"redirect-etag\"",
                        location = datedUrl,
                    )
                    datedUrl -> response(
                        hop = hop,
                        body = fixture("nhl_standings.json"),
                        etag = "\"standings-etag\"",
                    )
                    else -> error("unexpected URL ${hop.url}")
                }
            }
            val client = env.client(transport)
            val adapter = NhlAdapter(today = SPORTS_FIXED_TODAY)
            assertEquals("nhl", adapter.sourceId)
            assertEquals(EntityRatePolicies.NHL, adapter.bucketKey)
            assertTrue(adapter.enabledByDefault)
            assertNotNull(adapter.attributionNote)

            val result = adapter.fetchBatch(null, client)
            assertTrue("expected Batch, got $result", result is EntitySyncResult.Batch)
            val batch = result as EntitySyncResult.Batch
            assertEquals(2, batch.entities.count { it.kind == EntityKinds.TEAM })
            assertEquals("EDM", batch.entities.single { it.kind == EntityKinds.TEAM && it.sourceId == "EDM" }.sourceId)
            assertEquals(2, transport.hops.size)
            assertEquals("https://api-web.nhle.com/v1/standings/now", transport.hops[0].url)
            assertEquals(datedUrl, transport.hops[1].url)
            assertEquals("\"standings-etag\"", batch.etag)
        }
    }

    // ------------------------------------------------------------------
    // MLB
    // ------------------------------------------------------------------

    @Test
    fun `mlb parses teams leagues divisions sport relations and tolerates missing fields`() = runBlocking {
        val batch = MlbParser.parseTeams(fixture("mlb_teams.json"), SPORTS_FIXED_TODAY)
        assertEquals(3, batch.rawCount)
        assertEquals(0, batch.skippedCount)

        val athletics = batch.bySourceId("133")
        assertEquals("mlb", athletics.source)
        assertEquals("Athletics", athletics.name)
        assertEquals(EntityKinds.TEAM, athletics.kind)
        assertEquals(1901, athletics.releaseYear)
        assertEquals(1901, athletics.startYear)
        assertEquals(0.46, athletics.popularity, 1e-9)
        assertTrue(
            athletics.categories.containsAll(
                listOf("Team", "Sports", "Baseball", "MLB", "American League", "American League West"),
            ),
        )
        assertTrue(
            athletics.tags.containsAll(
                listOf("American League", "American League West", "Sacramento", "Sutter Health Park", "1901"),
            ),
        )
        assertTrue(athletics.aliases.containsAll(listOf("ATH", "Athletics")))

        val key = EntityKey.of(athletics)
        val league = batch.relationsFor(key, "league").single()
        assertEquals("American League", league.first.name)
        assertEquals(EntityKinds.TOPIC, league.first.kind)
        assertEquals(listOf("Baseball", "League", "Sports"), league.first.categories)
        assertEquals(0.30, league.first.popularity, 1e-9)
        assertEquals(0.9, league.second.weight, 1e-9)
        val sport = batch.relationsFor(key, "sport").single()
        assertEquals("Baseball", sport.first.name)
        assertEquals(listOf("Sport", "Sports"), sport.first.categories)
        assertEquals(0.35, sport.first.popularity, 1e-9)
        assertEquals(0.7, sport.second.weight, 1e-9)
        val division = batch.relationsFor(key, "division").single()
        assertEquals("American League West", division.first.name)
        assertEquals(EntityKinds.TOPIC, division.first.kind)
        assertEquals(listOf("Baseball", "Division", "Sports"), division.first.categories)
        assertEquals(0.25, division.first.popularity, 1e-9)
        assertEquals(0.65, division.second.weight, 1e-9)

        val malformed = MlbParser.parseTeams(
            """
                {
                  "teams": [
                    "broken",
                    {"id": 1},
                    {"name": "No Id"},
                    {"id": 99, "name": "Minimal Team"},
                    {"id": 100, "name": "No Division", "league": {"name": "National League"}}
                  ]
                }
            """.trimIndent(),
            SPORTS_FIXED_TODAY,
        )
        assertEquals(5, malformed.rawCount)
        assertEquals(3, malformed.skippedCount)
        val minimal = malformed.bySourceId("99")
        assertEquals("Minimal Team", minimal.name)
        assertEquals(0.46, minimal.popularity, 1e-9)
        assertTrue(minimal.categories.containsAll(listOf("Team", "Sports", "Baseball", "MLB")))
        assertTrue(malformed.relationsFor(EntityKey.of(minimal), "league").isEmpty())
        assertTrue(malformed.relationsFor(EntityKey.of(minimal), "division").isEmpty())
        assertEquals(1, malformed.relationsFor(EntityKey.of(minimal), "sport").size)
        val noDivision = malformed.bySourceId("100")
        assertTrue(malformed.relationsFor(EntityKey.of(noDivision), "league").any { it.first.name == "National League" })
        assertTrue(malformed.relationsFor(EntityKey.of(noDivision), "division").isEmpty())

        TestEnv().use { env ->
            val transport = FakeTransport { hop -> response(hop, fixture("mlb_teams.json")) }
            val client = env.client(transport)
            val adapter = MlbAdapter(today = SPORTS_FIXED_TODAY)
            assertEquals("mlb", adapter.sourceId)
            assertEquals(EntityRatePolicies.MLB, adapter.bucketKey)
            assertTrue(adapter.enabledByDefault)
            assertNotNull(adapter.attributionNote)
            val result = adapter.fetchBatch(null, client) as EntitySyncResult.Batch
            assertEquals(3, result.entities.count { it.kind == EntityKinds.TEAM })
            assertEquals("https://statsapi.mlb.com/api/v1/teams?sportId=1", transport.hops.single().url)
        }
    }

    // ------------------------------------------------------------------
    // OpenLigaDB
    // ------------------------------------------------------------------

    @Test
    fun `openligadb parses latest leagues season dedupe teams and skips malformed rows`() {
        val batch = OpenLigaDBParser.parseLeagues(fixture("openligadb_leagues.json"), SPORTS_FIXED_TODAY)
        assertEquals(6, batch.rawCount)
        assertEquals(0, batch.skippedCount)
        assertEquals(
            4,
            batch.entities.count { it.kind == EntityKinds.TOPIC && !it.sourceId.startsWith("d:") },
        )
        assertEquals(2, batch.entities.count { it.kind == EntityKinds.TOPIC && it.sourceId.startsWith("d:") })

        // Older bl1/bl2 rows are replaced by the latest season per shortcut.
        assertFalse(batch.entities.any { it.sourceId == "3" || it.sourceId == "4" })
        val league = batch.bySourceId("4937")
        assertEquals("openligadb", league.source)
        assertEquals("1. Fußball-Bundesliga 2026/2027", league.name)
        assertEquals(EntityKinds.TOPIC, league.kind)
        assertEquals(2026, league.releaseYear)
        assertEquals(0.24, league.popularity, 1e-9)
        assertTrue(league.categories.containsAll(listOf("League", "Sports", "Fußball")))
        assertTrue(league.tags.containsAll(listOf("bl1", "Fußball", "2026")))
        assertTrue(league.aliases.isEmpty())
        val sport = batch.relationsFor(EntityKey.of(league), "sport").single()
        assertEquals("Fußball", sport.first.name)
        assertEquals(EntityKinds.TOPIC, sport.first.kind)
        assertEquals(listOf("Sport", "Sports"), sport.first.categories)
        assertEquals(0.22, sport.first.popularity, 1e-9)
        assertEquals(0.7, sport.second.weight, 1e-9)

        val tableTennis = batch.bySourceId("4396")
        assertEquals("Tischtennis", batch.relationsFor(EntityKey.of(tableTennis), "sport").single().first.name)

        val malformed = OpenLigaDBParser.parseLeagues(
            """
                [
                  "broken",
                  null,
                  {"leagueName": "No Id"},
                  {"leagueId": 1, "leagueName": ""},
                  {
                    "leagueId": 99,
                    "leagueName": "Good League 2025",
                    "leagueShortcut": "gl",
                    "leagueSeason": "2025",
                    "sport": {"sportId": 1, "sportName": "Basketball"}
                  }
                ]
            """.trimIndent(),
            SPORTS_FIXED_TODAY,
        )
        assertEquals(5, malformed.rawCount)
        assertEquals(4, malformed.skippedCount)
        assertEquals(
            listOf("99"),
            malformed.entities
                .filter { it.kind == EntityKinds.TOPIC && !it.sourceId.startsWith("d:") }
                .map { it.sourceId },
        )
        val good = malformed.bySourceId("99")
        assertEquals(2025, good.releaseYear)
        assertTrue(good.categories.contains("Basketball"))

        val teamLeague = OpenLigaDBTeamLeague(
            shortcut = "bl1",
            season = "2025",
            leagueName = "1. Fußball-Bundesliga 2025/2026",
            sportName = "Fußball",
            leagueSourceId = "4937",
        )
        val teams = OpenLigaDBParser.parseTeams(
            fixture("openligadb_teams_bl1_2025.json"),
            teamLeague,
            SPORTS_FIXED_TODAY,
        )
        assertEquals(3, teams.rawCount)
        assertEquals(0, teams.skippedCount)
        val bayern = teams.bySourceId("40")
        assertEquals("openligadb", bayern.source)
        assertEquals("FC Bayern München", bayern.name)
        assertEquals(EntityKinds.TEAM, bayern.kind)
        assertEquals(0.26, bayern.popularity, 1e-9)
        assertTrue(bayern.categories.containsAll(listOf("Team", "Sports", "Fußball", "1. Fußball-Bundesliga 2025/2026")))
        assertTrue(bayern.tags.containsAll(listOf("FCB", "2025", "Fußball")))
        assertTrue(bayern.aliases.contains("FCB"))
        val key = EntityKey.of(bayern)
        val leagueRelation = teams.relationsFor(key, "league").single()
        assertEquals("1. Fußball-Bundesliga 2025/2026", leagueRelation.first.name)
        assertEquals("4937", leagueRelation.first.sourceId)
        assertEquals(EntityKinds.TOPIC, leagueRelation.first.kind)
        assertEquals(0.24, leagueRelation.first.popularity, 1e-9)
        assertEquals(0.9, leagueRelation.second.weight, 1e-9)
        val teamSport = teams.relationsFor(key, "sport").single()
        assertEquals("Fußball", teamSport.first.name)
        assertEquals(0.22, teamSport.first.popularity, 1e-9)
        assertEquals(0.7, teamSport.second.weight, 1e-9)

        val malformedTeams = OpenLigaDBParser.parseTeams(
            """["broken", {"teamId": 5}, {"teamName": "No Id"}, {"teamId": 6, "teamName": "Good Team"}]""",
            teamLeague,
            SPORTS_FIXED_TODAY,
        )
        assertEquals(4, malformedTeams.rawCount)
        assertEquals(3, malformedTeams.skippedCount)
        assertEquals(listOf("6"), malformedTeams.entities.filter { it.kind == EntityKinds.TEAM }.map { it.sourceId })
    }

    @Test
    fun `openligadb adapter pages leagues then optional team slices with season cursor`() = runBlocking {
        TestEnv().use { env ->
            val bl1 = OpenLigaDBTeamLeague(
                shortcut = "bl1",
                season = "2025",
                leagueName = "1. Fußball-Bundesliga 2025/2026",
                sportName = "Fußball",
                leagueSourceId = "4937",
            )
            val bl2 = OpenLigaDBTeamLeague(
                shortcut = "bl2",
                season = "2025",
                leagueName = "2. Fußball-Bundesliga 2025/2026",
                sportName = "Fußball",
                leagueSourceId = "4938",
            )
            val transport = FakeTransport { hop ->
                when {
                    hop.url.endsWith("/getavailableleagues") ->
                        response(hop, fixture("openligadb_leagues.json"))
                    hop.url.endsWith("/getavailableteams/bl1/2025") ->
                        response(hop, fixture("openligadb_teams_bl1_2025.json"))
                    hop.url.endsWith("/getavailableteams/bl2/2025") ->
                        response(hop, """["broken", {"teamId": 8, "teamName": "Second League Club", "shortName": "SLC"}]""")
                    else -> error("unexpected URL ${hop.url}")
                }
            }
            val client = env.client(transport)
            val adapter = OpenLigaDBAdapter(
                teamSlices = listOf(bl1, bl2),
                pageSize = 2,
                today = SPORTS_FIXED_TODAY,
            )
            assertEquals("openligadb", adapter.sourceId)
            assertEquals(EntityRatePolicies.OPENLIGADB, adapter.bucketKey)
            assertTrue(adapter.enabledByDefault)
            assertNotNull(adapter.attributionNote)

            val first = adapter.fetchBatch(null, client) as EntitySyncResult.Batch
            assertEquals(
                setOf("4937", "4938"),
                first.entities.filter { it.kind == EntityKinds.TOPIC && !it.sourceId.startsWith("d:") }.map { it.sourceId }.toSet(),
            )
            assertTrue(first.hasMore)
            assertEquals("leagues:2", first.nextCursor?.cursor)
            assertEquals("https://api.openligadb.de/getavailableleagues", transport.hops[0].url)

            val second = adapter.fetchBatch(first.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(
                setOf("4396", "507"),
                second.entities.filter { it.kind == EntityKinds.TOPIC && !it.sourceId.startsWith("d:") }.map { it.sourceId }.toSet(),
            )
            assertTrue(second.hasMore)
            assertEquals("teams:0", second.nextCursor?.cursor)
            assertEquals("https://api.openligadb.de/getavailableleagues", transport.hops[1].url)

            val third = adapter.fetchBatch(second.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(3, third.entities.count { it.kind == EntityKinds.TEAM })
            assertTrue(third.hasMore)
            assertEquals("teams:1", third.nextCursor?.cursor)
            assertEquals("https://api.openligadb.de/getavailableteams/bl1/2025", transport.hops[2].url)

            val fourth = adapter.fetchBatch(third.nextCursor, client) as EntitySyncResult.Batch
            assertEquals(listOf("8"), fourth.entities.filter { it.kind == EntityKinds.TEAM }.map { it.sourceId })
            assertEquals(1, fourth.skippedCount)
            assertFalse(fourth.hasMore)
            assertNull(fourth.nextCursor)
            assertEquals("https://api.openligadb.de/getavailableteams/bl2/2025", transport.hops[3].url)

            val invalid = adapter.fetchBatch(SyncCursor(cursor = "bad:0"), client)
            assertTrue(invalid is EntitySyncResult.Failed)
            assertFalse((invalid as EntitySyncResult.Failed).retryable)
        }
    }

    // ------------------------------------------------------------------
    // Shared wrapper: 304, 429/503 cooldowns, cancellation
    // ------------------------------------------------------------------

    private fun allSportsAdapters(): List<EntitySourceAdapter> = listOf(
        TheSportsDBAdapter(today = SPORTS_FIXED_TODAY),
        OpenF1Adapter(today = SPORTS_FIXED_TODAY),
        JolpicaAdapter(today = SPORTS_FIXED_TODAY),
        NhlAdapter(today = SPORTS_FIXED_TODAY),
        MlbAdapter(today = SPORTS_FIXED_TODAY),
        OpenLigaDBAdapter(today = SPORTS_FIXED_TODAY),
    )

    @Test
    fun `sports adapters forward conditional validators and return NotModified on 304`() = runBlocking {
        for (adapter in allSportsAdapters()) {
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
                    cursor = "",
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
    fun `sports adapters map 429 and 503 to RateLimited with persisted cooldowns`() = runBlocking {
        for (status in listOf(429, 503)) {
            val retryAfter = if (status == 429) 4 else 5
            for (adapter in allSportsAdapters()) {
                TestEnv().use { env ->
                    val transport = FakeTransport { hop ->
                        response(
                            hop = hop,
                            body = "",
                            status = status,
                            retryAfter = retryAfter.toString(),
                            errorSnippet = if (status == 429) "Too Many Requests" else "Service Unavailable",
                        )
                    }
                    val client = env.client(transport)
                    val result = adapter.fetchBatch(null, client)
                    assertTrue(
                        "expected RateLimited for ${adapter.sourceId} HTTP $status, got $result",
                        result is EntitySyncResult.RateLimited,
                    )
                    val rateLimited = result as EntitySyncResult.RateLimited
                    assertEquals(retryAfter * 1_000L, rateLimited.retryAfterMs)
                    assertEquals(1, transport.hops.size)
                    assertTrue(env.time.sleeps.isEmpty())
                    assertEquals(
                        env.time.nowMs + retryAfter * 1_000L,
                        env.core.loadQuota(adapter.bucketKey, HostRateLimiter.WINDOW_BACKOFF)?.resetAt,
                    )
                    assertEquals(
                        retryAfter * 1_000L,
                        client.cooldownRemainingMs(adapter.bucketKey),
                    )
                }
            }
        }
    }

    @Test
    fun `sports adapters propagate CancellationException without retrying or swallowing`() = runBlocking {
        TestEnv().use { env ->
            val policy = EntityHttpPolicy(
                retryPolicy = RetryPolicy(
                    maxAttempts = 3,
                    baseDelayMs = 100L,
                    maxDelayMs = 500L,
                    jitter = { _, _ -> 0L },
                ),
            )
            for (adapter in allSportsAdapters()) {
                var calls = 0
                val transport = object : EntityHttpTransport {
                    override suspend fun send(hop: EntityHttpHop): EntityHttpHopResponse {
                        calls += 1
                        throw CancellationException("cancelled 2.6c2 sync")
                    }
                }
                val client = env.client(transport, policy)
                try {
                    adapter.fetchBatch(null, client)
                    fail("expected CancellationException for ${adapter.sourceId}")
                } catch (cancelled: CancellationException) {
                    assertEquals("cancelled 2.6c2 sync", cancelled.message)
                }
                assertEquals(1, calls)
            }
            assertTrue(env.time.sleeps.isEmpty())
        }
    }
}
