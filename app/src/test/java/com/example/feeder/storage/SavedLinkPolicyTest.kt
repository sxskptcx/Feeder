package com.example.feeder.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import com.example.feeder.saved.SavedLinkFormat
import org.junit.Test

class SavedLinkPolicyTest {

    private fun link(
        url: String,
        title: String = "Title",
        savedAt: Long = 1L,
    ) = StoredSavedLink(
        pageUrl = url,
        title = title,
        creator = "Creator",
        source = "YOUTUBE",
        savedAt = savedAt,
    )

    @Test
    fun `add inserts the newest link first`() {
        val existing = listOf(link("https://a"), link("https://b"))
        val updated = SavedLinkPolicy.add(existing, link("https://c"))
        assertEquals(listOf("https://c", "https://a", "https://b"), updated.map { it.pageUrl })
    }

    @Test
    fun `saving the same url refreshes metadata without duplicating`() {
        val existing = listOf(link("https://a", "Old"), link("https://b"))
        val updated = SavedLinkPolicy.add(existing, link("https://a", "New", savedAt = 9L))
        assertEquals(2, updated.size)
        assertEquals("https://a", updated[0].pageUrl)
        assertEquals("New", updated[0].title)
        assertEquals(9L, updated[0].savedAt)
    }

    @Test
    fun `blank urls are ignored`() {
        val existing = listOf(link("https://a"))
        assertEquals(existing, SavedLinkPolicy.add(existing, link("   ")))
    }

    @Test
    fun `url is trimmed before storing`() {
        val updated = SavedLinkPolicy.add(emptyList(), link("  https://a  "))
        assertEquals("https://a", updated.single().pageUrl)
    }

    @Test
    fun `max entries keeps the newest links`() {
        val updated = SavedLinkPolicy.add(
            listOf(link("https://a"), link("https://b")),
            link("https://c"),
            maxEntries = 2,
        )
        assertEquals(listOf("https://c", "https://a"), updated.map { it.pageUrl })
    }

    @Test
    fun `non-positive max entries is a no-op`() {
        val existing = listOf(link("https://a"))
        assertEquals(existing, SavedLinkPolicy.add(existing, link("https://b"), maxEntries = 0))
    }

    @Test
    fun `remove deletes only the matching url`() {
        val existing = listOf(link("https://a"), link("https://b"), link("https://a"))
        val updated = SavedLinkPolicy.remove(existing, "https://a")
        assertEquals(listOf("https://b"), updated.map { it.pageUrl })
    }

    @Test
    fun `removing a blank or missing url keeps the list`() {
        val existing = listOf(link("https://a"))
        assertTrue(SavedLinkPolicy.remove(existing, "  ").size == 1)
        assertTrue(SavedLinkPolicy.remove(existing, "https://missing").size == 1)
    }

    @Test
    fun `sortForDisplay puts timestamped rows newest first and legacy rows below`() {
        val links = listOf(
            link("https://legacy-newer", savedAt = 0L),
            link("https://old", savedAt = 10L),
            link("https://legacy-older", savedAt = 0L),
            link("https://newest", savedAt = 30L),
            link("https://middle", savedAt = 20L),
        )
        val sorted = SavedLinkPolicy.sortForDisplay(links)
        assertEquals(
            listOf(
                "https://newest",
                "https://middle",
                "https://old",
                "https://legacy-newer",
                "https://legacy-older",
            ),
            sorted.map { it.pageUrl },
        )
    }

    @Test
    fun `undo restores a removed link at its original savedAt position`() {
        val oldest = link("https://oldest", savedAt = 10L)
        val middle = link("https://middle", savedAt = 20L)
        val newest = link("https://newest", savedAt = 30L)
        val without = SavedLinkPolicy.remove(listOf(newest, middle, oldest), middle.pageUrl)
        val restored = SavedLinkPolicy.restore(without, middle)
        assertEquals(
            listOf(newest, middle, oldest).map { it.pageUrl },
            SavedLinkPolicy.sortForDisplay(restored).map { it.pageUrl },
        )
        assertEquals(20L, restored.first { it.pageUrl == middle.pageUrl }.savedAt)
    }

