package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import kotlinx.serialization.Serializable
import kotlin.math.roundToInt

/**
 * Pure diagnostics model + policy for the developer observability overlay.
 *
 * Discovery runs in a WorkManager worker, so the UI cannot observe its local
 * coroutine state directly. This snapshot is the single shared truth: the
 * worker writes per-platform state, actual queries, insert counts, language
 * filtering and skip reasons; the feed writes runtime quarantine errors; the
 * overlay renders it. Android persistence lives in [DiscoveryTelemetry], while
 * every state transition and formatting rule stays pure-JVM and testable.
 */
object PlatformState {
    const val IDLE = "idle"
    const val QUEUED = "queued"
    const val RUNNING = "running"
    const val COOLDOWN = "cooldown"
    const val THROTTLED = "throttled"
    const val ERROR = "error"
    const val DONE = "done"
}

@Serializable
data class PlatformDiagnostics(
    val source: String = "",
    val state: String = PlatformState.IDLE,
    val cooldownRemainingMs: Long = 0,
    val queries: List<String> = emptyList(),
    val fetched: Int = 0,
    val inserted: Int = 0,
    val filteredOut: Int = 0,
    val languageHistogram: Map<String, Int> = emptyMap(),
    val lastError: String? = null,
    val updatedAt: Long = 0,
    val quota: Int = 0,
    val current: Int = 0,
    val deficit: Int = 0,
    val deduped: Int = 0,
    val elapsedMs: Long = 0,
    val endpointsUsed: List<String> = emptyList(),
    val skipReason: String? = null,
)

@Serializable
data class SourceQuarantine(
    val source: String = "",
    val rejected: Int = 0,
    val total: Int = 0,
    val rate: Double = 0.0,
    val lastError: String? = null,
)

@Serializable
data class DiscoveryDiagnostics(
    val workerRunning: Boolean = false,
    val platforms: Map<String, PlatformDiagnostics> = emptyMap(),
    val skipReason: String? = null,
    val lastRunAt: Long = 0,
    val languageFilter: List<String> = emptyList(),
    val quarantine: Map<String, SourceQuarantine> = emptyMap(),
    val runtimeErrors: Map<String, String> = emptyMap(),
    /** Wall-clock timestamps of runtime rejections (diagnostics only). */
    val runtimeErrorAt: Map<String, Long> = emptyMap(),
    val lastWorkerError: String? = null,
    /**
     * Legacy persisted field (kept only for backwards-compatible decode).
     * Instagram is never automatically paused or quota-zeroed; bad individual
     * posts are quarantined without disabling the platform.
     */
    val instagramPaused: Boolean = false,
)

/** Fetchers report the queries they actually send and any failure into a run sink. */
interface DiscoveryTelemetrySink {
    fun queriesSent(queries: List<String>) {}
    fun error(message: String) {}
    fun throttled(message: String) {}
    fun endpointOutcome(endpointId: String, outcome: EndpointBudgetPolicy.Outcome) {}

    companion object {
        val NONE: DiscoveryTelemetrySink = object : DiscoveryTelemetrySink {}
    }
}

/** Per-platform run collector handed to [PlatformFetchers]. */
class RecordingTelemetrySink : DiscoveryTelemetrySink {
    private val sent = LinkedHashSet<String>()
    var queries: List<String> = emptyList()
        private set
    var error: String? = null
        private set
    var throttled: Boolean = false
        private set
    val endpointOutcomes = LinkedHashMap<String, EndpointBudgetPolicy.Outcome>()

    override fun queriesSent(queries: List<String>) {
        for (query in queries) {
            val clean = query.trim().take(120)
            if (clean.isNotEmpty() && sent.size < 20) sent += clean
        }
        this.queries = sent.toList()
    }

    override fun error(message: String) {
        if (message.isNotBlank()) error = message.trim().take(160)
    }

    override fun throttled(message: String) {
        throttled = true
    }

