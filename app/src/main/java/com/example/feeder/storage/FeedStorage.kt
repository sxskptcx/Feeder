package com.example.feeder.storage

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

private const val CANDIDATES_FILE = "feed_candidates.json"
private const val WATCH_HISTORY_FILE = "feed_watch_history.json"
private const val INTERESTS_FILE = "feed_interests.json"
private const val EAT_EVENTS_FILE = "eat_events.json"
private const val USER_MENU_FILE = "user_menu.json"

/** User interest with weight, stored as JSON. */
@Serializable
data class StoredInterest(
    val topic: String,
    val interestWeight: Double = 1.0,
)

/** Watched video record, stored as JSON. */
@Serializable
data class StoredWatchHistory(
    val candidateId: Long,
    val watchedAt: Long,
    val watchDurationSec: Int,
    val completed: Boolean,
)

/** One "eat" (double-tap = like) signal, stored as JSON. */
@Serializable
data class StoredEatEvent(
    val videoId: String,
    val platform: String,
    val pageUrl: String,
    val title: String,
    val creator: String,
    val timestamp: Long,
    val foodEmoji: String,
)

/** One topic in the user's editable menu. */
@Serializable
data class StoredMenuItem(
    val id: String,
    val topic: String,
    val weight: Double = 1.0,
    val source: String = "AUTO",
    val eatCount: Int = 0,
    val lastEaten: Long = 0,
)

/** The user's complete editable menu. */
@Serializable
data class StoredUserProfile(
    val menuItems: List<StoredMenuItem> = emptyList(),
    val totalEats: Int = 0,
    val lastUpdated: Long = 0,
)

/**
 * Local storage for the feed: JSON files for candidate pool, user interests,
 * and watch history.
 *
 * This replaces Room (annotation processing is incompatible with AGP 9.5 +
 * built-in Kotlin in this environment).
 */
