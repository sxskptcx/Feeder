package com.example.feeder.feed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FeedFailurePolicyTest {

    @Test
    fun removesTheFailedPageAndTargetsTheNextVisiblePage() {
        val removal = FeedFailurePolicy.planRemoval(listOf("a", "b", "c")) { it == "b" }
        assertEquals(listOf("a", "c"), removal?.remaining)
        assertEquals(1, removal?.targetPage)
    }

    @Test
    fun removingTheLastPageClampsToTheNewLastPage() {
        val removal = FeedFailurePolicy.planRemoval(listOf("a", "b")) { it == "b" }
        assertEquals(listOf("a"), removal?.remaining)
        assertEquals(0, removal?.targetPage)

        val single = FeedFailurePolicy.planRemoval(listOf("a")) { it == "a" }
        assertEquals(emptyList<String>(), single?.remaining)
        assertEquals(0, single?.targetPage)
    }

    @Test
    fun missingPageIsANoOp() {
        assertNull(FeedFailurePolicy.planRemoval(listOf("a", "b")) { it == "missing" })
        assertNull(FeedFailurePolicy.planRemoval(emptyList<String>()) { true })
    }
}
