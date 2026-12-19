package com.example.feeder.repository

import android.util.Log
import com.example.feeder.ai.AiMenuChange
import com.example.feeder.ai.AiMenuChangesPolicy
import com.example.feeder.ai.EatEnrichmentPolicy
import com.example.feeder.ai.FacetState
import com.example.feeder.ai.HeuristicProfileEngine
import com.example.feeder.ai.MenuOperation
import com.example.feeder.ai.MenuProposalOutput
import com.example.feeder.ai.MenuProposalPolicy
import com.example.feeder.ai.MenuRebuildOutput
import com.example.feeder.ai.MenuRebuildPolicy
import com.example.feeder.ai.ProfileUpdateOutput
import com.example.feeder.ai.ProfileUpdatePolicy
import com.example.feeder.ai.ProfileViewerPolicy
import com.example.feeder.ai.SemanticInterest
import com.example.feeder.ai.SemanticProfilePolicy
import com.example.feeder.ai.StableHash
import com.example.feeder.ai.UserImage
import com.example.feeder.ai.UserImagePolicy
import com.example.feeder.feed.ResolvedStream
import com.example.feeder.feed.StreamResolver
import com.example.feeder.menu.MenuPolicy
import com.example.feeder.preference.PreferenceEngine
import com.example.feeder.preference.PreferenceEngineFactory
import com.example.feeder.storage.EvidencePolicy
import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.FeedStorage
import com.example.feeder.storage.SearchIndex
import com.example.feeder.storage.StoredAppSettings
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredEmbedding
import com.example.feeder.storage.StoredInterest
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

/** Revision reason for a model-applied profile update (bounded by the log policy). */
private const val AI_PROFILE_REASON = "AI profile update"

/** Revision reason for a cook-applied profile. */
private const val COOK_PROFILE_REASON = "AI cook"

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
private const val MAX_DISCOVERY_QUERIES = 100

