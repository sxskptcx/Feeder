package com.example.feeder.discovery

import android.content.Context
import android.content.SharedPreferences
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Small runtime discovery ledger persisted in its own SharedPreferences file
 * (`discovery_state`). It is never a StorageIntegrity document: it only holds
 * derived refill/generation state so a process death mid-fill can resume the
 * remaining deficits instead of restarting from scratch.
 */
/** Per-surface measured search yield (separate from platform cooldowns). */
@Serializable
data class SurfaceYieldEntry(
    val attempts: Int = 0,
    val successes: Int = 0,
    val empties: Int = 0,
    val throttles: Int = 0,
    val items: Int = 0,
)

@Serializable
data class DiscoveryLedgerState(
    /** Bumped when a new pool generation is committed (including Refeed swaps). */
    val generation: Long = 0L,
    /** True while a refeed generation is staged and waiting to commit. */
    val refeedPending: Boolean = false,
    /** Missing slots per source from the last/active fill round (honest deficit). */
    val pendingDeficits: Map<String, Int> = emptyMap(),
    val round: Int = 0,
    val updatedAt: Long = 0L,
    val lastCommitAt: Long = 0L,
    /** Per-query empty-yield/failure counts used to suppress dead queries. */
    val queryFailures: Map<String, Int> = emptyMap(),
    /**
     * Staged candidates for an in-progress Refeed generation. Persisted across
     * process death/background retries so slow sources accumulate to quota
     * before the atomic pool swap; the old pool remains visible meanwhile.
     */
    val stagedItems: List<FeedItem> = emptyList(),
    /** Measured per-endpoint search yield used to prefer productive surfaces. */
    val surfaceYield: Map<String, SurfaceYieldEntry> = emptyMap(),
    /**
     * Per-platform menu-match quality measured from fetched candidates (0..1).
     * Used only to boundedly prefer the platform serving the user's menu
     * topics best; never derived from watchtime or engagement.
     */
    val sourceMenuMatch: Map<String, Double> = emptyMap(),
    /** Menu revision this ledger state was last reconciled against. */
    val menuRevision: Long = 0L,
    /** Menu revision that produced [stagedItems]; -1 = legacy/none. */
    val stagedMenuRevision: Long = -1L,
)