    override fun endpointOutcome(endpointId: String, outcome: EndpointBudgetPolicy.Outcome) {
        val existing = endpointOutcomes[endpointId]
        endpointOutcomes[endpointId] = when {
            existing == EndpointBudgetPolicy.Outcome.SUCCESS -> existing
            outcome == EndpointBudgetPolicy.Outcome.SUCCESS -> outcome
            existing == null -> outcome
            existing.ordinal > outcome.ordinal -> existing
            else -> outcome
        }
    }
}

object DiscoveryDiagnosticsPolicy {

    private val SHORT_LABELS = mapOf(
        "YOUTUBE" to "YT",
        "REDDIT" to "Reddit",
        "X" to "X",
        "INSTAGRAM" to "IG",
        "TIKTOK" to "TikTok",
    )

    /**
     * One-line status for the temporary Refeed/Menu-update chip, e.g.
     * "Updating feed · YT 18/20 · Reddit 12/20". Returns null when no active
     * quota progress exists (caller falls back to "Updating feed…").
     */
    fun refeedStatusText(
        state: DiscoveryDiagnostics,
        activeSources: Collection<String> = SourceWeightPolicy.SOURCES,
    ): String? {
        val active = activeSources.map { it.uppercase() }.toSet()
        val parts = SourceWeightPolicy.SOURCES
            .filter { it in active }
            .mapNotNull { source ->
                val p = state.platforms[source] ?: return@mapNotNull null
                val quota = p.quota
                if (quota <= 0) return@mapNotNull null
                val current = p.current.coerceIn(0, quota)
                val label = SHORT_LABELS[source] ?: source
                "$label $current/$quota"
            }
        if (parts.isEmpty()) return null
        return "Updating feed · " + parts.joinToString(" · ")
    }

    /** Remaining Instagram 429 cooldown derived from the last diagnostics snapshot. */
    fun instagramCooldownRemainingMs(
        state: DiscoveryDiagnostics,
        nowMs: Long,
    ): Long {
        val p = state.platforms["INSTAGRAM"] ?: return 0L
        if (p.cooldownRemainingMs <= 0L) return 0L
        val elapsed = (nowMs - p.updatedAt).coerceAtLeast(0L)
        return (p.cooldownRemainingMs - elapsed).coerceAtLeast(0L)
    }

    fun instagramStatusLine(
        sessionState: String?,
        lastErrorCode: String?,
        cooldownRemainingMs: Long,
    ): String {
        if (cooldownRemainingMs > 0L) {
            val sec = (cooldownRemainingMs + 999L) / 1000L
            return "Rate-limited (429) — retry in ${sec}s"
        }
        return when (sessionState?.uppercase()) {
            "CONNECTED" -> "Connected (opt-in WebView session)"
            "EXPIRED_OR_CHALLENGED" -> when (lastErrorCode?.uppercase()) {
                "COOKIES_MISSING" -> "Session cookies incomplete — reconnect required"
                "LOGIN_REQUIRED", "LOGIN_REDIRECT" ->
                    "Instagram login required — reconnect required"
                "CHALLENGE_REDIRECT", "CHALLENGE_REQUIRED" ->
                    "Instagram checkpoint challenge — reconnect required"
                "HTTP_401", "HTTP_403" -> "Session rejected (401/403) — reconnect required"
                else -> "Session expired or challenged — reconnect required"
            }
            "LOGGED_OUT" -> "Logged out — opt-in login required"
            else -> "Status unknown — refresh or reconnect"
        }
    }

    fun empty(): DiscoveryDiagnostics = ensurePlatforms(DiscoveryDiagnostics())

    fun ensurePlatforms(state: DiscoveryDiagnostics): DiscoveryDiagnostics {
        val platforms = LinkedHashMap<String, PlatformDiagnostics>()
        for (source in SourceWeightPolicy.SOURCES) {
            platforms[source] = state.platforms[source] ?: PlatformDiagnostics(source = source)
        }
        return state.copy(platforms = platforms)
    }