    @Test
    fun `mergeMetadata fills blanks without overwriting known values or moving rows`() {
        val original = link("https://a", title = "", savedAt = 10L).copy(
            creator = "Known creator",
            durationMs = 5_000L,
            thumbnailUrl = "https://img/original.jpg",
            localThumbPath = "pinned.jpg",
        )
        val other = link("https://b", savedAt = 20L)
        val merged = SavedLinkPolicy.mergeMetadata(
            existing = listOf(other, original),
            pageUrl = original.pageUrl,
            update = original.copy(
                title = "Filled title",
                creator = "Other creator",
                durationMs = 99_000L,
                viewCount = 12_000L,
                likeCount = 34L,
                thumbnailUrl = "https://img/new.jpg",
                localThumbPath = null,
                metadataFetchedAt = 777L,
            ),
        )
        assertEquals(listOf("https://b", "https://a"), merged.map { it.pageUrl })
        val row = merged[1]
        assertEquals("Filled title", row.title)
        assertEquals("Known creator", row.creator)
        assertEquals(5_000L, row.durationMs)
        assertEquals(12_000L, row.viewCount)
        assertEquals(34L, row.likeCount)
        assertEquals("https://img/original.jpg", row.thumbnailUrl)
        assertEquals("pinned.jpg", row.localThumbPath)
        assertEquals(777L, row.metadataFetchedAt)
        assertEquals(10L, row.savedAt)
    }

    @Test
    fun `needsBackfill detects missing thumbnail or metadata`() {
        val complete = link("https://a").copy(
            thumbnailUrl = "https://img/x.jpg",
            durationMs = 1_000L,
            viewCount = 1L,
            likeCount = 1L,
        )
        assertTrue(!SavedLinkPolicy.needsBackfill(complete))
        assertTrue(SavedLinkPolicy.needsBackfill(complete.copy(thumbnailUrl = null)))
        assertTrue(SavedLinkPolicy.needsBackfill(complete.copy(title = "")))
        assertTrue(SavedLinkPolicy.needsBackfill(complete.copy(durationMs = null)))
        assertTrue(SavedLinkPolicy.needsBackfill(complete.copy(viewCount = null)))
        assertTrue(SavedLinkPolicy.needsBackfill(complete.copy(likeCount = null)))
    }

    @Test
    fun `legacy saved_links_json decodes with safe defaults`() {
        val legacy = """
            {"items":[
              {"pageUrl":"https://www.youtube.com/watch?v=abc","title":"Old","creator":"C","source":"YOUTUBE"},
              {"pageUrl":"https://x.com/a/status/1","title":"Old X","creator":"","source":"","savedAt":0}
            ]}
        """.trimIndent()
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val items = json.parseToJsonElement(legacy)
            .let { it as kotlinx.serialization.json.JsonObject }
            .getValue("items") as kotlinx.serialization.json.JsonArray
        val decoded = items.map {
            json.decodeFromJsonElement(StoredSavedLink.serializer(), it)
        }
        assertEquals(2, decoded.size)
        val first = decoded[0]
        assertEquals("Old", first.title)
        assertEquals(0L, first.savedAt)
        org.junit.Assert.assertNull(first.platform)
        org.junit.Assert.assertNull(first.thumbnailUrl)
        org.junit.Assert.assertNull(first.localThumbPath)
        org.junit.Assert.assertNull(first.durationMs)
        org.junit.Assert.assertNull(first.viewCount)
        org.junit.Assert.assertNull(first.likeCount)
        org.junit.Assert.assertNull(first.creatorHandle)
        assertEquals(0L, first.metadataFetchedAt)
        assertEquals(SourcePlatform.YOUTUBE, SavedLinkFormat.inferPlatform(first))
    }
}
