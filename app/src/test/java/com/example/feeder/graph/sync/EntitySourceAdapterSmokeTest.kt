package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntityKinds
import com.example.feeder.graph.EntityRecord
import com.example.feeder.graph.EntityTextPolicy
import com.example.feeder.graph.JdbcSqlDriver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class EntitySourceAdapterSmokeTest {

    private val today = LocalDate.of(2026, 12, 28)

    private fun fixture(name: String): String =
        checkNotNull(javaClass.getResourceAsStream("/graph/fixtures/$name")) {
            "Missing test fixture $name"
        }.bufferedReader(Charsets.UTF_8).use { it.readText() }

    private fun batch(parsed: ParsedSourceBatch): EntitySyncResult.Batch =
        EntitySyncResult.Batch(
            entities = parsed.entities,
            relations = parsed.relations,
            skippedCount = parsed.skippedCount,
            rawCount = parsed.rawCount,
        )

    @Test
    fun `gaming parsed batches upsert into real schema with relations fts and seed key compatibility`() {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver)
            core.initialize()

            // Seed-shaped rows (same kind/normalized_name/source ids as the bundled seed).
            val steamspySeedId = core.upsertEntity(
                EntityRecord(
                    source = "steamspy",
                    sourceId = "1077460",
                    name = "Cyber Maze Phantom Blaster",
                    kind = EntityKinds.GAME,
                    categories = listOf("Games", "Steam"),
                    tags = listOf("steamspy"),
                    popularity = 0.15,
                    releaseYear = 2024,
                ),
                nowMs = 100L,
            )
            val steamStoreSeedId = core.upsertEntity(
                EntityRecord(
                    source = "steam_store",
                    sourceId = "10",
                    name = "Counter-Strike",
                    kind = EntityKinds.GAME,
                    categories = listOf("Games", "Steam"),
                    tags = listOf("Action"),
                    popularity = 0.50,
                    releaseYear = 2000,
                ),
                nowMs = 100L,
            )
            assertEquals(2L, core.countEntities())
            assertEquals(0L, core.countRelations())

            val steamSpyBatch = batch(
                SteamSpyParser.parseAll(fixture("steamspy_all_page_0.json"), today),
            )
            val steamStoreBatch = batch(
                SteamStoreParser.parseAppDetails(fixture("steam_store_appdetails.json"), today),
            )
            val freeToGameBatch = batch(
                FreeToGameParser.parseGames(fixture("freetogame_games.json"), today),
            )
            val cheapSharkBatch = batch(
                CheapSharkParser.parseDeals(fixture("cheapshark_deals.json"), today),
            )

            val appliedSpy = EntityBatchApplier.apply(core, steamSpyBatch, nowMs = 1_000L)
            assertEquals(0, appliedSpy.skippedRelations)
            assertEquals(steamSpyBatch.relations.size, appliedSpy.relationCount)
            assertEquals(steamspySeedId, core.upsertEntity(steamSpyBatch.entities.first { it.sourceId == "1077460" }, nowMs = 1_000L))
            val updatedSeedRow = core.entityById(steamspySeedId)
            assertNotNull(updatedSeedRow)
            assertEquals("steamspy", updatedSeedRow!!.source)
            assertEquals("1077460", updatedSeedRow.sourceId)
            assertEquals(EntityTextPolicy.normalizeName("Cyber Maze Phantom Blaster"), updatedSeedRow.normalizedName)
            assertEquals(0.22, updatedSeedRow.popularity, 1e-9)
            assertEquals(2L + steamSpyBatch.entities.size - 1L, core.countEntities())

            val appliedStore = EntityBatchApplier.apply(core, steamStoreBatch, nowMs = 2_000L)
            assertEquals(0, appliedStore.skippedRelations)
            assertEquals(
                steamStoreSeedId,
                core.upsertEntity(steamStoreBatch.entities.first { it.sourceId == "10" }, nowMs = 2_000L),
            )
            val updatedStoreRow = core.entityById(steamStoreSeedId)
            assertNotNull(updatedStoreRow)
            assertEquals("steam_store", updatedStoreRow!!.source)
            assertEquals("10", updatedStoreRow.sourceId)
            assertEquals(EntityTextPolicy.normalizeName("Counter-Strike"), updatedStoreRow.normalizedName)
            assertTrue(updatedStoreRow.tags.contains("Valve"))

            val appliedFreeToGame = EntityBatchApplier.apply(core, freeToGameBatch, nowMs = 3_000L)
            val appliedCheapShark = EntityBatchApplier.apply(core, cheapSharkBatch, nowMs = 4_000L)
            assertEquals(0, appliedFreeToGame.skippedRelations)
            assertEquals(0, appliedCheapShark.skippedRelations)

            // Shared entities/relations across sources (e.g. Terraria + Re-Logic from
            // SteamSpy and Steam Store) must merge, not duplicate.
            val expectedEntities = buildSet {
                add(EntityKey(EntityKinds.GAME, EntityTextPolicy.normalizeName("Cyber Maze Phantom Blaster")))
                add(EntityKey(EntityKinds.GAME, EntityTextPolicy.normalizeName("Counter-Strike")))
                for (sourceBatch in listOf(steamSpyBatch, steamStoreBatch, freeToGameBatch, cheapSharkBatch)) {
                    for (entity in sourceBatch.entities) add(EntityKey.of(entity))
                }
            }
            val expectedRelations = buildSet {
                for (sourceBatch in listOf(steamSpyBatch, steamStoreBatch, freeToGameBatch, cheapSharkBatch)) {
                    for (relation in sourceBatch.relations) {
                        add(Triple(relation.subjectKey, relation.predicate, relation.objectKey))
                    }
                }
            }
            assertEquals(expectedRelations.size.toLong(), core.countRelations())
            assertEquals(expectedEntities.size.toLong(), core.countEntities())

            // No foreign-key violations after relation inserts.
            var foreignKeyViolations = 0
            driver.query("PRAGMA foreign_key_check", {}, { foreignKeyViolations += 1 })
            assertEquals(0, foreignKeyViolations)

            // FTS remains healthy after upserts and relations.
            val terraria = core.searchEntities("Terraria", kinds = listOf(EntityKinds.GAME))
                .map { it.entity }
                .first { it.name == "Terraria" && it.source == "steam_store" }
            assertTrue(core.searchEntities("Overwatch", kinds = listOf(EntityKinds.GAME)).isNotEmpty())
            assertTrue(core.searchEntities("Suicide Squad", kinds = listOf(EntityKinds.GAME)).isNotEmpty())
            assertTrue(core.searchEntities("Respawn", kinds = listOf(EntityKinds.CREATOR)).isNotEmpty())

            val terrariaNeighbors = core.neighbors(terraria.id, limit = 20)
            assertTrue(terrariaNeighbors.any { it.predicate == "developer" && it.entity.name == "Re-Logic" })
            assertTrue(terrariaNeighbors.any { it.predicate == "publisher" && it.entity.name == "Re-Logic" })
            assertTrue(terrariaNeighbors.any { it.predicate == "genre" && it.entity.name == "Indie" })
            assertTrue(terrariaNeighbors.all { it.weight in 0.0..1.0 })

            val overwatch = core.searchEntities("Overwatch", kinds = listOf(EntityKinds.GAME))
                .map { it.entity }
                .first { it.sourceId == "540" }
            val overwatchNeighbors = core.neighbors(overwatch.id, limit = 20)
            assertTrue(overwatchNeighbors.any { it.predicate == "developer" && it.entity.name == "Blizzard Entertainment" })
            assertTrue(overwatchNeighbors.any { it.predicate == "platform" && it.entity.name == "PC (Windows)" })
            assertTrue(overwatchNeighbors.any { it.predicate == "genre" && it.entity.name == "Shooter" })

            val cheapSharkGame = core.searchEntities("Suicide Squad", kinds = listOf(EntityKinds.GAME))
                .map { it.entity }
                .first { it.source == "cheapshark" }
            assertEquals("273928", cheapSharkGame.sourceId)
            assertEquals(2024, cheapSharkGame.releaseYear)
            assertTrue(cheapSharkGame.extra.contains("315210"))
            assertFalse(cheapSharkGame.name.contains("$"))
        }
    }

    @Test
    fun `music tv anime and itunes batches enrich seed rows with fts and relation queries intact`() {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver)
            core.initialize()

            val musicSeedId = core.upsertEntity(
                EntityRecord(
                    source = "wikidata",
                    sourceId = "Q1299",
                    name = "The Beatles",
                    kind = EntityKinds.MUSIC_ARTIST,
                    categories = listOf("Music", "Artist"),
                    tags = listOf("rock"),
                    popularity = 0.9,
                    startYear = 1960,
                ),
                nowMs = 100L,
            )
            val tvSeedId = core.upsertEntity(
                EntityRecord(
                    source = "wikidata",
                    sourceId = "Qtv1",
                    name = "Under the Dome",
                    kind = EntityKinds.TV_SHOW,
                    categories = listOf("TV", "Shows"),
                    tags = listOf("Drama"),
                    popularity = 0.4,
                    releaseYear = 2009,
                ),
                nowMs = 100L,
            )
            val animeSeedId = core.upsertEntity(
                EntityRecord(
                    source = "wikidata",
                    sourceId = "Qanime1",
                    name = "Attack on Titan",
                    kind = EntityKinds.ANIME,
                    categories = listOf("Anime", "Media"),
                    tags = listOf("Action"),
                    popularity = 0.8,
                    releaseYear = 2013,
                ),
                nowMs = 100L,
            )
            val albumSeedId = core.upsertEntity(
                EntityRecord(
                    source = "wikidata",
                    sourceId = "Qalbum1",
                    name = "A Charlie Brown Christmas (Remastered 2026)",
                    kind = EntityKinds.ALBUM,
                    categories = listOf("Music", "Album"),
                    tags = listOf("Jazz"),
                    popularity = 0.5,
                    releaseYear = 2026,
                ),
                nowMs = 100L,
            )
            val okComputerSeedId = core.upsertEntity(
                EntityRecord(
                    source = "wikidata",
                    sourceId = "Qok1",
                    name = "OK Computer",
                    kind = EntityKinds.ALBUM,
                    categories = listOf("Music", "Album"),
                    tags = listOf("Alternative"),
                    popularity = 0.7,
                    releaseYear = 1997,
                ),
                nowMs = 100L,
            )
            assertEquals(5L, core.countEntities())
            assertEquals(0L, core.countRelations())

            val parsedBatches = listOf(
                MusicBrainzParser.parseArtists(
                    fixture("musicbrainz_artist_search.json"),
                    tagSlice = "post-rock",
                    today = today,
                ),
                MusicBrainzParser.parseReleases(
                    fixture("musicbrainz_release_search.json"),
                    today = today,
                ),
                TvmazeParser.parseShows(fixture("tvmaze_shows_page_0.json"), today),
                AnilistParser.parsePage(fixture("anilist_popular_page_1.json"), today).batch,
                AnilistParser.parsePage(fixture("anilist_popular_page_2.json"), today).batch,
                ItunesRssParser.parseTopAlbums(
                    fixture("itunes_rss_topalbums_us.json"),
                    country = "us",
                    today = today,
                ),
                ItunesSearchParser.parseResults(
                    fixture("itunes_search_album.json"),
                    today = today,
                ),
            )
            val batches = parsedBatches.map { batch(it) }
            for ((index, parsedBatch) in batches.withIndex()) {
                val applied = EntityBatchApplier.apply(core, parsedBatch, nowMs = 1_000L + index)
                assertEquals(0, applied.skippedRelations)
                assertEquals(parsedBatch.relations.size, applied.relationCount)
            }

            // Existing seed rows are enriched in place via (kind, normalized_name), never duplicated.
            assertEquals(
                musicSeedId,
                core.upsertEntity(
                    parsedBatches[0].entities.first {
                        it.kind == EntityKinds.MUSIC_ARTIST &&
                            it.sourceId == "b10bbbfc-cf9e-42e0-be17-e2c3e1d2600d"
                    },
                    nowMs = 5_000L,
                ),
            )
            val beatles = core.entityById(musicSeedId)
            assertNotNull(beatles)
            assertEquals("musicbrainz", beatles!!.source)
            assertEquals("b10bbbfc-cf9e-42e0-be17-e2c3e1d2600d", beatles.sourceId)
            assertTrue(beatles.tags.contains("rock"))

            assertEquals(
                tvSeedId,
                core.upsertEntity(
                    parsedBatches[2].entities.first {
                        it.kind == EntityKinds.TV_SHOW && it.sourceId == "1"
                    },
                    nowMs = 5_000L,
                ),
            )
            assertEquals("tvmaze", core.entityById(tvSeedId)!!.source)

            assertEquals(
                animeSeedId,
                core.upsertEntity(
                    parsedBatches[3].entities.first {
                        it.kind == EntityKinds.ANIME && it.sourceId == "16498"
                    },
                    nowMs = 5_000L,
                ),
            )
            assertEquals("anilist", core.entityById(animeSeedId)!!.source)

            assertEquals(
                albumSeedId,
                core.upsertEntity(
                    parsedBatches[5].entities.first {
                        it.kind == EntityKinds.ALBUM && it.sourceId == "6788115676"
                    },
                    nowMs = 5_000L,
                ),
            )
            assertEquals("itunes_rss", core.entityById(albumSeedId)!!.source)

            assertEquals(
                okComputerSeedId,
                core.upsertEntity(
                    parsedBatches[1].entities.first {
                        it.kind == EntityKinds.ALBUM && it.name == "OK Computer"
                    },
                    nowMs = 5_000L,
                ),
            )
            assertEquals(
                okComputerSeedId,
                core.upsertEntity(
                    parsedBatches[6].entities.first {
                        it.kind == EntityKinds.ALBUM && it.name == "OK Computer"
                    },
                    nowMs = 5_000L,
                ),
            )

            val expectedEntities = buildSet {
                for (parsedBatch in parsedBatches) {
                    for (entity in parsedBatch.entities) add(EntityKey.of(entity))
                }
            }
            val expectedRelations = buildSet {
                for (parsedBatch in parsedBatches) {
                    for (relation in parsedBatch.relations) {
                        add(Triple(relation.subjectKey, relation.predicate, relation.objectKey))
                    }
                }
            }
            assertEquals(expectedEntities.size.toLong(), core.countEntities())
            assertEquals(expectedRelations.size.toLong(), core.countRelations())

            var foreignKeyViolations = 0
            driver.query("PRAGMA foreign_key_check", {}, { foreignKeyViolations += 1 })
            assertEquals(0, foreignKeyViolations)

            assertTrue(core.searchEntities("Beatles", kinds = listOf(EntityKinds.MUSIC_ARTIST)).isNotEmpty())
            assertTrue(core.searchEntities("Under the Dome", kinds = listOf(EntityKinds.TV_SHOW)).isNotEmpty())
            assertTrue(core.searchEntities("Attack on Titan", kinds = listOf(EntityKinds.ANIME)).isNotEmpty())
            assertTrue(core.searchEntities("Charlie Brown", kinds = listOf(EntityKinds.ALBUM)).isNotEmpty())
            assertTrue(core.searchEntities("OK Computer", kinds = listOf(EntityKinds.ALBUM)).isNotEmpty())
            assertTrue(core.searchEntities("Radiohead", kinds = listOf(EntityKinds.MUSIC_ARTIST)).isNotEmpty())

            val beatlesNeighbors = core.neighbors(musicSeedId, limit = 40)
            assertTrue(beatlesNeighbors.any { it.predicate == "from_area" && it.entity.name == "United Kingdom" })
            assertTrue(beatlesNeighbors.any { it.predicate == "begin_area" && it.entity.name == "Liverpool" })
            assertTrue(beatlesNeighbors.any { it.predicate == "country" && it.entity.name == "GB" })
            assertTrue(beatlesNeighbors.any { it.predicate == "genre" && it.entity.name == "rock" })

            val tvNeighbors = core.neighbors(tvSeedId, limit = 30)
            assertTrue(tvNeighbors.any { it.predicate == "network" && it.entity.name == "CBS" })
            assertTrue(tvNeighbors.any { it.predicate == "genre" && it.entity.name == "Drama" })

            val animeNeighbors = core.neighbors(animeSeedId, limit = 40)
            assertTrue(animeNeighbors.any { it.predicate == "studio" && it.entity.name == "WIT STUDIO" })
            assertTrue(animeNeighbors.any { it.predicate == "genre" && it.entity.name == "Action" })
            assertTrue(animeNeighbors.any { it.predicate == "tag" && it.entity.name == "Revenge" })

            val albumNeighbors = core.neighbors(albumSeedId, limit = 30)
            assertTrue(albumNeighbors.any { it.predicate == "artist" && it.entity.name == "Vince Guaraldi Trio" })
            assertTrue(albumNeighbors.any { it.predicate == "genre" && it.entity.name == "Jazz" })

            val okNeighbors = core.neighbors(okComputerSeedId, limit = 40)
            assertTrue(okNeighbors.any { it.predicate == "artist" && it.entity.name == "Radiohead" })
            assertTrue(okNeighbors.any { it.predicate == "label" && it.entity.name == "Parlophone" })
            assertTrue(okNeighbors.any { it.predicate == "genre" && it.entity.name == "alternative rock" })
            assertTrue(okNeighbors.all { it.weight in 0.0..1.0 })
        }
    }

    @Test
    fun `knowledge books hacker news and arxiv batches enrich seed rows with fts and relations intact`() {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver)
            core.initialize()

            // Seed-shaped row that the Open Library batch must enrich in place (same kind/name key).
            val duneSeedId = core.upsertEntity(
                EntityRecord(
                    source = "wikidata",
                    sourceId = "Q191552",
                    name = "Dune",
                    kind = EntityKinds.BOOK,
                    categories = listOf("Books", "Literature"),
                    tags = listOf("science fiction"),
                    popularity = 0.20,
                    releaseYear = 1965,
                ),
                nowMs = 100L,
            )
            assertEquals(1L, core.countEntities())
            assertEquals(0L, core.countRelations())

            val parsedBatches = listOf(
                WikidataParser.parseEntities(
                    fixture("wikidata_sparql_entities.json"),
                    kind = EntityKinds.GAME,
                    domain = "Games",
                    yearTarget = "release",
                    today = today,
                ),
                WikidataParser.parseRelations(
                    fixture("wikidata_sparql_relations.json"),
                    originKind = EntityKinds.GAME,
                    predicate = "genre",
                    objectKind = EntityKinds.TOPIC,
                    objectCategories = listOf("Genre", "Games"),
                    domain = "Games",
                    yearTarget = "release",
                    today = today,
                ),
                WikipediaParser.parseSearch(
                    fixture("wikipedia_search.json"),
                    query = "history",
                    kind = EntityKinds.HISTORY,
                    group = "History",
                    today = today,
                ),
                OpenLibraryParser.parseSearch(
                    fixture("openlibrary_search.json"),
                    subject = "science fiction",
                    today = today,
                ),
                HackerNewsParser.parseFirebaseItems(
                    listOf(
                        fixture("hn_firebase_item_8863.json"),
                        fixture("hn_firebase_item_8864.json"),
                    ),
                    listOf("8863", "8864"),
                    today,
                ),
                HackerNewsParser.parseAlgoliaSearch(
                    fixture("hn_algolia_search.json"),
                    today,
                ).batch,
                ArxivParser.parse(
                    fixture("arxiv_cs_ai.xml"),
                    category = "cs.AI",
                    today = today,
                ),
            )
            val batches = parsedBatches.map { batch(it) }
            for ((index, parsedBatch) in batches.withIndex()) {
                val applied = EntityBatchApplier.apply(core, parsedBatch, nowMs = 1_000L + index)
                assertEquals("batch $index skipped relations", 0, applied.skippedRelations)
                assertEquals("batch $index relation count", parsedBatch.relations.size, applied.relationCount)
            }

            // Open Library updates the existing seed row rather than duplicating Dune.
            val openLibraryDune = parsedBatches[3].entities.single {
                it.kind == EntityKinds.BOOK && it.sourceId == "/works/OL45804W"
            }
            assertEquals(
                duneSeedId,
                core.upsertEntity(openLibraryDune, nowMs = 9_000L),
            )
            val dune = core.entityById(duneSeedId)
            assertNotNull(dune)
            assertEquals("open_library", dune!!.source)
            assertEquals("/works/OL45804W", dune.sourceId)
            assertEquals(0.7346617209633034, dune.popularity, 1e-9)

            val expectedEntities = buildSet {
                for (parsedBatch in parsedBatches) {
                    for (entity in parsedBatch.entities) add(EntityKey.of(entity))
                }
            }
            val expectedRelations = buildSet {
                for (parsedBatch in parsedBatches) {
                    for (relation in parsedBatch.relations) {
                        add(Triple(relation.subjectKey, relation.predicate, relation.objectKey))
                    }
                }
            }
            assertEquals(expectedEntities.size.toLong(), core.countEntities())
            assertEquals(expectedRelations.size.toLong(), core.countRelations())

            var foreignKeyViolations = 0
            driver.query("PRAGMA foreign_key_check", {}, { foreignKeyViolations += 1 })
            assertEquals(0, foreignKeyViolations)

            assertTrue(core.searchEntities("Hollow Knight", kinds = listOf(EntityKinds.GAME)).isNotEmpty())
            assertTrue(core.searchEntities("Radiohead", kinds = listOf(EntityKinds.HISTORY)).isNotEmpty())
            assertTrue(core.searchEntities("Dune", kinds = listOf(EntityKinds.BOOK)).isNotEmpty())
            assertTrue(core.searchEntities("SQLite", kinds = listOf(EntityKinds.TECH)).isNotEmpty())
            assertTrue(core.searchEntities("Attention Is All You Need", kinds = listOf(EntityKinds.SCIENCE)).isNotEmpty())
            assertTrue(core.searchEntities("A Tiny Paper on ArXiv", kinds = listOf(EntityKinds.SCIENCE)).isNotEmpty())

            val hollowKnight = core.searchEntities("Hollow Knight", kinds = listOf(EntityKinds.GAME))
                .map { it.entity }
                .first { it.name == "Hollow Knight" }
            val hollowNeighbors = core.neighbors(hollowKnight.id, limit = 20)
            assertTrue(hollowNeighbors.any { it.predicate == "genre" && it.entity.name == "Metroidvania" })

            val duneNeighbors = core.neighbors(duneSeedId, limit = 30)
            assertTrue(duneNeighbors.any { it.predicate == "author" && it.entity.name == "Frank Herbert" })
            assertTrue(duneNeighbors.any { it.predicate == "subject" && it.entity.name == "Science fiction" })

            val hnSqlite = core.searchEntities("SQLite rewritten in Rust", kinds = listOf(EntityKinds.TECH))
                .map { it.entity }
                .first { it.sourceId == "8864" }
            val hnNeighbors = core.neighbors(hnSqlite.id, limit = 20)
            assertTrue(hnNeighbors.any { it.predicate == "author" && it.entity.name == "pg" })
            assertTrue(hnNeighbors.any { it.predicate == "source_host" && it.entity.name == "sqlite.org" })

            val attention = core.searchEntities("Attention Is All You Need", kinds = listOf(EntityKinds.SCIENCE))
                .map { it.entity }
                .first { it.sourceId == "1706.03762v7" }
            val attentionNeighbors = core.neighbors(attention.id, limit = 40)
            assertTrue(attentionNeighbors.any { it.predicate == "field" && it.entity.name == "cs.CL" })
            assertTrue(attentionNeighbors.any { it.predicate == "author" && it.entity.name == "Ashish Vaswani" })
            assertTrue(attentionNeighbors.all { it.weight in 0.0..1.0 })
        }
    }

    @Test
    fun `sports batches from all six sources enrich seed rows with fts relations and shared drivers teams`() {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver)
            core.initialize()

            // Seed-shaped rows that live sports updates must enrich in place (same kind/normalized_name).
            val landoSeedId = core.upsertEntity(
                EntityRecord(
                    source = "wikidata",
                    sourceId = "Qdriver1",
                    name = "Lando Norris",
                    kind = EntityKinds.ATHLETE,
                    categories = listOf("Sports"),
                    tags = listOf("Formula 1"),
                    popularity = 0.20,
                    startYear = 2019,
                ),
                nowMs = 100L,
            )
            val mclarenSeedId = core.upsertEntity(
                EntityRecord(
                    source = "wikidata",
                    sourceId = "Qteam1",
                    name = "McLaren",
                    kind = EntityKinds.TEAM,
                    categories = listOf("Team", "Sports"),
                    tags = listOf("Motorsport"),
                    popularity = 0.20,
                ),
                nowMs = 100L,
            )
            val theSportsLeagueSeedId = core.upsertEntity(
                EntityRecord(
                    source = "wikidata",
                    sourceId = "Qleague1",
                    name = "English Premier League",
                    kind = EntityKinds.TOPIC,
                    categories = listOf("League", "Sports"),
                    tags = listOf("Soccer"),
                    popularity = 0.10,
                ),
                nowMs = 100L,
            )
            val nhlTeamSeedId = core.upsertEntity(
                EntityRecord(
                    source = "wikidata",
                    sourceId = "Qnhl1",
                    name = "Edmonton Oilers",
                    kind = EntityKinds.TEAM,
                    categories = listOf("Team", "Sports"),
                    tags = listOf("NHL"),
                    popularity = 0.10,
                ),
                nowMs = 100L,
            )
            val mlbTeamSeedId = core.upsertEntity(
                EntityRecord(
                    source = "wikidata",
                    sourceId = "Qmlb1",
                    name = "Athletics",
                    kind = EntityKinds.TEAM,
                    categories = listOf("Team", "Sports"),
                    tags = listOf("MLB"),
                    popularity = 0.10,
                ),
                nowMs = 100L,
            )
            val openLigaSeedId = core.upsertEntity(
                EntityRecord(
                    source = "wikidata",
                    sourceId = "Qliga1",
                    name = "1. Fußball-Bundesliga 2026/2027",
                    kind = EntityKinds.TOPIC,
                    categories = listOf("League", "Sports"),
                    tags = listOf("Fußball"),
                    popularity = 0.10,
                ),
                nowMs = 100L,
            )
            assertEquals(6L, core.countEntities())
            assertEquals(0L, core.countRelations())

            val theSportsLeague = TheSportsDBParser.parseAllLeagues(
                fixture("thesportsdb_all_leagues.json"),
            ).first()
            val teamLeague = OpenLigaDBTeamLeague(
                shortcut = "bl1",
                season = "2025",
                leagueName = "1. Fußball-Bundesliga 2025/2026",
                sportName = "Fußball",
                leagueSourceId = "4937",
            )
            val parsedBatches = listOf(
                TheSportsDBParser.parseTeams(
                    fixture("thesportsdb_teams_4328.json"),
                    theSportsLeague,
                    today,
                ),
                OpenF1Parser.parseDrivers(fixture("openf1_drivers_latest.json"), today),
                JolpicaParser.parseDriversPage(
                    fixture("jolpica_drivers_2025_page1.json"),
                    season = 2025,
                    today = today,
                ).batch,
                JolpicaParser.parseDriversPage(
                    fixture("jolpica_drivers_2025_page2.json"),
                    season = 2025,
                    today = today,
                ).batch,
                JolpicaParser.parseConstructorsPage(
                    fixture("jolpica_constructors_2025.json"),
                    season = 2025,
                    today = today,
                ).batch,
                NhlParser.parseStandings(fixture("nhl_standings.json"), today),
                MlbParser.parseTeams(fixture("mlb_teams.json"), today),
                OpenLigaDBParser.parseLeagues(fixture("openligadb_leagues.json"), today),
                OpenLigaDBParser.parseTeams(
                    fixture("openligadb_teams_bl1_2025.json"),
                    teamLeague,
                    today,
                ),
            )
            val batches = parsedBatches.map { batch(it) }
            for ((index, parsedBatch) in batches.withIndex()) {
                val applied = EntityBatchApplier.apply(core, parsedBatch, nowMs = 1_000L + index)
                assertEquals("batch $index skipped relations", 0, applied.skippedRelations)
                assertEquals("batch $index relation count", parsedBatch.relations.size, applied.relationCount)
            }

            // Shared rows from OpenF1 + Jolpica enrich in place instead of duplicating.
            val openF1Lando = parsedBatches[1].entities.single {
                it.kind == EntityKinds.ATHLETE && it.name == "Lando NORRIS"
            }
            val jolpicaLando = parsedBatches[3].entities.single {
                it.kind == EntityKinds.ATHLETE && it.sourceId == "norris"
            }
            assertEquals(landoSeedId, core.upsertEntity(openF1Lando, nowMs = 5_000L))
            assertEquals(landoSeedId, core.upsertEntity(jolpicaLando, nowMs = 5_000L))
            val lando = core.entityById(landoSeedId)
            assertNotNull(lando)
            assertEquals(1, core.searchEntities("Lando Norris", kinds = listOf(EntityKinds.ATHLETE)).size)
            assertEquals("jolpica", lando!!.source)
            assertEquals("norris", lando.sourceId)
            assertEquals(0.5114556065940108, lando.popularity, 1e-9)

            val openF1Team = parsedBatches[1].entities.single {
                it.kind == EntityKinds.TEAM && it.name == "McLaren"
            }
            val jolpicaTeam = parsedBatches[4].entities.single {
                it.kind == EntityKinds.TEAM && it.sourceId == "mclaren"
            }
            assertEquals(mclarenSeedId, core.upsertEntity(openF1Team, nowMs = 5_000L))
            assertEquals(mclarenSeedId, core.upsertEntity(jolpicaTeam, nowMs = 5_000L))
            val mclaren = core.entityById(mclarenSeedId)
            assertNotNull(mclaren)
            assertEquals(1, core.searchEntities("McLaren", kinds = listOf(EntityKinds.TEAM)).size)
            assertEquals("jolpica", mclaren!!.source)
            assertEquals("mclaren", mclaren.sourceId)
            assertEquals(0.4238736453615468, mclaren.popularity, 1e-9)

            val theSportsLeagueEntity = parsedBatches[0].entities.single {
                it.kind == EntityKinds.TOPIC && it.sourceId == "4328"
            }
            assertEquals(theSportsLeagueSeedId, core.upsertEntity(theSportsLeagueEntity, nowMs = 5_000L))
            assertEquals("thesportsdb", core.entityById(theSportsLeagueSeedId)!!.source)

            val nhlTeam = parsedBatches[5].entities.single {
                it.kind == EntityKinds.TEAM && it.sourceId == "EDM"
            }
            assertEquals(nhlTeamSeedId, core.upsertEntity(nhlTeam, nowMs = 5_000L))
            assertEquals("nhl", core.entityById(nhlTeamSeedId)!!.source)

            val mlbTeam = parsedBatches[6].entities.single {
                it.kind == EntityKinds.TEAM && it.sourceId == "133"
            }
            assertEquals(mlbTeamSeedId, core.upsertEntity(mlbTeam, nowMs = 5_000L))
            assertEquals("mlb", core.entityById(mlbTeamSeedId)!!.source)

            val openLigaLeague = parsedBatches[7].entities.single {
                it.kind == EntityKinds.TOPIC && it.sourceId == "4937"
            }
            assertEquals(openLigaSeedId, core.upsertEntity(openLigaLeague, nowMs = 5_000L))
            assertEquals("openligadb", core.entityById(openLigaSeedId)!!.source)

            val expectedEntities = buildSet {
                for (parsedBatch in parsedBatches) {
                    for (entity in parsedBatch.entities) add(EntityKey.of(entity))
                }
            }
            val expectedRelations = buildSet {
                for (parsedBatch in parsedBatches) {
                    for (relation in parsedBatch.relations) {
                        add(Triple(relation.subjectKey, relation.predicate, relation.objectKey))
                    }
                }
            }
            assertEquals(expectedEntities.size.toLong(), core.countEntities())
            assertEquals(expectedRelations.size.toLong(), core.countRelations())

            var foreignKeyViolations = 0
            driver.query("PRAGMA foreign_key_check", {}, { foreignKeyViolations += 1 })
            assertEquals(0, foreignKeyViolations)

            assertTrue(core.searchEntities("Lando Norris", kinds = listOf(EntityKinds.ATHLETE)).isNotEmpty())
            assertTrue(core.searchEntities("McLaren", kinds = listOf(EntityKinds.TEAM)).isNotEmpty())
            assertTrue(core.searchEntities("Wigan Athletic", kinds = listOf(EntityKinds.TEAM)).isNotEmpty())
            assertTrue(core.searchEntities("Edmonton Oilers", kinds = listOf(EntityKinds.TEAM)).isNotEmpty())
            assertTrue(core.searchEntities("Athletics", kinds = listOf(EntityKinds.TEAM)).isNotEmpty())
            assertTrue(core.searchEntities("Bundesliga", kinds = listOf(EntityKinds.TOPIC)).isNotEmpty())
            assertTrue(core.searchEntities("Bayern", kinds = listOf(EntityKinds.TEAM)).isNotEmpty())

            val landoNeighbors = core.neighbors(landoSeedId, limit = 30)
            assertTrue(landoNeighbors.any { it.predicate == "team" && it.entity.name == "McLaren" })
            assertTrue(landoNeighbors.any { it.predicate == "nationality" && it.entity.name == "British" })
            assertTrue(landoNeighbors.all { it.weight in 0.0..1.0 })

            val wigan = core.searchEntities("Wigan Athletic", kinds = listOf(EntityKinds.TEAM))
                .map { it.entity }
                .first { it.source == "thesportsdb" }
            val wiganNeighbors = core.neighbors(wigan.id, limit = 30)
            assertTrue(wiganNeighbors.any { it.predicate == "league" && it.entity.name == "English Premier League" })
            assertTrue(wiganNeighbors.any { it.predicate == "league" && it.entity.name == "English League 1" })
            assertTrue(wiganNeighbors.any { it.predicate == "sport" && it.entity.name == "Soccer" })

            val edmontonNeighbors = core.neighbors(nhlTeamSeedId, limit = 30)
            assertTrue(edmontonNeighbors.any { it.predicate == "league" && it.entity.name == "National Hockey League" })
            assertTrue(edmontonNeighbors.any { it.predicate == "division" && it.entity.name == "Pacific" })
            assertTrue(edmontonNeighbors.any { it.predicate == "sport" && it.entity.name == "Ice Hockey" })

            val athleticsNeighbors = core.neighbors(mlbTeamSeedId, limit = 30)
            assertTrue(athleticsNeighbors.any { it.predicate == "league" && it.entity.name == "American League" })
            assertTrue(athleticsNeighbors.any { it.predicate == "division" && it.entity.name == "American League West" })
            assertTrue(athleticsNeighbors.any { it.predicate == "sport" && it.entity.name == "Baseball" })

            val leagueNeighbors = core.neighbors(openLigaSeedId, limit = 20)
            assertTrue(leagueNeighbors.any { it.predicate == "sport" && it.entity.name == "Fußball" })

            val bayern = core.searchEntities("Bayern", kinds = listOf(EntityKinds.TEAM))
                .map { it.entity }
                .first { it.sourceId == "40" }
            val bayernNeighbors = core.neighbors(bayern.id, limit = 20)
            assertTrue(bayernNeighbors.any { it.predicate == "league" && it.entity.name == "1. Fußball-Bundesliga 2025/2026" })
            assertTrue(bayernNeighbors.any { it.predicate == "sport" && it.entity.name == "Fußball" })
            assertTrue(bayernNeighbors.all { it.weight in 0.0..1.0 })
        }
    }
}