    private fun hasCompletedStats(p: PlatformDiagnostics): Boolean =
        p.fetched > 0 || p.inserted > 0 || p.queries.isNotEmpty() ||
            p.languageHistogram.isNotEmpty() ||
            p.state == PlatformState.DONE ||
            p.state == PlatformState.THROTTLED ||
            p.state == PlatformState.ERROR

    fun markQueued(state: DiscoveryDiagnostics, now: Long): DiscoveryDiagnostics {
        // KEEP enqueue called while a run is already active is a no-op; never
        // clobber the live per-platform state of the running worker.
        if (state.workerRunning) return state
        val base = ensurePlatforms(state)
        // Follow-up queued fills must NOT replace the previous completed
        // Refeed's per-platform rows with a bare "queued" state.
        val platforms = base.platforms.mapValues { (_, p) ->
            if (hasCompletedStats(p)) {
                p
            } else {
                p.copy(state = PlatformState.QUEUED, cooldownRemainingMs = 0, updatedAt = now)
            }
        }
        return base.copy(platforms = platforms, skipReason = null)
    }

    fun runStarted(
        state: DiscoveryDiagnostics,
        now: Long,
        languageFilter: List<String>,
    ): DiscoveryDiagnostics {
        val base = ensurePlatforms(state)
        // Defer per-platform reset to platformRunning(source): a skipped fill
        // run must leave the previous completed Refeed stats readable.
        val platforms = base.platforms.mapValues { (_, p) ->
            if (hasCompletedStats(p)) {
                p
            } else {
                p.copy(
                    state = PlatformState.QUEUED,
                    cooldownRemainingMs = 0,
                    updatedAt = now,
                )
            }
        }
        return base.copy(
            workerRunning = true,
            platforms = platforms,
            skipReason = null,
            lastRunAt = now,
            languageFilter = languageFilter.toList(),
            lastWorkerError = null,
        )
    }

    fun platformRunning(
        state: DiscoveryDiagnostics,
        source: String,
        now: Long,
    ): DiscoveryDiagnostics = updatePlatform(state, source) { p ->
        p.copy(
            state = PlatformState.RUNNING,
            cooldownRemainingMs = 0,
            queries = emptyList(),
            fetched = 0,
            inserted = 0,
            filteredOut = 0,
            languageHistogram = emptyMap(),
            lastError = null,
            updatedAt = now,
        )
    }

    fun platformCooldown(
        state: DiscoveryDiagnostics,
        source: String,
        waitMs: Long,
        now: Long,
    ): DiscoveryDiagnostics = updatePlatform(state, source) { p ->
        p.copy(
            state = PlatformState.COOLDOWN,
            cooldownRemainingMs = waitMs.coerceAtLeast(0),
            updatedAt = now,
        )
    }

    fun platformSkipped(
        state: DiscoveryDiagnostics,
        source: String,
        now: Long,
    ): DiscoveryDiagnostics = updatePlatform(state, source) { p ->
        if (hasCompletedStats(p)) {
            p.copy(updatedAt = now)
        } else {
            p.copy(
                state = PlatformState.IDLE,
                cooldownRemainingMs = 0,
                queries = emptyList(),
                fetched = 0,
                inserted = 0,
                filteredOut = 0,
                languageHistogram = emptyMap(),
                updatedAt = now,
            )
        }
    }

