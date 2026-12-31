package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QueryHistoryCodecTest {

    @Test
    fun `legacy newline query history decodes with default metadata`() {
        val legacy = "inmost gameplay\nradiohead album\n\nbreaking bad review"
        val entries = QueryHistoryCodec.decode(entriesJson = null, legacyRaw = legacy)
        assertEquals(
            listOf("inmost gameplay", "radiohead album", "breaking bad review"),
            entries.map { it.query },
        )
        assertTrue(entries.all { it.lastUsedAtMs == 0L })
        assertTrue(entries.all { it.seedEntityId == 0L && it.targetEntityId == 0L })
        assertTrue(entries.all { it.matchedTopic.isEmpty() && it.domain.isEmpty() })
    }

    @Test
    fun `rich entries round trip and decode ignores unknown fields and defaults`() {
        val entries = listOf(
            QueryHistoryEntry(
                query = "minecraft gameplay",
                lastUsedAtMs = 1_700_000_000_000L,
                seedEntityId = 11,
                targetEntityId = 11,
                matchedTopic = "Minecraft",
                domain = "Gaming",
                normalizedKey = "minecraft gameplay",
                wireQuery = "minecraft gameplay",
                platform = "YOUTUBE",
                normalizedEntityName = "minecraft",
                origin = "graph",
            ),
            QueryHistoryEntry(
                query = "radiohead album",
                lastUsedAtMs = 1_700_000_100_000L,
                seedEntityId = 22,
                targetEntityId = 33,
                matchedTopic = "Radiohead",
                domain = "Music",
                normalizedKey = "radiohead album",
                wireQuery = "radiohead album",
                platform = "YOUTUBE",
                normalizedEntityName = "radiohead",
                origin = "graph",
            ),
        )
        val encoded = QueryHistoryCodec.encode(entries)
        val decoded = QueryHistoryCodec.decode(encoded, legacyRaw = null)
        assertEquals(entries, decoded)

        // New/unknown fields and omitted optional fields must stay backward compatible.
        val jsonWithUnknown = """
            [
              {
                "query": "inmost review",
                "lastUsedAtMs": 12345,
                "targetEntityId": 7,
                "futureField": "ignored"
              }
            ]
        """.trimIndent()
        val decodedUnknown = QueryHistoryCodec.decode(jsonWithUnknown, legacyRaw = null)
        assertEquals(1, decodedUnknown.size)
        val entry = decodedUnknown.first()
        assertEquals("inmost review", entry.query)
        assertEquals(12345L, entry.lastUsedAtMs)
        assertEquals(7L, entry.targetEntityId)
        assertEquals(0L, entry.seedEntityId)
        assertEquals("", entry.matchedTopic)
    }

    @Test
    fun `corrupt metadata falls back to legacy query strings and merge keeps newest`() {
        val fallback = QueryHistoryCodec.decode(
            entriesJson = "{not valid json",
            legacyRaw = "first query\nsecond query",
        )
        assertEquals(listOf("first query", "second query"), fallback.map { it.query })

        val merged = QueryHistoryCodec.merge(
            existing = listOf(
                QueryHistoryEntry("first query", lastUsedAtMs = 100, targetEntityId = 1),
                QueryHistoryEntry("second query", lastUsedAtMs = 200, targetEntityId = 2),
            ),
            incoming = listOf(
                QueryHistoryEntry("FIRST QUERY", lastUsedAtMs = 300, targetEntityId = 9),
                QueryHistoryEntry("third query", lastUsedAtMs = 400, targetEntityId = 3),
            ),
        )
        assertEquals(listOf("second query", "FIRST QUERY", "third query"), merged.map { it.query })
        assertEquals(9L, merged.first { it.query.equals("first query", ignoreCase = true) }.targetEntityId)
        assertEquals(300L, merged.first { it.query.equals("first query", ignoreCase = true) }.lastUsedAtMs)
    }
}
