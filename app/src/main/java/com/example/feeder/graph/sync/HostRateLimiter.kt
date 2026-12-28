package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.SyncQuota
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Injectable wall clock for deterministic rate-limit tests. */
fun interface RateClock {
    fun nowMs(): Long
}

/** Injectable sleep function; tests advance a fake clock instead of waiting. */
fun interface RateSleeper {
    suspend fun sleep(ms: Long)
}

/**
 * Per-bucket limit grounded in docs/evidence/endpoint_probes_phase2.md.
 *
 * [minIntervalMs] spaces requests evenly across the window (e.g. 20 req / 10 s
 * => 500 ms between requests) so bursts cannot trip upstream limits.
 */
data class RateLimitPolicy(
    val bucket: String,
    val maxRequests: Int,
    val windowMs: Long,
    /** When true only one in-flight request (connection) may hold this bucket. */
    val serialConnections: Boolean = false,
) {
    init {
        require(maxRequests > 0) { "maxRequests must be positive" }
        require(windowMs > 0) { "windowMs must be positive" }
    }

    val minIntervalMs: Long
        get() = (windowMs / maxRequests).coerceAtLeast(1L)
}

/** Default bucket policies derived from Phase 2.2 live probes. */
object EntityRatePolicies {
    const val MUSICBRAINZ = "musicbrainz"
    const val ARXIV = "arxiv"
    const val TVMAZE = "tvmaze"
    const val ANILIST = "anilist"
    const val ITUNES = "itunes"
    const val THESPORTSDB = "thesportsdb"
    const val OPENF1 = "openf1"
    const val WIKIMEDIA = "wikimedia"
    const val WIKIDATA = "wikidata"
    const val WIKIDATA_SPARQL = "wikidata:sparql"
    const val WIKIPEDIA = "wikipedia"
    const val OPEN_LIBRARY = "openlibrary"
    const val STEAMSPY = "steamspy"
    const val STEAMSPY_DEFAULT = "steamspy:default"
    const val STEAMSPY_ALL = "steamspy:all"
    const val STEAM_STORE = "steam_store"
    const val ITCH = "itch"
    const val FREETOGAME = "freetogame"
    const val CHEAPSHARK = "cheapshark"
    const val JIKAN = "jikan"
    const val JOLPICA = "jolpica"
    const val NHL = "nhl"
    const val MLB = "mlb"
    const val OPENLIGADB = "openligadb"
    const val HN_FIREBASE = "hn_firebase"
    const val HN_ALGOLIA = "hn_algolia"
    const val DEFAULT = "default"

    val BUCKETS: Map<String, RateLimitPolicy> = listOf(
        // Strict single-connection endpoints.
        RateLimitPolicy(MUSICBRAINZ, maxRequests = 1, windowMs = 1_000L, serialConnections = true),
        RateLimitPolicy(ARXIV, maxRequests = 1, windowMs = 3_000L, serialConnections = true),
        // Observed / documented quotas.
        RateLimitPolicy(TVMAZE, maxRequests = 20, windowMs = 10_000L),
        RateLimitPolicy(ANILIST, maxRequests = 30, windowMs = 60_000L),
        RateLimitPolicy(ITUNES, maxRequests = 20, windowMs = 60_000L),
        RateLimitPolicy(THESPORTSDB, maxRequests = 30, windowMs = 60_000L),
        RateLimitPolicy(OPENF1, maxRequests = 30, windowMs = 60_000L),
        // Conservative contactable-UA rates for Wikimedia / Open Library.
        RateLimitPolicy(WIKIMEDIA, maxRequests = 30, windowMs = 60_000L),
        RateLimitPolicy(WIKIDATA, maxRequests = 30, windowMs = 60_000L),
        RateLimitPolicy(WIKIDATA_SPARQL, maxRequests = 30, windowMs = 60_000L),
        RateLimitPolicy(WIKIPEDIA, maxRequests = 30, windowMs = 60_000L),
        RateLimitPolicy(OPEN_LIBRARY, maxRequests = 30, windowMs = 60_000L),
        // Gaming / storefront endpoints.
        RateLimitPolicy(STEAMSPY_DEFAULT, maxRequests = 1, windowMs = 1_000L),
        RateLimitPolicy(STEAMSPY_ALL, maxRequests = 1, windowMs = 60_000L),
        RateLimitPolicy(STEAM_STORE, maxRequests = 1, windowMs = 1_000L),
        RateLimitPolicy(ITCH, maxRequests = 1, windowMs = 4_000L),
        RateLimitPolicy(FREETOGAME, maxRequests = 1, windowMs = 2_000L),
        RateLimitPolicy(CHEAPSHARK, maxRequests = 1, windowMs = 1_000L),
        // Other probed hosts.
        RateLimitPolicy(JIKAN, maxRequests = 1, windowMs = 3_000L),
        RateLimitPolicy(JOLPICA, maxRequests = 1, windowMs = 1_000L),
        RateLimitPolicy(NHL, maxRequests = 1, windowMs = 2_000L),
        RateLimitPolicy(MLB, maxRequests = 1, windowMs = 2_000L),
        RateLimitPolicy(OPENLIGADB, maxRequests = 1, windowMs = 2_000L),
        RateLimitPolicy(HN_FIREBASE, maxRequests = 1, windowMs = 1_000L),
        RateLimitPolicy(HN_ALGOLIA, maxRequests = 1, windowMs = 1_000L),
        RateLimitPolicy(DEFAULT, maxRequests = 1, windowMs = 1_000L),
    ).associateBy { it.bucket }

