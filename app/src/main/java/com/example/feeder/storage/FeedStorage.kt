package com.example.feeder.storage

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

private const val STORAGE_TAG = "FeederStorage"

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

/** One link the user saved from the feed, stored on-device for a future Saved section. */
@Serializable
data class StoredSavedLink(
    val pageUrl: String,
    val title: String = "",
    val creator: String = "",
    val source: String = "",
    val savedAt: Long = 0,
)

/** One topic in the user's editable menu. */
@Serializable
data class StoredMenuItem(
    val id: String,
    val topic: String,
    /** 0.0–1.0 per-item content frequency, controlled by the item slider. */
    val weight: Double = 1.0,
    val source: String = "AUTO",
    val eatCount: Int = 0,
    val lastEaten: Long = 0,
    /**
     * Category assigned by the on-device model (Phase 3) for grouping the
     * menu. Blank means "not categorized yet" (shown under Uncategorized).
     */
    val category: String = "",
    /**
     * Portion level 1..5 for this topic (see MenuPolicy.portionInfo).
     * Controls the target video length the model should surface for the topic.
     */
    val portion: Int = 3,
)

/** The user's complete editable menu. */
@Serializable
data class StoredUserProfile(
    val menuItems: List<StoredMenuItem> = emptyList(),
    val totalEats: Int = 0,
    val lastUpdated: Long = 0,
    /**
     * Universal discovery dial, 0.0–1.0:
     * 0.0 = Chef's Speciality (new / random), 1.0 = Comfort Food (preferred topics).
     * Prepared for the Phase 3 model; the current engine does not consume it yet.
     */
    val comfortMix: Double = 0.6,
    /**
     * Format dial, 0.0–1.0:
     * 0.0 = short reels, 1.0 = long documentaries.
     * Prepared for the Phase 3 model; the current engine does not consume it yet.
     */
    val formatMix: Double = 0.4,
)

/** Snapshot of everything the storage layer knows, shown in Settings. */
data class StorageStats(
    val totalFiles: Int = 0,
    val totalChars: Long = 0,
    val candidates: Int = 0,
    val unplayed: Int = 0,
    val played: Int = 0,
    val rejected: Int = 0,
    val eats: Int = 0,
    val menuItems: Int = 0,
    val savedLinks: Int = 0,
    val watchHistory: Int = 0,
    val vaultLabel: String? = null,
    val vaultAvailable: Boolean = false,
)

/** Outcome of restoring a durable copy into the working store. */
data class RestoreResult(
    val restored: List<String> = emptyList(),
    val failed: List<String> = emptyList(),
    val keptLocal: List<String> = emptyList(),
    val snapshotAt: Long = 0,
)

/**
 * Local storage for the feed: JSON documents for the candidate pool, user
 * interests, eats, menu, saved links and watch history.
 *
 * Phase 2.7 hardening (see README section 12):
 *  - every document is written through [StorageDocumentStore] (SHA-256
 *    envelope, generation counter, previous-generation backup slot);
 *  - one [ioMutex] serializes every read-modify-write across all files, so a
 *    restore/reset can never interleave with discovery or a feed action;
 *  - every successful write is mirrored to the user-chosen durable folder
 *    through [StorageVault] (best effort; mirror failures never affect the
 *    working store);
 *  - corrupt files fall back to their backup or are preserved as `.corrupt`
 *    instead of silently reading as empty.
 *
 * Data lives in `files/feeder_storage` by default. The vault folder is what
 * makes it survive uninstall.
 */
