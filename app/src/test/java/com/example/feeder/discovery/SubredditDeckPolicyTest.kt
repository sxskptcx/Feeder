package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SubredditDeckPolicyTest {

    private fun redditItem(sub: String, id: String, nsfw: Boolean = false): FeedItem = FeedItem(
        id = id.hashCode().toLong(),
        pageUrl = "https://www.reddit.com/r/$sub/comments/$id/clip/",
        source = "REDDIT",
        title = "Clip $id",
        creator = "u/test",
        durationSec = 10,
        isNsfw = nsfw,
    )

    @Test
    fun `sfw pool is large distinct and excludes over18 and known nsfw`() {
        val entries = listOf(
            SubredditEntry("Minecraft", "Gaming", "minecraft", 1_000),
            SubredditEntry("gonewild", "NSFW", "gonewild", 5_000_000, over18 = true),
            SubredditEntry("nsfw", "NSFW", "nsfw", 4_000_000, over18 = true),
            SubredditEntry("syntheticSFW", "General", "clips", 50_000),
        )
        val sfw = SubredditDeckPolicy.sfwPool(entries)
        assertTrue("expected 150+ curated SFW subs, got ${sfw.size}", sfw.size >= 150)
        assertTrue(sfw.all { !it.over18 })
        assertEquals(sfw.size, sfw.distinctBy { it.name.lowercase() }.size)
        assertFalse(sfw.any { it.name.equals("gonewild", true) || it.name.equals("nsfw", true) })
        val nsfw = SubredditDeckPolicy.nsfwPool(entries)
        assertTrue(nsfw.isNotEmpty())
        assertTrue(nsfw.all { it.over18 })
        assertTrue(nsfw.any { it.name.equals("gonewild", true) })
        val sfwNames = sfw.mapTo(HashSet()) { it.name.lowercase() }
        assertTrue(nsfw.none { it.name.lowercase() in sfwNames })
    }

    @Test
    fun `deck draws distinct subreddits across a cycle and respects cooldown`() {
        val pool = (1..8).map { SubredditEntry("sub$it", "Test") }
        val deck = SubredditDeckPolicy.Deck(
            sfwPool = pool,
            nsfwPool = listOf(SubredditEntry("nsfw1", "NSFW", over18 = true)),
            cooldown = setOf("sub1", "sub2"),
            random = Random(7),
        )
        val firstSix = (1..6).mapNotNull { deck.drawSfw() }
        assertEquals(6, firstSix.size)
        assertEquals(6, firstSix.distinct().size)
        assertFalse(firstSix.contains("sub1"))
        assertFalse(firstSix.contains("sub2"))
        assertTrue(deck.drawNsfw() == "nsfw1")
        assertFalse((1..10).mapNotNull { deck.drawSfw() }.contains("nsfw1"))
    }

    @Test
    fun `persisted remaining deck continues cycle without replaying used names`() {
        val pool = (1..10).map { SubredditEntry("sub$it", "Test") }
        val deck1 = SubredditDeckPolicy.Deck(pool, random = Random(3))
        val drawn1 = (1..4).mapNotNull { deck1.drawSfw() }
        assertEquals(4, drawn1.distinct().size)
        val remaining = deck1.remainingSfwNames
        assertTrue(remaining.isNotEmpty())
        assertTrue(remaining.none { it in drawn1 })
        val deck2 = SubredditDeckPolicy.Deck(
            sfwPool = pool,
            cooldown = drawn1.takeLast(SubredditDeckPolicy.COOLDOWN_SIZE),
            random = Random(4),
            remainingSfw = remaining,
        )
        val drawn2 = (1..6).mapNotNull { deck2.drawSfw() }
        assertEquals(10, (drawn1 + drawn2).distinct().size)
    }

    @Test
    fun `replacement draw never repeats failed or already drawn subreddit`() {
        val pool = (1..6).map { SubredditEntry("sub$it", "Test") }
        val deck = SubredditDeckPolicy.Deck(pool, random = Random(1))
        val first = deck.drawSfw()!!
        val failed = HashSet<String>().apply { add(first) }
        repeat(5) {
            val replacement = deck.drawReplacement(exclude = failed)!!
            assertFalse("replacement repeated failed $replacement", replacement in failed)
            failed += replacement
        }
        assertEquals(6, failed.size)
    }

    @Test
    fun `spread by subreddit never places consecutive same subreddit items adjacent`() {
        val items = listOf(
            redditItem("a", "1"), redditItem("a", "2"), redditItem("a", "3"),
            redditItem("b", "4"), redditItem("b", "5"),
            redditItem("c", "6"), redditItem("c", "7"),
        )
        val spread = SubredditDeckPolicy.spreadBySubreddit(items)
        assertEquals(items.size, spread.size)
        for (i in 1 until spread.size) {
            val prev = SubredditDeckPolicy.subredditNameOf(spread[i - 1].pageUrl)
            val cur = SubredditDeckPolicy.subredditNameOf(spread[i].pageUrl)
            assertNotEquals("adjacent same subreddit at $i", prev, cur)
        }
    }

    @Test
    fun `interleaveBuckets keeps consecutive Reddit items off the same subreddit`() {
        val buckets = listOf(
            listOf(redditItem("a", "1"), redditItem("a", "2"), redditItem("a", "3")),
            listOf(redditItem("b", "4"), redditItem("b", "5")),
            listOf(redditItem("c", "6"), redditItem("c", "7")),
        )
        val merged = PlatformFetchers.interleaveBuckets(buckets, 7)
        assertEquals(7, merged.size)
        for (i in 1 until merged.size) {
            val prev = SubredditDeckPolicy.subredditNameOf(merged[i - 1].pageUrl)
            val cur = SubredditDeckPolicy.subredditNameOf(merged[i].pageUrl)
            assertNotEquals("adjacent same subreddit at $i", prev, cur)
        }
    }

    @Test
    fun `match allowNsfw false excludes over18 entries`() = kotlinx.coroutines.runBlocking {
        val entries = listOf(
            SubredditEntry("gonewild", "NSFW", "gonewild adult", 4_000_000, over18 = true),
            SubredditEntry("gonewildclones", "NSFW", "gonewild clones", 2_000, over18 = true),
            SubredditEntry("nature", "Nature", "nature outdoors", 3_000_000),
        )
        val blocked = SubredditMatcher.match(
            entries,
            SubredditMenuTarget("gonewild"),
            limit = 4,
            allowNsfw = false,
        )
        assertTrue(blocked.isEmpty())
        val allowed = SubredditMatcher.match(
            entries,
            SubredditMenuTarget("gonewild"),
            limit = 4,
            allowNsfw = true,
        )
        assertTrue(allowed.isNotEmpty())
        assertNotNull(allowed.firstOrNull { it.entry.over18 })
        assertTrue(entries.any { it.over18 })
    }

    @Test
    fun `open pool prefers video-tagged sfw communities across categories`() {
        val entries = listOf(
            SubredditEntry("NatureIsFuckingLit", "Nature", "nature,video,awesome", 1_500_000),
            SubredditEntry("TextOnlyNature", "Nature", "nature,text", 1_500_000),
            SubredditEntry("GamingClips", "Gaming", "gaming,clips,video", 500_000),
            SubredditEntry("CookingGifs", "Food", "food,video,gif", 300_000),
            SubredditEntry("NSFWVideo", "NSFW", "nsfw,video", 2_000_000, over18 = true),
        )
        val pool = SubredditDeckPolicy.openPool(entries)
        val names = pool.map { it.name.lowercase() }
        assertTrue(names.contains("natureisfuckinglit"))
        assertTrue(names.contains("gamingclips"))
        assertTrue(names.contains("cookinggifs"))
        assertFalse(names.contains("textonlynature"))
        assertFalse(names.contains("nsfwvideo"))
        assertTrue(pool.all { !it.over18 })
    }

    @Test
    fun `open pool draws rotate through cooldown without immediate replay`() {
        val entries = (1..40).map {
            SubredditEntry("video$it", if (it % 2 == 0) "Nature" else "Gaming", "video", 50_000)
        }
        val pool = SubredditDeckPolicy.openPool(entries)
        val first = SubredditDeckPolicy.Deck(sfwPool = pool, random = Random(9))
        val drawn1 = SubredditDeckPolicy.drawDirectBrowse(first, 10)
        assertEquals(10, drawn1.distinct().size)
        val second = SubredditDeckPolicy.Deck(
            sfwPool = pool,
            cooldown = drawn1,
            random = Random(10),
            remainingSfw = first.remainingSfwNames,
        )
        val drawn2 = SubredditDeckPolicy.drawDirectBrowse(second, 10, exclude = drawn1.toSet())
        assertEquals(10, drawn2.distinct().size)
        assertTrue(drawn2.none { it in drawn1 })
    }
}
