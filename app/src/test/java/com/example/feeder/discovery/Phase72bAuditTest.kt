package com.example.feeder.discovery

import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class Phase72bAuditTest {

    @Test
    fun `subreddit history window is newest live reddit targets sorted by timestamp`() {
        val now = 1_800_000_000_000L
        val entries = (1..210).map { i ->
            QueryHistoryEntry(
                query = "r/sub$i",
                lastUsedAtMs = now - 1_000L - (210 - i) * 10L,
                platform = "REDDIT",
                subreddit = "sub$i",
                origin = "reddit_browse",
            )
        } + listOf(
            QueryHistoryEntry(
                query = "r/expired",
                lastUsedAtMs = now - QueryHistoryCodec.TTL_MS - 1_000L,
                platform = "REDDIT",
                subreddit = "expired",
                origin = "reddit_browse",
            ),
            QueryHistoryEntry(
                query = "r/other",
                lastUsedAtMs = now,
                platform = "REDDIT",
                subreddit = "other",
                origin = "reddit_browse",
            ),
            QueryHistoryEntry(
                query = "sub1stale",
                lastUsedAtMs = now - 5_000_000L,
                platform = "REDDIT",
                subreddit = "sub1",
                origin = "reddit_browse",
            ),
        )
        // Shuffle insertion order: window must be chosen by lastUsedAtMs.
        val history = QueryHistoryCodec.subredditHistory(
            entries = entries.shuffled(Random(7)),
            nowMs = now,
            window = QueryHistoryStore.SUBREDDIT_HISTORY_WINDOW,
        )
        assertEquals(120, history.size)
        assertEquals("other", history.first())
        assertTrue("sub210" in history)
        assertTrue("sub92" in history)
        assertFalse("sub91" in history)
        assertFalse("expired" in history)
        assertEquals(120, QueryHistoryStore.SUBREDDIT_HISTORY_WINDOW)
    }

    @Test
    fun `repeated reddit target refresh updates timestamp without growing entry count`() {
        val now = 1_800_000_000_000L
        val first = QueryHistoryEntry(
            query = "r/pinball",
            lastUsedAtMs = now - 60_000L,
            normalizedKey = QueryHistoryCodec.normalizedKey("r/pinball"),
            platform = "REDDIT",
            subreddit = "pinball",
            origin = "reddit_browse",
        )
        val refresh = first.copy(lastUsedAtMs = now)
        val merged = QueryHistoryCodec.merge(listOf(first), listOf(refresh))
        assertEquals(1, merged.size)
        assertEquals(now, merged.single().lastUsedAtMs)
    }

    @Test
    fun `menu backup guard rejects stale or deleted menu fallback`() {
        val oldHash = "sha-old"
        val newHash = "sha-new"
        assertFalse(MenuRecoveryPolicy.shouldRejectBackup(false, oldHash, newHash, false))
        // Crash before latest write verified: backup still matches latest saved.
        assertFalse(MenuRecoveryPolicy.shouldRejectBackup(true, oldHash, oldHash, false))
        // Latest menu was saved (newHash) but current corrupted -> backup stale.
        assertTrue(MenuRecoveryPolicy.shouldRejectBackup(true, oldHash, newHash, false))
        // Persisted empty menu must never be resurrected from any backup.
        assertTrue(MenuRecoveryPolicy.shouldRejectBackup(true, newHash, newHash, true))
        // Legacy backup without any guard hash is filtered by tombstones.
        assertFalse(MenuRecoveryPolicy.shouldRejectBackup(true, oldHash, "", false))
    }

    @Test
    fun `tombstoned menu items are dropped from restored or backup profiles`() {
        val tombstones = MenuTopicTombstones.ofTopics(listOf("Samsung", "Yung Lean"))
        val profile = StoredUserProfile(
            menuItems = listOf(
                StoredMenuItem(id = "1", topic = "Samsung"),
                StoredMenuItem(id = "2", topic = "Yung Lean"),
                StoredMenuItem(id = "3", topic = "Samsung Galaxy"),
                StoredMenuItem(id = "4", topic = "Dune"),
            ),
        )
        val (filtered, removed) = MenuRecoveryPolicy.filterTombstoned(profile, tombstones)
        assertEquals(2, removed)
        assertEquals(listOf("3", "4"), filtered.menuItems.map { it.id })
        // No tombstones -> untouched.
        val (same, none) = MenuRecoveryPolicy.filterTombstoned(profile, MenuTopicTombstones.EMPTY)
        assertEquals(0, none)
        assertEquals(profile, same)
    }

    @Test
    fun `rolling target window does not exhaust 400 subreddit pool across consecutive refeeds`() {
        val pool = (1..400).map { SubredditEntry("sub$it", "Test") }
        val now = 1_800_000_000_000L
        var historyEntries = emptyList<QueryHistoryEntry>()
        val drawnAll = ArrayList<String>()
        repeat(6) { run ->
            val excluded = QueryHistoryCodec.subredditHistory(
                entries = historyEntries,
                nowMs = now + run * 60_000L,
                window = QueryHistoryStore.SUBREDDIT_HISTORY_WINDOW,
            )
            val deck = SubredditDeckPolicy.Deck(
                sfwPool = pool,
                cooldown = excluded,
                random = Random(100 + run),
            )
            val drawn = (1..36).mapNotNull { deck.drawSfw() }
            assertEquals(36, drawn.size)
            assertEquals(36, drawn.distinct().size)
            assertTrue(drawn.none { it in excluded })
            drawnAll += drawn
            historyEntries = historyEntries + drawn.mapIndexed { idx, sub ->
                QueryHistoryEntry(
                    query = "r/$sub",
                    lastUsedAtMs = now + run * 60_000L + idx,
                    normalizedKey = QueryHistoryCodec.normalizedKey("r/$sub"),
                    platform = "REDDIT",
                    subreddit = sub,
                    origin = "reddit_browse",
                )
            }
        }
        // Runs 1..4 are 144 unique targets: the 120-target window excludes
        // every prior run for 3+ consecutive runs. The 400-sub curated pool
        // still has 280 eligible members (never exhausted).
        assertEquals(144, drawnAll.take(144).distinct().size)
        assertEquals(216, drawnAll.size)
    }

    @Test
    fun `source plan stops without wrap around for X and Instagram`() {
        val queries = (1..13).map { i ->
            QueryMixPolicy.Query("fresh topic $i", 0.5, QueryMixPolicy.REASON_GRAPH)
        }
        val attempted = queries.map { QueryHistoryCodec.normalizedKey(it.text) }
        for (source in listOf("X", "INSTAGRAM")) {
            val plan = SourceFetchPlanPolicy.plan(
                source = source,
                quota = 13,
                queries = queries,
                random = Random(9),
                attemptedQueries = attempted,
            )
            assertTrue("$source must not wrap around", plan.queries.isEmpty())
        }
    }
}
