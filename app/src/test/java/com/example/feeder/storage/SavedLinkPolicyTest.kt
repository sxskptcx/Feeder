package com.example.feeder.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
}