class FeedStorage private constructor(
    private val context: Context,
    private val scope: CoroutineScope,
) {

    private val json = Json { ignoreUnknownKeys = true }

    /** Directory for JSON files. */
    private val storageDir: File =
        File(context.filesDir, "feeder_storage").apply { mkdirs() }

    private val candidatesFile: File get() = File(storageDir, CANDIDATES_FILE)
    private val watchHistoryFile: File get() = File(storageDir, WATCH_HISTORY_FILE)
    private val interestsFile: File get() = File(storageDir, INTERESTS_FILE)
    private val eatEventsFile: File get() = File(storageDir, EAT_EVENTS_FILE)
    private val userMenuFile: File get() = File(storageDir, USER_MENU_FILE)

    // ------------------------------------------------------------------
    // Candidates
    // ------------------------------------------------------------------

    /** Save candidates to disk (replaces existing pool). Written synchronously so concurrent append/load cycles cannot lose updates. */
    suspend fun saveCandidates(candidates: List<FeedItem>) {
        val jsonStr = json.encodeToString(StoredCandidates(candidates))
        candidatesFile.writeText(jsonStr)
    }

    /** Load candidates from disk. */
    suspend fun loadCandidates(): List<FeedItem> {
        return try {
            val text = candidatesFile.readText()
            val stored = json.decodeFromString<StoredCandidates>(text)
            stored.items
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Append candidates to the existing pool (deduplicated by pageUrl). */
    suspend fun appendCandidates(candidates: List<FeedItem>) {
        val existing = loadCandidates()
        val existingUrls = existing.map { it.pageUrl }.toSet()
        val newOnes = candidates.filter { it.pageUrl !in existingUrls }
        var merged = existing + newOnes
        // Keep the file bounded: once past MAX_ROWS, drop the oldest PLAYED
        // rows first (played rows are history, not feed content).
        if (merged.size > MAX_ROWS) {
            val played = merged.filter { it.played }.sortedBy { it.id }
            val toDrop = merged.size - MAX_ROWS
            val dropIds = played.take(toDrop).map { it.id }.toSet()
            merged = merged.filter { it.id !in dropIds }
        }
        saveCandidates(merged)
    }

    /**
     * Mark a candidate as played. The row is KEPT (played = true) so an
     * in-progress UI session list never shifts indices mid-scroll; only the
     * unplayed count changes.
     */
    suspend fun markPlayed(candidateId: Long) {
        val candidates = loadCandidates()
        val updated = candidates.map { if (it.id == candidateId) it.copy(played = true) else it }
        saveCandidates(updated)
    }

    /** All candidate rows, played or not. */
    suspend fun loadUnplayedCandidates(): List<FeedItem> =
        loadCandidates().filter { !it.played }

    /** Count of unplayed candidates. */
    suspend fun countUnplayed(): Int = loadCandidates().count { !it.played }

    // ------------------------------------------------------------------
    // User Interests
    // ------------------------------------------------------------------

    /** Save user interests to disk. */
    suspend fun saveInterests(interests: List<StoredInterest>) {
        interestsFile.writeText(json.encodeToString(interests))
    }

    /** Load user interests from disk. */
    suspend fun loadInterests(): List<StoredInterest> {
        return try {
            val text = interestsFile.readText()
            json.decodeFromString(text)
        } catch (e: Exception) {
            emptyList()
        }
    }

    // ------------------------------------------------------------------
    // Watch History
    // ------------------------------------------------------------------

    /** Append a watch history record. */
    suspend fun appendWatchHistory(record: StoredWatchHistory) {
        val existing = loadWatchHistory()
        val updated = existing + listOf(record)
        saveWatchHistory(updated)
    }

    /** Load watch history from disk. */
    suspend fun loadWatchHistory(): List<StoredWatchHistory> {
        return try {
            val text = watchHistoryFile.readText()
            json.decodeFromString<StoredWatchHistoryList>(text).items
        } catch (e: Exception) {
            emptyList()
        }
    }

    private suspend fun saveWatchHistory(records: List<StoredWatchHistory>) {
        watchHistoryFile.writeText(json.encodeToString(StoredWatchHistoryList(records)))
    }

    // ------------------------------------------------------------------
    // Eat Events (Phase 2.5a — Eating Interaction Foundation)
    // ------------------------------------------------------------------

    /** Append an eat event to the append-only log. */
    suspend fun appendEatEvent(event: StoredEatEvent) {
        val existing = loadEatEvents()
        val updated = existing + listOf(event)
        saveEatEvents(updated)
    }

    /** Load all eat events from disk. */
    suspend fun loadEatEvents(): List<StoredEatEvent> {
        return try {
            val text = eatEventsFile.readText()
            json.decodeFromString<StoredEatEventList>(text).items
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Returns the set of page URLs that have already been eaten. */
    suspend fun eatenPageUrls(): Set<String> {
        return loadEatEvents().map { it.pageUrl }.toSet()
    }

    private suspend fun saveEatEvents(events: List<StoredEatEvent>) {
        eatEventsFile.writeText(json.encodeToString(StoredEatEventList(events)))
    }

    // ------------------------------------------------------------------
    // User Menu (Phase 2.5b — User Menu UI)
    // ------------------------------------------------------------------

    /** Save the user profile (menu + stats) to disk. */
    suspend fun saveUserProfile(profile: StoredUserProfile) {
        userMenuFile.writeText(json.encodeToString(profile))
    }

    /** Load the user profile from disk. */
    suspend fun loadUserProfile(): StoredUserProfile {
        return try {
            val text = userMenuFile.readText()
            json.decodeFromString(text)
        } catch (e: Exception) {
            StoredUserProfile()
        }
    }

    companion object {
        /** Hard cap on stored candidate rows (oldest played rows are pruned). */
        private const val MAX_ROWS = 400

        @Volatile private var instance: FeedStorage? = null

        fun getInstance(context: Context, scope: CoroutineScope): FeedStorage {
            return instance ?: synchronized(this) {
                instance ?: FeedStorage(context.applicationContext, scope).also { instance = it }
            }
        }
    }
}

/** Wrapper for serializing a list of FeedItem. */
@Serializable
private data class StoredCandidates(val items: List<FeedItem>)

/** Wrapper for serializing a list of StoredWatchHistory. */
@Serializable
private data class StoredWatchHistoryList(val items: List<StoredWatchHistory>)

/** Wrapper for serializing a list of StoredEatEvent. */
@Serializable
private data class StoredEatEventList(val items: List<StoredEatEvent>)

/** Read-only view of a candidate exposed to the UI layer. */
@Serializable
data class FeedItem(
    val id: Long,
    val pageUrl: String,
    val source: String,
    val title: String,
    val creator: String,
    val durationSec: Int,
    val thumbnailUrl: String = "",
    val viewCount: Long = 0,
    val played: Boolean = false,
)
