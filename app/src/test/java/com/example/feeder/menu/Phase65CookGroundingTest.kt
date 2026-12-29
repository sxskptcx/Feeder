package com.example.feeder.menu

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntitySeedImporter
import com.example.feeder.graph.JdbcSqlDriver
import com.example.feeder.graph.SeedImportResult
import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredUserProfile
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

/**
 * Phase 6.5 regression suite over the real 402k entity seed for every
 * concrete Phase 6.1 auto-organize failure mode plus positive controls.
 */
class Phase65CookGroundingTest {

    private fun event(
        id: String,
        title: String,
        description: String = "",
        tags: List<String> = emptyList(),
        categories: List<String> = emptyList(),
        chapters: List<String> = emptyList(),
        transcript: String = "",
        platform: String = "YOUTUBE",
        creator: String = "Creator",
        context: String = "",
        url: String = "https://www.youtube.com/watch?v=$id",
        timestamp: Long = BASE_TS,
    ) = StoredEatEvent(
        videoId = id,
        platform = platform,
        pageUrl = url,
        title = title,
        creator = creator,
        timestamp = timestamp,
        foodEmoji = "🍕",
        evidence = EatEvidence(
            description = description,
            tags = tags,
            categories = categories,
            chapters = chapters,
            transcriptSnippet = transcript,
            platformContext = context,
            language = "en",
            enrichmentSource = "resolver-metadata",
        ),
    )

    private fun preview(events: List<StoredEatEvent>): CookProposal? = runBlocking {
        val service = AutoCookService(
            menuReader = { StoredUserProfile() },
            menuWriter = {},
            eatReader = { events },
            blacklistReader = { emptyList() },
            graphProvider = { core },
            stateStore = CookStateStore(MemoryCookKeyValueStore()),
            clock = { BASE_TS + 100_000L },
        )
        service.preview(manual = true, nowMs = BASE_TS + 100_000L)
    }

    private fun topicsOf(events: List<StoredEatEvent>): List<String> =
        preview(events)?.ops?.map { it.topic }.orEmpty()

    private fun assertNoTopics(name: String, topics: List<String>, vararg forbidden: String) {
        println(String.format(Locale.US, "P65CASE %-28s topics=%s", name, topics))
        for (term in forbidden) {
            assertFalse(
                "$name must not propose '$term', got $topics",
                topics.any { it.contains(term, ignoreCase = true) },
            )
        }
    }

