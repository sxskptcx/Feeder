package com.example.feeder.discovery

import com.example.feeder.graph.EntityKinds
import com.example.feeder.graph.EntitySamplingPath
import com.example.feeder.graph.GraphQueryCandidate
import com.example.feeder.graph.GraphQueryCooldownMatcher
import com.example.feeder.graph.GraphQueryDedupePolicy
import com.example.feeder.language.LanguagePolicy
import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class Phase72MenuPurgeCooldownTest {

    private fun candidate(
        query: String,
        targetId: Long,
        entityName: String,
        topic: String = entityName,
        path: String = EntitySamplingPath.BUCKET_FALLBACK,
        hopDepth: Int = 0,
        seedId: Long = targetId,
    ): GraphQueryCandidate = GraphQueryCandidate(
        query = query,
        seedEntityId = seedId,
        targetEntityId = targetId,
        matchedTopic = topic,
        hopDepth = hopDepth,
        viaPredicate = "",
        kind = EntityKinds.SCIENCE,
        domain = "Science",
        popularityScore = 0.5,
        releaseYear = 2020,
        source = "seed",
        templateId = "phase72",
        samplingPath = path,
        targetEntityName = entityName,
    )

    @Test
    fun `tombstones match exact normalized topic or entity id not arbitrary substring`() {
        val tombstone = MenuTopicTombstones.ofTopics(listOf("Samsung"), listOf(328075L))
        assertTrue(tombstone.matchesTopic("  Samsung  "))
        assertTrue(tombstone.matchesTopic("samsung"))
        assertFalse(tombstone.matchesTopic("Samsung Galaxy"))
        assertTrue(tombstone.matchesEntityId(328075L))
        assertFalse(tombstone.matchesEntityId(328076L))
        assertTrue(tombstone.matchesQuery("samsung review"))
        assertTrue(tombstone.matchesQuery("samsung"))
        assertFalse(tombstone.matchesQuery("samsunghill review"))
        assertFalse(tombstone.matchesQuery("galaxy review"))
        // Explicit re-add is represented by a tombstone set without that topic.
        val afterReadd = MenuTopicTombstones.ofTopics(emptyList())
        assertFalse(afterReadd.matchesTopic("Samsung"))
        assertFalse(afterReadd.matchesEntityId(328075L))
    }

    @Test
    fun `tombstone blocks seed topic and fallback queries immediately`() {
        val tombstone = MenuTopicTombstones.ofTopics(listOf("Samsung"), listOf(328075L))
        val profile = StoredUserProfile(
            menuItems = listOf(StoredMenuItem(id = "1", topic = "Samsung")),
        )
        assertTrue(GraphQueryProfilePolicy.menuSeedTopics(profile, tombstones = tombstone).isEmpty())
        val pool = GraphQueryPool(
            candidates = listOf(
                candidate("samsung review", 328075L, "Samsung"),
                candidate("nebula quest review", 900L, "Nebula Quest"),
            ),
        )
        val mix = QueryMixPolicy.mix(
            menu = emptyList(),
            comfort = 0.0,
            formatMix = 0.5,
            count = 10,
            random = Random(1),
            graphPool = pool,
            tombstones = tombstone,
        )
        assertTrue(mix.queries.none { it.text.contains("samsung", ignoreCase = true) })
        val fallback = FallbackQueryPolicy.pool(
            formatMix = 0.5,
            random = Random(1),
            tombstones = MenuTopicTombstones.ofTopics(listOf("cooking")),
        )
        assertTrue(fallback.none { it.contains("cooking", ignoreCase = true) })
    }

    @Test
    fun `history prunes legacy zero timestamps and respects 48h ttl and 2000 cap`() {
        val now = 2_000_000_000_000L
        val legacy = QueryHistoryEntry(query = "legacy zero", lastUsedAtMs = 0L, origin = "old")
        val expired = QueryHistoryEntry(
            query = "expired",
            lastUsedAtMs = now - QueryHistoryCodec.TTL_MS - 1L,
            origin = "graph",
        )
        val active = QueryHistoryEntry(query = "active", lastUsedAtMs = now - 1_000L, origin = "graph")
        val pruned = QueryHistoryCodec.prune(listOf(legacy, expired, active), now)
        assertEquals(listOf("active"), pruned.map { it.query })
        assertTrue(QueryHistoryCodec.activeCooldownKeys(listOf(legacy, expired, active), 60_000L, now).let {
            "active" in it && "legacy zero" !in it && "expired" !in it
        })
        assertEquals(2000, QueryHistoryCodec.MAX_ENTRIES)
        assertEquals(48L * 60L * 60L * 1000L, QueryHistoryCodec.TTL_MS)

        val many = (1..2100).map { QueryHistoryEntry("q$it", lastUsedAtMs = now) }
        val merged = QueryHistoryCodec.merge(emptyList(), many)
        assertEquals(2000, merged.size)
        assertEquals("q101", merged.first().query)
    }

    @Test
    fun `source plan stops instead of wrapping and dedupes normalized stems`() {
        val queries = listOf(
            QueryMixPolicy.Query("Fortnite edits", 0.5, QueryMixPolicy.REASON_FALLBACK),
            QueryMixPolicy.Query("Fortnite edit", 0.5, QueryMixPolicy.REASON_FALLBACK),
        )
        val plan = SourceFetchPlanPolicy.plan(
            source = "X",
            quota = 13,
            queries = queries,
            capabilities = SourceFetchPlanPolicy.EndpointCapabilities(requestCap = 10),
            random = Random(1),
            attemptedQueries = listOf(QueryHistoryCodec.normalizedKey("Fortnite edits")),
        )
        // "Fortnite edit" shares the normalized stem key with "Fortnite edits".
        assertTrue(plan.queries.isEmpty())

        val fresh = QueryMixPolicy.mix(
            menu = emptyList(), comfort = 0.0, formatMix = 0.5, count = 4, random = Random(2),
        ).queries
        val attempted = fresh.take(2).map { QueryHistoryCodec.normalizedKey(it.text) }.toMutableSet()
        val round2 = SourceFetchPlanPolicy.plan(
            source = "X",
            quota = 13,
            queries = fresh,
            capabilities = SourceFetchPlanPolicy.EndpointCapabilities(requestCap = 10),
            random = Random(3),
            attemptedQueries = attempted,
        )
        assertTrue(round2.queries.isNotEmpty())
        val afterAll = attempted + round2.queries.map { QueryHistoryCodec.normalizedKey(it.text) }
        val round3 = SourceFetchPlanPolicy.plan(
            source = "X",
            quota = 13,
            queries = fresh,
            capabilities = SourceFetchPlanPolicy.EndpointCapabilities(requestCap = 10),
            random = Random(4),
            attemptedQueries = afterAll,
        )
        assertTrue("must stop instead of wrapping", round3.queries.isEmpty())
    }

    @Test
    fun `query mix never bypasses language filter or cooled fallback`() {
        val language = listOf("cs")
        val mix = QueryMixPolicy.mix(
            menu = emptyList(),
            comfort = 0.0,
            formatMix = 0.5,
            count = 100,
            random = Random(5),
            allowedLanguages = language,
        )
        assertTrue(
            "disallowed-language fallback leaked: ${mix.queries.map { it.text }.take(5)}",
            mix.queries.all { LanguagePolicy.allowsText(it.text, language) },
        )
        val disallowedMenu = QueryMixPolicy.mix(
            menu = listOf(QueryMixPolicy.MenuSeed("The best castle tutorial you will ever see", 1.0, "Gaming")),
            comfort = 1.0,
            formatMix = 0.5,
            count = 20,
            random = Random(7),
            allowedLanguages = language,
        )
        assertTrue(
            "off-language menu query was re-added by fallback bypass",
            disallowedMenu.queries.none { it.menuItem.contains("The best castle") },
        )
        assertTrue(disallowedMenu.queries.all { LanguagePolicy.allowsText(it.text, language) })

        val now = 1_800_000_000_000L
        val entirePool = FallbackQueryPolicy.expandedPool(0.5, 0.5)
        val recent = entirePool.map { QueryHistoryEntry(it, lastUsedAtMs = now - 1_000L) }
        val cooled = QueryMixPolicy.mix(
            menu = emptyList(),
            comfort = 0.0,
            formatMix = 0.5,
            count = 50,
            random = Random(6),
            recentEntries = recent,
            nowMs = now,
        )
        assertTrue("cooled fallback resurrected", cooled.queries.isEmpty())
    }

    @Test
    fun `restored subreddit deck respects cooldown and failed entries`() {
        val pool = (1..10).map { SubredditEntry("sub$it", "Test") }
        val deck = SubredditDeckPolicy.Deck(
            sfwPool = pool,
            cooldown = setOf("sub1", "sub2"),
            failedSubreddits = setOf("sub3"),
            random = Random(7),
            remainingSfw = listOf("sub1", "sub2", "sub3", "sub4", "sub5"),
        )
        val drawn = (1..4).mapNotNull { deck.drawSfw() }
        assertFalse(drawn.any { it in setOf("sub1", "sub2", "sub3") })
        assertTrue(drawn.containsAll(listOf("sub4", "sub5")))
        val replacement = deck.drawReplacement(
            exclude = drawn.toSet(),
            wantNsfw = false,
        )
        assertNotNull(replacement)
        assertFalse(replacement!! in setOf("sub1", "sub2", "sub3") + drawn)
    }


    @Test
    fun `bucket fallback seed topic cooldown and cross id entity name cooldown apply`() {
        val now = 5_000_000L
        val entries = listOf(
            QueryHistoryEntry(
                query = "philosophy of mathematics analysis",
                lastUsedAtMs = now - 1_000L,
                targetEntityId = 257628L,
                matchedTopic = "Philosophy of mathematics",
                normalizedEntityName = "philosophy of mathematics",
                origin = "graph",
            ),
            QueryHistoryEntry(
                query = "samsung review",
                lastUsedAtMs = now - 1_000L,
                targetEntityId = 328075L,
                matchedTopic = "Samsung",
                normalizedEntityName = "samsung",
                origin = "graph",
            ),
        )
        val matcher = GraphQueryCooldownMatcher(entries)
        // Different entity ID/kind, same normalized entity name -> blocked.
        val crossId = candidate(
            query = "philosophy of mathematics build",
            targetId = 296212L,
            entityName = "Philosophy of mathematics",
        )
        val hit = matcher.match(crossId, now)
        assertNotNull(hit)
        assertEquals("philosophy of mathematics analysis", hit!!.matchedEntryQuery)

        // BUCKET_FALLBACK with the same seed/matched topic is blocked too.
        val sameTopicBucket = candidate(
            query = "samsung documentary",
            targetId = 999L,
            entityName = "Samsung Documentary",
            topic = "Samsung",
        )
        assertNotNull(matcher.match(sameTopicBucket, now))

        // Cross-kind electron (creator + science) and patent (creator + history)
        // pairs are blocked by normalized entity-name cooldown.
        val electron = QueryHistoryEntry(
            query = "electron documentary",
            lastUsedAtMs = now - 1_000L,
            targetEntityId = 150724L,
            matchedTopic = "Electron",
            normalizedEntityName = "electron",
            origin = "graph",
        )
        val electronMatcher = GraphQueryCooldownMatcher(listOf(electron))
        val electronHit = electronMatcher.match(
            candidate(
                query = "electron analysis",
                targetId = 290009L,
                entityName = "Electron",
                path = EntitySamplingPath.BUCKET_FALLBACK,
            ),
            now,
        )
        assertNotNull(electronHit)
        assertEquals("electron documentary", electronHit!!.matchedEntryQuery)
    }

    @Test
    fun `seen video url gate blocks duplicate reddit pinball url across runs`() {
        val url = "https://www.reddit.com/r/pinball/comments/1yv6ygk/has_this_concept_been_used_in_a_pinball_machine/"
        val item = FeedItem(
            id = 1L,
            pageUrl = url,
            source = "REDDIT",
            title = "Pinball",
            creator = "u/test",
            durationSec = 12,
            discoveryQuery = "",
        )
        val firstRun = SeenUrlGate.filterFresh(listOf(item), emptySet())
        assertEquals(1, firstRun.size)
        val secondRun = SeenUrlGate.filterFresh(listOf(item), setOf(url))
        assertTrue(secondRun.isEmpty())
        assertTrue(SeenUrlGate.contains(url, setOf(url)))
    }

    @Test
    fun `reddit scoped planner honors query history cooldown`() {
        val now = 1_800_000_000_000L
        val history = listOf(
            QueryHistoryEntry(
                query = "nature",
                lastUsedAtMs = now - 1_000L,
                origin = "reddit_search",
                platform = "REDDIT",
            ),
        )
        val plan = RedditSlotPlanner.plan(
            menuSubreddits = listOf(
                RedditDiscoveryPolicy.MenuSubreddit("videos", label = "Videos", subredditQueries = listOf("nature", "space")),
            ),
            menuTopics = emptyList(),
            quota = 5,
            maxQueries = 5,
            recentHistoryEntries = history,
            nowMs = now,
        )
        val searchQueries = plan.slots.filter { it.kind == RedditSlotPlanner.SLOT_SEARCH }.map { it.query }
        assertTrue("cooled nature query re-dispatched", "nature" !in searchQueries)
    }

    @Test
    fun `ledger state round trips menu revision and staged revision`() {
        val state = DiscoveryLedgerState(
            generation = 7,
            refeedPending = true,
            stagedItems = emptyList(),
            menuRevision = 12,
            stagedMenuRevision = 11,
        )
        val decoded = DiscoveryLedger.decode(DiscoveryLedger.encode(state))
        assertEquals(12L, decoded.menuRevision)
        assertEquals(11L, decoded.stagedMenuRevision)
    }
}
