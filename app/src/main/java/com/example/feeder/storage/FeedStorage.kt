package com.example.feeder.storage

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

private const val CANDIDATES_FILE = "feed_candidates.json"
private const val WATCH_HISTORY_FILE = "feed_watch_history.json"
private const val INTERESTS_FILE = "feed_interests.json"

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

    // ------------------------------------------------------------------
    // Candidates
    // ------------------------------------------------------------------

    /** Save candidates to disk (replaces existing pool). */
    suspend fun saveCandidates(candidates: List<FeedItem>) {
        val jsonStr = json.encodeToString(StoredCandidates(candidates))
        scope.launch {
            candidatesFile.writeText(jsonStr)
        }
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
        val merged = existing + newOnes
        saveCandidates(merged)
    }

    /** Mark a candidate as played (remove from unplayed pool). */
    suspend fun markPlayed(candidateId: Long) {
        val candidates = loadCandidates()
        val updated = candidates.filter { it.id != candidateId }
        saveCandidates(updated)
    }

    /** Count of unplayed candidates. */
    suspend fun countUnplayed(): Int = loadCandidates().size

    // ------------------------------------------------------------------
    // User Interests
    // ------------------------------------------------------------------

    /** Save user interests to disk. */
    suspend fun saveInterests(interests: List<StoredInterest>) {
        val jsonStr = json.encodeToString(interests)
        scope.launch {
            interestsFile.writeText(jsonStr)
        }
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
        val jsonStr = json.encodeToString(StoredWatchHistoryList(records))
        scope.launch {
            watchHistoryFile.writeText(jsonStr)
        }
    }

    companion object {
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
