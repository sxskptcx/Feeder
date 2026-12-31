package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.StoredAppSettings
import com.example.feeder.storage.StoredUserProfile
import com.example.feeder.storage.StorageIntegrity
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.Locale

/** One prefetched candidate paired with its source-matched query history entry. */
@Serializable
data class PrefetchBufferedEntry(
    val item: FeedItem,
    val historyEntries: List<QueryHistoryEntry> = emptyList(),
)

/** Persisted background prefetch buffer for YouTube / Instagram / TikTok. */
@Serializable
data class PrefetchBufferState(
    val menuRevision: Long = -1L,
    val fingerprint: String = "",
    val builtAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val expiresAtMs: Long = 0L,
    val capacity: Int = 0,
    val items: List<PrefetchBufferedEntry> = emptyList(),
)

data class PrefetchSwapPlan(
    val sources: List<String>,
    val entriesBySource: Map<String, List<PrefetchBufferedEntry>>,
    val itemsBySource: Map<String, List<FeedItem>>,
    val historyEntries: List<QueryHistoryEntry>,
    val itemCount: Int,
)

/**
 * Pure-JVM contract for the background prefetch buffer.
 *
 * YouTube / Instagram / X / TikTok are prefetched; Reddit stays on the live
 * Refeed path (its embed source is rate-limited and cheaply fills the remaining
 * slots). Buffers are invalidated by menu revision, a stable profile/settings
 * fingerprint, per-source capacity and TTL.
 */
object PrefetchBufferPolicy {

    const val TTL_MS: Long = 60L * 60L * 1000L
    val PREFETCH_SOURCES: List<String> = listOf("YOUTUBE", "INSTAGRAM", "X", "TIKTOK")

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    fun isPrefetchSource(source: String): Boolean =
        source.trim().uppercase() in PREFETCH_SOURCES

    fun targetSlots(weights: Map<String, Double>): Map<String, Int> {
        val targets = PoolQuotaPolicy.targets(weights)
        val out = LinkedHashMap<String, Int>()
        for (source in PREFETCH_SOURCES) {
            val value = targets[source] ?: 0
            if (value > 0) out[source] = value
        }
        return out
    }

    fun capacity(weights: Map<String, Double>): Int = targetSlots(weights).values.sum()

    private fun num(value: Double): String =
        String.format(Locale.US, "%.6f", if (value.isFinite()) value.coerceIn(0.0, 1.0) else 0.0)

