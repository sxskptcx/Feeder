package com.example.feeder.repository

import com.example.feeder.feed.ResolvedStream
import com.example.feeder.feed.Source
import com.example.feeder.feed.StreamResolver
import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.FeedStorage
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredInterest
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import com.example.feeder.storage.StoredWatchHistory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * Single source of truth for the feed: bridges the local storage layer with the
 * StreamResolver for just-in-time stream resolution.
 *
 * The repository owns the candidate lifecycle:
 *  1. WorkManager inserts candidates into storage (background discovery).
 *  2. The UI reads unplayed candidates from storage.
 *  3. Before an item enters the visible feed, its stream URL is resolved and
 *     preflight-validated via StreamResolver.
 *  4. Failed candidates are quarantined (rejected=true); played candidates are
 *     flagged played=true when first settled and excluded from future pools.
 *     Rows stay on disk so live pager indices remain stable.
 *
 * Storage is backed by DataStore (user interests) + JSON files (candidates,
 * watch history) instead of Room, since Room's annotation processor is
 * incompatible with AGP 9.5 + built-in Kotlin in this environment.
 */
class FeedRepository(
    private val storage: FeedStorage,
    private val scope: CoroutineScope,
) {

    /** Load all candidate rows (played + unplayed) — used to merge new discoveries into a live session without shifting pager indices. */
    suspend fun loadCandidates(): List<FeedItem> =
        storage.loadCandidates()

    /** Load only unplayed candidates (initial feed content on app start). */
    suspend fun loadUnplayedCandidates(): List<FeedItem> =
        storage.loadUnplayedCandidates()

    /** Count of unplayed candidates currently in the pool. */
    suspend fun unplayedCount(): Int = storage.countUnplayed()

    /**
     * First-run seeding: when the pool is completely empty (fresh install,
     * offline), insert the Phase 1 test videos so the feed always has
     * something to show while the first discovery cycle runs.
     * Returns true if seeds were inserted.
     */
    suspend fun seedTestVideosIfEmpty(): Boolean {
        val seeds = com.example.feeder.feed.TestVideos.videos.map { tv ->
            FeedItem(
                id = 0L, // assigned atomically inside the storage mutex
                pageUrl = tv.pageUrl,
                source = tv.source.name,
                title = tv.pageUrl,
                creator = "Unknown",
                durationSec = 0,
            )
        }
        return storage.seedIfEmpty(seeds)
    }

    /**
     * Insert a batch of discovered candidates (called by the discovery worker).
     * Returns the number of newly inserted items.
     */
    suspend fun insertCandidates(candidates: List<FeedItem>): Int =
        storage.appendWithNewIds(candidates)

    /**
     * Resolve + preflight-validate a candidate's stream BEFORE it enters the
     * visible feed. Throws on failure; the caller quarantines the candidate
     * with [rejectCandidate] so it is never shown. Marking played happens only
     * when the validated video is actually shown ([markPlayed]).
     */
    suspend fun resolveStreamFor(feedItem: FeedItem): ResolvedStream =
        StreamResolver.resolve(feedItem.pageUrl)

    /** Permanently quarantine a candidate that failed resolution or playback. */
    suspend fun rejectCandidate(candidateId: Long) {
        storage.markRejected(candidateId)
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

    // ------------------------------------------------------------------
    // Eat Events (Phase 2.5a — Eating Interaction Foundation)
    // ------------------------------------------------------------------

    private val FOOD_EMOJIS = listOf("🍕", "🍔", "🍩", "🍟", "🌮", "🍣", "🍦", "🍿")

    /** Returns a random food emoji for the eat overlay. */
    fun randomFoodEmoji(): String = FOOD_EMOJIS.random(Random)

    /**
     * Records an "eat" (double-tap = like) for a feed item.
     * Appends an EatEvent to eat_events.json and updates the User Menu.
     */
    suspend fun recordEat(feedItem: FeedItem, foodEmoji: String = randomFoodEmoji()) {
        val event = StoredEatEvent(
            videoId = feedItem.pageUrl.hashCode().toString(),
            platform = feedItem.source,
            pageUrl = feedItem.pageUrl,
            title = feedItem.title,
            creator = feedItem.creator,
            timestamp = System.currentTimeMillis(),
            foodEmoji = foodEmoji,
        )
        storage.appendEatEvent(event)
        updateUserMenuFromEat(event)
    }

    /** Load all eat events from storage. */
    suspend fun getEatEvents(): List<StoredEatEvent> = storage.loadEatEvents()

    /** Returns true if the page URL has already been eaten. */
    suspend fun isEaten(pageUrl: String): Boolean =
        storage.eatenPageUrls().contains(pageUrl)

    // ------------------------------------------------------------------
    // User Menu (Phase 2.5b — User Menu UI + 2.5c — Preference Learning)
    // ------------------------------------------------------------------

    /** Load the user profile (menu + stats). */
    suspend fun getUserProfile(): StoredUserProfile = storage.loadUserProfile()

    /** Save the user profile (menu + stats). */
    suspend fun saveUserProfile(profile: StoredUserProfile) =
        storage.saveUserProfile(profile)

    /**
     * Updates the User Menu after an eat event: keyword extraction from the
     * eaten video's title/creator, topic grouping, and weight recalculation.
     * No ML — pure string matching.
     */
    private suspend fun updateUserMenuFromEat(event: StoredEatEvent) {
        val profile = storage.loadUserProfile()
        val keywords = extractKeywords(event.title, event.creator)

        // Find or create a MenuItem for the most relevant keyword.
        val primaryTopic = keywords.firstOrNull() ?: "General"
        val existingIndex = profile.menuItems.indexOfFirst { it.topic.equals(primaryTopic, ignoreCase = true) }

        val updatedMenuItems = if (existingIndex >= 0) {
            // Increment eatCount and weight for existing topic.
            val existing = profile.menuItems[existingIndex]
            val updated = existing.copy(
                eatCount = existing.eatCount + 1,
                lastEaten = event.timestamp,
                weight = (existing.eatCount + 1).toDouble() / (profile.totalEats + 1),
            )
            profile.menuItems.toMutableList().apply { set(existingIndex, updated) }
        } else {
            // Auto-create a new AUTO MenuItem when a topic reaches eat threshold.
            val newItem = StoredMenuItem(
                id = java.util.UUID.randomUUID().toString(),
                topic = primaryTopic,
                weight = 1.0 / (profile.totalEats + 1),
                source = "AUTO",
                eatCount = 1,
                lastEaten = event.timestamp,
            )
            profile.menuItems + newItem
        }

        val updatedProfile = profile.copy(
            menuItems = updatedMenuItems,
            totalEats = profile.totalEats + 1,
            lastUpdated = event.timestamp,
        )
        storage.saveUserProfile(updatedProfile)
    }

    /**
     * Simple tokenization: splits title + creator into lowercase words,
     * filters out stop words and short tokens, returns distinct keywords.
     */
    private fun extractKeywords(title: String, creator: String): List<String> {
        val stopWords = setOf(
            "the", "a", "an", "and", "or", "but", "in", "on", "at", "to", "for",
            "of", "with", "by", "is", "are", "was", "were", "be", "been", "being",
            "have", "has", "had", "do", "does", "did", "will", "would", "could",
            "should", "may", "might", "must", "shall", "can", "this", "that",
            "these", "those", "i", "you", "he", "she", "it", "we", "they",
            "what", "which", "who", "when", "where", "why", "how", "all", "each",
            "few", "more", "most", "other", "some", "any", "such", "no", "nor",
            "not", "only", "own", "same", "so", "than", "too", "very", "just",
        )
        val text = "$title $creator".lowercase()
        val tokens = text.split(Regex("\\W+")).filter { it.isNotEmpty() }
        return tokens
            .filter { it.length >= 3 && it !in stopWords }
            .distinct()
            .take(5)
    }

    /** Purge played candidates (no-op — played items are removed on resolve). */
    suspend fun purgePlayed() {
        // Played items are removed from the pool when resolved.
    }
}