    fun platformFinished(
        state: DiscoveryDiagnostics,
        source: String,
        fetched: Int,
        inserted: Int,
        filteredOut: Int,
        languageHistogram: Map<String, Int>,
        queries: List<String>,
        error: String?,
        throttled: Boolean,
        now: Long,
        quota: Int = 0,
        current: Int = 0,
        deficit: Int = 0,
        deduped: Int = 0,
        elapsedMs: Long = 0,
        endpointsUsed: List<String> = emptyList(),
        skipReason: String? = null,
        cooldownMs: Long = 0L,
    ): DiscoveryDiagnostics = updatePlatform(state, source) { p ->
        val nextState = when {
            throttled -> PlatformState.THROTTLED
            error != null && skipReason != null -> PlatformState.IDLE
            error != null -> PlatformState.ERROR
            else -> PlatformState.DONE
        }
        val cooldown = if (throttled) cooldownMs.coerceAtLeast(0L) else 0L
        val throttleLabel = if (cooldown > 0L) {
            "Rate-limited (429) · retry in ${(cooldown + 999) / 1000}s"
        } else {
            "throttled"
        }
        p.copy(
            state = nextState,
            cooldownRemainingMs = cooldown,
            queries = queries.distinct().take(20),
            fetched = fetched.coerceAtLeast(0),
            inserted = inserted.coerceAtLeast(0),
            filteredOut = filteredOut.coerceAtLeast(0),
            languageHistogram = languageHistogram.toMap(),
            lastError = error?.trim()?.take(160)?.ifEmpty { null }
                ?: if (throttled) throttleLabel else null,
            updatedAt = now,
            quota = quota.coerceAtLeast(0),
            current = current.coerceAtLeast(0),
            deficit = deficit.coerceAtLeast(0),
            deduped = deduped.coerceAtLeast(0),
            elapsedMs = elapsedMs.coerceAtLeast(0),
            endpointsUsed = endpointsUsed.distinct(),
            skipReason = skipReason?.trim()?.take(120)?.ifEmpty { null },
        )
    }

    /** Live quota/current/deficit update while a fill round is running. */
    fun platformProgress(
        state: DiscoveryDiagnostics,
        source: String,
        quota: Int,
        current: Int,
        deficit: Int,
        now: Long,
    ): DiscoveryDiagnostics = updatePlatform(state, source) { p ->
        p.copy(
            quota = quota.coerceAtLeast(0),
            current = current.coerceAtLeast(0),
            deficit = deficit.coerceAtLeast(0),
            updatedAt = now,
        )
    }

    fun runSkipped(
        state: DiscoveryDiagnostics,
        reason: String,
        now: Long,
    ): DiscoveryDiagnostics = state.copy(
        workerRunning = false,
        skipReason = reason,
        lastRunAt = now,
        platforms = ensurePlatforms(state).platforms.mapValues { (_, p) ->
            if (p.state == PlatformState.RUNNING) {
                p.copy(state = PlatformState.IDLE, updatedAt = now)
            } else {
                p
            }
        },
    )

    fun runFinished(
        state: DiscoveryDiagnostics,
        error: String? = null,
        now: Long,
    ): DiscoveryDiagnostics {
        val base = ensurePlatforms(state)
        val platforms = if (error == null) {
            base.platforms
        } else {
            base.platforms.mapValues { (_, p) ->
                if (p.state == PlatformState.RUNNING) {
                    p.copy(
                        state = PlatformState.ERROR,
                        lastError = error.trim().take(160).ifEmpty { "discovery failed" },
                        updatedAt = now,
                    )
                } else {
                    p
                }
            }
        }
        return base.copy(
            workerRunning = false,
            lastWorkerError = error?.trim()?.take(160)?.ifEmpty { null },
            platforms = platforms,
        )
    }

    /** Stops a cancelled worker without inventing a fresh error. */
    fun stopIfRunning(
        state: DiscoveryDiagnostics,
        now: Long,
    ): DiscoveryDiagnostics {
        if (!state.workerRunning) return state
        val base = ensurePlatforms(state)
        val platforms = base.platforms.mapValues { (_, p) ->
            if (p.state == PlatformState.RUNNING) {
                p.copy(state = PlatformState.IDLE, updatedAt = now)
            } else {
                p
            }
        }
        return base.copy(workerRunning = false, platforms = platforms)
    }

