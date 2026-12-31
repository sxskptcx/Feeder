package com.example.feeder.discovery

import android.content.Context
import android.content.SharedPreferences
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Android-backed holder for [DiscoveryDiagnostics].
 *
 * The snapshot is persisted to a small dedicated SharedPreferences document
 * (never a StorageIntegrity document), so the worker's last run survives
 * process restarts and the Dev overlay can be inspected immediately on open.
 * All transitions and formatting live in [DiscoveryDiagnosticsPolicy].
 */
object DiscoveryTelemetry {

    private const val PREFS_NAME = "discovery_diagnostics"
    private const val KEY_SNAPSHOT = "snapshot"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val lock = Any()
    private var prefs: SharedPreferences? = null
    private val _state = MutableStateFlow(DiscoveryDiagnosticsPolicy.empty())
    val state: StateFlow<DiscoveryDiagnostics> = _state.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            if (prefs != null) return
            val store = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val loaded = store.getString(KEY_SNAPSHOT, null)?.let { raw ->
                runCatching { json.decodeFromString<DiscoveryDiagnostics>(raw) }.getOrNull()
            }
            prefs = store
            _state.value = DiscoveryDiagnosticsPolicy.ensurePlatforms(
                loaded ?: DiscoveryDiagnostics(),
            )
        }
    }

    fun markQueued(context: Context, now: Long = System.currentTimeMillis()) {
        init(context)
        update { DiscoveryDiagnosticsPolicy.markQueued(it, now) }
    }

    fun runStarted(
        languageFilter: List<String>,
        now: Long = System.currentTimeMillis(),
    ) {
        update { DiscoveryDiagnosticsPolicy.runStarted(it, now, languageFilter) }
    }

    fun platformRunning(source: String, now: Long = System.currentTimeMillis()) {
        update { DiscoveryDiagnosticsPolicy.platformRunning(it, source, now) }
    }

    fun platformCooldown(
        source: String,
        waitMs: Long,
        now: Long = System.currentTimeMillis(),
    ) {
        update { DiscoveryDiagnosticsPolicy.platformCooldown(it, source, waitMs, now) }
    }

    fun platformSkipped(source: String, now: Long = System.currentTimeMillis()) {
        update { DiscoveryDiagnosticsPolicy.platformSkipped(it, source, now) }
    }

    fun platformFinished(
        source: String,
        fetched: Int,
        inserted: Int,
        filteredOut: Int,
        languageHistogram: Map<String, Int>,
        queries: List<String>,
        error: String?,
        throttled: Boolean,
        now: Long = System.currentTimeMillis(),
        quota: Int = 0,
        current: Int = 0,
        deficit: Int = 0,
        deduped: Int = 0,
        elapsedMs: Long = 0,
        endpointsUsed: List<String> = emptyList(),
        skipReason: String? = null,
        cooldownMs: Long = 0,
    ) {
        update {
            DiscoveryDiagnosticsPolicy.platformFinished(
                state = it,
                source = source,
                fetched = fetched,
                inserted = inserted,
                filteredOut = filteredOut,
                languageHistogram = languageHistogram,
                queries = queries,
                error = error,
                throttled = throttled,
                now = now,
                quota = quota,
                current = current,
                deficit = deficit,
                deduped = deduped,
                elapsedMs = elapsedMs,
                endpointsUsed = endpointsUsed,
                skipReason = skipReason,
                cooldownMs = cooldownMs,
            )
        }
    }

    fun platformProgress(
        source: String,
        quota: Int,
        current: Int,
        deficit: Int,
        now: Long = System.currentTimeMillis(),
    ) {
        update {
            DiscoveryDiagnosticsPolicy.platformProgress(
                state = it,
                source = source,
                quota = quota,
                current = current,
                deficit = deficit,
                now = now,
            )
        }
    }

    fun runSkipped(reason: String, now: Long = System.currentTimeMillis()) {
        update { DiscoveryDiagnosticsPolicy.runSkipped(it, reason, now) }
    }

    fun runFinished(
        error: String? = null,
        now: Long = System.currentTimeMillis(),
    ) {
        update { DiscoveryDiagnosticsPolicy.runFinished(it, error, now) }
    }

    fun stopIfRunning(now: Long = System.currentTimeMillis()) {
        update { DiscoveryDiagnosticsPolicy.stopIfRunning(it, now) }
    }

    fun recordRuntimeError(
        source: String,
        reason: String,
        now: Long = System.currentTimeMillis(),
    ) {
        update { DiscoveryDiagnosticsPolicy.recordRuntimeError(it, source, reason, now) }
    }

    fun clearRuntimeError(source: String) {
        update { DiscoveryDiagnosticsPolicy.clearRuntimeError(it, source) }
    }

    /**
     * Explicit manual "Retry probe" for Instagram (Bug 4): unpauses IG for one
     * probe run and clears the recorded wall reason. No automatic timer calls this.
     */
    fun requestInstagramProbe(context: Context) {
        init(context)
        update { DiscoveryDiagnosticsPolicy.requestInstagramProbe(it) }
    }

    fun refreshQuarantine(candidates: List<FeedItem>) {
        update { DiscoveryDiagnosticsPolicy.refreshQuarantine(it, candidates) }
    }

    /** Drops stale diagnostic query labels that match a deleted menu topic. */
    fun purgeQueries(matches: (String) -> Boolean) {
        synchronized(lock) {
            val current = _state.value
            val platforms = current.platforms.mapValues { (_, platform) ->
                val kept = platform.queries.filterNot(matches)
                if (kept.size == platform.queries.size) platform else platform.copy(queries = kept)
            }
            val next = current.copy(platforms = platforms)
            _state.value = next
            prefs?.edit()?.putString(KEY_SNAPSHOT, json.encodeToString(next))?.apply()
        }
    }

    fun clear(context: Context) {
        init(context)
        synchronized(lock) {
            prefs?.edit()?.remove(KEY_SNAPSHOT)?.apply()
            _state.value = DiscoveryDiagnosticsPolicy.empty()
        }
    }

    private fun update(transform: (DiscoveryDiagnostics) -> DiscoveryDiagnostics) {
        synchronized(lock) {
            val next = DiscoveryDiagnosticsPolicy.ensurePlatforms(transform(_state.value))
            _state.value = next
            prefs?.edit()?.putString(KEY_SNAPSHOT, json.encodeToString(next))?.apply()
        }
    }
}
