package com.example.feeder.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchIndexTest {

    @Test
    fun `tokenizer lowercases, splits punctuation and drops stop words`() {
        assertEquals(
            listOf("rain", "world", "speedrun"),
            SearchIndex.tokenize("The Rain-World: SPEEDRUN!"),
        )
        assertEquals(emptyList<String>(), SearchIndex.tokenize("the and of"))
        assertEquals(emptyList<String>(), SearchIndex.tokenize("  "))
    }

    @Test
    fun `unicode letters and digits are kept`() {
        assertEquals(listOf("café", "2026"), SearchIndex.tokenize("Café 2026"))
    }

    @Test
    fun `query terms are prefixes and all must match`() {
        val index = SearchIndex()
        index.add("1", "eat", "underground cloud rap mixtape")
        index.add("2", "eat", "cloud documentary")
        index.add("3", "menu", "underground gardening")
        assertEquals(listOf("1"), index.search("under cloud").map { it.id })
        assertTrue(index.search("cloud banana").isEmpty())
    }

    @Test
    fun `exact term outranks a longer prefix match`() {
        val index = SearchIndex()
        index.add("exact", "eat", "cloud")
        index.add("prefix", "eat", "clouds")
        val hits = index.search("cloud")
        assertEquals("exact", hits.first().id)
        assertTrue(hits.first().score > hits.last().score)
    }

    @Test
    fun `adding the same id replaces its terms`() {
        val index = SearchIndex()
        index.add("1", "eat", "alpha")
        index.add("1", "eat", "beta")
        assertTrue(index.search("alpha").isEmpty())
        assertEquals(listOf("1"), index.search("beta").map { it.id })
        assertEquals(1, index.size)
    }

    @Test
    fun `remove deletes the document from every posting`() {
        val index = SearchIndex()
        index.add("1", "eat", "shared term")
        index.add("2", "eat", "shared other")
        index.remove("1")
        assertEquals(listOf("2"), index.search("shared").map { it.id })
        index.remove("2")
        assertTrue(index.search("shared").isEmpty())
    }

    @Test
    fun `empty query and zero limit return nothing`() {
        val index = SearchIndex()
        index.add("1", "eat", "anything")
        assertTrue(index.search("").isEmpty())
        assertTrue(index.search("the").isEmpty())
        assertTrue(index.search("anything", limit = 0).isEmpty())
    }

    @Test
    fun `equal scores are ordered by id`() {
        val index = SearchIndex()
        index.add("b", "eat", "same")
        index.add("a", "eat", "same")
        assertEquals(listOf("a", "b"), index.search("same").map { it.id })
    }
}