object DiscoveryLedger {
    const val PREFS_NAME = "discovery_state"
    private const val KEY_STATE = "state"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val lock = Any()
    private var prefs: SharedPreferences? = null
    private val _state = MutableStateFlow(DiscoveryLedgerState())
    val state: StateFlow<DiscoveryLedgerState> = _state.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            if (prefs != null) return
            val store = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val loaded = store.getString(KEY_STATE, null)?.let { raw ->
                runCatching { json.decodeFromString<DiscoveryLedgerState>(raw) }.getOrNull()
            } ?: DiscoveryLedgerState()
            val currentRevision = MenuMutationStore(context.applicationContext).currentRevision()
            val stale = loaded.menuRevision != currentRevision ||
                (loaded.stagedItems.isNotEmpty() && loaded.stagedMenuRevision != currentRevision)
            val reconciled = if (stale) {
                loaded.copy(
                    menuRevision = currentRevision,
                    stagedMenuRevision = -1L,
                    stagedItems = emptyList(),
                    sourceMenuMatch = emptyMap(),
                    queryFailures = emptyMap(),
                )
            } else {
                loaded
            }
            prefs = store
            _state.value = reconciled
            if (reconciled != loaded) {
                store.edit().putString(KEY_STATE, json.encodeToString(reconciled)).apply()
            }
        }
    }

    fun current(): DiscoveryLedgerState = _state.value

    /**
     * Menu mutation invalidation: persist the new menu revision and drop every
     * staged/pending artifact derived from the previous menu. Empty-menu
     * mutations also mark a refeed pending for regeneration.
     */
    fun recordMenuMutation(
        context: Context,
        menuRevision: Long,
        menuEmpty: Boolean,
        now: Long = System.currentTimeMillis(),
    ) {
        init(context)
        update {
            it.copy(
                menuRevision = menuRevision,
                stagedMenuRevision = -1L,
                stagedItems = emptyList(),
                sourceMenuMatch = emptyMap(),
                queryFailures = emptyMap(),
                pendingDeficits = emptyMap(),
                refeedPending = it.refeedPending || menuEmpty,
                updatedAt = now,
            )
        }
    }

    /** Drops stale staged/ledger state whenever the stored revision is old. */
    fun reconcileMenuRevision(
        context: Context,
        currentMenuRevision: Long,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        init(context)
        var changed = false
        update { state ->
            val stale = state.menuRevision != currentMenuRevision ||
                (state.stagedItems.isNotEmpty() && state.stagedMenuRevision != currentMenuRevision)
            if (!stale) {
                state
            } else {
                changed = true
                state.copy(
                    menuRevision = currentMenuRevision,
                    stagedMenuRevision = -1L,
                    stagedItems = emptyList(),
                    sourceMenuMatch = emptyMap(),
                    queryFailures = emptyMap(),
                    updatedAt = now,
                )
            }
        }
        return changed
    }

    fun recordRefeedPending(
        context: Context,
        deficits: Map<String, Int>,
        now: Long = System.currentTimeMillis(),
        menuRevision: Long = MenuMutationStore(context).currentRevision(),
    ) {
        init(context)
        update {
            it.copy(
                refeedPending = true,
                pendingDeficits = deficits.filterValues { v -> v > 0 },
                round = 0,
                updatedAt = now,
                // A fresh manual Refeed starts a brand-new staged generation.
                stagedItems = emptyList(),
                stagedMenuRevision = -1L,
                menuRevision = menuRevision,
                // Menu/dials may have changed; old match scores are stale.
                sourceMenuMatch = emptyMap(),
            )
        }
    }

    fun recordStaged(
        context: Context,
        stagedItems: List<FeedItem>,
        deficits: Map<String, Int>,
        round: Int,
        now: Long = System.currentTimeMillis(),
        menuRevision: Long = MenuMutationStore(context).currentRevision(),
    ) {
        init(context)
        update {
            it.copy(
                refeedPending = true,
                stagedItems = stagedItems.take(200),
                stagedMenuRevision = if (stagedItems.isEmpty()) -1L else menuRevision,
                menuRevision = menuRevision,
                pendingDeficits = deficits.filterValues { v -> v > 0 },
                round = round,
                updatedAt = now,
            )
        }
    }

    fun recordPending(
        context: Context,
        deficits: Map<String, Int>,
        round: Int,
        now: Long = System.currentTimeMillis(),
    ) {
        init(context)
        update {
            it.copy(
                pendingDeficits = deficits.filterValues { v -> v > 0 },
                round = round,
                updatedAt = now,
            )
        }
    }

    /**
     * Bumps the generation as soon as ONE healthy platform has replaced its
     * unplayed share during a progressive Refeed. The UI sees this immediately
     * and drops pages ahead of the pager without waiting for slow platforms.
     */
    fun recordProgressiveCommit(
        context: Context,
        source: String,
        stagedItems: List<FeedItem>,
        deficits: Map<String, Int>,
        now: Long = System.currentTimeMillis(),
        menuRevision: Long = MenuMutationStore(context).currentRevision(),
    ) {
        init(context)
        update {
            it.copy(
                generation = it.generation + 1L,
                refeedPending = true,
                stagedItems = stagedItems.take(200),
                stagedMenuRevision = if (stagedItems.isEmpty()) -1L else menuRevision,
                menuRevision = menuRevision,
                pendingDeficits = deficits.filterValues { v -> v > 0 },
                updatedAt = now,
                lastCommitAt = now,
            )
        }
        // Keep source in the log so device verification can correlate commits.
        android.util.Log.i(
            "DiscoveryLedger",
            "progressive refeed commit source=${source.uppercase()} generation=${current().generation}",
        )
    }

    /**
     * Ends a progressive Refeed run: deficits stay recorded for normal
     * background fills, the update chip clears, and the generation advances so
     * the UI discards any remaining pages from the old generation.
     */
    fun recordRefeedFinished(
        context: Context,
        deficits: Map<String, Int>,
        now: Long = System.currentTimeMillis(),
    ) {
        init(context)
        update {
            it.copy(
                generation = it.generation + 1L,
                refeedPending = false,
                pendingDeficits = deficits.filterValues { v -> v > 0 },
                round = 0,
                updatedAt = now,
                lastCommitAt = now,
                stagedItems = emptyList(),
                stagedMenuRevision = -1L,
            )
        }
    }

    fun recordCommit(
        context: Context,
        refeed: Boolean,
        now: Long = System.currentTimeMillis(),
    ) {
        init(context)
        update {
            it.copy(
                generation = it.generation + 1L,
                refeedPending = false,
                pendingDeficits = emptyMap(),
                round = 0,
                updatedAt = now,
                lastCommitAt = now,
                stagedItems = emptyList(),
                stagedMenuRevision = -1L,
            )
        }
    }

    fun recordQueryOutcome(
        context: Context,
        query: String,
        producedAny: Boolean,
        now: Long = System.currentTimeMillis(),
    ) {
        val key = query.trim().lowercase().take(80)
        if (key.isEmpty()) return
        init(context)
        update { state ->
            val failures = state.queryFailures.toMutableMap()
            if (producedAny) {
                failures.remove(key)
            } else {
                failures[key] = ((failures[key] ?: 0) + 1).coerceAtMost(10)
            }
            state.copy(queryFailures = failures, updatedAt = now)
        }
    }

    /**
     * Updates measured yield for one search surface. Outcomes are tracked
     * separately per surface; success resets throttle status implicitly via the
     * next successful record and never disables a surface.
     */
    fun recordSurfaceYield(
        context: Context,
        surfaceId: String,
        itemsProduced: Int,
        outcome: EndpointBudgetPolicy.Outcome,
        now: Long = System.currentTimeMillis(),
    ) {
        val key = surfaceId.trim().lowercase().take(80)
        if (key.isEmpty()) return
        init(context)
        update { state ->
            val next = SurfaceYieldPolicy.record(
                state.surfaceYield[key],
                itemsProduced.coerceAtLeast(0),
                outcome,
            )
            state.copy(
                surfaceYield = state.surfaceYield + (key to next),
                updatedAt = now,
            )
        }
    }

    /**
     * Persists measured menu-match quality for one or more platforms so the
     * resolver/prefetch loop can prefer the platform that actually matches the
     * menu best while a Refeed/fill is running and after it completes.
     */
    fun recordSourceMenuMatches(
        context: Context,
        scores: Map<String, Double>,
        now: Long = System.currentTimeMillis(),
    ) {
        if (scores.isEmpty()) return
        init(context)
        update { state ->
            val next = state.sourceMenuMatch.toMutableMap()
            for ((source, score) in scores) {
                val key = source.trim().uppercase()
                if (key.isEmpty()) continue
                next[key] = if (score.isFinite()) score.coerceIn(0.0, 1.0) else 0.0
            }
            state.copy(sourceMenuMatch = next, updatedAt = now)
        }
    }

    /** Pure-JVM codec helpers (unit-tested without Android SharedPreferences). */
    internal fun encode(state: DiscoveryLedgerState): String = json.encodeToString(state)

    internal fun decode(raw: String): DiscoveryLedgerState =
        runCatching { json.decodeFromString<DiscoveryLedgerState>(raw) }
            .getOrDefault(DiscoveryLedgerState())

    /** Manual Refeed retries queries that previously yielded nothing. */
    fun resetQueryFailures(context: Context, now: Long = System.currentTimeMillis()) {
        init(context)
        update { it.copy(queryFailures = emptyMap(), updatedAt = now) }
    }

    fun clear(context: Context) {
        init(context)
        synchronized(lock) {
            prefs?.edit()?.remove(KEY_STATE)?.commit()
            _state.value = DiscoveryLedgerState()
        }
    }

    private fun update(transform: (DiscoveryLedgerState) -> DiscoveryLedgerState) {
        synchronized(lock) {
            val next = transform(_state.value)
            _state.value = next
            prefs?.edit()?.putString(KEY_STATE, json.encodeToString(next))?.apply()
        }
    }
}
