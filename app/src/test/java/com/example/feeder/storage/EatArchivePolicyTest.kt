package com.example.feeder.storage

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant

/** Monthly eat archiving: bucketing, cutoff, idempotent merge, hostile timestamps. */
class EatArchivePolicyTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun event(
        pageUrl: String,
        timestamp: Long,
        videoId: String = pageUrl.hashCode().toString(),
    ) = StoredEatEvent(
        videoId = videoId,
        platform = "YOUTUBE",
        pageUrl = pageUrl,
        title = "t",
        creator = "c",
        timestamp = timestamp,
        foodEmoji = "🍕",
    )

    private fun utc(year: Int, month: Int, day: Int): Long =
        Instant.parse("%04d-%02d-%02dT12:00:00Z".format(year, month, day)).toEpochMilli()

    private fun utcMidnight(year: Int, month: Int, day: Int): Long =
        Instant.parse("%04d-%02d-%02dT00:00:00Z".format(year, month, day)).toEpochMilli()

    @Test
    fun `archive names are strict and canonical`() {
        assertTrue(EatArchivePolicy.isArchiveName("eat_archive-2026-01.json"))
        assertTrue(EatArchivePolicy.isArchiveName("eat_archive-1999-12.json"))
        assertFalse(EatArchivePolicy.isArchiveName("eat_archive-2026-13.json"))
        assertFalse(EatArchivePolicy.isArchiveName("eat_archive-2026-00.json"))
        assertFalse(EatArchivePolicy.isArchiveName("eat_archive-2026-1.json"))
        assertFalse(EatArchivePolicy.isArchiveName("eat_archive-2026-01.json.bak"))
        assertFalse(EatArchivePolicy.isArchiveName("eat_events.json"))
        assertFalse(EatArchivePolicy.isArchiveName("../eat_archive-2026-01.json"))
        assertEquals("eat_archive-2026-07.json", EatArchivePolicy.archiveName("2026-07"))
    }

    @Test
    fun `monthKey uses UTC and rejects unusable timestamps`() {
        // 2026-01-01T00:30Z is still January even if the device is west of UTC.
        assertEquals("2026-01", EatArchivePolicy.monthKeyOrNull(utc(2026, 1, 1)))
        assertEquals("2025-12", EatArchivePolicy.monthKeyOrNull(utc(2025, 12, 31)))
        assertNull(EatArchivePolicy.monthKeyOrNull(Long.MAX_VALUE))
        assertNull(EatArchivePolicy.monthKeyOrNull(Long.MIN_VALUE))
    }

    @Test
    fun `cutoff keeps current and previous month`() {
        val now = utc(2026, 12, 15)
        // Start of November: December + November stay hot, October archives.
        assertEquals(utcMidnight(2026, 11, 1), EatArchivePolicy.hotCutoffMs(now))
        // Month boundary: on the first of the month the previous month is still hot.
        assertEquals(utcMidnight(2026, 11, 1), EatArchivePolicy.hotCutoffMs(utc(2026, 12, 1)))
        // One month only.
        assertEquals(utcMidnight(2026, 12, 1), EatArchivePolicy.hotCutoffMs(now, keepMonths = 1))
        // Invalid values clamp instead of throwing.
        assertEquals(utcMidnight(2026, 12, 1), EatArchivePolicy.hotCutoffMs(now, keepMonths = 0))
    }

    @Test
    fun `split separates old events per month and keeps the hot tail`() {
        val cutoff = utc(2026, 11, 1)
        val events = listOf(
            event("a", utc(2026, 12, 2)),
            event("b", utc(2026, 10, 5)),
            event("c", utc(2026, 10, 9)),
            event("d", utc(2025, 12, 31)),
            event("e", utc(2026, 11, 3)),
        )
        val split = EatArchivePolicy.splitForArchive(events, cutoff)
        assertEquals(listOf("a", "e"), split.hot.map { it.pageUrl })
        assertEquals(setOf("2026-10", "2025-12"), split.archive.keys)
        assertEquals(listOf("b", "c"), split.archive.getValue("2026-10").map { it.pageUrl })
        assertEquals(listOf("d"), split.archive.getValue("2025-12").map { it.pageUrl })
    }

    @Test
    fun `split keeps events with hostile timestamps hot instead of losing them`() {
        val cutoff = utc(2026, 11, 1)
        val split = EatArchivePolicy.splitForArchive(
            listOf(event("bad", Long.MIN_VALUE), event("old", utc(2020, 1, 1))),
            cutoff,
        )
        assertEquals(listOf("bad"), split.hot.map { it.pageUrl })
        assertEquals(listOf("old"), split.archive.values.flatten().map { it.pageUrl })
    }

    @Test
    fun `empty and all-hot splits are no-ops`() {
        assertFalse(EatArchivePolicy.splitForArchive(emptyList(), 0L).hasArchive)
        val split = EatArchivePolicy.splitForArchive(
            listOf(event("a", utc(2026, 12, 1))),
            utc(2026, 11, 1),
        )
        assertFalse(split.hasArchive)
        assertEquals(1, split.hot.size)
    }

    @Test
    fun `merge is idempotent ordered and deduplicates by identity`() {
        val a = event("a", 100)
        val b = event("b", 200)
        val merged = EatArchivePolicy.merge(listOf(b), listOf(a, b))
        assertEquals(listOf(a, b), merged)
        // Re-merging the same data (crash between shard and hot write) is stable.
        assertEquals(merged, EatArchivePolicy.merge(merged, listOf(a, b)))
        // Different timestamps for the same video are distinct signals.
        val again = event("a", 300)
        assertEquals(listOf(a, b, again), EatArchivePolicy.merge(merged, listOf(again)))
    }

    @Test
    fun `crash between shard and hot rewrite never loses or duplicates an eat`() = runBlocking {
        val json = Json
        val serializer = ListSerializer(StoredEatEvent.serializer())
        fun encode(events: List<StoredEatEvent>) = json.encodeToString(serializer, events)
        fun decode(text: String?) =
            text?.let { json.decodeFromString(serializer, it) } ?: emptyList()

        val store = StorageDocumentStore(FileStorageBackend(temp.root))
        val old = (1..3).map { event("old$it", utc(2025, 11, it)) }
        val fresh = event("fresh", utc(2026, 12, 1))

        // The shard write succeeded, then the process died before the hot
        // document was rewritten: both copies still contain the old events.
        store.write("eat_archive-2025-11.json", encode(old))
        store.write(StorageFiles.EAT_EVENTS, encode(old + fresh))

        // Read path: hot + shard merged by identity = exactly the original log.
        var loaded = emptyList<StoredEatEvent>()
        for (name in StorageFiles.dataFilesIn(temp.root.listFiles()!!.map { it.name })) {
            loaded = EatArchivePolicy.merge(loaded, decode(store.read(name)?.payload))
        }
        assertEquals((old + fresh).map { EatArchivePolicy.eventKey(it) },
            loaded.map { EatArchivePolicy.eventKey(it) })
        assertEquals(4, loaded.size)

        // Next append re-archives: the shard stays deduplicated and the hot log
        // shrinks to the fresh events only.
        val cutoff = EatArchivePolicy.hotCutoffMs(utc(2026, 12, 15))
        val split = EatArchivePolicy.splitForArchive(loaded, cutoff)
        val shard = EatArchivePolicy.merge(decode(store.read("eat_archive-2025-11.json")?.payload), split.archive.getValue("2025-11"))
        assertEquals(3, shard.size)
        assertEquals(listOf("fresh"), split.hot.map { it.pageUrl })
    }
}
