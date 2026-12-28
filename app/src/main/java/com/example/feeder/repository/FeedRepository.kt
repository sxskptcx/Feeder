package com.example.feeder.repository

import android.util.Log
import com.example.feeder.discovery.DiscoveryFilterPolicy
import com.example.feeder.discovery.DiscoveryFilterSettings
import com.example.feeder.discovery.DiscoveryTelemetry
import com.example.feeder.feed.ResolvePriority
import com.example.feeder.feed.ResolvedStream
import com.example.feeder.feed.StreamResolver
import com.example.feeder.menu.BlacklistPolicy
import com.example.feeder.menu.MenuPolicy
import com.example.feeder.preference.PreferenceEngine
import com.example.feeder.preference.PreferenceEngineFactory
import com.example.feeder.saved.SavedLinkMetadata
import com.example.feeder.storage.EvidencePolicy
import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.FeedStorage
import com.example.feeder.storage.SearchIndex
import com.example.feeder.storage.StoredAppSettings
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredSavedLink
import com.example.feeder.storage.StoredUserProfile
import com.example.feeder.storage.StoredWatchHistory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.random.Random

private const val REPO_TAG = "FeederRepository"

/** Phase 1 template videos retired for good; never seeded again. */
private val LEGACY_TEST_VIDEO_URLS: Set<String> = setOf(
    "https://www.youtube.com/watch?v=aqz-KE-bpKQ",
    "https://www.reddit.com/r/nextfuckinglevel/comments/1yds5zn/one_of_the_best_shots_of_all_time",
    "https://x.com/SpaceX/status/2104595426099728734",
    "https://www.instagram.com/reel/DJ4MEPMsSH7/",
    "https://www.tiktok.com/@looooooooch/video/7332342275151760642",
)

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
 * Phase 2.7.1: every storage call goes through [StorageBoundary], so a full
 * disk, revoked folder grant or corrupt document can never crash the feed -
 * it is logged and the caller gets a safe fallback.
 */
