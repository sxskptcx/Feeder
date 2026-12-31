package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.MenuItemKind
import com.example.feeder.storage.SourcePlatform
import com.example.feeder.storage.StoredAppSettings
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import com.example.feeder.storage.TimeRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrefetchBufferPolicyTest {
    private val baseProfile = StoredUserProfile(
        menuItems = listOf(
            StoredMenuItem(
                id = "m1", topic = "Dune", weight = 0.8f.toDouble(), category = "Film & TV",
                kind = MenuItemKind.TOPIC,
            ),
            StoredMenuItem(
                id = "c1", topic = "@creator", weight = 0.4, kind = MenuItemKind.CREATOR,
                platform = SourcePlatform.YOUTUBE, targetHandle = "@creator",
            ),
        ),
        comfortMix = 0.5,
        formatMix = 0.4,
        popularityMix = 0.5,
        noveltyMix = 0.5,
        timeRange = TimeRange.YEAR,
    )
    private val baseSettings = StoredAppSettings(
        allowedLanguages = emptyList(),
        sourceWeights = mapOf(
            "YOUTUBE" to 1.0, "REDDIT" to 1.0, "X" to 1.0, "INSTAGRAM" to 1.0, "TIKTOK" to 1.0,
        ),
        blacklistedTopics = listOf("spoilers"),
    )
    private val baseWeights = mapOf(
        "YOUTUBE" to 1.0, "REDDIT" to 1.0, "X" to 1.0, "INSTAGRAM" to 1.0, "TIKTOK" to 1.0,
    )
    private val targets = mapOf("YOUTUBE" to 2, "INSTAGRAM" to 1, "TIKTOK" to 1)

    private fun item(source: String, url: String, query: String) = FeedItem(
        id = 0L, pageUrl = url, source = source, title = "T", creator = "C",
        durationSec = 10, discoveryQuery = query,
    )

    private fun entry(source: String, url: String, query: String, history: List<QueryHistoryEntry> = emptyList()) =
        PrefetchBufferedEntry(item(source, url, query), history)

    private fun validState(now: Long = 10_000L) = PrefetchBufferState(
        menuRevision = 7L,
        fingerprint = PrefetchBufferPolicy.fingerprint(baseProfile, baseSettings, baseWeights),
        builtAtMs = now,
        updatedAtMs = now,
        expiresAtMs = now + PrefetchBufferPolicy.TTL_MS,
        capacity = 4,
        items = listOf(
            entry("YOUTUBE", "https://youtube.com/watch?v=aaaaaaaaaaa", "dune review"),
            entry("YOUTUBE", "https://youtube.com/watch?v=bbbbbbbbbbb", "dune trailer"),
            entry("INSTAGRAM", "https://www.instagram.com/reel/ABC123/", "dune scene"),
            entry("TIKTOK", "https://www.tiktok.com/@a/video/123", "dune edit"),
        ),
    )

    @Test
    fun `fingerprint changes on menu dials settings weights but ignores eat stats`() {
        val base = PrefetchBufferPolicy.fingerprint(baseProfile, baseSettings, baseWeights)
        assertEquals(base, PrefetchBufferPolicy.fingerprint(baseProfile.copy(totalEats = 99), baseSettings, baseWeights))
        assertEquals(
            base,
            PrefetchBufferPolicy.fingerprint(
                baseProfile.copy(menuItems = baseProfile.menuItems.map { it.copy(eatCount = 4, lastEaten = 55) }),
                baseSettings,
                baseWeights,
            ),
        )
        assertNotEquals(base, PrefetchBufferPolicy.fingerprint(baseProfile.copy(comfortMix = 0.7), baseSettings, baseWeights))
        assertNotEquals(base, PrefetchBufferPolicy.fingerprint(baseProfile.copy(timeRange = TimeRange.MONTH), baseSettings, baseWeights))
        assertNotEquals(
            base,
            PrefetchBufferPolicy.fingerprint(
                baseProfile.copy(menuItems = listOf(baseProfile.menuItems.first().copy(topic = "Dune Messiah"))),
                baseSettings, baseWeights,
            ),
        )
        assertNotEquals(base, PrefetchBufferPolicy.fingerprint(baseProfile, baseSettings.copy(blacklistedTopics = listOf("x")), baseWeights))
        assertNotEquals(base, PrefetchBufferPolicy.fingerprint(baseProfile, baseSettings.copy(allowedLanguages = listOf("en")), baseWeights))
        assertNotEquals(base, PrefetchBufferPolicy.fingerprint(baseProfile, baseSettings, baseWeights + ("X" to 0.0)))
        assertNotEquals(base, PrefetchBufferPolicy.fingerprint(baseProfile, baseSettings.copy(hideAiGenerated = true), baseWeights))
    }

    @Test
    fun `target slots only include active prefetch sources and never reddit`() {
        val slots = PrefetchBufferPolicy.targetSlots(baseWeights)
        assertEquals(listOf("YOUTUBE", "INSTAGRAM", "X", "TIKTOK"), slots.keys.toList())
        assertEquals(10, slots["YOUTUBE"])
        assertEquals(9, slots["INSTAGRAM"])
        assertEquals(9, slots["X"])
        assertEquals(9, slots["TIKTOK"])
        assertFalse("REDDIT" in slots)
        val muted = PrefetchBufferPolicy.targetSlots(baseWeights + ("TIKTOK" to 0.0))
        assertFalse("TIKTOK" in muted)
    }

    @Test
    fun `validation rejects revision fingerprint ttl capacity source and item problems`() {
        val state = validState()
        val fingerprint = state.fingerprint
        assertNull(PrefetchBufferPolicy.validationFailure(state, 7L, fingerprint, targets, 10_000L))
        assertEquals("menu_revision", PrefetchBufferPolicy.validationFailure(state, 8L, fingerprint, targets, 10_000L))
        assertEquals("fingerprint", PrefetchBufferPolicy.validationFailure(state, 7L, "other", targets, 10_000L))
        assertEquals("capacity", PrefetchBufferPolicy.validationFailure(state.copy(capacity = 5), 7L, fingerprint, targets, 10_000L))
        assertEquals(
            "expired",
            PrefetchBufferPolicy.validationFailure(state, 7L, fingerprint, targets, state.expiresAtMs),
        )
        assertEquals("empty", PrefetchBufferPolicy.validationFailure(state.copy(items = emptyList()), 7L, fingerprint, targets, 10_000L))
        assertEquals(
            "source",
            PrefetchBufferPolicy.validationFailure(
                state.copy(items = listOf(entry("REDDIT", "https://reddit.com/r/x/comments/1", "dune"))),
                7L, fingerprint, targets, 10_000L,
            ),
        )
        assertEquals(
            "item",
            PrefetchBufferPolicy.validationFailure(
                state.copy(items = listOf(entry("YOUTUBE", "https://youtube.com/watch?v=aaaaaaaaaaa", "q").copy(
                    item = item("YOUTUBE", "https://youtube.com/watch?v=aaaaaaaaaaa", "q").copy(played = true),
                ))),
                7L, fingerprint, targets, 10_000L,
            ),
        )
        assertEquals(
            "source_capacity",
            PrefetchBufferPolicy.validationFailure(
                state.copy(items = listOf(
                    entry("YOUTUBE", "https://youtube.com/watch?v=aaaaaaaaaaa", "q1"),
                    entry("YOUTUBE", "https://youtube.com/watch?v=bbbbbbbbbbb", "q2"),
                    entry("YOUTUBE", "https://youtube.com/watch?v=ccccccccccc", "q3"),
                )),
                7L, fingerprint, targets, 10_000L,
            ),
        )
    }

    @Test
    fun `prepare swap groups partial buffer sources and keeps source matched history only`() {
        val ytEntry = entry(
            "YOUTUBE", "https://youtube.com/watch?v=aaaaaaaaaaa", "dune review",
            listOf(
                QueryHistoryEntry(
                    query = "dune review", normalizedKey = "dune review", platform = "YOUTUBE",
                    resultUrls = listOf("https://youtube.com/watch?v=aaaaaaaaaaa"),
                ),
                QueryHistoryEntry(
                    query = "dune review", normalizedKey = "dune review", platform = "X",
                ),
            ),
        )
        val igEntry = entry(
            "INSTAGRAM", "https://www.instagram.com/reel/ABC123/", "dune scene",
            listOf(
                QueryHistoryEntry(
                    query = "dune scene", normalizedKey = "dune scene", platform = "INSTAGRAM",
                    resultUrls = listOf("https://www.instagram.com/reel/ABC123/"),
                ),
            ),
        )
        val state = validState().copy(items = listOf(ytEntry, igEntry))
        val fp = state.fingerprint
        val plan = PrefetchBufferPolicy.prepareSwap(state, 7L, fp, targets, 10_000L)!!
        assertEquals(listOf("YOUTUBE", "INSTAGRAM", "TIKTOK"), plan.sources)
        assertEquals(1, plan.itemsBySource["YOUTUBE"]!!.size)
        assertEquals(1, plan.itemsBySource["INSTAGRAM"]!!.size)
        assertTrue(plan.itemsBySource["TIKTOK"]!!.isEmpty())
        assertEquals(2, plan.historyEntries.size)
        assertEquals(setOf("YOUTUBE", "INSTAGRAM"), plan.historyEntries.map { it.platform }.toSet())
        assertEquals(2, plan.itemCount)
        assertNull(PrefetchBufferPolicy.prepareSwap(state, 8L, fp, targets, 10_000L))
        assertTrue(PrefetchBufferPolicy.isValid(state, 7L, fp, targets, 10_000L))
        assertFalse(PrefetchBufferPolicy.isComplete(state, targets))
    }

    @Test
    fun `codec round trip preserves per item history and cancel token invalidates`() {
        val state = validState().copy(
            items = listOf(
                entry(
                    "YOUTUBE", "https://youtube.com/watch?v=aaaaaaaaaaa", "dune review",
                    listOf(QueryHistoryEntry(query = "dune review", normalizedKey = "dune review", platform = "YOUTUBE")),
                ),
            ),
        )
        assertEquals(state, PrefetchBufferPolicy.decode(PrefetchBufferPolicy.encode(state)))
        assertEquals(PrefetchBufferState(), PrefetchBufferPolicy.decode("{broken"))
        val token = PrefetchCancelToken()
        val start = token.current()
        assertFalse(token.isCancelled(start))
        token.bump()
        assertTrue(token.isCancelled(start))
        assertFalse(token.isCancelled(token.current()))
    }
}