class FeedRepository(
    private val storage: FeedStorage,
    private val scope: CoroutineScope,
) {

    /** Preference engine - learns exclusively from explicit eat signals. */
    private var _preferenceEngine: PreferenceEngine? = null

    /**
     * Serializes read-modify-write cycles on user_image.json between the
     * background rebuild and explicit viewer edits (2.9d).
     */
    private val userImageMutex = Mutex()

    /** Serializes menu read-modify-write cycles (menu UI + suggestion review). */
    private val menuEditMutex = Mutex()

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
     * First-run seeding is RETIRED: the Phase 1 template videos kept coming
     * back after a data reset because this ran whenever the pool was empty.
     * Kept only so old call sites/tests can see the documented removal - the
     * feed no longer calls it.
     */
    @Deprecated("Template seeds are retired; discovery fills the ring.")
    suspend fun seedTestVideosIfEmpty(): Boolean =
        StorageBoundary.run(false, ::logStorageError) {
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
            storage.seedIfEmpty(seeds)
        }

    /**
     * Retires the Phase 1 template videos for good: any row still in the pool
     * for a template URL is quarantined (invisible, never served again).
     * Returns how many rows were retired.
     */
    suspend fun retireTestVideoSeeds(): Int = StorageBoundary.run(0, ::logStorageError) {
        val urls = com.example.feeder.feed.TestVideos.videos.mapTo(HashSet()) { it.pageUrl }
        val rows = storage.loadCandidates().filter { it.pageUrl in urls }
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
    suspend fun resolveStreamFor(feedItem: FeedItem): ResolvedStream =
        StreamResolver.resolve(feedItem.pageUrl)

    /** Permanently quarantine a candidate that failed resolution or playback. */
    suspend fun rejectCandidate(candidateId: Long) {
        StorageBoundary.run(Unit, ::logStorageError) { storage.markRejected(candidateId) }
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

    /** Reads a vector from the Phase 3 embedding table (null when absent). */
    suspend fun findEmbedding(key: String): StoredEmbedding? =
        StorageBoundary.run(null, ::logStorageError) { storage.findEmbedding(key) }

    /**
     * Aggregates the derived vector table into the multi-interest semantic
     * profile (Phase 3.0c). Inputs are only explicit signals (menu topics,
     * user-image facets, eaten videos); returns an empty list when no vectors
     * exist yet, so curation simply stays lexical.
     */
    suspend fun semanticInterests(nowMs: Long = System.currentTimeMillis()): List<SemanticInterest> =
        withContext(Dispatchers.IO) {
            StorageBoundary.run(emptyList(), ::logStorageError) {
                val rows = storage.loadEmbeddings()
                val anchor = rows.firstOrNull { it.model.isNotBlank() && it.dim > 0 }
                    ?: return@run emptyList()
                val profile = storage.loadUserProfile()
                val image = storage.loadUserImage()
                val eatLabels = storage.loadEatEvents().associate { it.pageUrl to it.title }
                SemanticProfilePolicy.aggregate(
                    rows = rows,
                    menuItems = profile.menuItems,
                    facets = image.facets.filter { it.state == FacetState.ACTIVE },
                    eatLabels = eatLabels,
                    modelId = anchor.model,
                    dim = anchor.dim,
                    nowMs = nowMs,
                )
            }
        }

    /** Get user interests (for Phase 3 ranking). */
    suspend fun getUserInterests(): List<StoredInterest> =
        StorageBoundary.run(emptyList(), ::logStorageError) { storage.loadInterests() }

    /** Save or update a user interest (for Phase 3 feedback buttons). */
    suspend fun saveUserInterest(interest: StoredInterest) {
        StorageBoundary.run(Unit, ::logStorageError) {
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
    }

    /**
     * One-time purge of the Phase-2 placeholder interests ("Technology",
     * "Science", "Documentaries", "Short Clips"). Those were seeded as
     * defaults and were then consumed as 0.9-weight "AI seeds" by discovery,
     * so every fresh install searched the same four generic topics instead of
     * model-generated queries. Real AI/user queries are never touched.
     */
    suspend fun retireLegacyInterestSeeds() {
        StorageBoundary.run(Unit, ::logStorageError) {
            val existing = storage.loadInterests()
            val legacy = setOf("technology", "science", "documentaries", "short clips")
            val kept = existing.filter { it.topic.trim().lowercase() !in legacy }
            if (kept.size != existing.size) {
                storage.saveInterests(kept)
            }
        }
    }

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

    /** Saves the language filter from the Menu's Languages tab. */
    suspend fun updateLanguageFilter(codes: List<String>) {
        StorageBoundary.run(Unit, ::logStorageError) {
            val current = storage.loadAppSettings()
            storage.saveAppSettings(
                current.copy(
                    allowedLanguages = com.example.feeder.language.LanguagePolicy.sanitize(codes),
                    updatedAt = System.currentTimeMillis(),
                ),
            )
        }
        // The filter changed: rows already in the pool that now fail it would
        // keep arriving from behind the pager. Mark disallowed UNPLAYED rows
        // rejected so the pool cleans itself immediately (played history and
        // already-rejected quarantine untouched).
        purgeDisallowedUnplayed(codes)
    }

    /**
     * Marks unplayed candidates whose detected language fails the filter as
     * rejected, so a language edit cleans the pool instead of waiting for
     * every stale row to be played. Unknown-language rows always pass
     * (LanguagePolicy.allows), so an empty result can never happen by accident.
     */
    suspend fun purgeDisallowedUnplayed(codes: List<String>) {
        StorageBoundary.run(Unit, ::logStorageError) block@{
            val allowed = com.example.feeder.language.LanguagePolicy.sanitize(codes)
            if (allowed.isEmpty()) return@block
            val unplayed = storage.loadUnplayedCandidates()
            val disallowed = ArrayList<Long>()
            for (item in unplayed) {
                val detected = if (item.videoLanguage.isNotBlank()) {
                    item.videoLanguage
                } else {
                    com.example.feeder.language.LanguageDetector.detect(
                        listOfNotNull(item.title, item.creator, item.description).joinToString(" "),
                    )
                }
                if (!com.example.feeder.language.LanguagePolicy.allows(detected, allowed)) {
                    disallowed += item.id
                }
            }
            if (disallowed.isNotEmpty()) {
                for (id in disallowed) storage.markRejected(id)
                android.util.Log.i(
                    "FeederRepository",
                    "Language filter purged ${disallowed.size} disallowed unplayed rows",
                )
            }
        }
    }

    /** Per-platform discovery weights (empty = equal). */
    suspend fun sourceWeights(): Map<String, Double> =
        StorageBoundary.run(emptyMap(), ::logStorageError) {
            storage.loadAppSettings().sourceWeights
        }

    /** Saves the Sources tab sliders (0..1 per platform). */
    suspend fun updateSourceWeights(weights: Map<String, Double>) {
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

    /**
     * Refeed: free the unplayed pool and restart discovery from the CURRENT
     * query mix (menu + dials + AI seeds). The AI seed store is NEVER touched
     * here: menu queries must not overwrite model-generated seeds, and a
     * cancelled generation must never lose an earlier batch. Played history
     * and the quarantine stay. Returns how many candidate rows were freed.
     */
    suspend fun refeed(): Int {
        val freed = StorageBoundary.run(0, ::logStorageError) {
            storage.clearUnplayedCandidates()
        }
        return freed
    }

    /** Persists AI-invented exploration queries for discovery (replaces). */
    suspend fun saveDiscoveryQueries(queries: List<String>) {
        StorageBoundary.run(Unit, ::logStorageError) {
            storage.saveInterests(toInterests(queries))
        }
    }

    /**
     * Merges new AI queries into the stored seeds (a cancelled generation must
     * never lose an earlier one). Returns the total stored.
     */
    suspend fun mergeDiscoveryQueries(queries: List<String>): Int =
        StorageBoundary.run(0, ::logStorageError) {
            val existing = storage.loadInterests().map { it.topic }
            val merged = toInterests(existing + queries)
            storage.saveInterests(merged)
            merged.size
        }

    private fun toInterests(queries: List<String>): List<StoredInterest> =
        queries
            .map { it.trim().take(80) }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .take(MAX_DISCOVERY_QUERIES)
            .map { StoredInterest(it, 1.0) }

    /** The AI-invented exploration queries currently in use. */
    suspend fun discoveryQueries(): List<String> =
        StorageBoundary.run(emptyList(), ::logStorageError) {
            storage.loadInterests().map { it.topic }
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

    /**
     * Incrementally folds new eat events into user_image.json (Phase 2.9b).
     *
     * The merged eat log is oldest-first, so [UserImage.builtFrom] is a valid
     * cursor: only eats not yet processed are replayed. A restored/reset log
     * that is shorter than the cursor rebuilds from scratch. Best effort - a
     * failure never affects the feed or the eat that caused it.
     */
    suspend fun updateUserImageIfNeeded() {
        userImageMutex.withLock {
            StorageBoundary.run(Unit, ::logStorageError) {
                val events = storage.loadEatEvents()
                var image = storage.loadUserImage()
                if (image.builtFrom.eats > events.size) image = UserImage()
                val start = image.builtFrom.eats.coerceIn(0, events.size)
                if (start >= events.size) return@run

                val enrichment = storage.loadEatEnrichment().associateBy { it.key }
                val engine = HeuristicProfileEngine()
                for (event in events.drop(start)) {
                    image = UserImagePolicy.applyEat(
                        image = image,
                        observation = engine.observe(
                            event,
                            EatEnrichmentPolicy.overlay(event, enrichment),
                        ),
                        nowMs = event.timestamp.coerceAtLeast(0),
                    )
                }

                val now = System.currentTimeMillis()
                image = UserImagePolicy.decayTo(image, now)
                image = UserImagePolicy.sanitize(image).copy(
                    generation = image.generation + 1,
                    updatedAt = now,
                    builtFrom = image.builtFrom.copy(
                        eats = events.size,
                        lastEatAt = maxOf(
                            image.builtFrom.lastEatAt,
                            events.lastOrNull()?.timestamp ?: 0L,
                        ),
                    ),
                )
                image = image.copy(summary = UserImagePolicy.summarize(image))
                storage.commitUserImage(image)
            }
        }
    }

    /** Restores the newest AI revision; null when there is nothing to undo. */
    suspend fun undoLastUserImageRevision(): UserImage? =
        userImageMutex.withLock {
            StorageBoundary.run(null, ::logStorageError) {
                storage.undoLastUserImageRevision()
            }
        }

    /** Number of undo snapshots kept for the taste profile. */
    suspend fun getProfileRevisionCount(): Int =
        StorageBoundary.run(0, ::logStorageError) {
            storage.loadProfileRevisions().size
        }

    /** Loads the persisted user image (2.9d reads it). */
    suspend fun getUserImage(): UserImage =
        StorageBoundary.run(UserImage(), ::logStorageError) { storage.loadUserImage() }

    /**
     * Applies one explicit viewer edit and records an undo revision in the
     * same storage transaction. The transform is re-run against the freshest
     * image under [userImageMutex], so a background rebuild cannot be lost.
     */
    suspend fun editUserImage(
        reason: String,
        transform: (UserImage) -> ProfileViewerPolicy.EditResult,
    ): ProfileViewerPolicy.EditResult = userImageMutex.withLock {
        StorageBoundary.run(
            ProfileViewerPolicy.EditResult.Rejected("Storage unavailable"),
            ::logStorageError,
        ) {
            val current = storage.loadUserImage()
            when (val result = transform(current)) {
                is ProfileViewerPolicy.EditResult.Applied -> {
                    storage.commitUserImage(
                        result.image,
                        ProfileViewerPolicy.revision(current, reason, System.currentTimeMillis()),
                    )
                    result
                }

                is ProfileViewerPolicy.EditResult.Rejected -> result
            }
        }
    }

    suspend fun renameUserFacet(facetId: String, newLabel: String) =
        editUserImage(ProfileViewerPolicy.REASON_RENAMED) {
            ProfileViewerPolicy.renameFacet(it, facetId, newLabel, System.currentTimeMillis())
        }

    suspend fun deleteUserFacet(facetId: String) =
        editUserImage(ProfileViewerPolicy.REASON_DELETED) {
            ProfileViewerPolicy.deleteFacet(it, facetId, System.currentTimeMillis())
        }

    suspend fun hideUserFacet(
        facetId: String,
        reason: String = ProfileViewerPolicy.REASON_HIDDEN,
    ) = editUserImage(reason) {
        ProfileViewerPolicy.hideFacet(
            it,
            facetId,
            reason,
            nowMs = System.currentTimeMillis(),
        )
    }

    suspend fun restoreUserFacet(facetIdOrLabel: String) =
        editUserImage(ProfileViewerPolicy.REASON_RESTORED) {
            ProfileViewerPolicy.restoreSuppressed(
                it,
                facetIdOrLabel,
                System.currentTimeMillis(),
            )
        }

    // ------------------------------------------------------------------
    // Menu suggestion review (Phase 2.9d)
    // ------------------------------------------------------------------

    /**
     * A deterministic local menu proposal built from the taste profile, or
     * null when nothing new is worth suggesting. The LLM replaces the source
     * later; the review/apply/undo path stays the same.
     */
    suspend fun suggestMenuFromProfile(): MenuProposalOutput? {
        val image = getUserImage()
        val profile = getUserProfile()
        return MenuProposalPolicy.suggestFromImage(image, profile)
            .takeIf { it.operations.isNotEmpty() }
    }

    /** Plans [proposal] against the current menu without saving anything. */
    suspend fun previewMenuProposal(proposal: MenuProposalOutput): MenuProposalPolicy.MenuPlan =
        menuEditMutex.withLock {
            val current = loadMenuOrNull() ?: return@withLock menuUnavailablePlan()
            MenuProposalPolicy.plan(current, proposal)
        }

    /**
     * Applies [proposal] atomically and returns the plan. The caller keeps
     * [MenuProposalPolicy.MenuPlan.previous] for Undo.
     */
    suspend fun applyMenuProposal(proposal: MenuProposalOutput): MenuProposalPolicy.MenuPlan =
        menuEditMutex.withLock {
            val current = loadMenuOrNull() ?: return@withLock menuUnavailablePlan()
            val plan = MenuProposalPolicy.plan(current, proposal)
            if (plan.changed) saveMenu(plan.profile)
            plan
        }

    /** Null on a real I/O failure (a corrupt document still reads as empty). */
    private suspend fun loadMenuOrNull(): StoredUserProfile? =
        StorageBoundary.run<StoredUserProfile?>(null, ::logStorageError) {
            storage.loadUserProfile()
        }

    /**
     * Undoes a menu proposal without reverting unrelated edits: only the menu
     * items are restored from [previous]; dials and totals stay as they are now.
     */
    suspend fun undoMenuProposal(previous: StoredUserProfile) {
        menuEditMutex.withLock {
            val current = loadMenuOrNull() ?: return@withLock
            saveMenu(MenuProposalPolicy.undo(current, previous))
        }
    }

    private fun menuUnavailablePlan(): MenuProposalPolicy.MenuPlan =
        MenuProposalPolicy.MenuPlan(
            profile = StoredUserProfile(),
            skipped = listOf(
                MenuProposalPolicy.MenuChange(
                    MenuProposalPolicy.KIND_SKIP,
                    "Menu",
                    "Could not read your menu",
                ),
            ),
        )

    // ------------------------------------------------------------------
    // AI update apply/undo (Phase 3.1b)
    // ------------------------------------------------------------------

    /**
     * Applies a validated model profile update and records one undo revision in
     * the same storage transaction. Re-runs against the freshest image under
     * [userImageMutex], so a background rebuild cannot be lost.
     */
    suspend fun applyProfileUpdate(update: ProfileUpdateOutput): ProfileUpdatePolicy.ApplyResult =
        userImageMutex.withLock {
            StorageBoundary.run(
                ProfileUpdatePolicy.ApplyResult(UserImage()),
                ::logStorageError,
            ) {
                val current = storage.loadUserImage()
                val now = System.currentTimeMillis()
                val result = ProfileUpdatePolicy.apply(current, update, now)
                if (result.changed) {
                    storage.commitUserImage(
                        result.image,
                        ProfileViewerPolicy.revision(current, AI_PROFILE_REASON, now),
                    )
                }
                result
            }
        }

    /**
     * Plans [operations] against the CURRENT menu under [menuEditMutex], saves
     * the result and appends one undoable entry to the AI change log. Planning
     * inside the lock means a menu edit made while the model was thinking is
     * never overwritten by a stale plan.
     */
    suspend fun applyAiMenuOperations(
        operations: List<MenuOperation>,
        baseGeneration: Long,
        trigger: String,
        promptId: String,
    ): AiMenuChange? = menuEditMutex.withLock {
        if (operations.isEmpty()) return@withLock null
        val current = loadMenuOrNull() ?: return@withLock null
        val plan = MenuProposalPolicy.plan(
            current,
            MenuProposalOutput(baseGeneration = baseGeneration, operations = operations),
            System.currentTimeMillis(),
            categorySource = MenuPolicy.CATEGORY_SOURCE_AI,
            protectUserItems = true,
        )
        if (!plan.changed) return@withLock null
        val at = System.currentTimeMillis()
        val summary = AiMenuChangesPolicy.summarize(plan)
        val change = AiMenuChange(
            id = StableHash.short("ai-menu|$at|$promptId|${summary.joinToString("|")}", 12),
            at = at,
            trigger = trigger,
            promptId = promptId,
            summary = summary,
            skipped = AiMenuChangesPolicy.summarizeSkipped(plan),
            previous = plan.previous,
        )
        StorageBoundary.run(Unit, ::logStorageError) {
            storage.commitAiMenuChange(plan.profile, change)
        }
        syncPreferenceEngine(plan.profile)
        change
    }

    /** Recent AI menu changes, newest first. */
    suspend fun getAiMenuChanges(): List<AiMenuChange> =
        StorageBoundary.run(emptyList(), ::logStorageError) { storage.loadAiMenuChanges() }

    /**
     * Commits the profile part of a reviewed cook. Fails (false) when the image
     * changed since the cook started, so a stale proposal is never written.
     */
    suspend fun commitCookProfile(beforeGeneration: Long, after: UserImage): Boolean =
        userImageMutex.withLock {
            StorageBoundary.run(false, ::logStorageError) {
                val current = storage.loadUserImage()
                if (current.generation != beforeGeneration) return@run false
                storage.commitUserImage(
                    after,
                    ProfileViewerPolicy.revision(
                        current,
                        COOK_PROFILE_REASON,
                        System.currentTimeMillis(),
                    ),
                )
                true
            }
        }

    /**
     * Applies a reviewed menu rebuild under [menuEditMutex], re-planning against
     * the CURRENT menu so user edits made during the cook are kept. Records one
     * undoable AI menu change.
     */
    suspend fun applyMenuRebuild(
        output: MenuRebuildOutput,
        blacklist: Collection<String>,
        promptId: String,
    ): MenuRebuildPolicy.Result? = menuEditMutex.withLock {
        StorageBoundary.run(null, ::logStorageError) {
            val current = storage.loadUserProfile()
            val plan = MenuRebuildPolicy.plan(
                current,
                output,
                blacklist,
                System.currentTimeMillis(),
                totalEats = storage.loadEatEvents().size,
            )
            if (!plan.changed) return@run plan
            val at = System.currentTimeMillis()
            val change = AiMenuChange(
                id = StableHash.short(
                    "ai-menu|$at|$promptId|${plan.added}|${plan.removed}",
                    12,
                ),
                at = at,
                trigger = "cook",
                promptId = promptId,
                summary = plan.changes,
                skipped = plan.skipped,
                previous = plan.previous,
            )
            storage.commitAiMenuChange(plan.profile, change)
            syncPreferenceEngine(plan.profile)
            plan
        }
    }

    /**
     * Undoes the NEWEST AI menu change only. Undoing an older one after newer
     * edits would silently revert them, so the stack is strict.
     */
    suspend fun undoAiMenuChange(id: String): Boolean = menuEditMutex.withLock {
        StorageBoundary.run(false, ::logStorageError) {
            val newest = storage.loadAiMenuChanges().firstOrNull() ?: return@run false
            if (newest.id != id) return@run false
            val current = storage.loadUserProfile()
            saveMenu(MenuProposalPolicy.undo(current, newest.previous))
            storage.removeAiMenuChange(id)
            true
        }
    }

    /** A manual category edit from the Menu; the AI will never overwrite it. */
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

    /** Locks/unlocks one item so AI rebuilds keep it exactly as it is. */
    suspend fun setMenuItemLocked(itemId: String, locked: Boolean) {
        menuEditMutex.withLock {
            val current = loadMenuOrNull() ?: return@withLock
            saveMenu(MenuPolicy.setLocked(current, itemId, locked))
        }
    }

    /** Labels the user blacklisted (kept in the legacy suppression list). */
    suspend fun getBlacklistedTopics(): List<String> =
        StorageBoundary.run(emptyList(), ::logStorageError) {
            storage.loadUserImage().suppressed.map { it.label }
        }

    /**
     * Vetoes a topic so no future cook can add it again. Stored in the user
     * image's suppression list, which the profile viewer can restore.
     */
    suspend fun blacklistMenuTopic(topic: String) {
        userImageMutex.withLock {
            StorageBoundary.run(Unit, ::logStorageError) {
                val current = storage.loadUserImage()
                val now = System.currentTimeMillis()
                val updated = UserImagePolicy.suppress(
                    current,
                    topic,
                    ProfileViewerPolicy.REASON_NOT_INTERESTED,
                )
                if (updated != current) {
                    storage.commitUserImage(
                        updated,
                        ProfileViewerPolicy.revision(current, "Menu topic blacklisted", now),
                    )
                }
            }
        }
    }

    /** Purge played candidates (no-op - played items are removed on resolve). */
    suspend fun purgePlayed() {
        // Played items are removed from the pool when resolved.
    }

    // ------------------------------------------------------------------
    // Saved Links (Phase 2.5e)
    // ------------------------------------------------------------------

    /** Persist a feed item's link on device for the future Saved section. */
    suspend fun saveLink(feedItem: FeedItem): Boolean =
        StorageBoundary.run(false, ::logStorageError) {
            storage.saveLink(
                StoredSavedLink(
                    pageUrl = feedItem.pageUrl,
                    title = feedItem.title,
                    creator = feedItem.creator,
                    source = feedItem.source,
                    savedAt = System.currentTimeMillis(),
                ),
            )
        }

    /** Remove a previously saved link. */
    suspend fun removeSavedLink(pageUrl: String): Boolean =
        StorageBoundary.run(false, ::logStorageError) { storage.removeSavedLink(pageUrl) }

    /** Page URLs already saved on device. */
    suspend fun savedPageUrls(): Set<String> =
        StorageBoundary.run(emptySet(), ::logStorageError) { storage.savedPageUrls() }

    /** All saved links (newest first) for the future Saved section. */
    suspend fun getSavedLinks(): List<StoredSavedLink> =
        StorageBoundary.run(emptyList(), ::logStorageError) { storage.loadSavedLinks() }
}
