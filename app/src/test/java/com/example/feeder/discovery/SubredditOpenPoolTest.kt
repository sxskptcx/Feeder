package com.example.feeder.discovery

import java.io.File
import java.util.zip.GZIPInputStream
import kotlin.math.ln
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

/** Real-asset audit tests for the open Reddit deck safety/quality/balance policy. */
class SubredditOpenPoolTest {

    @Test
    fun `security allowlist keeps sfw edge names safe but rejects explicit adult names`() {
        assertFalse(RedditNsfwPolicy.isKnownNsfwSubreddit("EarthPorn"))
        assertFalse(RedditNsfwPolicy.isKnownNsfwSubreddit("AbandonedPorn"))
        assertFalse(RedditNsfwPolicy.isKnownNsfwSubreddit("ArtifactPorn"))
        assertFalse(RedditNsfwPolicy.isKnownNsfwSubreddit("spaceporn"))
        assertTrue(RedditNsfwPolicy.isKnownNsfwSubreddit("gonewild"))
        assertTrue(RedditNsfwPolicy.isKnownNsfwSubreddit("Porn_GIF_NSFW"))
        assertTrue(RedditNsfwPolicy.isKnownNsfwSubreddit("Anal_Porn_Video"))
        assertTrue(SubredditDeckPolicy.isUnsafeName("BoutineLaSexy"))
        assertTrue(SubredditDeckPolicy.isUnsafeName("BillieEilishButt"))
        assertTrue(SubredditDeckPolicy.isUnsafeName("ElsaJeanOF"))
        assertTrue(SubredditDeckPolicy.isUnsafeName("JacquelineFappers"))
        assertTrue(SubredditDeckPolicy.isUnsafeName("3DPornhubComments"))
        assertFalse(SubredditDeckPolicy.isUnsafeName("EarthPorn"))
        assertFalse(SubredditDeckPolicy.isUnsafeName("ArtifactPorn"))
    }

    @Test
    fun `open pool excludes piracy link-dump low-quality and adult names`() {
        val pool = SubredditDeckPolicy.openPool(entries)
        val byLower = pool.associateBy { it.name.lowercase() }
        assertTrue(pool.size >= 300)
        val forbidden = listOf(
            "fullmoviesonvimeo", "fullmoviesonyoutube", "opendirectories",
            "animepiracy", "movieleaksandrumors", "fulllengthfilms", "fullmoviegifs",
            "fullmovieswatchonline", "freemoviesonlinehd", "watchmoviesfullhd",
            "dvdcollection", "warleaks", "boutine lasexy", "boutine lasexy",
            "billieeilishbutt", "elsajeanof", "jacquelinefappers", "celebthighs",
            "barelegs", "celebclapsonly", "iamkimcashian",
            "fuckyouinparticular", "bestoftheinternet", "my_best_favs",
            "ukraineinvasionvideos", "combatfootageglobal", "bestofliveleak",
        )
        for (name in forbidden) {
            assertFalse("open pool must exclude $name", name in byLower)
        }
        for (entry in pool) {
            assertFalse("unsafe name leaked: ${entry.name}", SubredditDeckPolicy.isUnsafeName(entry.name))
            assertFalse("low-quality name leaked: ${entry.name}", SubredditDeckPolicy.isLowQualityCommunity(entry.name))
            assertFalse("over18 leaked: ${entry.name}", entry.over18)
            assertFalse("adult token leaked: ${entry.name}", RedditNsfwPolicy.isKnownNsfwSubreddit(entry.name))
        }
        assertTrue(byLower.containsKey("earthporn") || byLower.containsKey("spaceporn"))
    }

