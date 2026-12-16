package com.example.feeder.ai

import com.example.feeder.storage.StoredUserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CookReviewPolicyTest {

    private val output = MenuRebuildOutput(
        baseGeneration = 1,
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
        batches = 1,
        modelId = "m",
        promptIds = listOf("profile-update.v1", "menu-rebuild.v1"),
        narrative = "You like games.",
        profileBefore = UserImage(generation = 1, summary = "old"),
        profileAfter = UserImage(generation = 2, summary = "new"),
        profileChanges = listOf("Added x"),
        profileSkipped = emptyList(),
        menuBefore = StoredUserProfile(),
        menuOutput = output,
        menuPlan = MenuRebuildPolicy.plan(
            StoredUserProfile(),
            output,
            UserImage(),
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
    fun reviewedProfileHonorsTheEditedSummary() {
        assertEquals(
            proposal.profileAfter,
            CookReviewPolicy.reviewedProfile(proposal, CookReview()),
        )
        val edited = CookReviewPolicy.reviewedProfile(
            proposal,
            CookReview(summaryOverride = "  edited summary  "),
        )
        assertEquals("edited summary", edited.summary)
        assertEquals(UserImage.SUMMARY_MODEL, edited.summarySource)
        assertEquals(2, edited.generation)
        val tooLong = CookReviewPolicy.reviewedProfile(
            proposal,
            CookReview(summaryOverride = "x".repeat(5000)),
        )
        assertEquals(UserImagePolicy.MAX_SUMMARY_CHARS, tooLong.summary.length)
    }

    @Test
    fun changeFlags() {
        assertTrue(CookReviewPolicy.profileChanged(proposal))
        assertFalse(
            CookReviewPolicy.profileChanged(proposal.copy(profileAfter = proposal.profileBefore)),
        )
        assertTrue(CookReviewPolicy.menuChanged(proposal))
    }
}
