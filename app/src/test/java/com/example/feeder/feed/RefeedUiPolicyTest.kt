package com.example.feeder.feed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RefeedUiPolicyTest {

    @Test
    fun refeedNeverShowsEmptyLoadingStateWhenVideoIsPlaying() {
        assertFalse(RefeedUiPolicy.shouldShowInitialLoading(feedSize = 3, refeedInProgress = true))
        assertFalse(RefeedUiPolicy.shouldShowInitialLoading(feedSize = 3, refeedInProgress = false))
        assertTrue(RefeedUiPolicy.shouldShowInitialLoading(feedSize = 0, refeedInProgress = false))
        // Initial cold start with zero candidates may keep its loading state.
        assertTrue(RefeedUiPolicy.shouldShowInitialLoading(feedSize = 0, refeedInProgress = true))
    }

    @Test
    fun feedRemainsNonEmptyAfterRefeedRequest() {
        assertTrue(RefeedUiPolicy.feedStaysVisibleAfterRefeed(5, 5))
        assertTrue(RefeedUiPolicy.feedStaysVisibleAfterRefeed(1, 1))
        assertFalse(RefeedUiPolicy.feedStaysVisibleAfterRefeed(5, 0))
        // Cold start with nothing visible yet is allowed to stay empty/loading.
        assertTrue(RefeedUiPolicy.feedStaysVisibleAfterRefeed(0, 0))
    }

    @Test
    fun skeletonsAndPoolStatusAreSuppressed() {
        assertFalse(RefeedUiPolicy.allowSkeletonPlaceholders(feedSize = 5, refeedInProgress = true))
        assertTrue(RefeedUiPolicy.allowSkeletonPlaceholders(feedSize = 5, refeedInProgress = false))
        assertFalse(RefeedUiPolicy.allowSkeletonPlaceholders(feedSize = 0, refeedInProgress = false))
        assertFalse(RefeedUiPolicy.showPoolStatusInNormalFeed())
    }

    @Test
    fun pagesAheadDropAsSoonAsAnyHealthyPlatformCommits() {
        assertFalse(
            RefeedUiPolicy.shouldDropPagesAhead(
                refeedRequested = true,
                generationBefore = 4,
                currentGeneration = 4,
            ),
        )
        // Progressive commit while the worker is still running on other sources.
        assertTrue(
            RefeedUiPolicy.shouldDropPagesAhead(
                refeedRequested = true,
                generationBefore = 4,
                currentGeneration = 5,
            ),
        )
        assertFalse(
            RefeedUiPolicy.shouldDropPagesAhead(
                refeedRequested = false,
                generationBefore = 4,
                currentGeneration = 5,
            ),
        )
    }

    @Test
    fun updateChipShowsOnlyDuringRequestedRefeed() {
        assertFalse(RefeedUiPolicy.shouldShowUpdateChip(false, false))
        assertTrue(RefeedUiPolicy.shouldShowUpdateChip(true, false))
        assertTrue(RefeedUiPolicy.shouldShowUpdateChip(false, true))
        assertTrue(RefeedUiPolicy.shouldShowUpdateChip(true, true))
    }
}