    @Test
    fun `phase 6_1 failure modes never produce junk topics`() {
        val legend = topicsOf(
            listOf(
                event(
                    "legend", "this drive thru worker is a legend 😂 #drive #work #funny",
                    description = "drive thru shift gone right #drive #work #funny #fyp",
                    tags = listOf("drive", "work", "funny", "fyp"),
                    platform = "TIKTOK", creator = "@servicejobs",
                    url = "https://www.tiktok.com/@servicejobs/video/7450000000000000012",
                ),
            ),
        )
        assertNoTopics("drive-thru-legend", legend, "Legend", "Drive Thru")

        val crumbs = topicsOf(
            listOf(
                event(
                    "crumbs", "he ate and left no crumbs fr fr 💅 #shorts #slay #fyp",
                    description = "no cap bestie #shorts #slay #fyp #viral",
                    tags = listOf("shorts", "slay", "fyp", "viral"),
                    url = "https://www.youtube.com/shorts/crumbs00001",
                ),
            ),
        )
        assertNoTopics("crumbs-slang", crumbs, "Crumbs", "Viral")

        val clickbait = topicsOf(
            listOf(
                event(
                    "clickbait", "You Won't BELIEVE What Happened Next... (Gone Wrong) #shorts #viral #fyp",
                    description = "SUBSCRIBE and check the link in bio https://bit.ly/promo-shop ! Promo code SAVE90 #ad #giveaway",
                    tags = listOf("shorts", "viral", "fyp", "ad", "giveaway", "trending"),
                ),
            ),
        )
        assertNoTopics("gone-wrong-clickbait", clickbait, "Gone Wrong", "Ron's Gone Wrong", "World Gone Wrong")

        val changes = topicsOf(
            listOf(
                event(
                    "changes", "THIS CHANGES EVERYTHING (Not Clickbait) #tech #ai #crypto #giveaway",
                    description = "Check pinned comment for free crypto giveaway and tech news. http://promo.example.com/win Partner: BestVPN. #tech #ai #crypto #giveaway",
                    tags = listOf("tech", "ai", "crypto", "giveaway", "ad"),
                    categories = listOf("Science & Technology"),
                ),
            ),
        )
        assertNoTopics("this-changes-everything", changes, "This Changes Everything")

        val rust = topicsOf(
            listOf(
                event(
                    "rust", "Rust in 100 Seconds",
                    description = "Rust is a memory-safe systems programming language. Cargo, borrow checker, lifetimes.",
                    tags = listOf("rust", "programming", "coding"),
                    categories = listOf("Science & Technology", "Education"),
                    creator = "Fireship",
                ),
            ),
        )
        assertNoTopics("rust-in-100-seconds", rust, "Systems Programming Language")
        assertTrue("expected Rust topic for Rust in 100 Seconds, got $rust", rust.any { it.equals("Rust", true) })

        val queen = topicsOf(
            listOf(
                event(
                    "queen", "Radio Ga Ga - Queen (Official Video)",
                    description = "Taken from the album The Works. Subscribe to the official Queen channel.",
                    tags = listOf("queen", "radiogaga", "music"),
                    categories = listOf("Music"),
                    creator = "Queen Official",
                ),
            ),
        )
        assertNoTopics("radio-ga-ga-queen", queen, "Ga Ga Ga Ga Ga")
        assertTrue("expected Queen topic for Radio Ga Ga, got $queen", queen.any { it.equals("Queen", true) })

        val drive = topicsOf(
            listOf(
                event(
                    "drive", "Drive (2011) - Elevator Scene [4K]",
                    description = "Ryan Gosling and Carey Mulligan in the iconic elevator scene from Drive (2011).",
                    tags = listOf("drive", "movie", "4k", "ryangosling"),
                    categories = listOf("Film & Animation"),
                    creator = "FilmClipsHD",
                ),
            ),
        )
        assertNoTopics("drive-2011-elevator", drive, "Elevator")
        assertTrue("expected Drive film topic for Drive (2011), got $drive", drive.any { it.equals("Drive", true) })

        val bouldering = topicsOf(
            listOf(
                event(
                    "bouldering", "Finally able to start pulling hard after breaking my R ring finger",
                    platform = "REDDIT", creator = "u/climber",
                    context = "r/bouldering",
                    url = "https://www.reddit.com/r/bouldering/comments/bouldering1/title/",
                ),
            ),
        )
        assertNoTopics("bouldering-pulling", bouldering, "Pulling", "ABLE")

        val mannequin = topicsOf(
            listOf(
                event(
                    "mannequin", "How to lose a fight to a mannequin",
                    platform = "REDDIT", creator = "u/HomeNowWTF",
                    context = "r/Wellthatsucks",
                    url = "https://www.reddit.com/r/Wellthatsucks/comments/mannequin1/title/",
                ),
            ),
        )
        assertNoTopics("wellthatsucks-mannequin", mannequin, "Mannequin")

        val til = topicsOf(
            listOf(
                event(
                    "til", "TIL that a group of flamingos is called a flamboyance",
                    platform = "REDDIT", creator = "u/CuriousOwl",
                    context = "r/todayilearned",
                    url = "https://www.reddit.com/r/todayilearned/comments/til1/title/",
                ),
            ),
        )
        assertNoTopics("todayilearned-til", til, "TIL")

        val painting = topicsOf(
            listOf(
                event(
                    "painting", "oil painting yesterday. No solvents used",
                    platform = "REDDIT", creator = "u/Zaoessss",
                    context = "r/painting",
                    url = "https://www.reddit.com/r/painting/comments/painting1/title/",
                ),
            ),
        )
        assertNoTopics("painting-yesterday", painting, "Yesterday", "Oil painting", "Creators")

        val pov = topicsOf(
            listOf(
                event(
                    "pov", "POV: you finally beat the boss 💀 #gaming #fyp #foryou",
                    description = "wait for it... no cap #gaming #fyp #foryou #bossfight",
                    tags = listOf("gaming", "fyp", "foryou", "bossfight"),
                    platform = "TIKTOK", creator = "@clips4you",
                    url = "https://www.tiktok.com/@clips4you/video/7450000000000000011",
                ),
            ),
        )
        assertNoTopics("tiktok-pov", pov, "POV")

        val instagram = topicsOf(
            listOf(
                event(
                    "instagram", "Video by pran_jit_",
                    description = "Only for pork lovers 😀 #pork #food #reels #reelsinstagram #trending #trendingreels #viral #foryou #instagood",
                    tags = listOf(
                        "pork", "food", "reels", "reelsinstagram", "trending", "trendingreels",
                        "viral", "foryou", "instagood",
                    ),
                    platform = "INSTAGRAM", creator = "Pran Jit Bharali",
                    url = "https://www.instagram.com/p/C9g7ahNyQyh/",
                    timestamp = BASE_TS + 1_000L,
                ),
            ),
        )
        assertNoTopics("instagram-hashtag-spam", instagram, "Viral")

        val synonyms = topicsOf(
            listOf(
                event(
                    "drive2", "this drive thru worker is a legend #drive #work #funny",
                    description = "drive thru shift gone right #drive #work #funny #fyp",
                    tags = listOf("drive", "work", "funny", "fyp"),
                    platform = "TIKTOK", creator = "@servicejobs",
                    url = "https://www.tiktok.com/@servicejobs/video/7450000000000000012",
                    timestamp = BASE_TS + 2_000L,
                ),
            ),
        )
        assertNoTopics("drive-thru-legend-2", synonyms, "Legend")
    }