    fun recordRuntimeError(
        state: DiscoveryDiagnostics,
        source: String,
        reason: String,
        now: Long,
    ): DiscoveryDiagnostics {
        val key = source.trim().uppercase().ifEmpty { "UNKNOWN" }
        val message = reason.trim().take(200).ifEmpty { "runtime rejection" }
        val errors = state.runtimeErrors + (key to message)
        val base = ensurePlatforms(state)
        val quarantine = base.quarantine.toMutableMap()
        quarantine[key] = (quarantine[key] ?: SourceQuarantine(source = key)).copy(
            lastError = message,
        )
        return base.copy(
            runtimeErrors = errors,
            runtimeErrorAt = base.runtimeErrorAt + (key to now.coerceAtLeast(0L)),
            quarantine = quarantine,
            lastRunAt = state.lastRunAt,
            instagramPaused = false,
        )
    }

    fun clearRuntimeError(
        state: DiscoveryDiagnostics,
        source: String,
    ): DiscoveryDiagnostics {
        val key = source.trim().uppercase()
        if (key !in state.runtimeErrors && key !in state.runtimeErrorAt) {
            return if (key == "INSTAGRAM" && state.instagramPaused) {
                state.copy(instagramPaused = false)
            } else {
                state
            }
        }
        val quarantine = state.quarantine.toMutableMap()
        quarantine[key] = (quarantine[key] ?: SourceQuarantine(source = key)).copy(lastError = null)
        return state.copy(
            runtimeErrors = state.runtimeErrors - key,
            runtimeErrorAt = state.runtimeErrorAt - key,
            quarantine = quarantine,
            instagramPaused = false,
        )
    }

    /**
     * Explicit manual "Retry probe" (Bug 4): lifts the pause for exactly one
     * probe run. No automatic timer calls this.
     */
    fun requestInstagramProbe(
        state: DiscoveryDiagnostics,
    ): DiscoveryDiagnostics {
        val quarantine = state.quarantine.toMutableMap()
        quarantine["INSTAGRAM"] = (quarantine["INSTAGRAM"] ?: SourceQuarantine(source = "INSTAGRAM"))
            .copy(lastError = null)
        return state.copy(
            runtimeErrors = state.runtimeErrors - "INSTAGRAM",
            runtimeErrorAt = state.runtimeErrorAt - "INSTAGRAM",
            quarantine = quarantine,
            instagramPaused = false,
        )
    }

    /**
     * Computes per-source quarantine counts from persisted candidate rows,
     * carrying the most recent runtime rejection reason forward.
     */
    fun quarantineStats(
        candidates: List<FeedItem>,
        runtimeErrors: Map<String, String>,
    ): Map<String, SourceQuarantine> {
        val result = LinkedHashMap<String, SourceQuarantine>()
        for (source in SourceWeightPolicy.SOURCES) {
            val rows = candidates.filter { it.source.uppercase() == source }
            val rejected = rows.count { it.rejected }
            val total = rows.size
            val error = runtimeErrors[source]
            if (total == 0 && error == null) continue
            result[source] = SourceQuarantine(
                source = source,
                rejected = rejected,
                total = total,
                rate = if (total > 0) rejected.toDouble() / total else 0.0,
                lastError = error,
            )
        }
        return result
    }

    fun refreshQuarantine(
        state: DiscoveryDiagnostics,
        candidates: List<FeedItem>,
    ): DiscoveryDiagnostics = ensurePlatforms(state).copy(
        quarantine = quarantineStats(candidates, state.runtimeErrors),
    )

    /**
     * Two compact lines for the bottom debug menu: the current fetched pool
     * (unplayed candidates) and the raw fetched count from the last discovery
     * run, per platform. Every platform is always listed — including Instagram
     * and TikTok — even when its count is zero.
     */
    fun bottomFetchSummary(
        state: DiscoveryDiagnostics,
        poolCounts: Map<String, Int>,
    ): List<String> {
        val base = ensurePlatforms(state)
        val labels = mapOf(
            "YOUTUBE" to "YT",
            "REDDIT" to "Reddit",
            "X" to "X",
            "INSTAGRAM" to "IG",
            "TIKTOK" to "TikTok",
        )
        var total = 0
        val poolParts = SourceWeightPolicy.SOURCES.map { source ->
            val count = (poolCounts[source] ?: poolCounts[source.lowercase()] ?: 0)
                .coerceAtLeast(0)
            total += count
            "${labels[source] ?: source} $count"
        }
        val lastParts = SourceWeightPolicy.SOURCES.map { source ->
            val fetched = base.platforms[source]?.fetched ?: 0
            "${labels[source] ?: source} $fetched"
        }
        return listOf(
            "Pool: ${poolParts.joinToString(" · ")} · total $total",
            "Last fetch: ${lastParts.joinToString(" · ")}",
        )
    }

