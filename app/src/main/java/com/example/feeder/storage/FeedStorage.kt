package com.example.feeder.storage

import android.content.Context
import android.util.Log
import com.example.feeder.ai.AiMenuChange
import com.example.feeder.ai.AiMenuChangesPolicy
import com.example.feeder.evidence.EatEnrichmentPolicy
import com.example.feeder.ai.ModelStorePolicy
import com.example.feeder.ai.StoredAiMenuChanges
import com.example.feeder.ai.StoredAiModels
import com.example.feeder.evidence.StoredEatEnrichment
import com.example.feeder.evidence.StoredEnrichmentEntry
import com.example.feeder.menu.MenuPolicy
import com.example.feeder.discovery.StoredTikTokGraph
import com.example.feeder.discovery.TikTokSnowballPolicy
import com.example.feeder.menu.BlacklistPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
    /**
     * Bounded metadata snapshot captured at eat time (Phase 2.9a).
     * Null for legacy events and for events written before enrichment existed;
     * the AI must treat it as optional evidence, never as a required field.
     */
    val evidence: EatEvidence? = null,
)

/**
 * One link the user saved from the feed, stored on-device for a future Saved section.
 *
 * Every field added after the first release is nullable/defaulted so legacy
 * `saved_links.json` rows (URL + title/creator/source only) decode cleanly
 * with no migration step.
 */
@Serializable
data class StoredSavedLink(
    val pageUrl: String,
    val title: String = "",
    val creator: String = "",
    val source: String = "",
    val savedAt: Long = 0,
    /** Platform inferred from the URL when [source] is blank (legacy rows). */
    val platform: SourcePlatform? = null,
    /** Remote thumbnail URL at save time; TikTok/IG CDN URLs expire, so the
     *  pinned [localThumbPath] below is the durable copy. */
    val thumbnailUrl: String? = null,
    /** Relative filename under `files/saved_thumbs/` (deterministic from the
     *  URL SHA-256); null until the thumbnail was pinned to disk. */
    val localThumbPath: String? = null,
    /** Video duration in ms; null = unknown (never render a fake 0:00). */
    val durationMs: Long? = null,
    /** Public view count; null = unknown (never render fake "0 views"). */
    val viewCount: Long? = null,
    /** Public like/upvote count; null = unknown. */
    val likeCount: Long? = null,
    /** Creator handle (e.g. "@handle") when known, else null. */
    val creatorHandle: String? = null,
    /** Epoch ms of the last successful metadata backfill; 0 = never. */
    val metadataFetchedAt: Long = 0L,
)

/** What a menu item represents: a search topic, a direct creator, or a subreddit. */
@Serializable
enum class MenuItemKind {
    TOPIC,
    CREATOR,
    SUBREDDIT,
}

/** Platform for a direct creator / subreddit menu item. */
@Serializable
enum class SourcePlatform {
    YOUTUBE,
    TIKTOK,
    INSTAGRAM,
    X,
    REDDIT,
    ;

    val displayName: String
        get() = when (this) {
            YOUTUBE -> "YouTube"
            TIKTOK -> "TikTok"
            INSTAGRAM -> "Instagram"
            X -> "X"
            REDDIT -> "Reddit"
        }
}

/** One scoped theme query attached to a creator / subreddit item. */
@Serializable
data class ScopedTheme(
    val query: String,
    /** true = strict "Only" hard gate; false = soft "Mostly" ~75/25 mix. */
    val onlyThisTheme: Boolean = false,
)

/** Discovery time window dial (persisted in the user profile; legacy default YEAR). */
@Serializable
enum class TimeRange(
    val windowSeconds: Long,
    val label: String,
    val subtitle: String,
) {
    DAY(24L * 60 * 60, "Day", "Past 24 hours"),
    WEEK(7L * 24 * 60 * 60, "Week", "Past 7 days"),
    MONTH(30L * 24 * 60 * 60, "Month", "Past 30 days"),
    YEAR(365L * 24 * 60 * 60, "Year", "Past 12 months"),
    ALL(0L, "All", "All time"),
    ;

    /** Epoch millis cutoff; 0 = no cutoff (All time). */
    fun cutoffEpochMs(nowMs: Long): Long =
        if (this == ALL) 0L else nowMs - windowSeconds * 1000L

    companion object {
        fun fromStorage(raw: String?): TimeRange =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: YEAR
    }
}

/** One topic in the user's editable menu. */
@Serializable
data class StoredMenuItem(
    val id: String,
    val topic: String,
    /** 0.0–1.0 per-item content frequency, controlled by the item slider. */
    val weight: Double = 1.0,
    /** "AI" (written by a cook) or "USER" (added by the user) only. */
    val source: String = "AI",
    /** Other names this same interest was previously known by. */
    val aliases: List<String> = emptyList(),
    val eatCount: Int = 0,
    val lastEaten: Long = 0,
    /**
     * Category assigned by a cook (or edited by the user) for grouping the
     * menu. Blank means "not categorized yet" (shown under Uncategorized).
     */
    val category: String = "",
    /**
     * Who set [category]: "AI", "USER" or "" (never categorized).
     */
    val categorySource: String = "",
    /** Second level under [category] (e.g. Gaming > Minecraft > parkour). */
    val subcategory: String = "",
    /** How many eats/clusters back this item; higher = more central. */
    val support: Int = 0,
    /**
     * Portion level 1..5 for this topic (see MenuPolicy.portionInfo).
     * Controls the target video length the model should surface for the topic.
     */
    val portion: Int = 3,
    /**
     * Protects the item from AI menu rebuilds (3.1c). A locked item is kept
     * exactly as-is; an unlocked AI item may be replaced on the next cook.
     * USER items are always kept, locked or not.
     */
    val locked: Boolean = false,
    /** TOPIC (default) or a direct CREATOR / SUBREDDIT item. */
    val kind: MenuItemKind = MenuItemKind.TOPIC,
    /** Required for CREATOR / SUBREDDIT items. */
    val platform: SourcePlatform? = null,
    /**
     * Exact normalized tag/handle/subreddit slug: "@handle" for creators and
     * "r/name" for subreddits (never a display nickname).
     */
    val targetHandle: String = "",
    /** Scoped theme filters attached to a creator / subreddit item. */
    val scopedThemes: List<ScopedTheme> = emptyList(),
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
     */
    val comfortMix: Double = 0.6,
    /**
     * Format dial, 0.0–1.0:
     * 0.0 = short reels, 1.0 = long documentaries.
     */
    val formatMix: Double = 0.4,
    /**
     * Popularity dial, 0.0–1.0:
     * 0.0 = niche / unknown videos with few views,
     * 1.0 = very popular videos with millions of views.
     * 0.5 is neutral (unknown view counts are never punished).
     */
    val popularityMix: Double = 0.5,
    /** Time window dial for discovery (legacy profiles default to YEAR). */
    val timeRange: TimeRange = TimeRange.YEAR,
)

/**
 * App-wide preferences that are not part of the learned menu (Phase 2.8).
 * Kept as its own JSON document so the AI can read the user's retention choice
 * without touching user_menu.json, which is the only document the model writes.
 */
/** Current user_settings.json schema; 2 moved the blacklist out of user_image.json. */
const val APP_SETTINGS_SCHEMA: Int = 2

