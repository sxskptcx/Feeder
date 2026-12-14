package com.example.feeder.repository

import com.example.feeder.feed.ResolvedStream
import com.example.feeder.feed.StreamResolver
import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.FeedStorage
import com.example.feeder.storage.StoredInterest
import com.example.feeder.storage.StoredWatchHistory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Single source of truth for the feed: bridges the local storage layer with the
 * StreamResolver for just-in-time stream resolution.
 *
 * The repository owns the candidate lifecycle:
 *  1. WorkManager inserts candidates into storage (background discovery).
 *  2. The UI reads unplayed candidates from storage.
 *  3. When a video is about to play, its stream URL is resolved via StreamResolver.
 *  4. Played candidates are removed from the pool and recorded in watch history.
 *
 * Storage is backed by DataStore (user interests) + JSON files (candidates,
 * watch history) instead of Room, since Room's annotation processor is
 * incompatible with AGP 9.5 + built-in Kotlin in this environment.
 */
class FeedRepository(
    private val storage: FeedStorage,
    private val scope: CoroutineScope,
) {

    /** Load unplayed candidates for the UI to observe. */
    suspend fun loadCandidates(): List<FeedItem> =
        storage.loadCandidates()

    /** Count of unplayed candidates currently in the pool. */
    suspend fun unplayedCount(): Int = storage.countUnplayed()

    /**
     * Insert a batch of discovered candidates (called by the discovery worker).
     * Returns the number of newly inserted items.
     */
    suspend fun insertCandidates(candidates: List<FeedItem>): Int {
        val existing = storage.loadCandidates()
        val existingUrls = existing.map { it.pageUrl }.toSet()
        val newOnes = candidates.filter { it.pageUrl !in existingUrls }
        if (newOnes.isEmpty()) return 0
        storage.appendCandidates(newOnes)
        return newOnes.size
    }

    /**
     * Resolve the stream URL for a candidate just-in-time, before playback.
     * The candidate is removed from the pool after resolution.
     */
    suspend fun resolveStreamFor(feedItem: FeedItem): ResolvedStream {
        val stream = StreamResolver.resolve(feedItem.pageUrl)
        storage.markPlayed(feedItem.id)
        return stream
    }

    /** Mark a candidate as played and record it in watch history. */
    suspend fun markPlayed(candidateId: Long, watchDurationSec: Int = 0, completed: Boolean = false) {
        storage.markPlayed(candidateId)
        scope.launch {
            storage.appendWatchHistory(
                StoredWatchHistory(
                    candidateId = candidateId,
                    watchedAt = System.currentTimeMillis(),
                    watchDurationSec = watchDurationSec,
                    completed = completed,
                ),
            )
        }
    }

    /** Get user interests (for Phase 3 ranking). */
    suspend fun getUserInterests(): List<StoredInterest> =
        storage.loadInterests()

    /** Save or update a user interest (for Phase 3 feedback buttons). */
    suspend fun saveUserInterest(interest: StoredInterest) {
        val existing = storage.loadInterests()
        val updated = existing.map { i ->
            if (i.topic == interest.topic) interest else i
        }
        val finalList = if (existing.none { it.topic == interest.topic }) {
            updated + interest
        } else {
            updated
        }
        storage.saveInterests(finalList)
    }

    /** Seed default interests if none exist (first-run). */
    suspend fun seedDefaultInterests() {
        val existing = storage.loadInterests()
        if (existing.isNotEmpty()) return
        val defaults = listOf(
            StoredInterest(topic = "Technology", interestWeight = 1.0),
            StoredInterest(topic = "Science", interestWeight = 1.0),
            StoredInterest(topic = "Documentaries", interestWeight = 0.8),
            StoredInterest(topic = "Short Clips", interestWeight = 0.6),
        )
        storage.saveInterests(defaults)
    }

    /** Purge played candidates (no-op — played items are removed on resolve). */
    suspend fun purgePlayed() {
        // Played items are removed from the pool when resolved.
    }
}
