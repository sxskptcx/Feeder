package com.example.feeder.discovery.engine

import com.example.feeder.storage.MenuItemKind
import com.example.feeder.storage.SourcePlatform
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ScopeModelTest {

    private fun topic(id: String, text: String, category: String = "") = StoredMenuItem(
        id = id,
        topic = text,
        category = category,
    )

    @Test
    fun `plain topic is generic and applies to all five platforms`() {
        val parsed = ScopeParser.parse("nature") as ScopeParseResult.Valid
        assertEquals(MenuItemKind.TOPIC, parsed.kind)
        assertNull(parsed.platform)
        assertEquals("nature", parsed.topic)
        val item = DiscoveryMenuProjection.fromItem(topic("1", "nature"))
        assertEquals(ScopeKind.GENERIC_TOPIC, item.scopeKind)
        assertTrue(item.isGeneric)
        for (p in listOf("YOUTUBE", "REDDIT", "TIKTOK", "INSTAGRAM", "X")) {
            assertTrue(item.appliesTo(p))
        }
    }

    @Test
    fun `ambiguous at handle never becomes generic and binds only with explicit platform`() {
        val ambiguous = ScopeParser.parse("@FifqoYT")
        assertTrue(ambiguous is ScopeParseResult.Error)
        val bound = ScopeParser.parse("@FifqoYT", SourcePlatform.YOUTUBE) as ScopeParseResult.Valid
        assertEquals(MenuItemKind.CREATOR, bound.kind)
        assertEquals(SourcePlatform.YOUTUBE, bound.platform)
        assertEquals("@FifqoYT", bound.targetHandle)
        val item = DiscoveryMenuProjection.fromItem(
            StoredMenuItem(
                id = "yt",
                topic = "@FifqoYT",
                kind = MenuItemKind.CREATOR,
                platform = SourcePlatform.YOUTUBE,
                targetHandle = "@FifqoYT",
            ),
        )
        assertEquals(ScopeKind.CREATOR, item.scopeKind)
        assertTrue(item.appliesTo("YOUTUBE"))
        for (p in listOf("TIKTOK", "INSTAGRAM", "X", "REDDIT")) {
            assertFalse(item.appliesTo(p))
        }
    }

    @Test
    fun `explicit syntax parses URLs and reddit subreddits users`() {
        val r = ScopeParser.parse("r/videos") as ScopeParseResult.Valid
        assertEquals(MenuItemKind.SUBREDDIT, r.kind)
        assertEquals(SourcePlatform.REDDIT, r.platform)
        assertEquals("r/videos", r.targetHandle)

        val lsd = ScopeParser.parse("https://www.reddit.com/r/LSD/") as ScopeParseResult.Valid
        assertEquals(MenuItemKind.SUBREDDIT, lsd.kind)
        assertEquals("r/LSD", lsd.targetHandle)

        val user = ScopeParser.parse("u/spez") as ScopeParseResult.Valid
        assertEquals(MenuItemKind.CREATOR, user.kind)
        assertEquals(SourcePlatform.REDDIT, user.platform)
        assertEquals("u/spez", user.targetHandle)
        assertEquals(ScopeKind.REDDIT_USER, DiscoveryMenuProjection.fromItem(
            StoredMenuItem(
                id = "u", topic = "u/spez", kind = MenuItemKind.CREATOR,
                platform = SourcePlatform.REDDIT, targetHandle = "u/spez",
            ),
        ).scopeKind)

        val yt = ScopeParser.parse("https://youtube.com/@FifqoYT") as ScopeParseResult.Valid
        assertEquals(SourcePlatform.YOUTUBE, yt.platform)
        assertEquals(MenuItemKind.CREATOR, yt.kind)
        assertEquals("@FifqoYT", yt.targetHandle)

        val tt = ScopeParser.parse("tt:@fifqo") as ScopeParseResult.Valid
        assertEquals(SourcePlatform.TIKTOK, tt.platform)
        val ig = ScopeParser.parse("https://instagram.com/natgeo") as ScopeParseResult.Valid
        assertEquals(SourcePlatform.INSTAGRAM, ig.platform)
        val x = ScopeParser.parse("https://x.com/natgeo") as ScopeParseResult.Valid
        assertEquals(SourcePlatform.X, x.platform)
    }

    @Test
    fun `platform scoped topic is isolated while plain topic is all-platform`() {
        val scoped = ScopeParser.parse("fifqo", SourcePlatform.YOUTUBE) as ScopeParseResult.Valid
        assertEquals(MenuItemKind.TOPIC, scoped.kind)
        assertEquals(SourcePlatform.YOUTUBE, scoped.platform)
        val item = DiscoveryMenuProjection.fromItem(
            StoredMenuItem(id = "s", topic = "fifqo", platform = SourcePlatform.YOUTUBE),
        )
        assertEquals(ScopeKind.SCOPED_TOPIC, item.scopeKind)
        assertTrue(item.appliesTo("YOUTUBE"))
        assertFalse(item.appliesTo("TIKTOK"))
    }

    @Test
    fun `planner enforces strict routing for generic fifqo and explicit creator and subreddit`() {
        val profile = StoredUserProfile(
            menuItems = listOf(
                topic("g", "fifqo"),
                StoredMenuItem(
                    id = "yt", topic = "@FifqoYT", kind = MenuItemKind.CREATOR,
                    platform = SourcePlatform.YOUTUBE, targetHandle = "@FifqoYT",
                    scopedThemes = emptyList(), category = "YouTube Creators",
                ),
                StoredMenuItem(
                    id = "rd", topic = "r/videos", kind = MenuItemKind.SUBREDDIT,
                    platform = SourcePlatform.REDDIT, targetHandle = "r/videos",
                    scopedThemes = emptyList(), category = "Reddit Subreddits",
                ),
            ),
        )
        val weights = SourceWeightPolicyFixture.all
        val plan = DiscoveryPlanner.plan(profile, weights, random = Random(1))
        val yt = plan.platforms.getValue("YOUTUBE")
        assertTrue(yt.genericItems.any { it.label == "fifqo" })
        assertTrue(yt.explicitItems.any { it.label == "@FifqoYT" })
        assertFalse(yt.explicitItems.any { it.label == "r/videos" })

        val reddit = plan.platforms.getValue("REDDIT")
        assertTrue(reddit.genericItems.any { it.label == "fifqo" })
        assertTrue(reddit.explicitItems.any { it.label == "r/videos" })
        assertFalse(reddit.explicitItems.any { it.label == "@FifqoYT" })

        for (source in listOf("TIKTOK", "INSTAGRAM", "X")) {
            val p = plan.platforms.getValue(source)
            assertTrue("generic fifqo must remain eligible on $source", p.genericItems.any { it.label == "fifqo" })
            assertFalse("YouTube creator must never leak to $source", p.explicitItems.any { it.label == "@FifqoYT" })
            assertFalse("Reddit subreddit must never leak to $source", p.explicitItems.any { it.label == "r/videos" })
        }
        // Explicit-only YouTube menu: no other platform gets any item.
        val creatorOnly = DiscoveryPlanner.plan(
            StoredUserProfile(menuItems = profile.menuItems.filter { it.id == "yt" }),
            weights,
            random = Random(2),
        )
        assertTrue(creatorOnly.platforms.getValue("YOUTUBE").hasAnyItems)
        for (source in listOf("REDDIT", "TIKTOK", "INSTAGRAM", "X")) {
            assertFalse(creatorOnly.platforms.getValue(source).hasAnyItems)
        }
    }

    @Test
    fun `planner does not leak explicit creator into generic plan of other platforms`() {
        val profile = StoredUserProfile(
            menuItems = listOf(
                StoredMenuItem(
                    id = "c", topic = "@FifqoYT", kind = MenuItemKind.CREATOR,
                    platform = SourcePlatform.YOUTUBE, targetHandle = "@FifqoYT",
                    scopedThemes = emptyList(),
                ),
                topic("n", "nature"),
            ),
        )
        val plan = DiscoveryPlanner.plan(profile, SourceWeightPolicyFixture.all, random = Random(3))
        for ((source, p) in plan.platforms) {
            val allLabels = (p.genericItems + p.explicitItems).map { it.label }
            assertTrue(allLabels.contains("nature"))
            assertEquals(source == "YOUTUBE", allLabels.contains("@FifqoYT"))
        }
    }

    @Test
    fun `discovery projection ignores category metadata bit for bit`() {
        val a = StoredMenuItem(
            id = "1", topic = "nature", category = "Nature", categorySource = "USER",
            subcategory = "Forests", kind = MenuItemKind.TOPIC, platform = null,
        )
        val b = a.copy(category = "", categorySource = "", subcategory = "")
        val pa = DiscoveryMenuProjection.from(StoredUserProfile(menuItems = listOf(a)))
        val pb = DiscoveryMenuProjection.from(StoredUserProfile(menuItems = listOf(b)))
        assertEquals(pa, pb)

        val planA = DiscoveryPlanner.plan(
            StoredUserProfile(menuItems = listOf(a)),
            SourceWeightPolicyFixture.all,
            random = Random(7),
        )
        val planB = DiscoveryPlanner.plan(
            StoredUserProfile(menuItems = listOf(b)),
            SourceWeightPolicyFixture.all,
            random = Random(7),
        )
        assertEquals(planA, planB)
    }

    @Test
    fun `scope parser rejects video URLs as creator bindings`() {
        val err = ScopeParser.parse("https://youtube.com/watch?v=abc123def45")
        assertTrue(err is ScopeParseResult.Error)
        val igPost = ScopeParser.parse("https://instagram.com/reel/abc/")
        assertTrue(igPost is ScopeParseResult.Error)
    }

    @Test
    fun `badge mapping is compact`() {
        val generic = DiscoveryMenuProjection.fromItem(topic("1", "nature"))
        assertEquals("All", DiscoveryMenuProjection.badge(generic))
        val yt = DiscoveryMenuProjection.fromItem(
            StoredMenuItem(id = "2", topic = "@x", kind = MenuItemKind.CREATOR,
                platform = SourcePlatform.YOUTUBE, targetHandle = "@x"),
        )
        assertEquals("YT", DiscoveryMenuProjection.badge(yt))
        val reddit = DiscoveryMenuProjection.fromItem(
            StoredMenuItem(id = "3", topic = "r/videos", kind = MenuItemKind.SUBREDDIT,
                platform = SourcePlatform.REDDIT, targetHandle = "r/videos"),
        )
        assertEquals("r/", DiscoveryMenuProjection.badge(reddit))
        assertNotNull(DiscoveryMenuProjection.fromItem(topic("4", "coffee")))
    }
}

object SourceWeightPolicyFixture {
    val all: Map<String, Double> = listOf("YOUTUBE", "REDDIT", "X", "INSTAGRAM", "TIKTOK")
        .associateWith { 1.0 }

    fun Map<String, Double>.routingWeights(): Map<String, Double> = this
}