    val DEFAULT_POLICY: RateLimitPolicy = checkNotNull(BUCKETS[DEFAULT])

    /**
     * Canonical bucket key: accepts logical keys, hostnames (optionally with
     * `:variant`) and maps known hosts to their probe-derived bucket so
     * `musicbrainz.org` and `musicbrainz` share one limiter state.
     */
    fun canonicalBucket(raw: String): String {
        val trimmed = raw.trim().lowercase(Locale.ROOT)
        if (trimmed.isEmpty()) return DEFAULT
        val parts = trimmed.split(':', limit = 2)
        val base = canonicalBase(parts[0].trim().removePrefix("www."))
        val variant = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        val combined = if (variant == null) base else "$base:$variant"
        return if (combined == STEAMSPY) STEAMSPY_DEFAULT else combined
    }

    fun bucketForUrl(url: String): String {
        val host = runCatching { java.net.URI(url).host }.getOrNull()
            ?: runCatching { java.net.URL(url).host }.getOrNull()
            ?: return DEFAULT
        return canonicalBucket(host)
    }

    private fun canonicalBase(hostOrKey: String): String {
        val host = hostOrKey.removePrefix("www.")
        return when {
            host == MUSICBRAINZ || host == "musicbrainz.org" || host.endsWith(".musicbrainz.org") ->
                MUSICBRAINZ
            host == ARXIV || host == "arxiv.org" || host.endsWith(".arxiv.org") -> ARXIV
            host == TVMAZE || host == "api.tvmaze.com" || host == "tvmaze.com" -> TVMAZE
            host == ANILIST || host == "anilist.co" || host == "graphql.anilist.co" -> ANILIST
            host == ITUNES || host == "itunes.apple.com" || host == "itunes.com" -> ITUNES
            host == THESPORTSDB || host == "thesportsdb.com" ||
                host.endsWith(".thesportsdb.com") -> THESPORTSDB
            host == OPENF1 || host == "openf1.org" || host.endsWith(".openf1.org") -> OPENF1
            host == "query.wikidata.org" -> WIKIDATA_SPARQL
            host == WIKIDATA || host == "wikidata.org" || host.endsWith(".wikidata.org") -> WIKIDATA
            host == WIKIPEDIA || host == "wikipedia.org" || host.endsWith(".wikipedia.org") -> WIKIPEDIA
            host == WIKIMEDIA || host == "wikimedia.org" || host.endsWith(".wikimedia.org") -> WIKIMEDIA
            host == OPEN_LIBRARY || host == "openlibrary.org" ||
                host.endsWith(".openlibrary.org") -> OPEN_LIBRARY
            host == STEAMSPY || host == "steamspy.com" || host.endsWith(".steamspy.com") -> STEAMSPY
            host == STEAM_STORE || host == "store.steampowered.com" || host == "steampowered.com" ->
                STEAM_STORE
            host == ITCH || host == "itch.io" || host.endsWith(".itch.io") -> ITCH
            host == FREETOGAME || host == "freetogame.com" ||
                host.endsWith(".freetogame.com") -> FREETOGAME
            host == CHEAPSHARK || host == "cheapshark.com" ||
                host.endsWith(".cheapshark.com") -> CHEAPSHARK
            host == JIKAN || host == "api.jikan.moe" || host == "jikan.moe" -> JIKAN
            host == JOLPICA || host == "jolpi.ca" || host.endsWith(".jolpi.ca") -> JOLPICA
            host == NHL || host == "api-web.nhle.com" || host == "nhle.com" -> NHL
            host == MLB || host == "statsapi.mlb.com" || host == "mlb.com" -> MLB
            host == OPENLIGADB || host == "openligadb.de" || host.endsWith(".openligadb.de") -> OPENLIGADB
            host == HN_FIREBASE || host == "hacker-news.firebaseio.com" -> HN_FIREBASE
            host == HN_ALGOLIA || host == "hn.algolia.com" -> HN_ALGOLIA
            else -> host
        }
    }
}

