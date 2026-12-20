package com.example.feeder.feed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrefetchPolicyTest {

    @Test
    fun `prefetch ahead is eight pages and target includes current page`() {
        assertEquals(8, PrefetchPolicy.AHEAD)
        assertEquals(9, PrefetchPolicy.targetSize(0))
        assertEquals(12, PrefetchPolicy.targetSize(3))
        assertEquals(9, PrefetchPolicy.targetSize(-4))
        assertEquals(1, PrefetchPolicy.targetSize(0, ahead = -2))
    }

    @Test
    fun `needs items only while below the window target`() {
        assertTrue(PrefetchPolicy.needsItems(feedSize = 0, currentPage = 0))
        assertTrue(PrefetchPolicy.needsItems(feedSize = 8, currentPage = 0))
        assertFalse(PrefetchPolicy.needsItems(feedSize = 9, currentPage = 0))
        assertTrue(PrefetchPolicy.needsItems(feedSize = 9, currentPage = 1))
        assertFalse(PrefetchPolicy.needsItems(feedSize = 10, currentPage = 1))
    }

    @Test
    fun `placeholder slots fill the open window bounded by candidates`() {
        assertEquals(8, PrefetchPolicy.placeholderSlots(feedSize = 1, currentPage = 0, availableCandidates = 50))
        assertEquals(2, PrefetchPolicy.placeholderSlots(feedSize = 1, currentPage = 0, availableCandidates = 2))
        assertEquals(0, PrefetchPolicy.placeholderSlots(feedSize = 1, currentPage = 0, availableCandidates = 0))
        assertEquals(0, PrefetchPolicy.placeholderSlots(feedSize = 9, currentPage = 0, availableCandidates = 50))
        assertEquals(7, PrefetchPolicy.placeholderSlots(feedSize = 3, currentPage = 1, availableCandidates = 50))
        assertEquals(0, PrefetchPolicy.placeholderSlots(feedSize = 1, currentPage = 0, availableCandidates = 50, ahead = 0))
    }

    @Test
    fun `semantic drain requires foreground open window and pending work`() {
        assertTrue(
            PrefetchPolicy.shouldDrainSemantics(
                feedSize = 2, currentPage = 0, pending = 4, foreground = true,
            ),
        )
        assertFalse(
            PrefetchPolicy.shouldDrainSemantics(
                feedSize = 2, currentPage = 0, pending = 4, foreground = false,
            ),
        )
        assertFalse(
            PrefetchPolicy.shouldDrainSemantics(
                feedSize = 2, currentPage = 0, pending = 0, foreground = true,
            ),
        )
        assertFalse(
            PrefetchPolicy.shouldDrainSemantics(
                feedSize = 9, currentPage = 0, pending = 4, foreground = true,
            ),
        )
        // Swiping one page reopens the window.
        assertTrue(
            PrefetchPolicy.shouldDrainSemantics(
                feedSize = 9, currentPage = 1, pending = 4, foreground = true,
            ),
        )
    }
}
