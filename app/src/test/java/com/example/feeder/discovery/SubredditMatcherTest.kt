package com.example.feeder.discovery

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubredditMatcherTest {

    private val entries = listOf(
        SubredditEntry("Minecraft", "Gaming", "gaming minecraft builds survival speedrun"),
        SubredditEntry("MinecraftBuilds", "Gaming", "minecraft builds architecture"),
        SubredditEntry("MinecraftMemes", "Comedy", "minecraft memes funny"),
        SubredditEntry("feedthebeast", "Gaming", "minecraft mods modded"),
        SubredditEntry("formula1", "Formula 1", "formula1 f1 motorsport racing grand prix"),
        SubredditEntry("F1", "Formula 1", "f1 formula1 racing"),
        SubredditEntry("chess", "Gaming", "chess openings tactics puzzles"),
        SubredditEntry("chessbeginners", "Gaming", "chess beginner help"),
        SubredditEntry("chesspuzzles", "Gaming", "chess puzzles tactics"),
        SubredditEntry("cooking", "Food", "food recipes kitchen"),
        SubredditEntry("gaming", "Gaming", "games discussion"),
        SubredditEntry("motorsport", "Cars", "racing formula f1 grand prix"),
        SubredditEntry("cars", "Cars", "cars automotive enthusiasts", subscribers = 7_313_726),
        SubredditEntry("carseveryday", "Cars", "cars everyday", subscribers = 5_000_000),
        SubredditEntry("carsdaily", "Cars", "cars daily", subscribers = 2_000),
        SubredditEntry("Slovakia", "General", "slovakia slovaks", subscribers = 269_625),
        SubredditEntry("SlovakiaClones", "General", "slovakia clones", subscribers = 2_000),
        SubredditEntry("Games", "Gaming", "games gaming", subscribers = 3_370_010),
        SubredditEntry("gonewild", "NSFW", "gonewild adult", subscribers = 4_964_405, over18 = true),
        SubredditEntry("gonewildclones", "NSFW", "gonewild adult", subscribers = 2_000, over18 = true),
    )

    @Test
    fun `exact normalized names and aliases match with top score`() = runBlocking {
        val minecraft = SubredditMatcher.match(
            entries,
            SubredditMenuTarget("Minecraft"),
            limit = 4,
        )
        assertEquals("Minecraft", minecraft.first().entry.name)
        assertEquals(1.0, minecraft.first().score, 0.001)

        val f1 = SubredditMatcher.match(
            entries,
            SubredditMenuTarget("Formula 1"),
            limit = 4,
        )
        assertEquals("formula1", f1.first().entry.name.lowercase())
        assertTrue(f1.any { it.entry.name.equals("F1", ignoreCase = true) })

        val alias = SubredditMatcher.match(
            entries,
            SubredditMenuTarget("F1"),
            limit = 2,
        )
        assertTrue(alias.any { it.entry.name == "formula1" })
    }

    @Test
    fun `lexical token overlap works while irrelevant topics are skipped`() = runBlocking {
        val chess = SubredditMatcher.match(
            entries,
            SubredditMenuTarget("Chess tactics"),
            limit = 4,
        )
        assertTrue(chess.isNotEmpty())
        assertEquals("chess", chess.first().entry.name)
        assertTrue(chess.any { it.entry.name == "chesspuzzles" })

        val unrelated = SubredditMatcher.match(
            entries,
            SubredditMenuTarget("Quantum Crocheting"),
            limit = 4,
        )
        assertTrue("strict threshold must skip random spam", unrelated.isEmpty())
    }

    @Test
    fun `multi item menu splits unique subreddits fairly across all items`() = runBlocking {
        val groups = SubredditMatcher.matchMenu(
            entries,
            listOf(
                SubredditMenuTarget("Minecraft", subcategory = "Minecraft"),
                SubredditMenuTarget("Formula 1", subcategory = "Formula 1"),
                SubredditMenuTarget("Chess", subcategory = "Chess"),
            ),
            perItem = 2,
        )
        assertEquals(3, groups.size)
        assertTrue(groups.all { it.matches.isNotEmpty() })
        assertTrue(groups.all { it.matches.size <= 2 })
        val names = groups.flatMap { group -> group.matches.map { it.entry.name.lowercase() } }
        assertEquals(names.size, names.distinct().size)
        assertTrue(groups[0].matches.any { it.entry.name == "Minecraft" })
        assertTrue(groups[1].matches.any { it.entry.name.equals("formula1", ignoreCase = true) })
        assertTrue(groups[2].matches.any { it.entry.name == "chess" })
    }

    @Test
    fun `asset parser skips malformed rows and dedupes names`() {
        val parsed = SubredditIndex.parse(
            """
            Minecraft	Gaming	gaming minecraft	9000000	0
            minecraft	Duplicate	dup	1	0
            # comment

            badrow
            Chess	Gaming	chess tactics	2500000	0
            gonewild	NSFW	gonewild adult	4960000	1
            """.trimIndent(),
        )
        assertEquals(listOf("Minecraft", "Chess", "gonewild"), parsed.map { it.name })
        assertEquals("Gaming", parsed.first().category)
        assertEquals("gaming minecraft", parsed.first().keywords)
        assertEquals(9_000_000L, parsed.first().subscribers)
        assertFalse(parsed.first().over18)
        assertTrue(parsed.last().over18)
    }

    @Test
    fun `fast inverted index resolves cars slovakia games nsfw and subscriber tie-breaks`() = runBlocking {
        val index = FastSubredditIndex(entries)
        assertEquals("cars", entries[index.indexOfExact("cars")!!].name)
        assertEquals("Slovakia", entries[index.indexOfExact("slovakia")!!].name)
        assertEquals("Games", entries[index.indexOfExact("games")!!].name)

        val cars = SubredditMatcher.match(entries, SubredditMenuTarget("cars"), limit = 1)
        assertEquals("cars", cars.first().entry.name)
        // Larger canonical sub beats a same-lexical small clone via log10(subs).
        assertTrue(cars.first().score > 1.0)

        val slovakia = SubredditMatcher.match(entries, SubredditMenuTarget("slovakia"), limit = 1)
        assertEquals("Slovakia", slovakia.first().entry.name)
        val games = SubredditMatcher.match(entries, SubredditMenuTarget("games"), limit = 1)
        assertEquals("Games", games.first().entry.name)
        val nsfw = SubredditMatcher.match(entries, SubredditMenuTarget("gonewild"), limit = 1)
        assertEquals("gonewild", nsfw.first().entry.name)
        assertTrue(nsfw.first().entry.over18)

        val cloneFight = SubredditMatcher.match(entries, SubredditMenuTarget("carseveryday"), limit = 1)
        assertEquals("carseveryday", cloneFight.first().entry.name)
    }

    @Test
    fun `subscriber dominance in high-confidence tier prefers larger suffix or alias communities`() = runBlocking {
        val fortnite = SubredditMatcher.match(
            listOf(
                SubredditEntry("FORTnITE", "Gaming", "fortnite", 675_751),
                SubredditEntry("FortNiteBR", "Gaming", "fortnitebr", 5_552_904),
                SubredditEntry("FortniteLeaks", "Gaming", "fortnite leaks", 464_112),
            ),
            SubredditMenuTarget("Fortnite"),
            limit = 3,
        )
        assertEquals("FortNiteBR", fortnite.first().entry.name)
        assertEquals(
            0.86 + SubredditMatcher.subscriberBoost(fortnite.first().entry) +
                SubredditMatcher.DOMINANCE_BONUS,
            fortnite.first().score,
            0.0001,
        )

        val apex = SubredditMatcher.match(
            listOf(
                SubredditEntry("apex", "General", "apex", 11_723),
                SubredditEntry("apexlegends", "Gaming", "apex legends", 3_007_685),
            ),
            SubredditMenuTarget("Apex"),
            limit = 2,
        )
        assertEquals("apexlegends", apex.first().entry.name)

        val counterStrike = SubredditMatcher.match(
            listOf(
                SubredditEntry("counterstrike", "General", "counter strike", 176_497),
                SubredditEntry("GlobalOffensive", "Gaming", "counter strike", 2_736_189),
            ),
            SubredditMenuTarget("Counter-Strike"),
            limit = 2,
        )
        assertEquals("GlobalOffensive", counterStrike.first().entry.name)
        assertEquals(0.95, SubredditMatcher.lexicalScore(SubredditMenuTarget("Counter-Strike"), counterStrike.first().entry), 0.0001)
    }

    @Test
    fun `dominance requires five times subscribers and high confidence lexical tier`() {
        assertEquals(0.0, SubredditMatcher.dominanceBonus(0.86, 499_999, 100_000), 0.0)
        assertEquals(
            SubredditMatcher.DOMINANCE_BONUS,
            SubredditMatcher.dominanceBonus(0.86, 500_000, 100_000),
            0.0,
        )
        assertEquals(0.0, SubredditMatcher.dominanceBonus(0.84, 10_000_000, 100_000), 0.0)
        assertEquals(0.0, SubredditMatcher.dominanceBonus(1.0, 10_000_000, 100_000), 0.0)
        assertEquals(0.0, SubredditMatcher.dominanceBonus(0.86, 0, 100_000), 0.0)
        assertEquals(0.0, SubredditMatcher.dominanceBonus(0.86, 10_000_000, 0), 0.0)
    }

    @Test
    fun `dominant exact communities stay safe for minecraft dune rust and league of legends`() = runBlocking {
        val safetyEntries = listOf(
            SubredditEntry("Minecraft", "Gaming", "minecraft", 8_297_968),
            SubredditEntry("MinecraftMemes", "Gaming", "minecraft memes", 3_353_278),
            SubredditEntry("dune", "Movies & TV", "dune", 607_346),
            SubredditEntry("dunedin", "Travel", "dunedin", 33_917),
            SubredditEntry("rust", "Programming", "rust language", 333_805),
            SubredditEntry("playrust", "Gaming", "rust game", 679_597),
            SubredditEntry("leagueoflegends", "Gaming", "league of legends", 7_974_324),
            SubredditEntry("PremierLeague", "General", "premier league", 49_393_349),
        )
        assertEquals(
            "Minecraft",
            SubredditMatcher.match(safetyEntries, SubredditMenuTarget("Minecraft"), limit = 2).first().entry.name,
        )
        assertEquals(
            "dune",
            SubredditMatcher.match(safetyEntries, SubredditMenuTarget("Dune"), limit = 2).first().entry.name,
        )
        assertEquals(
            "rust",
            SubredditMatcher.match(safetyEntries, SubredditMenuTarget("Rust"), limit = 2).first().entry.name,
        )
        val league = SubredditMatcher.match(safetyEntries, SubredditMenuTarget("League of Legends"), limit = 2)
        assertEquals("leagueoflegends", league.first().entry.name)
        // Partial-token-only PremierLeague stays below despite its 49M subscribers.
        assertEquals(0.675, SubredditMatcher.lexicalScore(SubredditMenuTarget("League of Legends"), safetyEntries.last()), 0.001)
        assertEquals(0.0, SubredditMatcher.dominanceBonus(0.675, 49_393_349, 7_974_324), 0.0)
        assertTrue(league.none { it.entry.name == "PremierLeague" && it.score >= league.first().score })
    }

    @Test
    fun `two letter exact name and alias matching work without partial token noise`() = runBlocking {
        val goEntries = listOf(
            SubredditEntry("Google", "Tech", "search", 20_000_000),
            SubredditEntry("Golang", "Programming", "go programming language", 295_891),
            SubredditEntry("gogame", "Gaming", "go board game", 4_280),
            SubredditEntry("Go", "Programming", "go language", 1_000),
        )
        assertEquals(1.0, SubredditMatcher.lexicalScore(SubredditMenuTarget("Go"), goEntries.last()), 0.0001)
        assertEquals(0.95, SubredditMatcher.lexicalScore(SubredditMenuTarget("Go"), goEntries[1]), 0.0001)
        assertEquals(0.0, SubredditMatcher.lexicalScore(SubredditMenuTarget("Go"), goEntries[0]), 0.0001)

        val results = SubredditMatcher.match(goEntries, SubredditMenuTarget("Go"), limit = 4)
        assertTrue(results.any { it.entry.name == "Golang" })
        assertTrue(results.any { it.entry.name == "gogame" })
        assertTrue(results.any { it.entry.name == "Go" })
        assertFalse(results.any { it.entry.name == "Google" })

        val noiseEntries = listOf(
            SubredditEntry("Tomorrow", "General", "tomorrow", 100_000),
            SubredditEntry("Inside", "General", "inside", 100_000),
            SubredditEntry("Office", "General", "office", 100_000),
        )
        for (target in listOf("Go to Mars", "Life in Rome", "History of Art")) {
            for (entry in noiseEntries) {
                assertEquals(
                    "short stopword tokens must not match $entry",
                    0.0,
                    SubredditMatcher.lexicalScore(SubredditMenuTarget(target), entry),
                    0.0001,
                )
            }
        }
        assertTrue(SubredditMatcher.match(noiseEntries, SubredditMenuTarget("Go to Mars"), limit = 4).isEmpty())
    }

    @Test
    fun `nsfw entries are filtered out when allowNsfw is false`() = runBlocking {
        val withNsfw = entries + listOf(
            SubredditEntry("MinecraftNSFW", "NSFW", "minecraft nsfw", 500_000, over18 = true),
        )
        val blockedExact = SubredditMatcher.match(
            withNsfw,
            SubredditMenuTarget("gonewild"),
            limit = 4,
            allowNsfw = false,
        )
        assertTrue(blockedExact.isEmpty())
        val sfwOnly = SubredditMatcher.match(
            withNsfw,
            SubredditMenuTarget("Minecraft"),
            limit = 4,
            allowNsfw = false,
        )
        assertTrue(sfwOnly.isNotEmpty())
        assertTrue(sfwOnly.none { it.entry.over18 })
        assertTrue(sfwOnly.none { it.entry.name == "MinecraftNSFW" })
    }

    @Test
    fun `benchmark lookup on large synthetic index stays under 10ms after load`() = runBlocking {
        val synthetic = ArrayList<SubredditEntry>(20000)
        for (i in 0 until 20000) {
            synthetic += SubredditEntry(
                name = "topic${i}community",
                category = "General",
                keywords = "topic${i} community discussion",
                subscribers = (i + 1).toLong() * 100L,
            )
        }
        synthetic += SubredditEntry("cars", "Cars", "cars automotive", subscribers = 7_000_000)
        synthetic += SubredditEntry("Slovakia", "General", "slovakia", subscribers = 260_000)
        synthetic += SubredditEntry("Games", "Gaming", "games gaming", subscribers = 3_300_000)
        SubredditIndex.replaceForTest(synthetic)
        // Warm up once, then measure exact/fast lookup (index already built).
        assertEquals("cars", SubredditMatcher.match(synthetic, SubredditMenuTarget("cars"), limit = 1).first().entry.name)
        val started = System.nanoTime()
        repeat(20) {
            assertEquals("cars", SubredditMatcher.match(synthetic, SubredditMenuTarget("cars"), limit = 1).first().entry.name)
            assertEquals("Slovakia", SubredditMatcher.match(synthetic, SubredditMenuTarget("slovakia"), limit = 1).first().entry.name)
            assertEquals("Games", SubredditMatcher.match(synthetic, SubredditMenuTarget("games"), limit = 1).first().entry.name)
        }
        val avgMs = (System.nanoTime() - started) / 1_000_000.0 / 60.0
        assertTrue("avg lookup ${avgMs}ms must stay <10ms", avgMs < 10.0)
    }
}