@Serializable
data class StoredAppSettings(
    val schema: Int = APP_SETTINGS_SCHEMA,
    /** One of [WatchHistoryRetention.storageValue]. */
    val watchHistoryRetention: String = WatchHistoryRetention.MONTH.storageValue,
    /**
     * The text model the user picked in Settings (3.1c). Empty means "let the
     * app pick the best installed model for this device". User-owned: the AI
     * never writes this document.
     */
    val activeTextModelId: String = "",
    /**
     * Languages the user wants in the feed (ISO 639-1). Empty = all.
     * User-owned: a cook never writes it.
     */
    val allowedLanguages: List<String> = emptyList(),
    /**
     * Per-platform discovery weights (0..1). Empty = equal.
     * User-owned: a cook never writes it.
     */
    val sourceWeights: Map<String, Double> = emptyMap(),
    /**
     * Topics the user vetoed ("Delete & blacklist"). User-owned: AI tasks read
     * this list but never write it. Migrated once from legacy user_image
     * suppression entries (see [APP_SETTINGS_SCHEMA]).
     */
    val blacklistedTopics: List<String> = emptyList(),
    /**
     * Hide NSFW (Reddit only). Default ON: Reddit over_18/flair/known-NSFW
     * candidates are dropped at ingestion and hidden from the unplayed queue.
     * OFF keeps them fetchable but bounded by RedditNsfwPolicy's ratio cap
     * (~1 in 7 Reddit videos) and never back-to-back. Other platforms are
     * never affected.
     */
    val hideRedditNsfw: Boolean = true,
    /**
     * Hide AI-generated videos across all 5 platforms using deterministic
     * zero-login metadata/hashtag/word-boundary signals. Default OFF (preserves
     * existing feed behavior until the user opts in).
     */
    val hideAiGenerated: Boolean = false,
    /**
     * Show the top discovery/fetch debug pool bar. Default OFF so the feed
     * opens clean; backward-compatible for legacy settings JSON.
     */
    val debugMode: Boolean = false,
    val updatedAt: Long = 0,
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
    val watchHistoryRetention: String = WatchHistoryRetention.MONTH.storageValue,
    /** Operations waiting in the append-only journals. */
    val journalEntries: Int = 0,
    val journalChars: Long = 0,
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

    /** App files directory; Saved Videos pins thumbnails under `saved_thumbs/`. */
    internal val filesDirPath: File get() = appContext.filesDir

    /** Application context for rare best-effort probes (e.g. saved IG metadata). */
    internal val appContextRef: Context get() = appContext

    private val json = Json { ignoreUnknownKeys = true }
    /** Documents whose header/default fields must be spelled out on disk. */
    private val fullJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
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

    /**
     * App-scoped worker for deferred writes. Deliberately NOT the composition
     * scope: a flush scheduled just before the Activity goes away must still
     * run (Phase 2.7.1).
     */
    private val writeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Coalesced played/rejected flags. A burst of page settles or failed
     * resolutions becomes ONE candidate-document rewrite instead of one per
     * event; reads observe the pending flags immediately.
     */
    private val pendingFlags = PendingCandidateFlags()
    private val flagSignal = Channel<Unit>(Channel.CONFLATED)

    /**
     * Phase 2.8 - append-only journals. Writes land here as small operations;
     * [maybeCompactCandidatesUnlocked] / [maybeCompactWatchHistoryUnlocked]
     * fold them into the base document when [JournalPolicy] says so. The base
     * documents stay the plain, AI-readable JSON contract.
     */
    private val candidateJournal = DocumentJournal(backend, StorageFiles.CANDIDATES)
    private val watchJournal = DocumentJournal(backend, StorageFiles.WATCH_HISTORY)

    /**
     * Parsed-document caches (Phase 2.8). The feed re-reads the unplayed pool
     * every 250 ms; without these every loop re-parsed the whole JSON. All
     * access happens under [ioMutex] and every mutation invalidates exactly the
     * affected cache.
     */
    private var candidatesCache: List<FeedItem>? = null
    private var watchHistoryCache: List<StoredWatchHistory>? = null
    private var appSettingsCache: StoredAppSettings? = null
    private var embeddingsCache: List<StoredEmbedding>? = null

    /**
     * Merged eat log + eaten URL set, cached in memory (Phase 2.7.1).
     * Every page asks "was this eaten?"; with monthly shards that would
     * otherwise re-read and re-parse every shard per composition. All access
     * happens under [ioMutex]; every mutation invalidates it.
     */
    private var eatEventsCache: List<StoredEatEvent>? = null
    private var eatenUrlsCache: Set<String>? = null
    private var eatEnrichmentCache: List<StoredEnrichmentEntry>? = null
    private var aiMenuChangesCache: List<AiMenuChange>? = null
    private var tiktokGraphCache: StoredTikTokGraph? = null
    private var aiModelsCache: StoredAiModels? = null
    private var eatSearchIndex: SearchIndex? = null
    private var menuSearchIndex: SearchIndex? = null

    init {
        writeScope.launch {
            for (ignored in flagSignal) {
                delay(FLAG_FLUSH_DEBOUNCE_MS)
                try {
                    io { flushPendingFlagsUnlocked() }
                } catch (error: Exception) {
                    Log.w(STORAGE_TAG, "Buffered candidate flags could not be flushed", error)
                }
            }
        }
    }

    private suspend fun <T> io(block: suspend () -> T): T = ioMutex.withLock { block() }

    private suspend fun readPayload(name: String): String? = store.read(name)?.payload

    /**
     * Writes one document and mirrors it to the durable folder. Eat events,
     * menu edits and archive shards are mirrored synchronously (they are the
     * non-rebuildable source of truth and tiny); everything else is queued
     * and flushed after the debounce / on app stop.
     */
    private suspend fun writePayload(name: String, payload: String) {
        store.write(name, payload)
        try {
            if (isCriticalMirror(name)) {
                vault.mirrorNow(name, payload)
            } else {
                vault.enqueueMirror(name, payload)
            }
        } catch (error: Exception) {
            Log.w(STORAGE_TAG, "Mirror failed for $name", error)
        }
    }

    private fun isCriticalMirror(name: String): Boolean =
        name == StorageFiles.EAT_EVENTS ||
            name == StorageFiles.USER_MENU ||
            EatArchivePolicy.isArchiveName(name)

    private fun invalidateEatCache() {
        eatEventsCache = null
        eatenUrlsCache = null
        eatSearchIndex = null
    }

    // ------------------------------------------------------------------
    // Candidates
    // ------------------------------------------------------------------

    private suspend fun loadCandidatesUnlocked(applyPending: Boolean = true): List<FeedItem> {
        // Phase 2.8: parsed pool cached in memory. The feed reads it every
        // 250 ms; re-reading and re-parsing the whole JSON each time was the
        // main scaling cost. Every mutation invalidates this cache.
        val rows = candidatesCache ?: loadCandidatesFromDiskUnlocked().also { candidatesCache = it }
        // Read-your-writes: flags that are buffered but not on disk yet are
        // applied in memory so the feed never re-offers a just-rejected row.
        return if (applyPending) pendingFlags.applyTo(rows) else rows
    }

    /** Base document + every journal operation, in order. */
    private suspend fun loadCandidatesFromDiskUnlocked(): List<FeedItem> {
        val text = readPayload(StorageFiles.CANDIDATES)
        val base = if (text == null) {
            emptyList()
        } else {
            try {
                json.decodeFromString<StoredCandidates>(text).items
            } catch (error: Exception) {
                Log.w(STORAGE_TAG, "Corrupt candidate payload; starting empty", error)
                emptyList()
            }
        }
        val journal = candidateJournal.read()
        if (journal.invalidLines > 0) {
            Log.w(STORAGE_TAG, "Skipped ${journal.invalidLines} invalid candidate journal line(s)")
        }
        if (journal.entries.isEmpty()) return base
        return CandidateJournalCodec.replay(base, journal.entries)
    }

    private suspend fun saveCandidatesUnlocked(candidates: List<FeedItem>) {
        writePayload(StorageFiles.CANDIDATES, json.encodeToString(StoredCandidates(candidates)))
        // Base first, journal second: a crash in between replays idempotently.
        candidateJournal.clear()
        candidatesCache = candidates
    }

    /** Save candidates to disk (replaces existing pool). Serialized + atomic. */
    suspend fun saveCandidates(candidates: List<FeedItem>) = io {
        flushPendingFlagsUnlocked()
        saveCandidatesUnlocked(candidates)
    }

    /** Load candidates from disk (played/rejected included). */
    suspend fun loadCandidates(): List<FeedItem> = io { loadCandidatesUnlocked() }

    /** Append candidates to the existing pool (deduplicated by pageUrl). */
    suspend fun appendCandidates(candidates: List<FeedItem>) = io {
        val existing = loadCandidatesUnlocked()
        val withIds = CandidatePoolPolicy.assignNewIds(existing, candidates)
        if (withIds.isEmpty()) return@io
        candidateJournal.append(withIds.map(CandidateJournalCodec::put))
        candidatesCache = existing + withIds
        maybeCompactCandidatesUnlocked()
    }

    /**
     * Atomically assigns fresh ids to discovered candidates (id == 0 from
     * fetchers), deduplicates against the existing pool, and appends them to
     * the journal. Returns the number of rows actually inserted. Safe for
     * concurrent platform fetches from the discovery worker.
     */
    suspend fun appendWithNewIds(candidates: List<FeedItem>): Int {
        if (candidates.isEmpty()) return 0
        return io {
            val existing = loadCandidatesUnlocked()
            val withIds = CandidatePoolPolicy.assignNewIds(existing, candidates)
            if (withIds.isEmpty()) return@io 0
            candidateJournal.append(withIds.map(CandidateJournalCodec::put))
            candidatesCache = existing + withIds
            maybeCompactCandidatesUnlocked()
            withIds.size
        }
    }

    /**
     * Mark a candidate as played. The row is KEPT (played = true) so an
     * in-progress UI session list never shifts indices mid-scroll; only the
     * unplayed count changes. The flag is buffered and persisted in the next
     * coalesced journal batch (Phase 2.7.1 / 2.8).
     */
    suspend fun markPlayed(candidateId: Long) {
        scheduleFlagFlush(pendingFlags.markPlayed(candidateId))
    }

    /**
     * Quarantines a candidate whose page/stream failed preflight resolution or
     * playback. Rejected rows are excluded from the unplayed pool forever so
     * an unavailable video can never be shown again.
     */
    suspend fun markRejected(candidateId: Long) {
        scheduleFlagFlush(pendingFlags.markRejected(candidateId))
    }

    private suspend fun scheduleFlagFlush(pendingCount: Int) {
        flagSignal.trySend(Unit)
        // A big burst (e.g. a whole failed resolution batch) is flushed at
        // once instead of waiting for the debounce.
        if (pendingCount >= MAX_PENDING_FLAGS) flushPendingWrites()
    }

    /**
     * Persists buffered played/rejected flags as one journal batch.
     * Called by the debounce loop, on reads that must be durable, and on
     * app stop.
     */
    suspend fun flushPendingWrites() = io { flushPendingFlagsUnlocked() }

    private suspend fun flushPendingFlagsUnlocked() {
        val snapshot = pendingFlags.snapshot()
        if (snapshot.isEmpty) return
        val now = System.currentTimeMillis()
        val entry = CandidateJournalCodec.flags(
            played = snapshot.played,
            rejected = snapshot.rejected,
            at = now,
        )
        if (entry != null) candidateJournal.append(entry)
        // Only clear after the journal append succeeded; a disk-full failure
        // keeps the flags pending for the next attempt.
        pendingFlags.clear(snapshot)
        val current = loadCandidatesUnlocked(applyPending = false)
        candidatesCache = snapshot.applyTo(current, at = now)
        maybeCompactCandidatesUnlocked()
    }

    /**
     * Folds the candidate journal into the base document when it grew enough
     * (or when [force] requests it, e.g. before an export/stop), applying the
     * user's watch-history retention and the rejected-cache bound.
     */
    private suspend fun maybeCompactCandidatesUnlocked(force: Boolean = false) {
        val journal = candidateJournal.read()
        val merged = loadCandidatesUnlocked(applyPending = false)
        val retention = WatchHistoryRetention.fromStorage(
            loadAppSettingsUnlocked().watchHistoryRetention,
        )
        val pruned = CandidatePoolPolicy.mergeAndPrune(
            existing = merged,
            incoming = emptyList(),
            playedCutoffMs = WatchHistoryPolicy.cutoffMs(retention, System.currentTimeMillis()),
            rejectedKeep = REJECTED_KEEP,
        )
        val journalNeedsWrite = journal.bytes > 0 && (
            force || JournalPolicy.shouldCompact(
                entries = maxOf(journal.entries.size, 1),
                journalBytes = journal.bytes,
                baseChars = readPayload(StorageFiles.CANDIDATES)?.length ?: 0,
            )
        )
        if (!journalNeedsWrite && pruned.size == merged.size) return
        saveCandidatesUnlocked(pruned)
    }

    /**
     * Best-effort flush of buffered flags and queued vault mirrors when the
     * app goes to the background. Runs on an app-owned scope so it survives
     * the Activity that triggered it.
     */
    fun flushOnStop() {
        writeScope.launch {
            try {
                io {
                    flushPendingFlagsUnlocked()
                    applyWatchHistoryRetentionUnlocked()
                    maybeCompactCandidatesUnlocked(force = true)
                    maybeCompactWatchHistoryUnlocked(force = true)
                    archiveOldEatsUnlocked()
                }
            } catch (error: Exception) {
                Log.w(STORAGE_TAG, "Could not flush storage journals on stop", error)
            }
            try {
                vault.flushNow()
            } catch (error: Exception) {
                Log.w(STORAGE_TAG, "Could not flush durable mirror on stop", error)
            }
        }
    }

    /** All unplayed, non-rejected candidates (the only rows the feed may show). */
    /**
     * Drops every unplayed candidate (a Refeed), keeping played history and the
     * rejected quarantine. The journal is folded first so no queued operation
     * can resurrect a removed row. Returns how many rows were freed.
     */
    suspend fun clearUnplayedCandidates(): Int = io {
        flushPendingFlagsUnlocked()
        maybeCompactCandidatesUnlocked(force = true)
        val all = loadCandidatesUnlocked(applyPending = false)
        val kept = all.filter { it.played || it.rejected }
        val removed = all.size - kept.size
        if (removed > 0) {
            saveCandidatesUnlocked(kept)
            Log.i(STORAGE_TAG, "Refeed freed $removed unplayed candidates")
        }
        removed
    }

    /**
     * Drops specific unplayed candidate ids (e.g. rows hidden by the NSFW/AI
     * discovery filter toggles) while preserving every played row, rejected
     * quarantine row, Saved Videos document and row order. Returns how many
     * unplayed rows were actually removed.
     */
    suspend fun removeUnplayedCandidates(ids: Set<Long>): Int = io {
        if (ids.isEmpty()) return@io 0
        flushPendingFlagsUnlocked()
        val all = loadCandidatesUnlocked(applyPending = false)
        val kept = all.filter { it.played || it.rejected || it.id !in ids }
        val removed = all.size - kept.size
        if (removed > 0) {
            saveCandidatesUnlocked(kept)
            Log.i(STORAGE_TAG, "Filtered out $removed unplayed candidate row(s)")
        }
        removed
    }

    /**
     * Transactional Refeed swap: replaces the entire unplayed pool with
     * [newItems] in ONE storage-mutex/journaled operation. Played history and
     * the rejected quarantine survive; new rows get fresh ids via the existing
     * candidate policy so an in-flight UI session never collides with old ids.
     * No envelope, journal or SAF format changes. Returns how many new rows
     * were inserted.
     */
    suspend fun replaceUnplayed(newItems: List<FeedItem>): Int = io {
        flushPendingFlagsUnlocked()
        val all = loadCandidatesUnlocked(applyPending = false)
        val history = all.filter { it.played || it.rejected }
        val added = CandidatePoolPolicy.assignNewIds(history, newItems)
        saveCandidatesUnlocked(history + added)
        Log.i(
            STORAGE_TAG,
            "Refeed swapped pool: added ${added.size}, kept ${history.size} history rows",
        )
        added.size
    }

    /**
     * Progressive per-platform Refeed commit: replaces ONLY the unplayed rows
     * belonging to [sources] while keeping played/rejected history and every
     * other platform's unplayed rows intact. One journaled operation under the
     * storage mutex, same envelope format, no storage-layer rewrite. Returns
     * how many new rows were inserted for those sources.
     */
    suspend fun replaceUnplayedForSources(
        sources: Collection<String>,
        newItems: List<FeedItem>,
    ): Int = io {
        val targetSources = sources.map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()
        if (targetSources.isEmpty()) return@io 0
        flushPendingFlagsUnlocked()
        val all = loadCandidatesUnlocked(applyPending = false)
        val kept = all.filter { row ->
            row.played || row.rejected || row.source.trim().uppercase() !in targetSources
        }
        val scoped = newItems.filter { it.source.trim().uppercase() in targetSources }
        val added = CandidatePoolPolicy.assignNewIds(kept, scoped)
        saveCandidatesUnlocked(kept + added)
        Log.i(
            STORAGE_TAG,
            "Refeed updated ${targetSources.sorted()}: added ${added.size}, kept ${kept.size} rows",
        )
        added.size
    }

    /**
     * Drops excess unplayed rows above each source's current quota target
     * while preserving played/rejected history and row order. Rebalances a
     * pool left over from old weights or stale staged generations; returns how
     * many rows were removed.
     */
    suspend fun trimUnplayedToTargets(targets: Map<String, Int>): Int = io {
        flushPendingFlagsUnlocked()
        val all = loadCandidatesUnlocked(applyPending = false)
        val kept = CandidatePoolPolicy.trimUnplayedToTargets(all, targets)
        val removed = all.size - kept.size
        if (removed > 0) {
            saveCandidatesUnlocked(kept)
            Log.i(STORAGE_TAG, "Pool trim removed $removed over-target unplayed rows")
        }
        removed
    }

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

    /**
     * Appends a watch-history record. The journal makes this O(new bytes);
     * the user's retention is applied immediately afterwards.
     *
     * Watch history is a playback record only - it is never fed to the
     * preference engine (explicit eats are the only signal).
     */
    suspend fun appendWatchHistory(record: StoredWatchHistory) = io {
        if (currentRetentionUnlocked() == WatchHistoryRetention.NONE) {
            // The user asked to keep nothing: make sure old rows disappear too.
            applyWatchHistoryRetentionUnlocked()
            return@io
        }
        watchJournal.append(json.encodeToString(record))
        watchHistoryCache = null
        applyWatchHistoryRetentionUnlocked()
        maybeCompactWatchHistoryUnlocked()
    }

    private suspend fun currentRetentionUnlocked(): WatchHistoryRetention =
        WatchHistoryRetention.fromStorage(loadAppSettingsUnlocked().watchHistoryRetention)

    /** Base document + journal entries, deduplicated oldest-first. */
    private suspend fun loadWatchHistoryFromDiskUnlocked(): List<StoredWatchHistory> {
        val text = readPayload(StorageFiles.WATCH_HISTORY)
        val base = if (text == null) {
            emptyList()
        } else {
            try {
                json.decodeFromString<StoredWatchHistoryList>(text).items
            } catch (error: Exception) {
                Log.w(STORAGE_TAG, "Corrupt watch-history payload", error)
                emptyList()
            }
        }
        val journal = watchJournal.read()
        if (journal.entries.isEmpty()) return base
        val appended = journal.entries.mapNotNull { raw ->
            try {
                json.decodeFromString<StoredWatchHistory>(raw)
            } catch (_: Exception) {
                null
            }
        }
        return WatchHistoryPolicy.merge(base, appended)
    }

    private suspend fun loadWatchHistoryUnlocked(): List<StoredWatchHistory> {
        watchHistoryCache?.let { return it }
        val pruned = WatchHistoryPolicy.prune(
            records = loadWatchHistoryFromDiskUnlocked(),
            retention = currentRetentionUnlocked(),
            nowMs = System.currentTimeMillis(),
        )
        watchHistoryCache = pruned
        return pruned
    }

    /** Load watch history (already filtered by the user's retention). */
    suspend fun loadWatchHistory(): List<StoredWatchHistory> = io { loadWatchHistoryUnlocked() }

    /**
     * Rewrites the base document when the retention removed something (or
     * when [forceWrite] is set). Used on app start/stop and after the setting
     * changes, so expired rows actually leave the disk instead of only being
     * filtered at read time.
     */
    private suspend fun applyWatchHistoryRetentionUnlocked(forceWrite: Boolean = false) {
        val retention = currentRetentionUnlocked()
        val merged = loadWatchHistoryFromDiskUnlocked()
        val pruned = WatchHistoryPolicy.prune(merged, retention, System.currentTimeMillis())
        val journal = watchJournal.read()
        val mustWrite = forceWrite ||
            pruned.size != merged.size ||
            (retention == WatchHistoryRetention.NONE && journal.entries.isNotEmpty())
        watchHistoryCache = pruned
        if (!mustWrite) return
        writePayload(StorageFiles.WATCH_HISTORY, json.encodeToString(StoredWatchHistoryList(pruned)))
        watchJournal.clear()
    }

    private suspend fun maybeCompactWatchHistoryUnlocked(force: Boolean = false) {
        val journal = watchJournal.read()
        val shouldWrite = journal.bytes > 0 &&
            (force || JournalPolicy.shouldCompact(
                entries = maxOf(journal.entries.size, 1),
                journalBytes = journal.bytes,
                baseChars = readPayload(StorageFiles.WATCH_HISTORY)?.length ?: 0,
            ))
        if (!shouldWrite) return
        val pruned = WatchHistoryPolicy.prune(
            records = loadWatchHistoryFromDiskUnlocked(),
            retention = currentRetentionUnlocked(),
            nowMs = System.currentTimeMillis(),
        )
        writePayload(StorageFiles.WATCH_HISTORY, json.encodeToString(StoredWatchHistoryList(pruned)))
        watchJournal.clear()
        watchHistoryCache = pruned
    }

    /** Deletes every watch-history record now (kept eats are untouched). */
    suspend fun clearWatchHistory() = io {
        writePayload(StorageFiles.WATCH_HISTORY, json.encodeToString(StoredWatchHistoryList(emptyList())))
        watchJournal.clear()
        watchHistoryCache = emptyList()
    }

    // ------------------------------------------------------------------
    // Eat Events (append-only source of truth for the learned menu)
    // ------------------------------------------------------------------

    /**
     * Appends an eat event to the hot log, then moves eats older than the
     * current/previous month into immutable monthly archive shards
     * (Phase 2.7.1). The shard is written BEFORE the hot log shrinks, so a
     * crash in between at worst duplicates events, which [loadEatEventsUnlocked]
     * deduplicates - never loses one.
     */
    suspend fun appendEatEvent(event: StoredEatEvent) = io {
        // Invalidate first: even a failed write may have changed the file.
        invalidateEatCache()
        val hot = loadEatDocumentUnlocked(StorageFiles.EAT_EVENTS)
        writePayload(
            StorageFiles.EAT_EVENTS,
            json.encodeToString(StoredEatEventList(hot + listOf(event))),
        )
        // Archiving is maintenance: the eat itself is already persisted, so a
        // shard failure must not make the caller think the eat was lost.
        try {
            archiveOldEatsUnlocked()
        } catch (error: Exception) {
            Log.w(STORAGE_TAG, "Could not archive old eat events; will retry", error)
        }
    }

    private suspend fun loadEatDocumentUnlocked(name: String): List<StoredEatEvent> {
        val text = readPayload(name) ?: return emptyList()
        return try {
            json.decodeFromString<StoredEatEventList>(text).items
        } catch (error: Exception) {
            Log.w(STORAGE_TAG, "Corrupt eat-events payload in $name", error)
            emptyList()
        }
    }

    /** Hot log plus every archive shard, in a stable oldest-first order. */
    private suspend fun loadEatEventsUnlocked(): List<StoredEatEvent> {
        eatEventsCache?.let { return it }
        var events = emptyList<StoredEatEvent>()
        for (name in eatDocumentNamesUnlocked()) {
            events = EatArchivePolicy.merge(events, loadEatDocumentUnlocked(name))
        }
        eatEventsCache = events
        return events
    }

    private suspend fun eatDocumentNamesUnlocked(): List<String> =
        StorageFiles.dataFilesIn(backend.list())
            .filter { it == StorageFiles.EAT_EVENTS || EatArchivePolicy.isArchiveName(it) }

    private suspend fun archiveOldEatsUnlocked(nowMs: Long = System.currentTimeMillis()) {
        val hot = loadEatDocumentUnlocked(StorageFiles.EAT_EVENTS)
        val cutoff = EatArchivePolicy.hotCutoffMs(nowMs)
        val split = EatArchivePolicy.splitForArchive(hot, cutoff)
        if (!split.hasArchive) return
        for ((month, events) in split.archive) {
            val name = EatArchivePolicy.archiveName(month)
            val existing = loadEatDocumentUnlocked(name)
            writePayload(
                name,
                json.encodeToString(StoredEatEventList(EatArchivePolicy.merge(existing, events))),
            )
        }
        writePayload(StorageFiles.EAT_EVENTS, json.encodeToString(StoredEatEventList(split.hot)))
    }

    /** Load all eat events (hot log + monthly archives) from disk. */
    suspend fun loadEatEvents(): List<StoredEatEvent> = io { loadEatEventsUnlocked() }

    /** Returns the set of page URLs that have already been eaten. */
    suspend fun eatenPageUrls(): Set<String> = io {
        eatenUrlsCache?.let { return@io it }
        val urls = loadEatEventsUnlocked().mapTo(HashSet()) { it.pageUrl }
        eatenUrlsCache = urls
        urls
    }

    // ------------------------------------------------------------------
    // Eat enrichment sidecar (Phase 2.9a.1)
    // ------------------------------------------------------------------

    /** Enriched evidence keyed to eat events (never a source of truth). */
    suspend fun loadEatEnrichment(): List<StoredEnrichmentEntry> = io {
        loadEatEnrichmentUnlocked()
    }

    private suspend fun loadEatEnrichmentUnlocked(): List<StoredEnrichmentEntry> {
        eatEnrichmentCache?.let { return it }
        val text = readPayload(StorageFiles.EAT_ENRICHMENT)
        val parsed = if (text == null) {
            emptyList()
        } else {
            try {
                EatEnrichmentPolicy.merge(
                    json.decodeFromString<StoredEatEnrichment>(text).items,
                )
            } catch (error: Exception) {
                Log.w(STORAGE_TAG, "Corrupt eat-enrichment payload; ignoring", error)
                emptyList()
            }
        }
        eatEnrichmentCache = parsed
        return parsed
    }

    /** Inserts or replaces one sidecar entry and persists the merged document. */
    suspend fun saveEatEnrichmentEntry(entry: StoredEnrichmentEntry) = io {
        val updated = EatEnrichmentPolicy.upsert(loadEatEnrichmentUnlocked(), entry)
        writePayload(
            StorageFiles.EAT_ENRICHMENT,
            fullJson.encodeToString(StoredEatEnrichment(items = updated)),
        )
        eatEnrichmentCache = updated
    }

    /** Drops sidecar entries whose eat event no longer exists. Safe to call often. */
    suspend fun pruneEatEnrichment() = io { pruneEatEnrichmentUnlocked() }

    private suspend fun pruneEatEnrichmentUnlocked() {
        val entries = loadEatEnrichmentUnlocked()
        if (entries.isEmpty()) return
        val liveKeys = loadEatEventsUnlocked().mapTo(HashSet()) {
            EatEnrichmentPolicy.eventKey(it)
        }
        val pruned = EatEnrichmentPolicy.prune(entries, liveKeys)
        if (pruned == entries) return
        writePayload(
            StorageFiles.EAT_ENRICHMENT,
            fullJson.encodeToString(StoredEatEnrichment(items = pruned)),
        )
        eatEnrichmentCache = pruned
    }

    // ------------------------------------------------------------------
    // AI menu change log (Phase 3.1b)
    // ------------------------------------------------------------------

    /** Recent AI menu changes with their Undo snapshots, newest first. */
    suspend fun loadAiMenuChanges(): List<AiMenuChange> = io { loadAiMenuChangesUnlocked() }

    private suspend fun loadAiMenuChangesUnlocked(): List<AiMenuChange> {
        aiMenuChangesCache?.let { return it }
        val text = readPayload(StorageFiles.AI_MENU_CHANGES)
        val parsed = if (text == null) {
            emptyList()
        } else {
            try {
                AiMenuChangesPolicy.sanitizeAll(
                    json.decodeFromString<StoredAiMenuChanges>(text).items,
                )
            } catch (error: Exception) {
                Log.w(STORAGE_TAG, "Corrupt AI-menu-change payload; ignoring", error)
                emptyList()
            }
        }
        aiMenuChangesCache = parsed
        return parsed
    }

    /** Appends one AI menu change, keeping the bounded newest-first ring. */
    suspend fun appendAiMenuChange(change: AiMenuChange) = io {
        val updated = AiMenuChangesPolicy.append(loadAiMenuChangesUnlocked(), change)
        writePayload(
            StorageFiles.AI_MENU_CHANGES,
            fullJson.encodeToString(StoredAiMenuChanges(items = updated)),
        )
        aiMenuChangesCache = updated
    }

    /** Removes one change (after its Undo was applied). */
    suspend fun removeAiMenuChange(id: String) = io {
        val updated = AiMenuChangesPolicy.remove(loadAiMenuChangesUnlocked(), id)
        writePayload(
            StorageFiles.AI_MENU_CHANGES,
            fullJson.encodeToString(StoredAiMenuChanges(items = updated)),
        )
        aiMenuChangesCache = updated
    }

    /**
     * Persists an AI-applied menu and its undo entry under one I/O lock. A
     * crash between the two writes keeps the new menu but can lose that undo
     * entry - never the reverse (the entry is written after the menu).
     */
    suspend fun commitAiMenuChange(profile: StoredUserProfile, change: AiMenuChange) = io {
        writePayload(StorageFiles.USER_MENU, json.encodeToString(profile))
        menuSearchIndex = null
        val updated = AiMenuChangesPolicy.append(loadAiMenuChangesUnlocked(), change)
        writePayload(
            StorageFiles.AI_MENU_CHANGES,
            fullJson.encodeToString(StoredAiMenuChanges(items = updated)),
        )
        aiMenuChangesCache = updated
    }

    // ------------------------------------------------------------------
    // TikTok snowball graph (C5)
    // ------------------------------------------------------------------

    suspend fun loadTikTokGraph(): TikTokSnowballPolicy.Graph = io {
        val cached = tiktokGraphCache
        if (cached != null) return@io cached.toGraph()
        val text = readPayload(StorageFiles.TIKTOK_GRAPH)
        val stored = if (text == null) {
            StoredTikTokGraph()
        } else {
            try {
                json.decodeFromString<StoredTikTokGraph>(text)
            } catch (error: Exception) {
                Log.w(STORAGE_TAG, "Corrupt TikTok graph; ignoring", error)
                StoredTikTokGraph()
            }
        }
        tiktokGraphCache = stored
        stored.toGraph()
    }

    suspend fun saveTikTokGraph(graph: TikTokSnowballPolicy.Graph) = io {
        val stored = StoredTikTokGraph.from(graph)
        writePayload(StorageFiles.TIKTOK_GRAPH, fullJson.encodeToString(stored))
        tiktokGraphCache = stored
    }

    // ------------------------------------------------------------------
    // AI model manifest (Phase 3.0a)
    // ------------------------------------------------------------------

    /**
     * Installed-model manifest. The bytes live in files/models and are NOT
     * part of this document: it only records id, version, file name, size,
     * checksum, license and when it was installed. Reads are sanitized, so a
     * hand-edited or restored manifest can never point outside the folder.
     */
    suspend fun loadAiModels(): StoredAiModels = io { loadAiModelsUnlocked() }

    private suspend fun loadAiModelsUnlocked(): StoredAiModels {
        aiModelsCache?.let { return it }
        val text = readPayload(StorageFiles.AI_MODELS)
        val parsed = if (text == null) {
            StoredAiModels()
        } else {
            try {
                ModelStorePolicy.sanitizeManifest(json.decodeFromString<StoredAiModels>(text))
            } catch (error: Exception) {
                Log.w(STORAGE_TAG, "Corrupt AI-model manifest; using an empty list", error)
                StoredAiModels()
            }
        }
        aiModelsCache = parsed
        return parsed
    }

    suspend fun saveAiModels(models: StoredAiModels) = io {
        val sanitized = ModelStorePolicy.sanitizeManifest(models)
        writePayload(StorageFiles.AI_MODELS, fullJson.encodeToString(sanitized))
        aiModelsCache = sanitized
    }

    // ------------------------------------------------------------------
    // User Menu
    // ------------------------------------------------------------------

    /** Save the user profile (menu + stats) to disk. */
    suspend fun saveUserProfile(profile: StoredUserProfile) = io {
        writePayload(StorageFiles.USER_MENU, json.encodeToString(profile))
        menuSearchIndex = null
    }

    /** Load the user profile from disk. */
    suspend fun loadUserProfile(): StoredUserProfile = io { loadUserProfileUnlocked() }

    private suspend fun loadUserProfileUnlocked(): StoredUserProfile {
        val text = readPayload(StorageFiles.USER_MENU) ?: return StoredUserProfile()
        return try {
            val decoded = json.decodeFromString<StoredUserProfile>(text)
            val sanitized = MenuPolicy.sanitizeProfile(decoded)
            val migrated = MenuPolicy.migrateLegacyMenu(sanitized)
            if (migrated != decoded) {
                writePayload(StorageFiles.USER_MENU, json.encodeToString(migrated))
                menuSearchIndex = null
                Log.i(STORAGE_TAG, "Migrated legacy menu rows to protected user rows")
            }
            migrated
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

    /**
     * Re-inserts a previously removed [link] (Undo) WITHOUT changing its
     * original `savedAt`, so it snaps back to the exact same display spot.
     */
    suspend fun restoreSavedLink(link: StoredSavedLink): Boolean = io {
        val existing = loadSavedLinksUnlocked()
        val wasSaved = existing.any { it.pageUrl == link.pageUrl }
        val updated = SavedLinkPolicy.restore(existing, link)
        writePayload(StorageFiles.SAVED_LINKS, json.encodeToString(StoredSavedLinksList(updated)))
        !wasSaved
    }

    /**
     * Merges backfilled metadata (title/thumb/duration/views/likes/pinned
     * thumb path) into the row for [pageUrl] without moving its position.
     */
    suspend fun updateSavedLinkMetadata(
        pageUrl: String,
        update: StoredSavedLink,
    ): Boolean = io {
        val existing = loadSavedLinksUnlocked()
        val updated = SavedLinkPolicy.mergeMetadata(existing, pageUrl, update)
        if (updated == existing) return@io false
        writePayload(StorageFiles.SAVED_LINKS, json.encodeToString(StoredSavedLinksList(updated)))
        true
    }

    /** The removed row for [pageUrl] (for the Undo snackbar), or null. */
    suspend fun savedLinkFor(pageUrl: String): StoredSavedLink? = io {
        loadSavedLinksUnlocked().firstOrNull { it.pageUrl == pageUrl }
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
    // App settings (Phase 2.8)
    // ------------------------------------------------------------------

    /** Current app-wide preferences (watch-history retention, future knobs). */
    suspend fun loadAppSettings(): StoredAppSettings = io { loadAppSettingsUnlocked() }

    private suspend fun loadAppSettingsUnlocked(): StoredAppSettings {
        appSettingsCache?.let { return it }
        val text = readPayload(StorageFiles.APP_SETTINGS)
        val parsed = if (text == null) {
            StoredAppSettings()
        } else {
            try {
                json.decodeFromString<StoredAppSettings>(text)
            } catch (error: Exception) {
                Log.w(STORAGE_TAG, "Corrupt app-settings payload; using defaults", error)
                StoredAppSettings()
            }
        }
        val sanitized = parsed.copy(
            schema = APP_SETTINGS_SCHEMA,
            watchHistoryRetention = WatchHistoryRetention
                .fromStorage(parsed.watchHistoryRetention).storageValue,
            blacklistedTopics = BlacklistPolicy.sanitize(parsed.blacklistedTopics),
        )
        val migrated = if (parsed.schema < APP_SETTINGS_SCHEMA) {
            // One-time migration: labels the user blacklisted in the legacy
            // user_image.json suppression list move into the user-owned
            // settings document. The schema bump means this runs once even
            // when the legacy list is empty or the file is already gone.
            val legacy = try {
                BlacklistPolicy.extractLegacySuppressedLabels(
                    readPayload(StorageFiles.USER_IMAGE),
                )
            } catch (error: Exception) {
                Log.w(STORAGE_TAG, "Legacy blacklist migration skipped; using settings", error)
                emptyList()
            }
            sanitized.copy(
                blacklistedTopics = BlacklistPolicy.migrate(sanitized.blacklistedTopics, legacy),
            ).also { migratedSettings ->
                writePayload(StorageFiles.APP_SETTINGS, fullJson.encodeToString(migratedSettings))
            }
        } else {
            sanitized
        }
        appSettingsCache = migrated
        return migrated
    }

    /**
     * Persists a settings change and applies it immediately: watch history and
     * played candidate rows are pruned with the new retention, and the
     * candidate journal is folded so the effect is on disk right away.
     */
    suspend fun saveAppSettings(settings: StoredAppSettings) = io {
        val sanitized = settings.copy(
            schema = APP_SETTINGS_SCHEMA,
            watchHistoryRetention = WatchHistoryRetention
                .fromStorage(settings.watchHistoryRetention).storageValue,
            blacklistedTopics = BlacklistPolicy.sanitize(settings.blacklistedTopics),
            updatedAt = System.currentTimeMillis(),
        )
        writePayload(StorageFiles.APP_SETTINGS, fullJson.encodeToString(sanitized))
        appSettingsCache = sanitized
        watchHistoryCache = null
        applyWatchHistoryRetentionUnlocked(forceWrite = true)
        maybeCompactCandidatesUnlocked(force = true)
    }

    // ------------------------------------------------------------------
    // Full-text search (Phase 2.8) over the AI-facing documents
    // ------------------------------------------------------------------

    /** Prefix-AND search over the merged eat log (hot document + monthly shards). */
    suspend fun searchEatEvents(query: String, limit: Int = 50): List<SearchIndex.SearchHit> = io {
        val events = loadEatEventsUnlocked()
        val index = eatSearchIndex ?: SearchIndex().also { idx ->
            for (event in events) {
                idx.add(
                    id = EatArchivePolicy.eventKey(event),
                    kind = "eat",
                    text = "${event.title} ${event.creator} ${event.platform} ${event.pageUrl}",
                )
            }
            eatSearchIndex = idx
        }
        index.search(query, limit)
    }

    /** Prefix-AND search over the user's menu topics and categories. */
    suspend fun searchMenu(query: String, limit: Int = 50): List<SearchIndex.SearchHit> = io {
        val profile = loadUserProfileUnlocked()
        val index = menuSearchIndex ?: SearchIndex().also { idx ->
            for (item in profile.menuItems) {
                idx.add(item.id, "menu", "${item.topic} ${item.category} ${item.source}")
            }
            menuSearchIndex = idx
        }
        index.search(query, limit)
    }

    // ------------------------------------------------------------------
    // Embedding table (Phase 2.8 groundwork for the local model)
    // ------------------------------------------------------------------

    suspend fun loadEmbeddings(): List<StoredEmbedding> = io { loadEmbeddingsUnlocked() }

    private suspend fun loadEmbeddingsUnlocked(): List<StoredEmbedding> {
        embeddingsCache?.let { return it }
        val text = readPayload(StorageFiles.EMBEDDINGS)
        val items = if (text == null) {
            emptyList()
        } else {
            try {
                fullJson.decodeFromString<StoredEmbeddingDocument>(text).items
            } catch (error: Exception) {
                Log.w(STORAGE_TAG, "Corrupt embedding payload; starting empty", error)
                emptyList()
            }
        }
        embeddingsCache = items
        return items
    }

    /** Inserts or replaces one vector; returns the new table size. */
    suspend fun saveEmbedding(embedding: StoredEmbedding): Int = io {
        val updated = EmbeddingTable.upsert(loadEmbeddingsUnlocked(), embedding)
        val document = StoredEmbeddingDocument(
            model = embedding.model,
            dim = embedding.dim,
            items = updated,
        )
        writePayload(StorageFiles.EMBEDDINGS, fullJson.encodeToString(document))
        embeddingsCache = updated
        updated.size
    }

    /**
     * Replaces the whole embedding table in one document generation
     * (Phase 3.0b backfill: upserts + pruning are computed by
     * [com.example.feeder.ai.EmbeddingBackfillPolicy]). Writing once keeps the
     * cost of embedding N vectors at one envelope write instead of N.
     */
    suspend fun saveEmbeddings(
        items: List<StoredEmbedding>,
        model: String,
        dim: Int,
    ): Int = io {
        val document = StoredEmbeddingDocument(model = model, dim = dim, items = items)
        writePayload(StorageFiles.EMBEDDINGS, fullJson.encodeToString(document))
        embeddingsCache = items
        items.size
    }

    // ------------------------------------------------------------------
    // Maintenance (Phase 2.8)
    // ------------------------------------------------------------------

    /**
     * Cheap housekeeping run at app start and on stop: persist pending flags,
     * apply retention, fold journals and archive old eats. Safe to call often;
     * every step is a no-op when nothing changed.
     */
    suspend fun runMaintenance() = io {
        flushPendingFlagsUnlocked()
        applyWatchHistoryRetentionUnlocked()
        maybeCompactCandidatesUnlocked()
        maybeCompactWatchHistoryUnlocked()
        archiveOldEatsUnlocked()
        pruneEatEnrichmentUnlocked()
    }

    // ------------------------------------------------------------------
    // Phase 2.7 - durable storage control (Settings sheet)
    // ------------------------------------------------------------------

    /** The durable-copy folder manager (SAF location + mirror queue). */
    fun vault(): StorageVault = vault

    /** Absolute path of the app-private working directory. */
    fun workingPath(): String = backend.label

    /** Every data file currently present, with its payload (for copy/export). */
    suspend fun snapshotPayloads(): Map<String, String> = io {
        // Exports must include flags that are still buffered in memory and
        // every operation still sitting in a journal: fold both first.
        flushPendingFlagsUnlocked()
        maybeCompactCandidatesUnlocked(force = true)
        maybeCompactWatchHistoryUnlocked(force = true)
        archiveOldEatsUnlocked()
        store.readAllPayloads()
    }

    /** Aggregate stats shown in the Settings sheet. */
    suspend fun storageStats(): StorageStats = io {
        flushPendingFlagsUnlocked()
        val candidates = loadCandidatesUnlocked()
        val payloads = store.readAllPayloads()
        val settings = loadAppSettingsUnlocked()
        val candidateJournalSnapshot = candidateJournal.read()
        val watchJournalSnapshot = watchJournal.read()
        StorageStats(
            totalFiles = payloads.size,
            totalChars = payloads.values.sumOf { it.length.toLong() },
            candidates = candidates.size,
            unplayed = candidates.count { !it.played && !it.rejected },
            played = candidates.count { it.played },
            rejected = candidates.count { it.rejected },
            eats = loadEatEventsUnlocked().size,
            menuItems = loadUserProfileUnlocked().menuItems.size,
            savedLinks = loadSavedLinksUnlocked().size,
            watchHistory = loadWatchHistoryUnlocked().size,
            watchHistoryRetention = settings.watchHistoryRetention,
            journalEntries = candidateJournalSnapshot.entries.size + watchJournalSnapshot.entries.size,
            journalChars = candidateJournalSnapshot.bytes + watchJournalSnapshot.bytes,
            vaultLabel = vault.currentLabel().ifBlank { null },
            vaultAvailable = vault.isAvailable(),
        )
    }

    /**
     * Restores [payloads] into the working store (per-file replace).
     * Files absent from the payload map are kept, never deleted, so restoring
     * an older/partial durable copy cannot silently erase newer local data.
     * The current state is first snapshotted under a `pre_restore_` prefix.
     */
    suspend fun restorePayloads(payloads: Map<String, String>): RestoreResult = io {
        // Persist buffered flags and fold journals first, so the pre-restore
        // snapshot is exact and no stale journal operation can replay onto the
        // restored documents.
        flushPendingFlagsUnlocked()
        maybeCompactCandidatesUnlocked(force = true)
        maybeCompactWatchHistoryUnlocked(force = true)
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
        for (name in payloads.keys.filter { StorageFiles.isDataFile(it) }) {
            val payload = payloads[name] ?: continue
            try {
                store.write(name, payload)
                restored += name
            } catch (error: Exception) {
                Log.w(STORAGE_TAG, "Restore failed for $name", error)
                failed += name
            }
        }
        // Restored documents replace the old state; journals are empty after
        // the compaction above, but clear them defensively.
        candidateJournal.clear()
        watchJournal.clear()
        val localNames = StorageFiles.dataFilesIn(backend.list())
        invalidateAllCaches()
        RestoreResult(
            restored = restored,
            failed = failed,
            keptLocal = localNames.filter { it !in payloads },
            snapshotAt = snapshotAt,
        )
    }

    /** Deletes every Feeder data document (working store only). */
    suspend fun resetAll() = io {
        val names = backend.list()
        for (name in StorageFiles.dataFilesIn(names)) {
            store.delete(name)
        }
        names
            .filter { it.startsWith(SNAPSHOT_PREFIX) }
            .forEach { old ->
                try {
                    backend.delete(old)
                } catch (_: Exception) {
                    // Best effort: orphan snapshots never affect the feed.
                }
            }
        candidateJournal.clear()
        watchJournal.clear()
        // Buffered flags refer to the deleted pool: applying them to the next
        // pool (whose ids restart from 1) would wrongly quarantine fresh rows.
        pendingFlags.clear(pendingFlags.snapshot())
        invalidateAllCaches()
    }

    private fun invalidateAllCaches() {
        candidatesCache = null
        watchHistoryCache = null
        appSettingsCache = null
        embeddingsCache = null
        eatEventsCache = null
        eatenUrlsCache = null
        eatEnrichmentCache = null
        aiMenuChangesCache = null
        tiktokGraphCache = null
        aiModelsCache = null
        eatSearchIndex = null
        menuSearchIndex = null
    }

    companion object {
        /**
         * How many quarantined (rejected) rows are remembered. This is a
         * dead-link cache, not feed content: the oldest entries are dropped
         * first and a forgotten URL is simply retried and re-rejected if it is
         * ever discovered again. Unplayed candidates are never capped.
         */
        const val REJECTED_KEEP: Int = 20_000

        /** Coalescing window for played/rejected flag writes. */
        private const val FLAG_FLUSH_DEBOUNCE_MS = 400L

        /** Flush immediately once this many flags are buffered (big reject batches). */
        private const val MAX_PENDING_FLAGS = 64

        /** Prefix for the automatic snapshot taken before a restore. */
        const val SNAPSHOT_PREFIX: String = "pre_restore_"

        @Volatile private var instance: FeedStorage? = null

        fun getInstance(context: Context, scope: CoroutineScope): FeedStorage {
            return instance ?: synchronized(this) {
                instance ?: FeedStorage(context.applicationContext, scope).also { instance = it }
            }
        }

        /** Flushes buffered writes on ON_STOP when storage was ever used. */
        fun flushOnStopIfInitialized() {
            instance?.flushOnStop()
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
    /** When the row was marked played (epoch ms; 0 for legacy rows). */
    val playedAt: Long = 0,
    /** True when resolution/playback failed or the source is unavailable. Never shown again. */
    val rejected: Boolean = false,
    /**
     * The discovery query that surfaced this video (displayed on the page so
     * the user sees WHY each video was fetched; "" for legacy rows). Bounded;
     * never a signal.
     */
    val discoveryQuery: String = "",
    /**
     * The language the resolver metadata declares for the video itself
     * (yt-dlp language, FxTwitter lang, Arctic Shift language) - the language
     * IN the video, not the upload region. Empty when unknown; the textual
     * detector is the fallback at pick time. Never a preference signal.
     */
    val videoLanguage: String = "",
    /** Public upload/publish timestamp (epoch ms; 0 = unknown). Used for Time Dial filtering. */
    val publishedAt: Long = 0L,
    /**
     * Deterministic Reddit NSFW flag (over_18 / subreddit_over_18 / NSFW flair
     * / known NSFW subreddit / parser marker). Default false for legacy rows.
     */
    val isNsfw: Boolean = false,
    /**
     * Deterministic platform metadata AI-generated flag (e.g. TikTok aigc,
     * Reddit AI marker). Text/hashtag heuristics are applied separately by
     * AiContentFilterPolicy. Default false for legacy rows.
     */
    val isAiGenerated: Boolean = false,
    /**
     * Exact why/who label for direct Creator / Subreddit slots (e.g.
     * "@FiFqoYT · Clash Royale" or "r/videos · nature (only)").
     */
    val sourceLabel: String = "",
    /**
     * Session-only tombstone: large strings were dropped to bound memory
     * behind the pager ([com.example.feeder.feed.FeedMemoryPolicy]). Never
     * written to storage (defaults to false and is omitted from JSON).
     */
    val pruned: Boolean = false,
)