    /** Stable fingerprint of everything except menuRevision that affects prefetched queries. */
    fun fingerprint(
        profile: StoredUserProfile,
        settings: StoredAppSettings,
        weights: Map<String, Double>,
    ): String {
        val sb = StringBuilder("prefetch-v1\n")
        sb.append("dials=")
            .append(num(profile.comfortMix)).append(',')
            .append(num(profile.formatMix)).append(',')
            .append(num(profile.popularityMix)).append(',')
            .append(num(profile.noveltyMix)).append(',')
            .append(profile.timeRange.name).append('\n')
        val menu = profile.menuItems.sortedWith(
            compareBy<com.example.feeder.storage.StoredMenuItem> { it.id }
                .thenBy { it.topic }
                .thenBy { it.kind.name }
                .thenBy { it.targetHandle },
        )
        for (item in menu) {
            sb.append("m|")
                .append(item.id).append('|')
                .append(item.topic).append('|')
                .append(num(item.weight)).append('|')
                .append(item.kind.name).append('|')
                .append(item.platform?.name.orEmpty()).append('|')
                .append(item.targetHandle).append('|')
                // Category/subcategory are UI-only and deliberately excluded
                // from the discovery/prefetch fingerprint.
                .append(item.aliases.joinToString("\u001f")).append('|')
                .append(item.searchInSubreddits).append('|')
                .append(item.scopedThemes.joinToString("\u001f") {
                    "${it.query}:${it.onlyThisTheme}"
                }).append('|')
                .append(item.subredditQueries.joinToString("\u001f")).append('\n')
        }
        val langs = settings.allowedLanguages.map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }.distinct().sorted()
        sb.append("langs=").append(langs.joinToString(",")).append('\n')
        val blacklist = settings.blacklistedTopics.map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }.distinct().sorted()
        sb.append("blacklist=").append(blacklist.joinToString(",")).append('\n')
        val sortedWeights = SourceWeightPolicy.SOURCES.joinToString(",") { source ->
            "$source=${num(weights[source] ?: 0.0)}"
        }
        sb.append("weights=").append(sortedWeights).append('\n')
        sb.append("ai=").append(settings.hideAiGenerated)
            .append(" nsfw=").append(settings.hideRedditNsfw).append('\n')
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(sb.toString().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** Null when valid; otherwise a stable rejection reason. */
    fun validationFailure(
        state: PrefetchBufferState,
        expectedRevision: Long,
        expectedFingerprint: String,
        expectedTargets: Map<String, Int>,
        nowMs: Long,
    ): String? {
        val expectedCapacity = expectedTargets.values.sum()
        if (expectedTargets.isEmpty() || expectedCapacity <= 0) return "inactive"
        if (state.menuRevision != expectedRevision) return "menu_revision"
        if (state.fingerprint.isBlank() || state.fingerprint != expectedFingerprint) return "fingerprint"
        if (state.capacity != expectedCapacity) return "capacity"
        if (state.expiresAtMs <= 0L || nowMs >= state.expiresAtMs) return "expired"
        if (state.updatedAtMs <= 0L || state.updatedAtMs > nowMs + 5L * 60L * 1000L) return "clock"
        if (state.items.isEmpty()) return "empty"
        if (state.items.size > expectedCapacity) return "capacity"
        val seenUrls = HashSet<String>()
        val counts = HashMap<String, Int>()
        for (entry in state.items) {
            val item = entry.item
            val source = item.source.trim().uppercase()
            val target = expectedTargets[source] ?: return "source"
            if (!isPrefetchSource(source)) return "source"
            if (item.pageUrl.isBlank() || !seenUrls.add(item.pageUrl)) return "item"
            if (item.played || item.rejected) return "item"
            val count = (counts[source] ?: 0) + 1
            if (count > target) return "source_capacity"
            counts[source] = count
        }
        return null
    }

    fun isValid(
        state: PrefetchBufferState,
        expectedRevision: Long,
        expectedFingerprint: String,
        expectedTargets: Map<String, Int>,
        nowMs: Long,
    ): Boolean = validationFailure(
        state, expectedRevision, expectedFingerprint, expectedTargets, nowMs,
    ) == null

    fun isComplete(state: PrefetchBufferState, expectedTargets: Map<String, Int>): Boolean {
        val counts = state.items.groupingBy { it.item.source.trim().uppercase() }.eachCount()
        return expectedTargets.all { (source, target) -> (counts[source] ?: 0) >= target }
    }

    /** Matches per-item wire history entries for the same platform/query, preferring URL match. */
    fun matchHistoryForItem(
        item: FeedItem,
        source: String,
        entries: Collection<QueryHistoryEntry>,
    ): List<QueryHistoryEntry> {
        val key = QueryHistoryCodec.normalizedKey(item.discoveryQuery)
        if (key.isEmpty()) return emptyList()
        val platform = source.trim().uppercase()
        val matches = entries.filter { entry ->
            entry.platform.trim().uppercase() == platform &&
                QueryHistoryCodec.entryKey(entry) == key
        }
        if (matches.isEmpty()) return emptyList()
        val exact = matches.firstOrNull { item.pageUrl in it.resultUrls } ?: matches.first()
        return listOf(exact)
    }

    /**
     * Builds the atomic swap plan from a validated buffer. Every active
     * prefetch source is included (possibly with an empty list) so a partial
     * buffer swaps its source rows and the live Refeed tops up only deficits.
     */
    fun prepareSwap(
        state: PrefetchBufferState,
        expectedRevision: Long,
        expectedFingerprint: String,
        expectedTargets: Map<String, Int>,
        nowMs: Long,
    ): PrefetchSwapPlan? {
        if (!isValid(state, expectedRevision, expectedFingerprint, expectedTargets, nowMs)) {
            return null
        }
        val sources = PREFETCH_SOURCES.filter { (expectedTargets[it] ?: 0) > 0 }
        val bySource = LinkedHashMap<String, MutableList<PrefetchBufferedEntry>>()
        val itemsBySource = LinkedHashMap<String, List<FeedItem>>()
        for (source in sources) {
            bySource[source] = ArrayList()
            itemsBySource[source] = emptyList()
        }
        for (entry in state.items) {
            val source = entry.item.source.trim().uppercase()
            val target = expectedTargets[source] ?: continue
            val list = bySource[source] ?: continue
            if (list.size < target) list += entry
        }
        val history = ArrayList<QueryHistoryEntry>()
        var total = 0
        for (source in sources) {
            val entries = bySource[source].orEmpty().toList()
            bySource[source] = entries.toMutableList()
            itemsBySource[source] = entries.map { it.item.copy(source = source) }
            total += entries.size
            for (entry in entries) {
                val matched = if (entry.historyEntries.isNotEmpty()) {
                    entry.historyEntries
                } else {
                    emptyList()
                }
                for (h in matched) {
                    if (h.platform.trim().uppercase() == source) history += h
                }
            }
        }
        if (total <= 0) return null
        return PrefetchSwapPlan(
            sources = sources,
            entriesBySource = bySource.mapValues { it.value.toList() },
            itemsBySource = itemsBySource,
            historyEntries = history,
            itemCount = total,
        )
    }

    fun encode(state: PrefetchBufferState): String =
        StorageIntegrity.sanitizeUnicode(json.encodeToString(sanitizeState(state)))

    fun decode(raw: String?): PrefetchBufferState {
        if (raw.isNullOrBlank()) return PrefetchBufferState()
        return runCatching {
            sanitizeState(json.decodeFromString<PrefetchBufferState>(StorageIntegrity.sanitizeUnicode(raw)))
        }.getOrDefault(PrefetchBufferState())
    }

    /** Repairs lone UTF-16 surrogates before buffered titles/URLs hit SharedPreferences. */
    fun sanitizeState(state: PrefetchBufferState): PrefetchBufferState {
        var changed = false
        val items = state.items.map { entry ->
            val item = entry.item
            val safeItem = item.copy(
                pageUrl = StorageIntegrity.sanitizeUnicode(item.pageUrl),
                title = StorageIntegrity.sanitizeUnicode(item.title),
                creator = StorageIntegrity.sanitizeUnicode(item.creator),
                thumbnailUrl = StorageIntegrity.sanitizeUnicode(item.thumbnailUrl),
                description = StorageIntegrity.sanitizeUnicode(item.description),
                discoveryQuery = StorageIntegrity.sanitizeUnicode(item.discoveryQuery),
                mediaUrl = StorageIntegrity.sanitizeUnicode(item.mediaUrl),
            )
            val history = entry.historyEntries.map { h ->
                h.copy(
                    query = StorageIntegrity.sanitizeUnicode(h.query),
                    matchedTopic = StorageIntegrity.sanitizeUnicode(h.matchedTopic),
                    wireQuery = StorageIntegrity.sanitizeUnicode(h.wireQuery),
                    normalizedKey = StorageIntegrity.sanitizeUnicode(h.normalizedKey),
                    normalizedEntityName = StorageIntegrity.sanitizeUnicode(h.normalizedEntityName),
                    resultUrls = h.resultUrls.map { StorageIntegrity.sanitizeUnicode(it) },
                )
            }
            if (safeItem != item || history != entry.historyEntries) {
                changed = true
                PrefetchBufferedEntry(safeItem, history)
            } else {
                entry
            }
        }
        return if (changed) state.copy(items = items) else state
    }
}