class FeedStorage private constructor(
    context: Context,
    @Suppress("UNUSED_PARAMETER") scope: CoroutineScope,
) {

    private val appContext = context.applicationContext
    private val json = Json { ignoreUnknownKeys = true }
    private val backend = FileStorageBackend(
        File(appContext.filesDir, StorageVault.WORKING_DIR).apply { mkdirs() },
    )
    private val store = StorageDocumentStore(backend)
    private val vault = StorageVault.get(appContext)

    /**
     * Serializes every working-store operation (reads included). At this scale
     * (bounded JSON documents, a few hundred KB) one mutex is simpler and
     * safer than per-file locks, and it lets snapshot/restore/reset be truly
     * atomic with respect to discovery, playback marking and the UI.
     */
    private val ioMutex = Mutex()

    private suspend fun <T> io(block: suspend () -> T): T = ioMutex.withLock { block() }

    private suspend fun readPayload(name: String): String? = store.read(name)?.payload

    /** Writes one document and queues its durable mirror (never throws for the mirror). */
    private suspend fun writePayload(name: String, payload: String) {
        store.write(name, payload)
        try {
            vault.enqueueMirror(name, payload)
        } catch (error: Exception) {
            Log.w(STORAGE_TAG, "Mirror enqueue failed for $name", error)
        }
    }

    // ------------------------------------------------------------------
    // Candidates
    // ------------------------------------------------------------------

    private suspend fun loadCandidatesUnlocked(): List<FeedItem> {
        val text = readPayload(StorageFiles.CANDIDATES) ?: return emptyList()
        return try {
            json.decodeFromString<StoredCandidates>(text).items
        } catch (error: Exception) {
            Log.w(STORAGE_TAG, "Corrupt candidate payload; starting empty", error)
            emptyList()
        }
    }

    private suspend fun saveCandidatesUnlocked(candidates: List<FeedItem>) {
        writePayload(StorageFiles.CANDIDATES, json.encodeToString(StoredCandidates(candidates)))
    }

    /** Save candidates to disk (replaces existing pool). Serialized + atomic. */
    suspend fun saveCandidates(candidates: List<FeedItem>) = io {
        saveCandidatesUnlocked(candidates)
    }

    /** Load candidates from disk. */
    suspend fun loadCandidates(): List<FeedItem> = io { loadCandidatesUnlocked() }

    /** Append candidates to the existing pool (deduplicated by pageUrl). */
    suspend fun appendCandidates(candidates: List<FeedItem>) = io {
        val existing = loadCandidatesUnlocked()
        saveCandidatesUnlocked(CandidatePoolPolicy.mergeAndPrune(existing, candidates))
    }

    /**
     * Atomically seeds the pool only if it is still empty. Needed for first-run
     * test seeds racing an app-start discovery worker: check + write happen
     * under the same mutex so seed ids can never collide with discovered ids.
     */
    suspend fun seedIfEmpty(seeds: List<FeedItem>): Boolean {
        if (seeds.isEmpty()) return false
        return io {
            val existing = loadCandidatesUnlocked()
            if (existing.isNotEmpty()) return@io false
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
        return io {
            val existing = loadCandidatesUnlocked()
            val withIds = CandidatePoolPolicy.assignNewIds(existing, candidates)
            if (withIds.isEmpty()) return@io 0
            saveCandidatesUnlocked(CandidatePoolPolicy.mergeAndPrune(existing, withIds))
            withIds.size
        }
    }

    /**
     * Mark a candidate as played. The row is KEPT (played = true) so an
     * in-progress UI session list never shifts indices mid-scroll; only the
     * unplayed count changes.
     */
    suspend fun markPlayed(candidateId: Long) = io {
        val candidates = loadCandidatesUnlocked()
        val updated = candidates.map { if (it.id == candidateId) it.copy(played = true) else it }
        saveCandidatesUnlocked(updated)
    }

    /**
     * Quarantines a candidate whose page/stream failed preflight resolution or
     * playback. Rejected rows are excluded from the unplayed pool forever so
     * an unavailable video can never be shown again.
     */
    suspend fun markRejected(candidateId: Long) = io {
        val candidates = loadCandidatesUnlocked()
        val updated = candidates.map {
            if (it.id == candidateId) it.copy(rejected = true) else it
        }
        saveCandidatesUnlocked(updated)
    }

    /** All unplayed, non-rejected candidates (the only rows the feed may show). */
    suspend fun loadUnplayedCandidates(): List<FeedItem> = io {
        loadCandidatesUnlocked().filter { !it.played && !it.rejected }
    }

    /** Count of playable unplayed candidates (excludes rejected rows). */
    suspend fun countUnplayed(): Int = io {
        loadCandidatesUnlocked().count { !it.played && !it.rejected }
    }

    // ------------------------------------------------------------------
    // User Interests
    // ------------------------------------------------------------------

    /** Save user interests to disk. */
    suspend fun saveInterests(interests: List<StoredInterest>) = io {
        writePayload(StorageFiles.INTERESTS, json.encodeToString(interests))
    }

    /** Load user interests from disk. */
    suspend fun loadInterests(): List<StoredInterest> = io {
        val text = readPayload(StorageFiles.INTERESTS) ?: return@io emptyList()
        try {
            json.decodeFromString(text)
        } catch (error: Exception) {
            Log.w(STORAGE_TAG, "Corrupt interests payload", error)
            emptyList()
        }
    }

    // ------------------------------------------------------------------
    // Watch History
    // ------------------------------------------------------------------

    /** Append a watch history record (bounded: oldest rows are dropped). */
    suspend fun appendWatchHistory(record: StoredWatchHistory) = io {
        val existing = loadWatchHistoryUnlocked()
        val updated = (existing + listOf(record)).takeLast(MAX_WATCH_HISTORY)
        writePayload(
            StorageFiles.WATCH_HISTORY,
            json.encodeToString(StoredWatchHistoryList(updated)),
        )
    }

    private suspend fun loadWatchHistoryUnlocked(): List<StoredWatchHistory> {
        val text = readPayload(StorageFiles.WATCH_HISTORY) ?: return emptyList()
        return try {
            json.decodeFromString<StoredWatchHistoryList>(text).items
        } catch (error: Exception) {
            Log.w(STORAGE_TAG, "Corrupt watch-history payload", error)
            emptyList()
        }
    }

    /** Load watch history from disk. */
    suspend fun loadWatchHistory(): List<StoredWatchHistory> = io { loadWatchHistoryUnlocked() }

    // ------------------------------------------------------------------
    // Eat Events (append-only source of truth for the learned menu)
    // ------------------------------------------------------------------

    /** Append an eat event to the append-only log. */
    suspend fun appendEatEvent(event: StoredEatEvent) = io {
        val existing = loadEatEventsUnlocked()
        writePayload(
            StorageFiles.EAT_EVENTS,
            json.encodeToString(StoredEatEventList(existing + listOf(event))),
        )
    }

    private suspend fun loadEatEventsUnlocked(): List<StoredEatEvent> {
        val text = readPayload(StorageFiles.EAT_EVENTS) ?: return emptyList()
        return try {
            json.decodeFromString<StoredEatEventList>(text).items
        } catch (error: Exception) {
            Log.w(STORAGE_TAG, "Corrupt eat-events payload", error)
            emptyList()
        }
    }

    /** Load all eat events from disk. */
    suspend fun loadEatEvents(): List<StoredEatEvent> = io { loadEatEventsUnlocked() }

    /** Returns the set of page URLs that have already been eaten. */
    suspend fun eatenPageUrls(): Set<String> = io {
        loadEatEventsUnlocked().mapTo(HashSet()) { it.pageUrl }
    }

    // ------------------------------------------------------------------
    // User Menu
    // ------------------------------------------------------------------

    /** Save the user profile (menu + stats) to disk. */
    suspend fun saveUserProfile(profile: StoredUserProfile) = io {
        writePayload(StorageFiles.USER_MENU, json.encodeToString(profile))
    }

    /** Load the user profile from disk. */
    suspend fun loadUserProfile(): StoredUserProfile = io {
        val text = readPayload(StorageFiles.USER_MENU) ?: return@io StoredUserProfile()
        try {
            json.decodeFromString(text)
        } catch (error: Exception) {
            Log.w(STORAGE_TAG, "Corrupt user-menu payload", error)
            StoredUserProfile()
        }
    }

    // ------------------------------------------------------------------
    // Saved Links
    // ------------------------------------------------------------------

    /** All saved links, newest first. Corrupt/missing files read as empty. */
    suspend fun loadSavedLinks(): List<StoredSavedLink> = io { loadSavedLinksUnlocked() }

    private suspend fun loadSavedLinksUnlocked(): List<StoredSavedLink> {
        val text = readPayload(StorageFiles.SAVED_LINKS) ?: return emptyList()
        return try {
            json.decodeFromString<StoredSavedLinksList>(text).items
        } catch (error: Exception) {
            Log.w(STORAGE_TAG, "Corrupt saved-links payload", error)
            emptyList()
        }
    }

    /**
     * Saves [link] on device. Returns true when it was newly added; saving an
     * already-saved URL refreshes its metadata but keeps one row per URL.
     */
    suspend fun saveLink(link: StoredSavedLink): Boolean = io {
        val existing = loadSavedLinksUnlocked()
        val wasSaved = existing.any { it.pageUrl == link.pageUrl }
        val updated = SavedLinkPolicy.add(existing, link)
        writePayload(StorageFiles.SAVED_LINKS, json.encodeToString(StoredSavedLinksList(updated)))
        !wasSaved
    }

    /** Removes a saved link. Returns true when a row was actually removed. */
    suspend fun removeSavedLink(pageUrl: String): Boolean = io {
        val existing = loadSavedLinksUnlocked()
        val updated = SavedLinkPolicy.remove(existing, pageUrl)
        if (updated.size == existing.size) return@io false
        writePayload(StorageFiles.SAVED_LINKS, json.encodeToString(StoredSavedLinksList(updated)))
        true
    }

    /** Page URLs currently saved on device (used by the long-press sheet). */
    suspend fun savedPageUrls(): Set<String> = io {
        loadSavedLinksUnlocked().mapTo(HashSet()) { it.pageUrl }
    }

    // ------------------------------------------------------------------
    // Phase 2.7 - durable storage control (Settings sheet)
    // ------------------------------------------------------------------

    /** The durable-copy folder manager (SAF location + mirror queue). */
    fun vault(): StorageVault = vault

    /** Absolute path of the app-private working directory. */
    fun workingPath(): String = backend.label

    /** Every data file currently present, with its payload (for copy/export). */
    suspend fun snapshotPayloads(): Map<String, String> = io { store.readAllPayloads() }

    /** Aggregate stats shown in the Settings sheet. */
    suspend fun storageStats(): StorageStats = io {
        val candidates = loadCandidatesUnlocked()
        val payloads = store.readAllPayloads()
        StorageStats(
            totalFiles = payloads.size,
            totalChars = payloads.values.sumOf { it.length.toLong() },
            candidates = candidates.size,
            unplayed = candidates.count { !it.played && !it.rejected },
            played = candidates.count { it.played },
            rejected = candidates.count { it.rejected },
            eats = loadEatEventsUnlocked().size,
            menuItems = loadUserProfileStats().menuItems.size,
            savedLinks = loadSavedLinksUnlocked().size,
            watchHistory = loadWatchHistoryUnlocked().size,
            vaultLabel = vault.currentLabel().ifBlank { null },
            vaultAvailable = vault.isAvailable(),
        )
    }

    private suspend fun loadUserProfileStats(): StoredUserProfile {
        val text = readPayload(StorageFiles.USER_MENU) ?: return StoredUserProfile()
        return try {
            json.decodeFromString(text)
        } catch (_: Exception) {
            StoredUserProfile()
        }
    }

    /**
     * Restores [payloads] into the working store (per-file replace).
     * Files absent from the payload map are kept, never deleted, so restoring
     * an older/partial durable copy cannot silently erase newer local data.
     * The current state is first snapshotted under a `pre_restore_` prefix.
     */
    suspend fun restorePayloads(payloads: Map<String, String>): RestoreResult = io {
        val snapshotAt = System.currentTimeMillis()
        val current = store.readAllPayloads()
        // Keep exactly one pre-restore snapshot to bound disk usage.
        backend.list()
            .filter { it.startsWith(SNAPSHOT_PREFIX) }
            .forEach { old ->
                try {
                    backend.delete(old)
                } catch (_: Exception) {
                    // A leftover snapshot is harmless; it is retried next time.
                }
            }
        for ((name, payload) in current) {
            try {
                backend.write("$SNAPSHOT_PREFIX$snapshotAt.$name", payload)
            } catch (error: Exception) {
                Log.w(STORAGE_TAG, "Could not snapshot $name before restore", error)
            }
        }
        val restored = mutableListOf<String>()
        val failed = mutableListOf<String>()
        for (name in StorageFiles.all) {
            val payload = payloads[name] ?: continue
            try {
                store.write(name, payload)
                restored += name
            } catch (error: Exception) {
                Log.w(STORAGE_TAG, "Restore failed for $name", error)
                failed += name
            }
        }
        RestoreResult(
            restored = restored,
            failed = failed,
            keptLocal = StorageFiles.all.filter { it !in payloads },
            snapshotAt = snapshotAt,
        )
    }

    /** Deletes every Feeder data document (working store only). */
    suspend fun resetAll() = io {
        for (name in StorageFiles.all) {
            store.delete(name)
        }
        backend.list()
            .filter { it.startsWith(SNAPSHOT_PREFIX) }
            .forEach { old ->
                try {
                    backend.delete(old)
                } catch (_: Exception) {
                    // Best effort: orphan snapshots never affect the feed.
                }
            }
    }

    companion object {
        /**
         * Hard cap on stored candidate rows (see [CandidatePoolPolicy]).
         * Rejected rows are pruned first, then oldest played rows. High-water
         * target is 500 unplayed, leaving headroom for session history.
         */
        const val MAX_ROWS: Int = CandidatePoolPolicy.MAX_ROWS

        /** Watch history is derived data: keep the newest rows only. */
        const val MAX_WATCH_HISTORY: Int = 5_000

        /** Prefix for the automatic snapshot taken before a restore. */
        const val SNAPSHOT_PREFIX: String = "pre_restore_"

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

/** Wrapper for serializing a list of StoredSavedLink. */
@Serializable
private data class StoredSavedLinksList(val items: List<StoredSavedLink>)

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
    /** Likes/upvotes when the platform exposes them (0 = unknown). */
    val likeCount: Long = 0,
    /** Caption/description text when available (already cleaned and bounded). */
    val description: String = "",
    val played: Boolean = false,
    /** True when resolution/playback failed or the source is unavailable. Never shown again. */
    val rejected: Boolean = false,
)