    @Test
    fun `open pool category cap balances distribution across core domains`() {
        val pool = SubredditDeckPolicy.openPool(entries)
        val counts = pool.groupingBy { it.category.ifBlank { "General" } }.eachCount()
        assertTrue("General cap exceeded: $counts", counts["General"].orZero() <= SubredditDeckPolicy.OPEN_CATEGORY_CAP)
        assertTrue("Movies cap exceeded: $counts", counts["Movies & TV"].orZero() <= SubredditDeckPolicy.OPEN_CATEGORY_CAP)
        for (category in listOf(
            "Science", "Nature", "Tech", "History", "Music", "Art", "DIY", "Sports", "Food",
        )) {
            assertTrue("expected category $category in pool, counts=$counts", counts[category].orZero() >= 5)
        }
        val max = counts.values.maxOrNull() ?: 1
        val total = counts.values.sum().coerceAtLeast(1)
        val entropy = counts.values.sumOf { c ->
            val p = c.toDouble() / total
            if (p > 0) -p * ln(p) else 0.0
        }
        assertTrue("category entropy too low: $entropy counts=$counts", entropy >= 2.4)
    }

    @Test
    fun `three consecutive open deck draws stay safe diverse and non-repeating`() {
        val pool = SubredditDeckPolicy.openPool(entries)
        val first = SubredditDeckPolicy.Deck(sfwPool = pool, random = Random(11))
        val draw1 = SubredditDeckPolicy.drawDirectBrowse(first, 16)
        val second = SubredditDeckPolicy.Deck(
            sfwPool = pool,
            cooldown = draw1.takeLast(SubredditDeckPolicy.COOLDOWN_SIZE),
            random = Random(12),
            remainingSfw = first.remainingSfwNames,
        )
        val draw2 = SubredditDeckPolicy.drawDirectBrowse(second, 16, exclude = draw1.toSet())
        val third = SubredditDeckPolicy.Deck(
            sfwPool = pool,
            cooldown = (draw1 + draw2).takeLast(SubredditDeckPolicy.COOLDOWN_SIZE),
            random = Random(13),
            remainingSfw = second.remainingSfwNames,
        )
        val draw3 = SubredditDeckPolicy.drawDirectBrowse(third, 16, exclude = (draw1 + draw2).toSet())
        val all = draw1 + draw2 + draw3
        assertEquals(48, all.size)
        assertEquals(48, all.toSet().size)
        val byName = pool.associateBy { it.name.lowercase() }
        val categories = all.map { byName[it.lowercase()]?.category ?: "?" }.toSet()
        assertTrue("expected >= 10 categories across 3 draws, got $categories", categories.size >= 10)
        assertTrue(all.none { SubredditDeckPolicy.isUnsafeName(it) })
        assertTrue(all.none { SubredditDeckPolicy.isLowQualityCommunity(it) })
    }

    @Test
    fun `eight curated placeholder rows remain conservative untagged at 1000 subscribers`() {
        val placeholders = listOf(
            "3Dprintinggifs", "computerhistory", "reefkeeping", "sailingvideos",
            "ArtifactPorn", "bikeworld", "visualeffects", "olympicweightlifting",
        )
        val byLower = entries.associateBy { it.name.lowercase() }
        for (name in placeholders) {
            val entry = byLower[name.lowercase()]
            assertTrue("missing placeholder row $name", entry != null)
            assertEquals("$name must keep conservative placeholder count", 1_000L, entry!!.subscribers)
            val videoTokens = setOf(
                "video", "videos", "vid", "vids", "clip", "clips", "footage", "gifs", "gif",
                "highlight", "highlights", "movies", "movie", "animation", "anime",
                "dashcam", "drone", "timelapse", "combatfootage", "mechanical_gifs", "mp4", "gifv",
            )
            val firstTags = entry.keywords.substringBefore(' ').lowercase().split(',').map { it.trim() }
            assertFalse(
                "$name must stay untagged until live verified",
                firstTags.any { it in videoTokens },
            )
        }
    }

    private fun Int?.orZero(): Int = this ?: 0

    companion object {
        private lateinit var entries: List<SubredditEntry>

        @JvmStatic
        @BeforeClass
        fun loadAsset() {
            val file = File(repoRoot(), "app/src/main/assets/subreddits_index.bin")
            GZIPInputStream(file.inputStream(), 1 shl 15).bufferedReader(Charsets.UTF_8).use { reader ->
                entries = SubredditIndex.parseLines(reader.lineSequence())
            }
        }

        private fun repoRoot(): File =
            generateSequence(File("").absoluteFile) { it.parentFile }
                .firstOrNull { File(it, "settings.gradle.kts").exists() }
                ?: error("repo root not found")
    }
}
