package com.example.feeder.feed

import org.junit.Assert.assertEquals
import org.junit.Test

class FeedServeOrderPolicyTest {

    @Test
    fun `later fast success appends then earlier ready success takes reserved slot`() {
        val items = mutableListOf("current")
        val later = FeedServeOrderPolicy.insertionIndex(
            feedSize = items.size,
            settledPage = 0,
            estimatedPage = 2,
        )
        items.add(later, "reddit")
        assertEquals(listOf("current", "reddit"), items)

        val earlier = FeedServeOrderPolicy.insertionIndex(
            feedSize = items.size,
            settledPage = 0,
            estimatedPage = 1,
        )
        items.add(earlier, "youtube")
        assertEquals(listOf("current", "youtube", "reddit"), items)
    }

    @Test
    fun `settled and previously watched pages never move`() {
        val insertion = FeedServeOrderPolicy.insertionIndex(
            feedSize = 4,
            settledPage = 2,
            estimatedPage = 1,
        )
        assertEquals(3, insertion)
    }

    @Test
    fun `hostile indices are clamped to the list`() {
        assertEquals(0, FeedServeOrderPolicy.insertionIndex(0, 0, -10))
        assertEquals(3, FeedServeOrderPolicy.insertionIndex(3, 0, 99))
    }
}