class FeedRepository(
    private val storage: FeedStorage,
    private val scope: CoroutineScope,
) {

    /** Preference engine - learns exclusively from explicit eat signals. */
    private var _preferenceEngine: PreferenceEngine? = null

    /** Serializes menu read-modify-write cycles (menu UI + suggestion review). */
    private val menuEditMutex = Mutex()

    /** Serializes user_settings.json read-modify-write cycles (user-owned fields). */
    private val settingsMutex = Mutex()

    private fun logStorageError(error: Exception) {
        Log.w(REPO_TAG, "Storage operation failed", error)
    }

    /**
     * Expose the engine so the feed UI (curation, menu, transparency panel) can query it.
     * Loaded lazily on first access from persisted profile + eat events.
     */
    suspend fun getPreferenceEngine(): PreferenceEngine {
        return _preferenceEngine ?: run {
            val profile = StorageBoundary.run(StoredUserProfile(), ::logStorageError) {
                storage.loadUserProfile()
            }
            val events = StorageBoundary.run(emptyList(), ::logStorageError) {
                storage.loadEatEvents()
            }
            val engine = PreferenceEngineFactory.create(profile, events)
            _preferenceEngine = engine
            engine
        }
    }

    /** Load all candidate rows (played + unplayed) - used to merge new discoveries into a live session without shifting pager indices. */
    suspend fun loadCandidates(): List<FeedItem> =
        StorageBoundary.run(emptyList(), ::logStorageError) { storage.loadCandidates() }

    /** Load only unplayed candidates (initial feed content on app start). */
    suspend fun loadUnplayedCandidates(): List<FeedItem> =
        StorageBoundary.run(emptyList(), ::logStorageError) { storage.loadUnplayedCandidates() }

    /** Count of unplayed candidates currently in the pool. */
    suspend fun unplayedCount(): Int =
        StorageBoundary.run(0, ::logStorageError) { storage.countUnplayed() }

    /**
     * One-time retirement of the Phase 1 template videos: any row still in the
     * pool for a legacy template URL is quarantined (invisible, never served
     * again). New installs have nothing to retire.
     */
    suspend fun retireLegacyTestVideoSeeds(): Int = StorageBoundary.run(0, ::logStorageError) {
        val rows = storage.loadCandidates().filter { it.pageUrl in LEGACY_TEST_VIDEO_URLS }
        for (row in rows) storage.markRejected(row.id)
        rows.size
    }

    /**
     * Insert a batch of discovered candidates (called by the discovery worker).
     * Returns the number of newly inserted items.
     */
    suspend fun insertCandidates(candidates: List<FeedItem>): Int =
        StorageBoundary.run(0, ::logStorageError) { storage.appendWithNewIds(candidates) }

    /**
     * Resolve + preflight-validate a candidate's stream BEFORE it enters the
     * visible feed. Throws on failure; the caller quarantines the candidate
     * with [rejectCandidate] so it is never shown. Marking played happens only
     * when the validated video is actually shown ([markPlayed]).
     */
    suspend fun resolveStreamFor(
        feedItem: FeedItem,
        priority: ResolvePriority = ResolvePriority.NEXT,
    ): ResolvedStream = StreamResolver.resolve(feedItem.pageUrl, priority)

    /** Permanently quarantine a candidate that failed resolution or playback. */
    suspend fun rejectCandidate(
        candidateId: Long,
        source: String? = null,
        reason: String? = null,
    ) {
        StorageBoundary.run(Unit, ::logStorageError) { storage.markRejected(candidateId) }
        if (!source.isNullOrBlank()) {
            DiscoveryTelemetry.recordRuntimeError(
                source = source,
                reason = reason.orEmpty().ifBlank { "quarantined" },
            )
        }
    }

    /** Recomputes the dev overlay's quarantine snapshot from candidate rows. */
    suspend fun refreshDiscoveryQuarantine() {
        val candidates = StorageBoundary.run(emptyList(), ::logStorageError) {
            storage.loadCandidates()
        }
        DiscoveryTelemetry.refreshQuarantine(candidates)
    }

    /** Mark a candidate as played and record it in watch history. */
    suspend fun markPlayed(candidateId: Long, watchDurationSec: Int = 0, completed: Boolean = false) {
        StorageBoundary.run(Unit, ::logStorageError) {
            storage.markPlayed(candidateId)
        }
        scope.launch {
            StorageBoundary.run(Unit, ::logStorageError) {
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
    }

    /**
     * Phase 2.8 housekeeping: applies the user's watch-history retention,
     * folds storage journals and archives old eats. Called once at app start;
     * every step is a no-op when nothing changed.
     */
    suspend fun runStorageMaintenance() {
        StorageBoundary.run(Unit, ::logStorageError) { storage.runMaintenance() }
    }

    /** App-wide preferences (currently the watch-history retention). */
    suspend fun getAppSettings(): StoredAppSettings =
        StorageBoundary.run(StoredAppSettings(), ::logStorageError) { storage.loadAppSettings() }

    /** Persists a settings change and applies its retention immediately. */
    suspend fun saveAppSettings(settings: StoredAppSettings) {
        StorageBoundary.run(Unit, ::logStorageError) { storage.saveAppSettings(settings) }
    }

    /** Current NSFW/AI discovery filter toggles. */
    suspend fun getDiscoveryFilterSettings(): DiscoveryFilterSettings =
        StorageBoundary.run(DiscoveryFilterSettings(), ::logStorageError) {
            DiscoveryFilterSettings.from(storage.loadAppSettings())
        }

    /**
     * Applies the active NSFW (Reddit only) / AI-generated filters to the
     * unplayed candidate pool in place: drops only unplayed rows that fail the
     * filters (plus excess/adjacent NSFW rows when Reddit NSFW is allowed).
     * Played history, rejected quarantine and Saved Videos are never touched.
     * Returns how many unplayed rows were removed.
     */
    suspend fun purgeFilteredUnplayed(): Int =
        purgeFilteredUnplayed(getDiscoveryFilterSettings())

    suspend fun purgeFilteredUnplayed(
        settings: DiscoveryFilterSettings,
    ): Int = StorageBoundary.run(0, ::logStorageError) {
        val unplayed = storage.loadUnplayedCandidates()
        val kept = DiscoveryFilterPolicy.filterQueue(unplayed, settings)
        val keptIds = kept.mapTo(HashSet()) { it.id }
        val droppedIds = unplayed.asSequence()
            .map { it.id }
            .filter { it !in keptIds }
            .toSet()
        val removed = if (droppedIds.isEmpty()) 0 else {
            storage.removeUnplayedCandidates(droppedIds)
        }
        android.util.Log.d(
            "FeederFilter",
            "queue refresh unplayed=${unplayed.size} removed=$removed " +
                "hideNsfw=${settings.hideRedditNsfw} hideAi=${settings.hideAiGenerated}",
        )
        removed
    }

    /** The local playback record, already filtered by the user's retention. */
    suspend fun getWatchHistory(): List<StoredWatchHistory> =
        StorageBoundary.run(emptyList(), ::logStorageError) { storage.loadWatchHistory() }

    /** Deletes every watch-history record now (eats are untouched). */
    suspend fun clearWatchHistory() {
        StorageBoundary.run(Unit, ::logStorageError) { storage.clearWatchHistory() }
    }

    /** Prefix-AND full-text search over the merged eat log. */
    suspend fun searchEats(query: String, limit: Int = 50): List<SearchIndex.SearchHit> =
        StorageBoundary.run(emptyList(), ::logStorageError) { storage.searchEatEvents(query, limit) }

    /** Prefix-AND full-text search over the user's menu topics. */
    suspend fun searchMenu(query: String, limit: Int = 50): List<SearchIndex.SearchHit> =
        StorageBoundary.run(emptyList(), ::logStorageError) { storage.searchMenu(query, limit) }

    // ------------------------------------------------------------------
    // Eat Events (Phase 2.5a - Eating Interaction Foundation)
    // ------------------------------------------------------------------

    private val FOOD_EMOJIS = listOf("🍕", "🍔", "🍩", "🍟", "🌮", "🍣", "🍦", "🍿")

    /** Returns a random food emoji for the eat overlay. */
    fun randomFoodEmoji(): String = FOOD_EMOJIS.random(Random)

    /**
     * Records an "eat" (double-tap = like) for a feed item.
     * Appends an EatEvent to the eat log and updates the User Menu
     * through the preference engine (explicit eat signals only - never
     * watchtime or hidden engagement metrics).
     */
    suspend fun recordEat(
        feedItem: FeedItem,
        stream: ResolvedStream? = null,
        foodEmoji: String = randomFoodEmoji(),
    ) {
        val now = System.currentTimeMillis()
        val event = StoredEatEvent(
            videoId = feedItem.pageUrl.hashCode().toString(),
            platform = feedItem.source,
            pageUrl = feedItem.pageUrl,
            title = feedItem.title,
            creator = feedItem.creator,
            timestamp = now,
            foodEmoji = foodEmoji,
            // Capture the metadata the feed already validated (2.9a) plus the
            // richer extractor fields when the stream is available (2.9a.1).
            evidence = EvidencePolicy.from(
                item = feedItem,
                nowMs = now,
                tags = stream?.tags.orEmpty(),
                categories = stream?.categories.orEmpty(),
                language = stream?.language.orEmpty(),
                creatorSubscribers = stream?.creatorSubscribers ?: 0L,
            ),
        )
        // If the source-of-truth append failed, stop: the eat never happened.
        val appended = StorageBoundary.run(false, ::logStorageError) {
            storage.appendEatEvent(event)
            true
        }
        if (!appended) return
        // 3.1c: no menu write here. Eats are evidence; the menu changes only
        // when the user cooks or edits it explicitly.
    }

    /** Load all eat events from storage (hot log + monthly archives). */
    suspend fun getEatEvents(): List<StoredEatEvent> =
        StorageBoundary.run(emptyList(), ::logStorageError) { storage.loadEatEvents() }

    /** Returns true if the page URL has already been eaten. */
    suspend fun isEaten(pageUrl: String): Boolean =
        StorageBoundary.run(false, ::logStorageError) {
            storage.eatenPageUrls().contains(pageUrl)
        }

    // ------------------------------------------------------------------
    // User Menu (Phase 2.5b - User Menu UI + 2.5c - Preference Learning)
    // ------------------------------------------------------------------

    /** The user's feed language filter (empty = all). */
    suspend fun languageFilter(): List<String> =
        StorageBoundary.run(emptyList(), ::logStorageError) {
            storage.loadAppSettings().allowedLanguages
        }

    /**
     * Saves the language filter from the Menu's Languages tab. A language edit
     * invalidates every unplayed row already selected under the old filter, so
     * the pool is cleared (played history and quarantine survive) and the next
     * discovery run refills it for the new language selection.
     */
    suspend fun updateLanguageFilter(codes: List<String>) {
        val sanitized = com.example.feeder.language.LanguagePolicy.sanitize(codes)
        settingsMutex.withLock {
            StorageBoundary.run(Unit, ::logStorageError) {
                val current = storage.loadAppSettings()
                storage.saveAppSettings(
                    current.copy(
                        allowedLanguages = sanitized,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            }
        }
        val freed = StorageBoundary.run(0, ::logStorageError) {
            storage.clearUnplayedCandidates()
        }
        android.util.Log.i(
            "FeederRepository",
            "Language filter changed; cleared $freed stale unplayed rows",
        )
    }

    /** Per-platform discovery weights (empty = equal). */
    suspend fun sourceWeights(): Map<String, Double> =
        StorageBoundary.run(emptyMap(), ::logStorageError) {
            storage.loadAppSettings().sourceWeights
        }

    /** Saves the Sources tab sliders (0..1 per platform). */
    suspend fun updateSourceWeights(weights: Map<String, Double>) {
        settingsMutex.withLock {
            StorageBoundary.run(Unit, ::logStorageError) {
                val current = storage.loadAppSettings()
                storage.saveAppSettings(
                    current.copy(
                        sourceWeights = com.example.feeder.discovery.SourceWeightPolicy.sanitize(weights),
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            }
        }
    }

    /** Load the user profile (menu + stats). */
    suspend fun getUserProfile(): StoredUserProfile =
        StorageBoundary.run(StoredUserProfile(), ::logStorageError) { storage.loadUserProfile() }

    /** Save the user profile (menu + stats). */
    suspend fun saveUserProfile(profile: StoredUserProfile) {
        StorageBoundary.run(Unit, ::logStorageError) { storage.saveUserProfile(profile) }
    }

    /**
     * Persists an explicit Menu UI edit (items, portion, frequency, global
     * dials) and updates the live preference engine so curation reacts on the
     * next pipeline pass. Only explicit user actions reach this method.
     */
    suspend fun updateUserMenu(profile: StoredUserProfile) {
        menuEditMutex.withLock { saveMenu(profile) }
    }

    /** Save + engine sync; callers hold [menuEditMutex]. */
    private suspend fun saveMenu(profile: StoredUserProfile) {
        StorageBoundary.run(Unit, ::logStorageError) {
            withContext(Dispatchers.IO) { storage.saveUserProfile(profile) }
        }
        syncPreferenceEngine(profile)
    }

    /** Updates the live engine after a menu write; callers hold [menuEditMutex]. */
    private suspend fun syncPreferenceEngine(profile: StoredUserProfile) {
        val engine = _preferenceEngine ?: getPreferenceEngine().also { _preferenceEngine = it }
        engine.updateProfile(profile)
    }

    /** Null on a real I/O failure (a corrupt document still reads as empty). */
    private suspend fun loadMenuOrNull(): StoredUserProfile? =
        StorageBoundary.run<StoredUserProfile?>(null, ::logStorageError) {
            storage.loadUserProfile()
        }

    /** A manual category edit from the Menu. */
    suspend fun updateMenuItemCategory(
        itemId: String,
        category: String,
    ): StoredUserProfile? = menuEditMutex.withLock {
        val current = loadMenuOrNull() ?: return@withLock null
        val updated = MenuPolicy.setCategory(
            current,
            itemId,
            category,
            MenuPolicy.CATEGORY_SOURCE_USER,
        )
        if (updated == current) return@withLock current
        saveMenu(updated)
        updated
    }

    /** Legacy locked flag toggle (all menu rows are protected USER rows). */
    suspend fun setMenuItemLocked(itemId: String, locked: Boolean) {
        menuEditMutex.withLock {
            val current = loadMenuOrNull() ?: return@withLock
            saveMenu(MenuPolicy.setLocked(current, itemId, locked))
        }
    }

    /** Labels the user blacklisted (user-owned, in user_settings.json). */
    suspend fun getBlacklistedTopics(): List<String> =
        StorageBoundary.run(emptyList(), ::logStorageError) {
            storage.loadAppSettings().blacklistedTopics
        }

    /** Vetoes a topic so future menu/discovery suggestions never include it. */
    suspend fun blacklistMenuTopic(topic: String) {
        settingsMutex.withLock {
            StorageBoundary.run(Unit, ::logStorageError) {
                val current = storage.loadAppSettings()
                val updatedTopics = BlacklistPolicy.add(current.blacklistedTopics, topic)
                if (updatedTopics != current.blacklistedTopics) {
                    storage.saveAppSettings(current.copy(blacklistedTopics = updatedTopics))
                }
            }
        }
    }

    /** Removes one topic from the user-owned blacklist. */
    suspend fun unblacklistMenuTopic(topic: String) {
        settingsMutex.withLock {
            StorageBoundary.run(Unit, ::logStorageError) {
                val current = storage.loadAppSettings()
                val updatedTopics = BlacklistPolicy.remove(current.blacklistedTopics, topic)
                if (updatedTopics != current.blacklistedTopics) {
                    storage.saveAppSettings(current.copy(blacklistedTopics = updatedTopics))
                }
            }
        }
    }

    /** Purge played candidates (no-op - played items are removed on resolve). */
    suspend fun purgePlayed() {
        // Played items are removed from the pool when resolved.
    }

    // ------------------------------------------------------------------
    // Saved Links (Phase 2.5e + Phase 2.6 Saved Videos)
    // ------------------------------------------------------------------

    /**
     * Persist a feed item's link on device for the Saved Videos page.
     * Every field already known on the [FeedItem] is snapshotted immediately
     * (zero UI lag); a background coroutine then pins the thumbnail file
     * locally so offline miniatures never rot (Coil's LRU disk cache evicts,
     * and TikTok/Instagram CDN URLs expire).
     */
    suspend fun saveLink(feedItem: FeedItem): Boolean {
        val savedAt = System.currentTimeMillis()
        val stored = StorageBoundary.run(false, ::logStorageError) {
            storage.saveLink(
                StoredSavedLink(
                    pageUrl = feedItem.pageUrl,
                    title = feedItem.title,
                    creator = feedItem.creator,
                    source = feedItem.source,
                    savedAt = savedAt,
                    platform = SavedLinkMetadata.platformFor(feedItem.source, feedItem.pageUrl),
                    thumbnailUrl = feedItem.thumbnailUrl.takeIf { it.isNotBlank() },
                    durationMs = feedItem.durationSec.takeIf { it > 0 }?.let { it * 1000L },
                    viewCount = feedItem.viewCount.takeIf { it > 0 },
                    likeCount = feedItem.likeCount.takeIf { it > 0 },
                    metadataFetchedAt = savedAt,
                ),
            )
        }
        // Best-effort pinned thumbnail; failures never block the save.
        scope.launch {
            SavedLinkMetadata.pinThumbnail(storage, feedItem.pageUrl, feedItem.thumbnailUrl)
        }
        return stored
    }

    /**
     * Snapshot a resolved stream's richer metadata (resolved at play time)
     * into the already-saved row, without moving its position.
     */
    suspend fun updateSavedLinkFromStream(stream: ResolvedStream): Boolean {
        val existing = getSavedLink(stream.pageUrl) ?: return false
        return StorageBoundary.run(false, ::logStorageError) {
            storage.updateSavedLinkMetadata(
                pageUrl = stream.pageUrl,
                update = existing.copy(
                    title = stream.title.takeIf { it.isNotBlank() && it != "(untitled)" }
                        ?: existing.title,
                    creator = stream.creator.takeIf { it.isNotBlank() && it != "Unknown" }
                        ?: existing.creator,
                    durationMs = stream.durationSec.takeIf { it > 0 }
                        ?.let { it * 1000L } ?: existing.durationMs,
                    viewCount = stream.viewCount.takeIf { it > 0 } ?: existing.viewCount,
                    likeCount = stream.likeCount.takeIf { it > 0 } ?: existing.likeCount,
                    metadataFetchedAt = System.currentTimeMillis(),
                ),
            )
        }
    }

    /** The saved row for [pageUrl] (Undo target), or null when not saved. */
    suspend fun getSavedLink(pageUrl: String): StoredSavedLink? =
        StorageBoundary.run(null, ::logStorageError) { storage.savedLinkFor(pageUrl) }

    /**
     * Removes a previously saved link. When the user later taps Undo, the
     * row returned here is re-inserted with its ORIGINAL `savedAt` so it
     * snaps back to the exact same sorted position. The pinned thumbnail file
     * is NOT deleted yet; the caller deletes it only after Undo expires.
     */
    suspend fun removeSavedLink(pageUrl: String): StoredSavedLink? {
        val removed = StorageBoundary.run(null, ::logStorageError) {
            val row = storage.savedLinkFor(pageUrl)
            storage.removeSavedLink(pageUrl)
            row
        }
        return removed
    }

    /** Re-inserts a removed row with its original `savedAt` (Undo). */
    suspend fun restoreSavedLink(link: StoredSavedLink): Boolean =
        StorageBoundary.run(false, ::logStorageError) { storage.restoreSavedLink(link) }

    /**
     * Deletes the pinned thumbnail file for [pageUrl] (called only after the
     * Undo snackbar expired/dismissed). Missing files are a no-op.
     */
    suspend fun deletePinnedThumb(pageUrl: String) {
        StorageBoundary.run(Unit, ::logStorageError) {
            SavedLinkMetadata.deletePinnedThumb(storage, pageUrl)
        }
    }

    /** Page URLs already saved on device. */
    suspend fun savedPageUrls(): Set<String> =
        StorageBoundary.run(emptySet(), ::logStorageError) { storage.savedPageUrls() }

    /**
     * All saved links in strict display order: latest saved first
     * ([SavedLinkPolicy.sortForDisplay]); legacy `savedAt == 0` rows sit at
     * the bottom in reversed insertion order.
     */
    suspend fun getSavedLinks(): List<StoredSavedLink> =
        StorageBoundary.run(emptyList(), ::logStorageError) {
            val links = storage.loadSavedLinks()
            withContext(Dispatchers.IO) { SavedLinkMetadata.sortForDisplay(links) }
        }

    /**
     * Backfills metadata + pinned miniatures for the saved rows that are
     * still missing data, bounded to [maxConcurrent] parallel fetches. Runs
     * only while the Saved Videos screen is open; safe to cancel on exit.
     */
    suspend fun backfillSavedLinks(maxConcurrent: Int = 3) {
        val pending = StorageBoundary.run(emptyList(), ::logStorageError) {
            storage.loadSavedLinks().filter { SavedLinkMetadata.needsBackfill(it) }
        }
        if (pending.isEmpty()) return
        SavedLinkMetadata.backfill(
            storage = storage,
            links = pending,
            maxConcurrent = maxConcurrent,
        )
    }
}
