package com.example.feeder.storage

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * End-to-end protocol test of the Phase 2.8 journal: base document + journal
 * replay + compaction, including a crash between the base rewrite and the
 * journal truncation.
 */
class JournaledPoolProtocolTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Serializable
    private data class Pool(val items: List<FeedItem>)

    private val json = Json { ignoreUnknownKeys = true }
    private val backend by lazy { FileStorageBackend(temp.root) }
    private val store by lazy { StorageDocumentStore(backend) }
    private val journal by lazy { DocumentJournal(backend, StorageFiles.CANDIDATES) }

    private fun item(id: Long, played: Boolean = false) = FeedItem(
        id = id,
        pageUrl = "https://example.com/$id",
        source = "YOUTUBE",
        title = "item $id",
        creator = "creator",
        durationSec = 10,
        played = played,
    )

    private suspend fun readPool(): List<FeedItem> {
        val base = store.read(StorageFiles.CANDIDATES)?.payload
            ?.let { json.decodeFromString<Pool>(it).items }
            ?: emptyList()
        val snapshot = journal.read()
        return CandidateJournalCodec.replay(base, snapshot.entries)
    }

    @Test
    fun `journal operations replay over the base and survive a crash before truncation`() = runBlocking {
        store.write(StorageFiles.CANDIDATES, json.encodeToString(Pool(listOf(item(1)))))
        journal.append(
            listOf(
                CandidateJournalCodec.put(item(2)),
                CandidateJournalCodec.flags(played = listOf(1), rejected = emptyList(), at = 100)!!,
            ),
        )

        val before = readPool()
        assertEquals(listOf(1L, 2L), before.map { it.id })
        assertTrue(before.first().played)
        assertEquals(100L, before.first().playedAt)

        // Simulate compaction writing the base, then a crash before clear().
        store.write(StorageFiles.CANDIDATES, json.encodeToString(Pool(before)))

        val afterCrash = readPool()
        assertEquals(before.map { it.id }, afterCrash.map { it.id })
        assertEquals(2, afterCrash.size)
        assertTrue(afterCrash.first { it.id == 1L }.played)

        journal.clear()
        assertEquals(before.map { it.id }, readPool().map { it.id })
    }
}
