package com.example.feeder.storage

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

    /**
     * Serializes every candidate-file read-modify-write. Discovery (worker
     * thread), markPlayed/reject (UI coroutine) can otherwise interleave and
     * silently lose appended rows or resurrect rejected items.
     */
    private val candidatesMutex = Mutex()

    // ------------------------------------------------------------------
    // Candidates
    // ------------------------------------------------------------------

    private fun writeAtomic(file: File, text: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.writeText(text)
            tmp.delete()
        }
    }

    private suspend fun saveCandidatesUnlocked(candidates: List<FeedItem>) {
        val jsonStr = json.encodeToString(StoredCandidates(candidates))
        writeAtomic(candidatesFile, jsonStr)
    }

    private suspend fun loadCandidatesUnlocked(): List<FeedItem> {
        return try {
            val text = candidatesFile.readText()
            val stored = json.decodeFromString<StoredCandidates>(text)
            stored.items
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Save candidates to disk (replaces existing pool). Serialized + atomic. */
    suspend fun saveCandidates(candidates: List<FeedItem>) {
        candidatesMutex.withLock { saveCandidatesUnlocked(candidates) }
    }

    /** Load candidates from disk. */
    suspend fun loadCandidates(): List<FeedItem> =
        candidatesMutex.withLock { loadCandidatesUnlocked() }

    /** Append candidates to the existing pool (deduplicated by pageUrl). */
    suspend fun appendCandidates(candidates: List<FeedItem>) {
        candidatesMutex.withLock {
            val existing = loadCandidatesUnlocked()
            saveCandidatesUnlocked(CandidatePoolPolicy.mergeAndPrune(existing, candidates))
        }
    }

    /**
     * Atomically seeds the pool only if it is still empty. Needed for first-run
     * test seeds racing an app-start discovery worker: check + write happen
     * under the same mutex so seed ids can never collide with discovered ids.
     */
    suspend fun seedIfEmpty(seeds: List<FeedItem>): Boolean {
        if (seeds.isEmpty()) return false
        return candidatesMutex.withLock {
            val existing = loadCandidatesUnlocked()
            if (existing.isNotEmpty()) return@withLock false
            val withIds = CandidatePoolPolicy.assignNewIds(emptyList(), seeds)
            saveCandidatesUnlocked(withIds)
            withIds.isNotEmpty()
        }
    }

    /**
     * Atomically assigns fresh ids to discovered candidates (id == 0 from
     * fetchers), deduplicates against the existing pool, and appends them.
     * Returns the number of rows actually inserted. Safe for concurrent
     * platform fetches from the discovery worker.
     */
    suspend fun appendWithNewIds(candidates: List<FeedItem>): Int {
        if (candidates.isEmpty()) return 0
        return candidatesMutex.withLock {
            val existing = loadCandidatesUnlocked()
            val withIds = CandidatePoolPolicy.assignNewIds(existing, candidates)
            if (withIds.isEmpty()) return@withLock 0
            saveCandidatesUnlocked(CandidatePoolPolicy.mergeAndPrune(existing, withIds))
            withIds.size
        }
    }

    /**
     * Mark a candidate as played. The row is KEPT (played = true) so an
     * in-progress UI session list never shifts indices mid-scroll; only the
     * unplayed count changes.
     */
    suspend fun markPlayed(candidateId: Long) {
        candidatesMutex.withLock {
            val candidates = loadCandidatesUnlocked()
            val updated = candidates.map { if (it.id == candidateId) it.copy(played = true) else it }
            saveCandidatesUnlocked(updated)
        }
    }

    /**
     * Quarantines a candidate whose page/stream failed preflight resolution or
     * playback. Rejected rows are excluded from the unplayed pool forever so
     * an unavailable video can never be shown again.
     */
    suspend fun markRejected(candidateId: Long) {
        candidatesMutex.withLock {
            val candidates = loadCandidatesUnlocked()
            val updated = candidates.map {
                if (it.id == candidateId) it.copy(rejected = true) else it
            }
            saveCandidatesUnlocked(updated)
        }
    }

    /** All unplayed, non-rejected candidates (the only rows the feed may show). */
    suspend fun loadUnplayedCandidates(): List<FeedItem> =
        candidatesMutex.withLock {
            loadCandidatesUnlocked().filter { !it.played && !it.rejected }
        }

    /** Count of playable unplayed candidates (excludes rejected rows). */
    suspend fun countUnplayed(): Int =
        candidatesMutex.withLock {
            loadCandidatesUnlocked().count { !it.played && !it.rejected }
        }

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
        /**
         * Hard cap on stored candidate rows (see [CandidatePoolPolicy]).
         * Rejected rows are pruned first, then oldest played rows. High-water
         * target is 500 unplayed, leaving headroom for session history.
         */
        const val MAX_ROWS: Int = CandidatePoolPolicy.MAX_ROWS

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
    /** True when resolution/playback failed or the source is unavailable. Never shown again. */
    val rejected: Boolean = false,
)