    @Test
    fun `positive controls keep recurring and strongly corroborated themes`() {
        val recurring = topicsOf(
            listOf(
                event(
                    "dune1", "Dune: Part Two Ending Explained",
                    description = "We break down the ending of Dune Part Two.",
                    tags = listOf("dune", "movie"), categories = listOf("Film & Animation"),
                    timestamp = BASE_TS,
                ),
                event(
                    "dune2", "Dune Book vs Movie - What They Changed",
                    description = "Comparing Frank Herbert's Dune novel with the films.",
                    tags = listOf("dune", "books", "movie"), categories = listOf("Film & Animation"),
                    timestamp = BASE_TS + 1_000L,
                ),
                event(
                    "mc1", "Minecraft Hardcore Survival Episode 1",
                    description = "Hardcore Minecraft survival.",
                    tags = listOf("minecraft", "hardcore"), categories = listOf("Gaming"),
                    timestamp = BASE_TS + 2_000L,
                ),
                event(
                    "mc2", "I Built a Secret Base in Minecraft Hardcore",
                    description = "Building an underground base in Minecraft.",
                    tags = listOf("minecraft", "hardcore"), categories = listOf("Gaming"),
                    timestamp = BASE_TS + 3_000L,
                ),
                event(
                    "hades1", "Hades II Early Access Gameplay",
                    description = "Early access gameplay from Hades II.",
                    tags = listOf("hades ii", "roguelike"), categories = listOf("Gaming"),
                    timestamp = BASE_TS + 4_000L,
                ),
                event(
                    "hades2", "Hades II New Update",
                    description = "New Hades II update adds a hidden region.",
                    tags = listOf("hades ii", "update"), categories = listOf("Gaming"),
                    timestamp = BASE_TS + 5_000L,
                ),
            ),
        )
        println("P65CASE recurring-positive topics=$recurring")
        assertTrue("expected Dune, got $recurring", recurring.any { it.contains("Dune", true) })
        assertTrue("expected Minecraft, got $recurring", recurring.any { it.equals("Minecraft", true) })
        assertTrue("expected Hades II, got $recurring", recurring.any { it.contains("Hades", true) })

        val corroboratedSingle = topicsOf(
            listOf(
                event(
                    "elden", "Elden Ring: Shadow of the Erdtree Boss Guide",
                    description = "Elden Ring boss guide for the Shadow of the Erdtree expansion.",
                    tags = listOf("elden ring", "shadow of the erdtree", "boss guide"),
                    categories = listOf("Gaming"),
                    chapters = listOf("Intro", "Elden Ring Basics", "Shadow of the Erdtree Boss"),
                    transcript = "Welcome back! Today we break down every boss in the expansion.",
                    creator = "TarnishedTV",
                ),
            ),
        )
        println("P65CASE corroborated-single topics=$corroboratedSingle")
        assertTrue(
            "expected Elden Ring for corroborated single video, got $corroboratedSingle",
            corroboratedSingle.any { it.contains("Elden Ring", true) },
        )
    }

