package com.example.feeder.ai

import com.example.feeder.storage.StoredUserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CookReviewPolicyTest {

    private val output = MenuRebuildOutput(
        baseGeneration = 0,
        categories = listOf("Gaming", "Animals"),
        items = listOf(
            MenuRebuildItem("minecraft", "Gaming", 3, 0.8),
            MenuRebuildItem("dog and cat", "Animals", 2, 0.6),
        ),
    )

    private val proposal = CookProposal(
        id = "c1",
        trigger = "manual",
        startedAt = 0,
        finishedAt = 10,
        eats = 5,
        batches = 0,
        modelId = "m",
        promptIds = listOf("menu-rebuild.v2"),
        menuBefore = StoredUserProfile(),
        menuOutput = output,
        menuPlan = MenuRebuildPolicy.plan(
            StoredUserProfile(),
            output,
            emptyList(),
            nowMs = 10,
        ),
        menuSkipped = emptyList(),
    )

    @Test
    fun allTopicsIsCanonical() {
        assertEquals(setOf("minecraft", "dog and cat"), CookReviewPolicy.allTopics(proposal))
    }

    @Test
    fun reviewedMenuFiltersAndAppliesOverrides() {
        val review = CookReview(
            acceptedTopics = setOf("minecraft", "dog and cat"),
            categoryOverrides = mapOf("minecraft" to "Blocks"),
        )
        val menu = CookReviewPolicy.reviewedMenu(proposal, review)!!
        assertEquals(listOf("Animals", "Blocks"), menu.categories)
        assertEquals("Blocks", menu.items.first().category)

        val onlyOne = CookReviewPolicy.reviewedMenu(
            proposal,
            review.copy(acceptedTopics = setOf("minecraft")),
        )!!
        assertEquals(1, onlyOne.items.size)
        assertEquals(listOf("Blocks"), onlyOne.categories)

        assertNull(
            CookReviewPolicy.reviewedMenu(proposal, review.copy(acceptedTopics = emptySet())),
        )
        assertNull(CookReviewPolicy.reviewedMenu(proposal.copy(menuOutput = null), review))
    }

    @Test
    fun menuChangedReflectsThePlan() {
        assertTrue(CookReviewPolicy.menuChanged(proposal))
        assertFalse(
            CookReviewPolicy.menuChanged(
                proposal.copy(menuOutput = null, menuPlan = null),
            ),
        )
        val matchedOnly = proposal.copy(
            menuOutput = null,
            menuPlan = null,
            matchedSupport = mapOf("ai_1" to 2),
        )
        assertTrue(CookReviewPolicy.menuChanged(matchedOnly))
        assertTrue(CookReviewPolicy.hasApplicableChanges(matchedOnly))
        assertNull(CookReviewPolicy.reviewedMenu(matchedOnly, CookReview()))
    }
}
