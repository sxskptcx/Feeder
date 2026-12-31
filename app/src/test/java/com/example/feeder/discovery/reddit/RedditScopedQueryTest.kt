package com.example.feeder.discovery.reddit

import com.example.feeder.discovery.QueryHistoryCodec
import com.example.feeder.discovery.QueryMixPolicy
import com.example.feeder.discovery.RedditDiscoveryPolicy
import com.example.feeder.discovery.RedditSlotPlanner
import com.example.feeder.discovery.SourceFetchPlanPolicy
import com.example.feeder.menu.MenuPolicy
import com.example.feeder.storage.MenuItemKind
import com.example.feeder.storage.SourcePlatform
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random
import com.example.feeder.discovery.mix
import com.example.feeder.discovery.route
import com.example.feeder.discovery.plan

class RedditScopedQueryTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `legacy menu json without new fields deserializes with safe defaults`() {
        val legacy = """
            {"menuItems":[
              {"id":"1","topic":"r/videos","kind":"SUBREDDIT","platform":"REDDIT","targetHandle":"r/videos","source":"USER"},
              {"id":"2","topic":"nature","source":"USER"}
            ],"totalEats":0,"comfortMix":0.6}
        """.trimIndent()
        val decoded = json.decodeFromString<StoredUserProfile>(legacy)
        assertEquals(2, decoded.menuItems.size)
        assertEquals(emptyList<String>(), decoded.menuItems[0].subredditQueries)
        assertFalse(decoded.menuItems[0].searchInSubreddits)
        assertEquals(emptyList<String>(), decoded.menuItems[1].subredditQueries)
        assertFalse(decoded.menuItems[1].searchInSubreddits)
    }

    @Test
    fun `new menu fields round-trip and policy enforces trim dedupe cap and toggle`() {
        val profile = StoredUserProfile(
            menuItems = listOf(
                StoredMenuItem(
                    id = "sub1",
                    topic = "r/videos",
                    kind = MenuItemKind.SUBREDDIT,
                    platform = SourcePlatform.REDDIT,
                    targetHandle = "r/videos",
                    subredditQueries = listOf("Nature", "nature", "space"),
                ),
                StoredMenuItem(
                    id = "topic1",
                    topic = "nature",
                    searchInSubreddits = true,
                ),
            ),
        )
        val encoded = json.encodeToString(StoredUserProfile.serializer(), profile)
        val decoded = json.decodeFromString<StoredUserProfile>(encoded)
        assertEquals(listOf("Nature", "nature", "space"), decoded.menuItems[0].subredditQueries)
        assertTrue(decoded.menuItems[1].searchInSubreddits)
        val sanitized = MenuPolicy.sanitizeProfile(decoded)
        assertEquals(listOf("Nature", "space"), sanitized.menuItems[0].subredditQueries)
        assertTrue(sanitized.menuItems[1].searchInSubreddits)
        val added = MenuPolicy.addSubredditQuery(sanitized, "sub1", "  NATURE  ")
        assertEquals(listOf("Nature", "space"), added.menuItems[0].subredditQueries)
        val added2 = MenuPolicy.addSubredditQuery(added, "sub1", "ocean")
        assertEquals(listOf("Nature", "space", "ocean"), added2.menuItems[0].subredditQueries)
        val removed = MenuPolicy.removeSubredditQuery(added2, "sub1", "SPACE")
        assertEquals(listOf("Nature", "ocean"), removed.menuItems[0].subredditQueries)
        val toggled = MenuPolicy.setSearchInSubreddits(removed, "topic1", false)
        assertFalse(toggled.menuItems[1].searchInSubreddits)
        var capped = added2
        for (i in 1..20) capped = MenuPolicy.addSubredditQuery(capped, "sub1", "query$i")
        assertEquals(MenuPolicy.MAX_SUBREDDIT_QUERIES, capped.menuItems[0].subredditQueries.size)
    }

    @Test
    fun `subreddit custom query produces mixed browse and search slots`() {
        val subs = listOf(
            RedditDiscoveryPolicy.MenuSubreddit(
                targetSubreddit = "videos",
                label = "videos",
                weight = 1.0,
                subredditQueries = listOf("nature"),
            ),
        )
        val plan = RedditSlotPlanner.plan(
            menuSubreddits = subs,
            menuTopics = emptyList(),
            quota = 30,
            maxQueries = 8,
        )
        assertEquals(listOf("nature"), plan.effectiveQueriesBySub["videos"])
        assertTrue(plan.slots.any { it.kind == RedditSlotPlanner.SLOT_BROWSE })
        val searches = plan.slots.filter { it.kind == RedditSlotPlanner.SLOT_SEARCH }
        assertTrue(searches.isNotEmpty())
        assertEquals("nature", searches.single().query)
        assertEquals("videos", searches.single().subreddit)
    }

    @Test
    fun `topic searchInSubreddits true injects without duplicating custom query and false does not inject`() {
        val subs = listOf(
            RedditDiscoveryPolicy.MenuSubreddit(
                targetSubreddit = "videos",
                subredditQueries = listOf("nature"),
            ),
        )
        val trueTopic = listOf(
            RedditDiscoveryPolicy.MenuTopic(query = "nature", menuItem = "nature", searchInSubreddits = true),
            RedditDiscoveryPolicy.MenuTopic(query = "fortnite", menuItem = "fortnite", searchInSubreddits = true),
        )
        val injected = RedditSlotPlanner.plan(subs, trueTopic, quota = 30, maxQueries = 8)
        assertEquals(listOf("nature", "fortnite"), injected.effectiveQueriesBySub["videos"])

        val falseTopic = listOf(
            RedditDiscoveryPolicy.MenuTopic(query = "fortnite", menuItem = "fortnite", searchInSubreddits = false),
        )
        val notInjected = RedditSlotPlanner.plan(subs, falseTopic, quota = 30, maxQueries = 8)
        assertEquals(listOf("nature"), notInjected.effectiveQueriesBySub["videos"])
        val noCustomSubs = listOf(
            RedditDiscoveryPolicy.MenuSubreddit(targetSubreddit = "videos", subredditQueries = emptyList()),
        )
        val falseOnly = RedditSlotPlanner.plan(noCustomSubs, falseTopic, quota = 30, maxQueries = 8)
        assertTrue(falseOnly.effectiveQueriesBySub["videos"].isNullOrEmpty())
        assertFalse(falseOnly.slots.any { it.kind == RedditSlotPlanner.SLOT_SEARCH })
    }

    @Test
    fun `single slot allocation alternates browse and search across runs and rotates queries`() {
        val subs = listOf(
            RedditDiscoveryPolicy.MenuSubreddit(
                targetSubreddit = "videos",
                subredditQueries = listOf("nature", "ocean"),
            ),
        )
        var rotation = RedditSlotPlanner.RotationState()
        val kinds = ArrayList<String>()
        val queries = ArrayList<String>()
        for (run in 1..4) {
            val plan = RedditSlotPlanner.plan(subs, emptyList(), quota = 5, maxQueries = 1, rotation = rotation)
            val slot = plan.slots.single()
            kinds += slot.kind
            if (slot.kind == RedditSlotPlanner.SLOT_SEARCH) queries += slot.query
            rotation = plan.nextRotation
        }
        assertEquals(
            listOf(
                RedditSlotPlanner.SLOT_BROWSE,
                RedditSlotPlanner.SLOT_SEARCH,
                RedditSlotPlanner.SLOT_BROWSE,
                RedditSlotPlanner.SLOT_SEARCH,
            ),
            kinds,
        )
        assertEquals(listOf("nature", "ocean"), queries)
    }

    @Test
    fun `source fetch plan keeps existing kinds plus scoped search and respects topic flag`() {
        val mix = QueryMixPolicy.mix(
            menu = listOf(QueryMixPolicy.MenuSeed("nature", 0.8, "Nature_&_Wildlife")),
            comfort = 0.2,
            formatMix = 0.5,
            count = 100,
            random = Random(3),
        ).queries
        val subs = listOf(
            RedditDiscoveryPolicy.MenuSubreddit(
                targetSubreddit = "videos",
                subredditQueries = listOf("nature"),
            ),
        )
        val plan = SourceFetchPlanPolicy.plan(
            source = "REDDIT",
            quota = 30,
            queries = mix,
            random = Random(9),
            menuSubreddits = subs,
            menuTopics = listOf(
                RedditDiscoveryPolicy.MenuTopic(query = "nature", searchInSubreddits = true),
                RedditDiscoveryPolicy.MenuTopic(query = "ocean", searchInSubreddits = false),
            ),
        )
        val kinds = plan.queries.map { it.slotKind }.toSet()
        assertTrue(RedditDiscoveryPolicy.SLOT_MENU_PAIRED in kinds)
        assertTrue(RedditDiscoveryPolicy.SLOT_MENU_SUBREDDIT in kinds)
        assertTrue(RedditDiscoveryPolicy.SLOT_RANDOM in kinds)
        assertTrue(plan.queries.size <= 8)
        // "nature" is already covered inside r/videos; it must not also run as
        // a duplicate standalone global topic slot in the same Refeed.
        val natureScoped = plan.queries.count {
            it.slotKind == RedditDiscoveryPolicy.SLOT_MENU_PAIRED &&
                RedditDiscoveryPolicy.normalizeSubreddit(it.targetSubreddit) == "videos" &&
                QueryHistoryCodec.normalizedKey(it.text) == "nature"
        }
        assertEquals(1, natureScoped)
        assertTrue(plan.queries.none {
            QueryHistoryCodec.normalizedKey(it.text) == "nature" &&
                it.slotKind != RedditDiscoveryPolicy.SLOT_MENU_PAIRED
        })
        val keys = plan.queries.map {
            "${it.slotKind}|${it.targetSubreddit}|${QueryHistoryCodec.normalizedKey(it.text)}"
        }
        assertEquals(keys.size, keys.distinct().size)

        val falsePlan = SourceFetchPlanPolicy.plan(
            source = "REDDIT",
            quota = 30,
            queries = mix,
            random = Random(9),
            menuSubreddits = listOf(RedditDiscoveryPolicy.MenuSubreddit(targetSubreddit = "videos")),
            menuTopics = listOf(
                RedditDiscoveryPolicy.MenuTopic(query = "nature", searchInSubreddits = false),
            ),
        )
        assertFalse(falsePlan.queries.any { it.slotKind == RedditDiscoveryPolicy.SLOT_MENU_PAIRED })
    }
}