/** Persistence seam over `sync_quotas` for deterministic host tests. */
interface RateQuotaStore {
    fun load(source: String, window: String): SyncQuota?
    fun save(quota: SyncQuota)
}

class GraphRateQuotaStore(private val core: EntityGraphCore) : RateQuotaStore {
    override fun load(source: String, window: String): SyncQuota? = core.loadQuota(source, window)
    override fun save(quota: SyncQuota) = core.saveQuota(quota)
}

/**
 * Per-bucket rate limiter with optional single-connection serialization and
 * persisted quota/backoff state.
 *
 * State is persisted into the existing `sync_quotas` table using three windows
 * per bucket (`rate`, `next_allowed`, `backoff_until`) so restarts retain both
 * spacing timestamps and `Retry-After` cooldowns.
 */
class HostRateLimiter(
    private val quotaStore: RateQuotaStore,
    private val clock: RateClock = RateClock { System.currentTimeMillis() },
    private val sleeper: RateSleeper = RateSleeper { delay(it) },
    private val policies: Map<String, RateLimitPolicy> = EntityRatePolicies.BUCKETS,
    private val defaultPolicy: RateLimitPolicy = EntityRatePolicies.DEFAULT_POLICY,
) {
    constructor(
        core: EntityGraphCore,
        clock: RateClock = RateClock { System.currentTimeMillis() },
        sleeper: RateSleeper = RateSleeper { delay(it) },
        policies: Map<String, RateLimitPolicy> = EntityRatePolicies.BUCKETS,
        defaultPolicy: RateLimitPolicy = EntityRatePolicies.DEFAULT_POLICY,
    ) : this(GraphRateQuotaStore(core), clock, sleeper, policies, defaultPolicy)

    private data class BucketState(
        var windowStartAt: Long = 0L,
        var usedInWindow: Int = 0,
        var nextAllowedAt: Long = 0L,
        var backoffUntil: Long = 0L,
    )

    private val stateLock = Mutex()
    private val states = HashMap<String, BucketState>()
    private val serialSemaphores = ConcurrentHashMap<String, Semaphore>()

    fun canonicalBucket(bucket: String): String = EntityRatePolicies.canonicalBucket(bucket)

    fun policyFor(bucket: String): RateLimitPolicy =
        policies[canonicalBucket(bucket)] ?: defaultPolicy

    fun nowMs(): Long = clock.nowMs()

    /**
     * Waits for a rate slot, then runs [block]. For policies marked
     * [RateLimitPolicy.serialConnections] only one caller may execute [block]
     * at a time (single in-flight HTTP connection).
     */
    suspend fun <T> withPermit(bucket: String, block: suspend () -> T): T {
        val key = canonicalBucket(bucket)
        val policy = policies[key] ?: defaultPolicy
        if (!policy.serialConnections) {
            acquireSlot(key, policy)
            return block()
        }
        val semaphore = serialSemaphores.computeIfAbsent(key) { Semaphore(1) }
        return semaphore.withPermit {
            acquireSlot(key, policy)
            block()
        }
    }

    suspend fun acquire(bucket: String) {
        val key = canonicalBucket(bucket)
        val policy = policies[key] ?: defaultPolicy
        acquireSlot(key, policy)
    }

    /**
     * Records a persisted cooldown (from `Retry-After`, 429/503 handling or
     * exponential backoff). Existing longer cooldowns are preserved.
     */
    suspend fun recordBackoff(
        bucket: String,
        delayMs: Long,
        nowMs: Long = clock.nowMs(),
    ): Long {
        val key = canonicalBucket(bucket)
        val policy = policies[key] ?: defaultPolicy
        val until = (nowMs.coerceAtLeast(0L) + delayMs.coerceAtLeast(0L))
            .let { if (it < 0L) Long.MAX_VALUE else it }
        return stateLock.withLock {
            val state = stateForLocked(key, policy)
            state.backoffUntil = maxOf(state.backoffUntil, until)
            persistLocked(key, policy, state)
            state.backoffUntil
        }
    }

    suspend fun backoffUntil(bucket: String): Long {
        val key = canonicalBucket(bucket)
        val policy = policies[key] ?: defaultPolicy
        return stateLock.withLock { stateForLocked(key, policy).backoffUntil }
    }

    suspend fun nextAllowedAt(bucket: String): Long {
        val key = canonicalBucket(bucket)
        val policy = policies[key] ?: defaultPolicy
        return stateLock.withLock {
            val state = stateForLocked(key, policy)
            maxOf(state.nextAllowedAt, state.backoffUntil)
        }
    }

    private suspend fun acquireSlot(key: String, policy: RateLimitPolicy) {
        while (true) {
            var waitMs = 0L
            stateLock.withLock {
                val now = clock.nowMs().coerceAtLeast(0L)
                val state = stateForLocked(key, policy)
                val windowResetAt = if (state.windowStartAt > 0L) {
                    state.windowStartAt + policy.windowMs
                } else {
                    0L
                }
                val windowExpired = state.windowStartAt == 0L || now >= windowResetAt
                val used = if (windowExpired) 0 else state.usedInWindow
                val effectiveWindowStart = if (windowExpired) now else state.windowStartAt
                val effectiveWindowReset = effectiveWindowStart + policy.windowMs
                val quotaReadyAt = if (used >= policy.maxRequests) effectiveWindowReset else 0L
                val readyAt = maxOf(state.nextAllowedAt, state.backoffUntil, quotaReadyAt)
                waitMs = (readyAt - now).coerceAtLeast(0L)
                if (waitMs == 0L) {
                    state.windowStartAt = effectiveWindowStart
                    state.usedInWindow = used + 1
                    state.nextAllowedAt = now + policy.minIntervalMs
                    persistLocked(key, policy, state)
                    return
                }
            }
            sleeper.sleep(waitMs)
        }
    }

    private fun stateForLocked(key: String, policy: RateLimitPolicy): BucketState =
        states.getOrPut(key) { loadState(key, policy) }

    private fun loadState(key: String, policy: RateLimitPolicy): BucketState {
        val rate = quotaStore.load(key, WINDOW_RATE)
        val next = quotaStore.load(key, WINDOW_NEXT_ALLOWED)
        val backoff = quotaStore.load(key, WINDOW_BACKOFF)
        val windowResetAt = rate?.resetAt ?: 0L
        val windowStartAt = if (windowResetAt > 0L) {
            (windowResetAt - policy.windowMs).coerceAtLeast(0L)
        } else {
            0L
        }
        return BucketState(
            windowStartAt = windowStartAt,
            usedInWindow = (rate?.used ?: 0).coerceAtLeast(0),
            nextAllowedAt = (next?.resetAt ?: 0L).coerceAtLeast(0L),
            backoffUntil = (backoff?.resetAt ?: 0L).coerceAtLeast(0L),
        )
    }

    private fun persistLocked(key: String, policy: RateLimitPolicy, state: BucketState) {
        val windowResetAt = if (state.windowStartAt > 0L) {
            state.windowStartAt + policy.windowMs
        } else {
            0L
        }
        quotaStore.save(
            SyncQuota(
                source = key,
                window = WINDOW_RATE,
                used = state.usedInWindow.coerceAtLeast(0),
                limit = policy.maxRequests,
                resetAt = windowResetAt.coerceAtLeast(0L),
            ),
        )
        quotaStore.save(
            SyncQuota(
                source = key,
                window = WINDOW_NEXT_ALLOWED,
                used = 0,
                limit = 0,
                resetAt = state.nextAllowedAt.coerceAtLeast(0L),
            ),
        )
        quotaStore.save(
            SyncQuota(
                source = key,
                window = WINDOW_BACKOFF,
                used = 0,
                limit = 0,
                resetAt = state.backoffUntil.coerceAtLeast(0L),
            ),
        )
    }

    companion object {
        const val WINDOW_RATE = "rate"
        const val WINDOW_NEXT_ALLOWED = "next_allowed"
        const val WINDOW_BACKOFF = "backoff_until"
    }
}
