package com.example.feeder.graph

import com.example.feeder.discovery.QueryMixPolicy
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EntityGraphQueryBuilderTest {

    private fun open(): Pair<EntityGraphCore, JdbcSqlDriver> {
        val driver = JdbcSqlDriver.inMemory()
        val core = EntityGraphCore(driver)
        core.initialize()
        return core to driver
    }

    private fun EntityGraphCore.add(
        name: String,
        kind: String,
        source: String = "seed",
        popularity: Double = 0.5,
        releaseYear: Int? = null,
        aliases: List<String> = emptyList(),
        tags: List<String> = emptyList(),
        categories: List<String> = emptyList(),
    ): Long = upsertEntity(
        EntityRecord(
            source = source,
            sourceId = "id:${kind}:$name",
            name = name,
            kind = kind,
            aliases = aliases,
            tags = tags,
            categories = categories,
            popularity = popularity,
            releaseYear = releaseYear,
        ),
    )

    @Test
    fun `exact normalized name reranks above prefix and token matches`() {
        val (core, driver) = open()
        driver.use {
            core.add("Dune", EntityKinds.BOOK, popularity = 0.66, releaseYear = 1965)
            core.add("Dune", EntityKinds.FILM, popularity = 0.56, releaseYear = 1984)
            core.add("Chapterhouse Dune", EntityKinds.BOOK, popularity = 0.46, releaseYear = 1985)
            core.add("Breaking Bad", EntityKinds.TV_SHOW, source = "tvmaze", popularity = 0.88)
            core.add("Breaking Bad", EntityKinds.CREATOR, source = "wikipedia", popularity = 0.63)
            core.add("Minecraft", EntityKinds.GAME, popularity = 0.75, releaseYear = 2011)
            core.add("MinecraftEdu", EntityKinds.GAME, popularity = 0.03, releaseYear = 2011)
            core.add("Radiohead", EntityKinds.MUSIC_ARTIST, source = "musicbrainz", popularity = 0.76)
            core.add("Anyone Can Play Radiohead", EntityKinds.ALBUM, popularity = 0.30)
            core.add("Radiohead: The Best Of", EntityKinds.ALBUM, popularity = 0.40)
            // Common alias entry found through FTS (exact alias boost path).
            core.add("Frank Herbert", EntityKinds.CREATOR, popularity = 0.63, aliases = listOf("FH"))

            val builder = EntityGraphQueryBuilder(core)

            assertEquals("Dune", builder.findSeedEntities("Dune", preferredKinds = listOf(EntityKinds.BOOK)).first().name)
            assertEquals(EntityKinds.BOOK, builder.findSeedEntities("Dune", preferredKinds = listOf(EntityKinds.BOOK)).first().kind)
            assertEquals("Dune", builder.findSeedEntities("Dune").first().name)
            assertEquals(EntityKinds.FILM, builder.findSeedEntities("Dune", preferredKinds = listOf(EntityKinds.FILM)).first().kind)

            val breakingBad = builder.findSeedEntities("breaking bad").first()
            assertEquals("Breaking Bad", breakingBad.name)
            assertEquals(EntityKinds.TV_SHOW, breakingBad.kind)

            val minecraft = builder.findSeedEntities("minecraft").first()
            assertEquals("Minecraft", minecraft.name)
            assertEquals(EntityKinds.GAME, minecraft.kind)

            val radiohead = builder.findSeedEntities("radiohead").first()
            assertEquals("Radiohead", radiohead.name)
            assertEquals(EntityKinds.MUSIC_ARTIST, radiohead.kind)

            val aliasMatch = builder.findSeedEntities("FH").firstOrNull()
            assertEquals("Frank Herbert", aliasMatch?.name)
        }
    }

    @Test
    fun `expands one hop hubs and two hop siblings across high signal predicates`() {
        val (core, driver) = open()
        driver.use {
            // Game graph: developer/studio/genre/series/publisher.
            val alpha = core.add("Alpha Quest", EntityKinds.GAME, popularity = 0.6, releaseYear = 2020)
            val dev = core.add("DevStudio", EntityKinds.CREATOR, popularity = 0.4)
            val pub = core.add("PubHouse", EntityKinds.CREATOR, popularity = 0.4)
            val studio = core.add("StudioX", EntityKinds.CREATOR, popularity = 0.4)
            val genre = core.add("Space Sim", EntityKinds.TOPIC, popularity = 0.3)
            val series = core.add("Alpha Series", EntityKinds.TOPIC, popularity = 0.3)
            val beta = core.add("Beta Quest", EntityKinds.GAME, popularity = 0.5)
            val gamma = core.add("Gamma Quest", EntityKinds.GAME, popularity = 0.4)
            val delta = core.add("Delta Quest", EntityKinds.GAME, popularity = 0.3)
            val epsilon = core.add("Epsilon Quest", EntityKinds.GAME, popularity = 0.3)
            val zeta = core.add("Zeta Quest", EntityKinds.GAME, popularity = 0.3)

            core.insertRelation(alpha, "developer", dev, 0.9)
            core.insertRelation(alpha, "publisher", pub, 0.8)
            core.insertRelation(alpha, "studio", studio, 0.8)
            core.insertRelation(alpha, "genre", genre, 0.8)
            core.insertRelation(alpha, "series", series, 0.8)
            core.insertRelation(beta, "developer", dev, 0.9)
            core.insertRelation(gamma, "publisher", pub, 0.8)
            core.insertRelation(zeta, "studio", studio, 0.8)
            core.insertRelation(delta, "genre", genre, 0.8)
            core.insertRelation(epsilon, "series", series, 0.8)
            // Noisy/invalid edges: same-title topic and a self relation.
            val noiseTopic = core.add("Alpha Quest", EntityKinds.TOPIC, popularity = 0.2)
            core.insertRelation(noiseTopic, "genre", genre, 0.9)
            core.insertRelation(alpha, "developer", alpha, 0.5)

            // Album label and team league edges.
            val album = core.add("Orbit", EntityKinds.ALBUM, popularity = 0.5)
            val label = core.add("LabelX", EntityKinds.CREATOR, popularity = 0.3)
            val albumSibling = core.add("Orbit Two", EntityKinds.ALBUM, popularity = 0.4)
            core.insertRelation(album, "label", label, 0.9)
            core.insertRelation(albumSibling, "label", label, 0.9)

            val team = core.add("FC Alpha", EntityKinds.TEAM, popularity = 0.5)
            val league = core.add("LeagueX", EntityKinds.TOPIC, popularity = 0.3)
            val teamSibling = core.add("FC Beta", EntityKinds.TEAM, popularity = 0.4)
            core.insertRelation(team, "league", league, 0.9)
            core.insertRelation(teamSibling, "league", league, 0.9)

            // TV studio edge.
            val show = core.add("Show Alpha", EntityKinds.TV_SHOW, popularity = 0.6)
            val showStudio = core.add("Show Studio", EntityKinds.CREATOR, popularity = 0.3)
            val showSibling = core.add("Show Beta", EntityKinds.TV_SHOW, popularity = 0.5)
            core.insertRelation(show, "studio", showStudio, 0.9)
            core.insertRelation(showSibling, "studio", showStudio, 0.9)

            val builder = EntityGraphQueryBuilder(core)
            val seedAlpha = core.entityById(alpha)!!
            val expansion = builder.expandNeighbors(seedAlpha, sameKindSiblingsOnly = true)

            assertTrue(expansion.any { it.hopDepth == 1 && it.entity.id == dev && it.viaPredicate == "developer" })
            assertTrue(expansion.any { it.hopDepth == 1 && it.entity.id == pub && it.viaPredicate == "publisher" })
            assertTrue(expansion.any { it.hopDepth == 1 && it.entity.id == studio && it.viaPredicate == "studio" })
            assertTrue(expansion.any { it.hopDepth == 1 && it.entity.id == genre && it.viaPredicate == "genre" })
            assertTrue(expansion.any { it.hopDepth == 1 && it.entity.id == series && it.viaPredicate == "series" })
            val siblings = expansion.filter { it.hopDepth == 2 }
            assertEquals(
                setOf("Beta Quest", "Gamma Quest", "Delta Quest", "Epsilon Quest", "Zeta Quest"),
                siblings.map { it.entity.name }.toSet(),
            )
            assertTrue(siblings.all { it.entity.kind == EntityKinds.GAME })
            assertTrue(siblings.all { it.entity.id != alpha })
            assertTrue(siblings.none { it.entity.name == "Alpha Quest" })
            assertTrue(expansion.none { it.entity.id == alpha })
            assertTrue(expansion.all { it.viaPredicate in EntityQueryGuards.HIGH_SIGNAL_PREDICATES })

            // Cross-kind same-title sibling must still be excluded.
            val permissive = builder.expandNeighbors(seedAlpha, sameKindSiblingsOnly = false)
            assertTrue(permissive.none { it.hopDepth == 2 && it.entity.id == noiseTopic })

            val albumExpansion = builder.expandNeighbors(core.entityById(album)!!)
            assertTrue(albumExpansion.any { it.hopDepth == 2 && it.entity.id == albumSibling })

            val teamExpansion = builder.expandNeighbors(core.entityById(team)!!)
            assertTrue(teamExpansion.any { it.hopDepth == 2 && it.entity.id == teamSibling })

            val showExpansion = builder.expandNeighbors(core.entityById(show)!!)
            assertTrue(showExpansion.any { it.hopDepth == 2 && it.entity.id == showSibling })
        }
    }

    @Test
    fun `noisy hub predicates and mega hubs never drive default two hop expansion`() {
        val (core, driver) = open()
        driver.use {
            val seed = core.add("Noise Seed", EntityKinds.GAME, popularity = 0.5)
            val narrowHub = core.add("Indie Dev", EntityKinds.CREATOR, popularity = 0.4)
            val broadHub = core.add("Drama", EntityKinds.TOPIC, popularity = 0.3)
            val narrowSibling = core.add("Narrow Sibling", EntityKinds.GAME, popularity = 0.4)
            val broadSiblings = (1..5).map { core.add("Broad Sibling $it", EntityKinds.GAME, popularity = 0.3) }
            core.insertRelation(seed, "developer", narrowHub, 0.9)
            core.insertRelation(narrowSibling, "developer", narrowHub, 0.9)
            core.insertRelation(seed, "genre", broadHub, 0.9)
            broadSiblings.forEach { core.insertRelation(it, "genre", broadHub, 0.8) }
            // Add more broad siblings to push Drama above the test mega-hub threshold.
            (6..8).forEach { index ->
                val sibling = core.add("Broad Sibling $index", EntityKinds.GAME, popularity = 0.2)
                core.insertRelation(sibling, "genre", broadHub, 0.8)
            }

            val noisy = mapOf(
                "source_host" to "github.com",
                "country" to "US",
                "from_area" to "United States",
                "begin_area" to "Some Area",
                "platform" to "PC",
                "nationality" to "American",
                "division" to "Division One",
            )
            for ((predicate, hubName) in noisy) {
                val hub = core.add(hubName, EntityKinds.TOPIC, popularity = 0.3)
                val sibling = core.add("Noisy $predicate Sibling", EntityKinds.GAME, popularity = 0.3)
                core.insertRelation(seed, predicate, hub, 0.8)
                core.insertRelation(sibling, predicate, hub, 0.8)
            }

            val builder = EntityGraphQueryBuilder(
                core,
                random = Random(7),
                maxHubs = 4,
                siblingsPerHub = 2,
                megaHubDegreeThreshold = 3,
            )
            val seedEntity = core.entityById(seed)!!
            val expansion = builder.expandNeighbors(seedEntity)

            assertTrue(expansion.any { it.hopDepth == 2 && it.entity.id == narrowSibling })
            assertTrue(expansion.none { it.viaPredicate in EntityQueryGuards.EXCLUDED_HUB_PREDICATES })
            assertTrue(expansion.none { it.entity.name == "Drama" || it.hubName == "Drama" })
            assertTrue(expansion.none { it.entity.name in broadSiblings.map { s -> core.entityById(s)!!.name } })

            // Query generation also never surfaces noisy hubs/predicates.
            val queries = builder.buildQueries("Noise Seed", maxQueries = 20, random = Random(7))
            assertTrue(queries.isNotEmpty())
            assertTrue(queries.all { it.viaPredicate !in EntityQueryGuards.EXCLUDED_HUB_PREDICATES })
            assertTrue(queries.none { it.query.contains("github") || it.query.contains("united states") || it.query.contains("drama") })
            assertTrue(queries.any { it.hopDepth == 2 && it.targetEntityId == narrowSibling })

            // If only broad hubs exist, a single bounded expansion still works.
            val broadOnlySeed = core.add("Broad Seed", EntityKinds.GAME, popularity = 0.5)
            val mega = core.add("Mega Genre", EntityKinds.TOPIC, popularity = 0.3)
            core.insertRelation(broadOnlySeed, "genre", mega, 0.9)
            val megaSiblings = (1..6).map { index ->
                val entity = core.add("Mega Sibling $index", EntityKinds.GAME, popularity = 0.3)
                core.insertRelation(entity, "genre", mega, 0.8)
                entity
            }
            val broadExpansion = builder.expandNeighbors(core.entityById(broadOnlySeed)!!)
            val broadHop2 = broadExpansion.filter { it.hopDepth == 2 }
            assertTrue(broadHop2.isNotEmpty())
            assertTrue(broadHop2.size <= 2)
            assertTrue(broadHop2.all { it.hubName == "Mega Genre" && it.entity.id in megaSiblings })
        }
    }

    @Test
    fun `headline url domain year code gibberish and edition junk are filtered or cleaned`() {
        val (core, driver) = open()
        driver.use {
            val sqlite = core.add(
                "SQLite",
                EntityKinds.TECH,
                source = "wikipedia",
                popularity = 0.5,
                categories = listOf("Tech"),
            )
            val junkNames = listOf(
                Triple("sqlite.org", "hn_algolia", EntityKinds.TOPIC),
                Triple("sqliteonline", "hn_algolia", EntityKinds.CREATOR),
                Triple("Show HN: A Junk Headline (2024)", "hn_algolia", EntityKinds.TECH),
                Triple("A Very Long Paper Title About Completely Different Things", "arxiv", EntityKinds.SCIENCE),
                Triple("github.com", "hn_firebase", EntityKinds.TOPIC),
                Triple("apnews.com", "wikipedia", EntityKinds.TOPIC),
                Triple("1999", "wikidata", EntityKinds.FILM),
                Triple("tt0903747", "wikidata", EntityKinds.TV_SHOW),
                Triple("asdfgh", "wikidata", EntityKinds.GAME),
                Triple("Band!!!???", "wikidata", EntityKinds.MUSIC_ARTIST),
                Triple("One Two Three Four Five Six", "wikidata", EntityKinds.BOOK),
            )
            val junkIds = junkNames.map { (name, source, kind) ->
                core.add(name, kind, source = source, popularity = 0.99)
            }
            junkIds.forEachIndexed { index, id ->
                val entity = core.entityById(id)
                if (entity != null) {
                    // Link some junk names into the graph to prove traversal skips them too.
                    if (index % 2 == 0) core.insertRelation(sqlite, "genre", id, 0.9)
                    core.insertRelation(id, "developer", sqlite, 0.9)
                }
            }

            // Edition-suffixed sibling reachable through an author hub.
            val dune = core.add("Dune", EntityKinds.BOOK, popularity = 0.66, releaseYear = 1965)
            val author = core.add("Frank Herbert", EntityKinds.CREATOR, popularity = 0.63)
            val duneMessiah = core.add("Dune Messiah Deluxe Edition", EntityKinds.BOOK, popularity = 0.5)
            val duneRemaster = core.add("Dune (Remastered)", EntityKinds.BOOK, popularity = 0.4)
            core.insertRelation(dune, "author", author, 0.9)
            core.insertRelation(duneMessiah, "author", author, 0.9)
            core.insertRelation(duneRemaster, "author", author, 0.9)

            assertEquals("Dune", EntityQueryGuards.stripEditionJunk("Dune (Remastered)"))
            assertEquals("Dune", EntityQueryGuards.stripEditionJunk("Dune Deluxe Edition"))
            assertEquals("Dune", EntityQueryGuards.stripEditionJunk("Dune Ultimate Edition"))
            assertEquals("Dune", EntityQueryGuards.stripEditionJunk("Dune Complete Edition"))
            assertEquals("Dune", EntityQueryGuards.stripEditionJunk("Dune - EP"))
            assertEquals("Dune", EntityQueryGuards.stripEditionJunk("Dune (Original Soundtrack)"))
            assertEquals("Dune", EntityQueryGuards.stripEditionJunk("Dune (disambiguation)"))
            assertEquals("The Album", EntityQueryGuards.stripEditionJunk("The Album"))
            assertEquals("dune messiah", EntityQueryGuards.toQueryPhrase("Dune Messiah Deluxe Edition"))

            val builder = EntityGraphQueryBuilder(core, random = Random(11))
            val seed = builder.findSeedEntities("SQLite", preferredKinds = listOf(EntityKinds.TECH)).first()
            assertEquals(sqlite, seed.id)
            assertEquals("SQLite", seed.name)
            val sqliteQueries = builder.buildQueries("SQLite", category = "Tech", random = Random(11))
            assertTrue(sqliteQueries.isNotEmpty())
            sqliteQueries.forEach { candidate ->
                assertTrue(QueryMixPolicy.isPlausibleQuery(candidate.query))
                assertTrue(QueryMixPolicy.isKeywordQuery(candidate.query))
                assertFalse(candidate.source in EntityQueryGuards.RAW_HEADLINE_SOURCES)
                assertFalse(candidate.query.contains("sqliteonline"))
                assertFalse(candidate.query.contains("sqlite org"))
                assertFalse(candidate.query.contains("apnews"))
                assertFalse(candidate.query.contains("github"))
                assertFalse(candidate.query.contains("show hn"))
                assertFalse(candidate.query.contains("paper title"))
            }
            assertTrue(builder.buildQueries("sqliteonline", random = Random(11)).isEmpty())
            assertTrue(builder.buildQueries("apnews.com", random = Random(11)).isEmpty())
            assertTrue(builder.buildQueries("tt0903747", random = Random(11)).isEmpty())
            assertTrue(builder.buildQueries("1999", random = Random(11)).isEmpty())

            val duneQueries = builder.buildQueries("Dune", category = "Books & Words", random = Random(11))
            assertTrue(duneQueries.isNotEmpty())
            assertTrue(duneQueries.any { it.hopDepth == 2 && it.targetEntityId == duneMessiah })
            duneQueries.forEach { candidate ->
                assertTrue(candidate.query, !candidate.query.contains("deluxe"))
                assertTrue(candidate.query, !candidate.query.contains("edition"))
                assertTrue(candidate.query, !candidate.query.contains("remastered"))
                assertTrue(QueryMixPolicy.isKeywordQuery(candidate.query))
            }
            EntityQueryGuards.apply {
                assertFalse(isQueryableEntity(core.entityById(junkIds[1])!!)) // raw HN source
                assertFalse(isQueryableEntity(core.entityById(junkIds[5])!!)) // apnews.com domain
                assertFalse(isQueryableEntity(core.entityById(junkIds[6])!!)) // bare year
                assertFalse(isQueryableEntity(core.entityById(junkIds[7])!!)) // raw id
                assertFalse(isQueryableEntity(core.entityById(junkIds[8])!!)) // gibberish
                assertFalse(isQueryableEntity(core.entityById(junkIds[9])!!)) // punctuation spam
                assertFalse(isQueryableEntity(core.entityById(junkIds[10])!!)) // > 5 words
            }
        }
    }

    @Test
    fun `all emitted queries pass validators with multi category spread deterministically`() {
        val (core, driver) = open()
        driver.use {
            fun addHubWithSibling(
                seedName: String,
                seedKind: String,
                hubName: String,
                predicate: String,
                siblingName: String,
                siblingKind: String = seedKind,
            ) {
                val seed = core.add(seedName, seedKind, popularity = 0.6, releaseYear = 2020)
                val hub = core.add(hubName, EntityKinds.CREATOR, popularity = 0.4)
                val sibling = core.add(siblingName, siblingKind, popularity = 0.4, releaseYear = 2019)
                core.insertRelation(seed, predicate, hub, 0.9)
                core.insertRelation(sibling, predicate, hub, 0.9)
            }
            addHubWithSibling("Pixel Quest", EntityKinds.GAME, "Pixel Forge", "developer", "Pixel Racer")
            addHubWithSibling("Echo Band", EntityKinds.MUSIC_ARTIST, "Label Nine", "label", "Neon Band")
            addHubWithSibling("Night Case", EntityKinds.TV_SHOW, "Channel One", "network", "Day Case")
            addHubWithSibling("Glass Sea", EntityKinds.BOOK, "Author One", "author", "Glass Storm")
            addHubWithSibling("Metro FC", EntityKinds.TEAM, "Premier Division", "league", "Metro United")

            val topics = listOf(
                EntityGraphQueryBuilder.QueryTopicSeed("Pixel Quest", "Gaming"),
                EntityGraphQueryBuilder.QueryTopicSeed("Echo Band", "Music"),
                EntityGraphQueryBuilder.QueryTopicSeed("Night Case", "Film & TV"),
                EntityGraphQueryBuilder.QueryTopicSeed("Glass Sea", "Books & Words"),
                EntityGraphQueryBuilder.QueryTopicSeed("Metro FC", "Sports & Movement"),
            )

            fun generate(): List<GraphQueryCandidate> = EntityGraphQueryBuilder(core, Random(123))
                .buildQueries(topics, maxQueries = 40, random = Random(456))

            val first = generate()
            val second = generate()
            assertEquals(first, second)
            assertTrue(first.isNotEmpty())

            val seenQueries = HashSet<String>()
            for (candidate in first) {
                assertTrue("duplicate query ${candidate.query}", seenQueries.add(candidate.query))
                assertTrue(candidate.query, QueryMixPolicy.isPlausibleQuery(candidate.query))
                assertTrue(candidate.query, QueryMixPolicy.isKeywordQuery(candidate.query))
                val words = candidate.query.split(' ').filter { it.isNotBlank() }
                assertTrue(candidate.query, words.size in 2..4)
                assertTrue(candidate.query, candidate.hopDepth in 0..2)
                assertTrue(candidate.query, candidate.viaPredicate !in EntityQueryGuards.EXCLUDED_HUB_PREDICATES)
                assertTrue(candidate.query, candidate.source !in EntityQueryGuards.RAW_HEADLINE_SOURCES)
                assertTrue(candidate.query, candidate.kind.isNotBlank())
                assertTrue(candidate.query, candidate.domain.isNotBlank())
                assertTrue(candidate.query, candidate.popularityScore in 0.0..1.0)
            }
            assertTrue("expected multiple domains, got ${first.map { it.domain }.toSet()}",
                first.map { it.domain }.toSet().size >= 4)
            assertTrue("expected multiple matched topics",
                first.map { it.matchedTopic }.toSet().size >= 4)
            assertTrue(first.any { it.hopDepth == 0 })
            assertTrue(first.any { it.hopDepth == 1 })
            assertTrue(first.any { it.hopDepth == 2 })
            // Sibling queries carry viaPredicate provenance and distinct target ids.
            val hop2 = first.filter { it.hopDepth == 2 }
            assertTrue(hop2.isNotEmpty())
            assertTrue(hop2.all { it.viaPredicate.isNotBlank() })
            assertTrue(hop2.all { it.targetEntityId != it.seedEntityId })
            assertEquals(hop2.size, hop2.map { it.targetEntityId to it.query }.distinct().size)
        }
    }
}