    /** Compact multiline overlay content, also unit-tested as the rendering truth. */
    fun overlayLines(state: DiscoveryDiagnostics): List<String> {
        val base = ensurePlatforms(state)
        val lines = ArrayList<String>()
        val header = buildString {
            append("discovery ")
            append(if (base.workerRunning) "RUNNING" else "idle")
            append(" · skip=")
            append(base.skipReason ?: "-")
            if (base.languageFilter.isNotEmpty()) {
                append(" · lang=")
                append(base.languageFilter.joinToString(","))
            }
            if (!base.lastWorkerError.isNullOrBlank()) {
                append(" · error=")
                append(base.lastWorkerError.take(80))
            }
        }
        lines += header
        for (source in SourceWeightPolicy.SOURCES) {
            val p = base.platforms[source] ?: PlatformDiagnostics(source = source)
            val cooldown = if (p.cooldownRemainingMs > 0) {
                " ${((p.cooldownRemainingMs + 999) / 1000)}s"
            } else {
                ""
            }
            lines += "${source.padEnd(9)} ${p.state.padEnd(9)}$cooldown " +
                "q=${p.queries.size} fetch=${p.fetched} in=${p.inserted} drop=${p.filteredOut}"
            if (p.quota > 0 || p.current > 0 || p.deficit > 0 || p.deduped > 0 || p.elapsedMs > 0) {
                lines += "  quota=${p.quota} current=${p.current} deficit=${p.deficit} " +
                    "dedup=${p.deduped} ${p.elapsedMs}ms"
            }
            if (p.endpointsUsed.isNotEmpty()) {
                lines += "  endpoints: " + p.endpointsUsed.joinToString(",")
            }
            if (!p.skipReason.isNullOrBlank()) {
                lines += "  skip: ${p.skipReason.take(100)}"
            }
            if (p.queries.isNotEmpty()) {
                lines += "  queries: " + p.queries.joinToString(" | ").take(150)
            }
            if (p.languageHistogram.isNotEmpty()) {
                val langs = p.languageHistogram.entries
                    .sortedWith(
                        compareByDescending<Map.Entry<String, Int>> { it.value }
                            .thenBy { it.key },
                    )
                    .joinToString(" ") { "${it.key}=${it.value}" }
                lines += "  langs: $langs"
            }
            if (!p.lastError.isNullOrBlank()) {
                lines += "  error: ${p.lastError.take(100)}"
            }
        }
        val quarantine = base.quarantine.values.filter {
            it.rejected > 0 || !it.lastError.isNullOrBlank()
        }
        if (quarantine.isEmpty()) {
            lines += "quarantine: none"
        } else {
            for (q in quarantine) {
                val percent = (q.rate.coerceIn(0.0, 1.0) * 100).roundToInt()
                val error = q.lastError?.take(80)?.let { " · $it" }.orEmpty()
                lines += "${q.source} quarantine ${q.rejected}/${q.total} ($percent%)$error"
            }
        }
        return lines
    }

    private fun updatePlatform(
        state: DiscoveryDiagnostics,
        source: String,
        transform: (PlatformDiagnostics) -> PlatformDiagnostics,
    ): DiscoveryDiagnostics {
        val base = ensurePlatforms(state)
        val key = source.trim().uppercase()
        val current = base.platforms[key] ?: PlatformDiagnostics(source = key)
        val platforms = LinkedHashMap(base.platforms)
        platforms[key] = transform(current)
        return base.copy(platforms = platforms)
    }
}