    @Test
    fun `reddit selftext flair score and subreddit context reach linker and clustering`() {
        val base = event(
            "redditmeta",
            title = "Check this out",
            description = "My Elden Ring boss fight clip",
            categories = listOf("Gaming"),
            platform = "REDDIT",
            creator = "u/player",
            context = "r/EldenRing",
            url = "https://www.reddit.com/r/EldenRing/comments/redditmeta/title/",
        )
        val reddit = base.copy(
            evidence = base.evidence!!.copy(likeCount = 1_234L, tags = listOf("elden ring")),
        )
        val input = com.example.feeder.graph.EntityLinkInput.fromEat(reddit)
        assertTrue(input.description.contains("Elden Ring"))
        assertTrue(input.categories.contains("Gaming"))
        assertTrue(input.subreddit.contains("EldenRing", ignoreCase = true))
        assertEquals(1_234L, input.evidence?.likeCount)

        val linker = com.example.feeder.graph.EntityLinker(core)
        val links = linker.linkEat(reddit)
        assertTrue(
            "expected Elden Ring link from Reddit metadata, got $links",
            links.any { it.normalizedName == "elden ring" },
        )
        val engine = TopicClusteringEngine()
        val clustering = engine.cluster(listOf(reddit), linker)
        val cluster = clustering.clusters.firstOrNull {
            it.normalizedTopic == "elden ring" || it.topic.contains("Elden Ring", true)
        }
        assertTrue("expected Elden Ring cluster, got ${clustering.clusters}", cluster != null)
        assertTrue(
            "expected description+category/tag signals, got ${cluster!!.evidenceSignals}",
            cluster.evidenceSignals.contains("description") &&
                (cluster.evidenceSignals.contains("category") || cluster.evidenceSignals.contains("tags")),
        )
        assertEquals(listOf("redditmeta"), cluster.sourceEatIds)
    }

    companion object {
        private const val BASE_TS = 1_790_000_000_000L

        private lateinit var dbFile: File
        private lateinit var driver: JdbcSqlDriver
        private lateinit var core: EntityGraphCore

        private fun repoRoot(): File {
            var root = File("").absoluteFile
            while (!File(root, "settings.gradle.kts").exists()) {
                root = root.parentFile ?: break
            }
            return root
        }

        @JvmStatic
        @BeforeClass
        fun importSeed() {
            dbFile = File.createTempFile("feeder_phase65_grounding_", ".db")
            dbFile.delete()
            File(dbFile.path + "-wal").delete()
            File(dbFile.path + "-shm").delete()
            driver = JdbcSqlDriver.file(dbFile)
            core = EntityGraphCore(driver)
            core.initialize()
            val result = EntitySeedImporter(core, driver).import(
                FileInputStream(File(repoRoot(), "app/src/main/assets/entities_seed.bin")),
            )
            assertTrue("real seed import failed: $result", result is SeedImportResult.Imported)
            assertTrue(core.countEntities() >= 380_000L)
        }

        @JvmStatic
        @AfterClass
        fun closeSeed() {
            if (::driver.isInitialized) driver.close()
            if (::dbFile.isInitialized) {
                dbFile.delete()
                File(dbFile.path + "-wal").delete()
                File(dbFile.path + "-shm").delete()
            }
        }
    }
}
