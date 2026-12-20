package com.example.feeder.discovery

import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class DiscoveryQueryPolicyTest {

    // ------------------------------------------------------------------
    // Builders
    // ------------------------------------------------------------------

    private fun menuItem(topic: String, weight: Double = 1.0, id: String = topic) =
        StoredMenuItem(id = id, topic = topic, weight = weight)

    private fun profile(vararg items: StoredMenuItem) =
        StoredUserProfile(menuItems = items.toList())

    private fun eat(
        title: String,
        platform: String = "YOUTUBE",
        context: String = "",
        timestamp: Long = 1L,
    ) = StoredEatEvent(
        videoId = "id$timestamp",
        platform = platform,
        pageUrl = "https://example.com/$timestamp",
        title = title,
        creator = "creator",
        timestamp = timestamp,
        foodEmoji = "🍕",
        evidence = if (context.isBlank()) null else EatEvidence(platformContext = context),
    )

    private fun taste(
        profile: StoredUserProfile = StoredUserProfile(),
        blacklist: List<String> = emptyList(),
        eats: List<StoredEatEvent> = emptyList(),
        aiQueries: List<String> = emptyList(),
    ) = DiscoveryTaste.from(profile, blacklist, eats, aiQueries)

    // ------------------------------------------------------------------
    // First-run fallback
    // ------------------------------------------------------------------

    @Test
    fun `AI exploration queries become deduped seeds`() {
        val t = taste(
            aiQueries = listOf("deep sea gigantism", "  ", "Deep Sea Gigantism", "medieval cooking"),
        )
        assertEquals(
            listOf("deep sea gigantism", "medieval cooking"),
            t.seeds.map { it.text }.sorted(),
        )
        assertTrue(t.seeds.all { it.weight > 0.0 })
    }

    @Test
    fun `off-language AI seeds are dropped but unknown proper nouns pass`() {
        val t = taste(
            aiQueries = listOf(
                "The best minecraft castle tutorial you will ever see",
                "Nejlepší momenty z této sezóny",
                "Minecraft",
            ),
        )
        val filtered = DiscoveryTaste.from(
            StoredUserProfile(),
            aiQueries = listOf(
                "The best minecraft castle tutorial you will ever see",
                "Nejlepší momenty z této sezóny",
                "Minecraft",
            ),
            allowedLanguages = listOf("cs"),
        )
        assertEquals(3, t.seeds.size)
        assertEquals(
            listOf("Minecraft", "Nejlepší momenty z této sezóny").sorted(),
            filtered.seeds.map { it.text }.sorted(),
        )
    }

    @Test
    fun `off-language menu and eaten-title seeds are dropped without starving`() {
        val filtered = DiscoveryTaste.from(
            profile = profile(
                menuItem("Minecraft"),
                menuItem("The best minecraft castle tutorial you will ever see"),
            ),
            eats = listOf(
                eat("Nejlepší momenty z této sezóny", timestamp = 5),
                eat("Rain World", timestamp = 4),
            ),
            allowedLanguages = listOf("cs"),
        )
        assertEquals(
            listOf("Minecraft", "Rain World", "Nejlepší momenty z této sezóny").sorted(),
            filtered.seeds.map { it.text }.sorted(),
        )
    }

    @Test
    fun `empty taste returns a full random batch for every platform`() {
        val random = Random(7)
        val batches = listOf(
            DiscoveryQueryPolicy.youtubeQueries(DiscoveryTaste.EMPTY, 3, random),
            DiscoveryQueryPolicy.redditCommunities(DiscoveryTaste.EMPTY, 4, random),
            DiscoveryQueryPolicy.instagramTags(DiscoveryTaste.EMPTY, 2, random),
            DiscoveryQueryPolicy.tiktokCreators(DiscoveryTaste.EMPTY, 2, random),
        )
        assertEquals(listOf(3, 4, 2, 2), batches.map { it.size })
        for (batch in batches) {
            assertTrue(batch.all { it.isNotBlank() })
            assertEquals(batch.size, batch.distinctBy { it.lowercase() }.size)
        }
    }

    @Test
    fun `non-positive count returns no hints`() {
        for (search in 0 downTo -5) {
            assertTrue(DiscoveryQueryPolicy.youtubeQueries(DiscoveryTaste.EMPTY, search).isEmpty())
            assertTrue(DiscoveryQueryPolicy.redditCommunities(DiscoveryTaste.EMPTY, search).isEmpty())
        }
    }

    @Test
    fun `every platform fills its batch for many random seeds`() {
        val seeded = taste(
            profile = profile(menuItem("rain world speedrun")),
            eats = listOf(eat("Rain World part 12", "REDDIT", "r/rainworld", 3)),
        )
        for (source in listOf(DiscoveryTaste.EMPTY, seeded)) {
            for (seed in 0 until 50) {
                val random = Random(seed)
                assertEquals(3, DiscoveryQueryPolicy.youtubeQueries(source, 3, random).size)
                assertEquals(4, DiscoveryQueryPolicy.redditCommunities(source, 4, random).size)
                assertEquals(2, DiscoveryQueryPolicy.instagramTags(source, 2, random).size)
                assertEquals(2, DiscoveryQueryPolicy.tiktokCreators(source, 2, random).size)
            }
        }
    }

    // ------------------------------------------------------------------
    // Preference-aware hints
    // ------------------------------------------------------------------

    @Test
    fun `menu topic becomes a YouTube query`() {
        val queries = DiscoveryQueryPolicy.youtubeQueries(
            taste(profile(menuItem("rain world speedrun"))),
            3,
            Random(1),
        )
        assertTrue(queries.contains("rain world speedrun"))
    }

    @Test
    fun `one seed is never duplicated inside a batch`() {
        val queries = DiscoveryQueryPolicy.youtubeQueries(
            taste(profile(menuItem("rain world speedrun"))),
            3,
            Random(1),
        )
        assertEquals(3, queries.size)
        assertEquals(1, queries.count { it == "rain world speedrun" })
    }

    @Test
    fun `higher weight seed wins the draw more often`() {
        val items = listOf(
            menuItem("alpha topic", 1.0),
            menuItem("beta topic", 0.5),
            menuItem("gamma topic", 0.25),
            menuItem("delta topic", 0.1),
            menuItem("epsilon topic", 0.05),
        )
        val source = taste(profile(*items.toTypedArray()))
        var alpha = 0
        var epsilon = 0
        for (seed in 0 until 200) {
            val queries = DiscoveryQueryPolicy.youtubeQueries(source, 3, Random(seed))
            if (queries.contains("alpha topic")) alpha++
            if (queries.contains("epsilon topic")) epsilon++
        }
        assertTrue("alpha=$alpha epsilon=$epsilon", alpha > epsilon)
    }

    @Test
    fun `single hint prefers the profile over exploration`() {
        val hint = DiscoveryQueryPolicy.youtubeQueries(
            taste(profile(menuItem("rain world"))),
            1,
            Random(3),
        )
        assertEquals(listOf("rain world"), hint)
    }

    @Test
    fun `duplicate topics are folded case-insensitively`() {
        val source = taste(profile(menuItem("Rain World"), menuItem("rain world", id = "other")))
        assertEquals(1, source.seeds.count { it.text.equals("rain world", ignoreCase = true) })
    }

    @Test
    fun `blank topics and blacklist entries produce no seeds`() {
        val source = taste(
            profile = profile(menuItem("   ")),
            blacklist = listOf("", "   "),
        )
        assertTrue(source.seeds.isEmpty())
    }

    @Test
    fun `eat titles are seeds, newest first and bounded`() {
        val eats = (0 until 30).map { eat("eat title $it", timestamp = it.toLong()) }
        val source = taste(eats = eats)
        assertTrue(source.seeds.any { it.text == "eat title 29" })
        assertFalse(source.seeds.any { it.text == "eat title 0" })
        assertTrue(source.seeds.size <= DiscoveryTaste.MAX_SEEDS)
    }

    @Test
    fun `taste seeds are capped`() {
        val items = (0 until 500).map { menuItem("topic $it") }
        val source = taste(profile = profile(*items.toTypedArray()))
        assertEquals(DiscoveryTaste.MAX_SEEDS, source.seeds.size)
    }

    @Test
    fun `menu AI and eats are the only taste seed sources`() {
        val source = taste(
            profile = profile(menuItem("rain world speedrun", 0.8)),
            aiQueries = listOf("deep sea gigantism"),
            eats = listOf(eat("Rain World part 12", timestamp = 1)),
        )
        val texts = source.seeds.map { it.text }
        assertEquals(
            setOf("rain world speedrun", "deep sea gigantism", "Rain World part 12"),
            texts.toSet(),
        )
    }

    // ------------------------------------------------------------------
    // User-owned blacklist
    // ------------------------------------------------------------------

    @Test
    fun `blacklisted label is excluded from menu and AI seeds`() {
        val source = taste(
            profile = profile(menuItem("Rain World")),
            blacklist = listOf("rain world"),
            aiQueries = listOf("rain world speedrun", "space documentary"),
        )
        assertFalse(source.seeds.any { it.text.contains("Rain World", ignoreCase = true) })
        assertTrue(source.seeds.any { it.text == "space documentary" })
    }

    @Test
    fun `blacklisted label also removes matching eat titles`() {
        val source = taste(
            blacklist = listOf("rain world"),
            eats = listOf(
                eat("Rain World speedrun", timestamp = 2),
                eat("space documentary", timestamp = 1),
            ),
        )
        assertFalse(source.seeds.any { it.text.contains("Rain World", ignoreCase = true) })
        assertTrue(source.seeds.any { it.text == "space documentary" })
    }

    // ------------------------------------------------------------------
    // Platform identity mapping
    // ------------------------------------------------------------------

    @Test
    fun `evidence context becomes platform hints`() {
        val source = taste(
            eats = listOf(
                eat("a", "REDDIT", "r/rainworld", 1),
                eat("b", "REDDIT", "r/rainworld", 2),
                eat("c", "X", "@NASA", 3),
                eat("d", "TIKTOK", "@natgeo", 4),
            ),
        )
        assertEquals(listOf("rainworld"), source.subreddits)
        assertEquals(listOf("NASA"), source.accounts)
        assertEquals(listOf("natgeo"), source.creators)
    }

    @Test
    fun `handle dedupe is case-insensitive`() {
        val source = taste(
            eats = listOf(eat("a", "X", "@NASA", 1), eat("b", "X", "@nasa", 2)),
        )
        assertEquals(1, source.accounts.size)
        assertTrue(source.accounts.single().equals("NASA", ignoreCase = true))
    }

    @Test
    fun `malformed evidence contexts are ignored`() {
        val source = taste(
            eats = listOf(
                eat("a", "REDDIT", "r/", 1),
                eat("b", "REDDIT", "https://x.com/foo", 2),
                eat("c", "REDDIT", "r/bad/name", 3),
                eat("d", "X", "@", 4),
                eat("e", "X", "@bad handle", 5),
                eat("f", "TIKTOK", "r/foo", 6),
                eat("g", "TIKTOK", "a".repeat(40), 7),
            ),
        )
        assertTrue(source.subreddits.isEmpty())
        assertTrue(source.accounts.isEmpty())
        assertTrue(source.creators.isEmpty())
    }

    @Test
    fun `platform hints never leak across platforms`() {
        val source = taste(
            eats = listOf(
                eat("a", "REDDIT", "r/rainworld", 1),
                eat("b", "X", "@NASA", 2),
            ),
        )
        assertFalse(source.accounts.contains("rainworld"))
        assertFalse(source.subreddits.contains("NASA"))
    }

    @Test
    fun `eaten subreddit is used by reddit discovery`() {
        val source = taste(eats = listOf(eat("a", "REDDIT", "r/rainworld", 1)))
        val subs = DiscoveryQueryPolicy.redditCommunities(source, 4, Random(5))
        assertTrue(subs.contains("rainworld"))
    }

    @Test
    fun `eaten creator is used by TikTok discovery`() {
        val source = taste(eats = listOf(eat("a", "TIKTOK", "@natgeo", 1)))
        val users = DiscoveryQueryPolicy.tiktokCreators(source, 2, Random(5))
        assertTrue(users.contains("natgeo"))
    }

    @Test
    fun `curated match maps a topic onto a known community`() {
        val source = taste(profile(menuItem("woodworking")))
        val subs = DiscoveryQueryPolicy.redditCommunities(source, 4, Random(5))
        assertTrue(subs.contains("woodworking"))
    }

    // ------------------------------------------------------------------
    // Hostile input / determinism
    // ------------------------------------------------------------------

    @Test
    fun `hostile seed text is cleaned and bounded`() {
        val hostile = "\u0001  " + "x".repeat(500) + "\n\t"
        val source = taste(profile = profile(menuItem(hostile)))
        val seed = source.seeds.firstOrNull()
        assertTrue(seed != null)
        assertTrue(seed!!.text.length <= DiscoveryQueryPolicy.MAX_HINT_CHARS)
        assertFalse(seed.text.any { Character.isISOControl(it) })
        val hints = DiscoveryQueryPolicy.youtubeQueries(source, 3, Random(2))
        assertTrue(hints.all { it.length <= DiscoveryQueryPolicy.MAX_HINT_CHARS })
        assertTrue(hints.all { it.isNotBlank() })
    }

    @Test
    fun `non-finite and negative weights never crash or escape bounds`() {
        val source = taste(
            profile = profile(
                menuItem("nan topic", Double.NaN),
                menuItem("infinite topic", Double.POSITIVE_INFINITY),
                menuItem("negative topic", -1.0),
            ),
        )
        assertTrue(source.seeds.all { it.weight.isFinite() && it.weight in 0.0..1.0 })
        assertTrue(source.seeds.any { it.text == "nan topic" })
        assertEquals(3, DiscoveryQueryPolicy.youtubeQueries(source, 3, Random(1)).size)
    }

    @Test
    fun `same seed is deterministic and different seeds differ`() {
        val source = taste(profile(menuItem("rain world speedrun")))
        assertEquals(
            DiscoveryQueryPolicy.youtubeQueries(source, 3, Random(42)),
            DiscoveryQueryPolicy.youtubeQueries(source, 3, Random(42)),
        )
        assertNotEquals(
            DiscoveryQueryPolicy.youtubeQueries(source, 3, Random(42)),
            DiscoveryQueryPolicy.youtubeQueries(source, 3, Random(43)),
        )
    }
}
