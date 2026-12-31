package com.example.feeder.discovery

import android.content.Context
import android.content.SharedPreferences
import com.example.feeder.graph.EntityQueryGuards
import com.example.feeder.storage.StoredUserProfile
import com.example.feeder.graph.EntityTextPolicy
import com.example.feeder.storage.FeedItem
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
// MenuTopicTombstones is shared by discovery/graph/fallback policies.

/**
 * Pure tombstone set for deleted menu topics. Matching is exact normalized
 * topic-name / entity-id based (never an arbitrary substring match).
 */
data class MenuTopicTombstones(
    val topics: Set<String> = emptySet(),
    val entityIds: Set<Long> = emptySet(),
) {
    val isEmpty: Boolean get() = topics.isEmpty() && entityIds.isEmpty()

    fun matchesTopic(raw: String): Boolean {
        val key = normalizeMenuTopic(raw)
        return key.isNotEmpty() && key in topics
    }

    fun matchesEntityId(entityId: Long): Boolean = entityId != 0L && entityId in entityIds

    /**
     * Query strings emitted for an entity are its normalized name plus an
     * optional suffix ("samsung review"). Match the exact topic phrase at a
     * token boundary, never a partial-word substring.
     */
    fun matchesQuery(raw: String): Boolean {
        if (topics.isEmpty()) return false
        val normalized = normalizeMenuTopic(raw)
        if (normalized.isEmpty()) return false
        val queryTokens = normalized.split(' ').filter { it.isNotEmpty() }
        for (topic in topics) {
            if (topic.isEmpty()) continue
            val topicTokens = topic.split(' ').filter { it.isNotEmpty() }
            if (topicTokens.isEmpty() || topicTokens.size > queryTokens.size) continue
            var start = 0
            while (start <= queryTokens.size - topicTokens.size) {
                var ok = true
                for (i in topicTokens.indices) {
                    if (queryTokens[start + i] != topicTokens[i]) {
                        ok = false
                        break
                    }
                }
                if (ok) return true
                start++
            }
        }
        return false
    }

    companion object {
        val EMPTY: MenuTopicTombstones = MenuTopicTombstones()

        fun ofTopics(topics: Collection<String>, entityIds: Collection<Long> = emptyList()): MenuTopicTombstones =
            MenuTopicTombstones(
                topics = topics.map(::normalizeMenuTopic).filter { it.isNotEmpty() }.toSet(),
                entityIds = entityIds.filter { it > 0L }.toSet(),
            )
    }
}

fun normalizeMenuTopic(raw: String): String {
    val cleaned = EntityQueryGuards.stripEditionJunk(raw.trim())
    return EntityTextPolicy.normalizeName(cleaned.ifBlank { raw })
}

/** Monotonic menu revision + menu-empty flag persisted across restarts. */
class MenuMutationStore(context: Context) {
    private val prefs: SharedPreferences = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun currentRevision(): Long = prefs.getLong(KEY_REVISION, 0L).coerceAtLeast(0L)

    @Synchronized
    fun bumpRevision(menuEmpty: Boolean): Long {
        val next = currentRevision() + 1L
        prefs.edit()
            .putLong(KEY_REVISION, next)
            .putBoolean(KEY_MENU_EMPTY, menuEmpty)
            .commit()
        return next
    }

    fun isMenuEmpty(): Boolean = prefs.getBoolean(KEY_MENU_EMPTY, false)

    fun setMenuEmpty(menuEmpty: Boolean) {
        prefs.edit().putBoolean(KEY_MENU_EMPTY, menuEmpty).apply()
    }

    /** Records the authoritative last-saved menu payload hash (backup guard). */
    @Synchronized
    fun recordMenuSaved(payloadSha256: String, menuEmpty: Boolean) {
        prefs.edit()
            .putString(KEY_LAST_PAYLOAD_SHA256, payloadSha256)
            .putBoolean(KEY_MENU_EMPTY, menuEmpty)
            .commit()
    }

    fun lastSavedMenuSha256(): String = prefs.getString(KEY_LAST_PAYLOAD_SHA256, "").orEmpty()

    companion object {
        private const val PREFS = "discovery_menu_state"
        private const val KEY_REVISION = "menu_revision"
        private const val KEY_MENU_EMPTY = "menu_empty"
        private const val KEY_LAST_PAYLOAD_SHA256 = "last_menu_payload_sha256"
    }
}

/**
 * Pure recovery rules protecting the user menu from stale `.bak` / vault
 * fallbacks resurrecting deleted items or bypassing menu revision/tombstones.
 */
object MenuRecoveryPolicy {
    /**
     * A backup slot is only acceptable for USER_MENU when it is still the
     * latest committed payload (e.g. crash before the new write verified),
     * never when a newer menu was saved or the menu is known to be empty.
     */
    fun shouldRejectBackup(
        fromBackup: Boolean,
        backupPayloadSha256: String,
        recordedLatestSha256: String,
        persistedMenuEmpty: Boolean,
    ): Boolean {
        if (!fromBackup) return false
        if (persistedMenuEmpty) return true
        return recordedLatestSha256.isNotBlank() &&
            recordedLatestSha256 != backupPayloadSha256
    }

    /**
     * Drops tombstoned menu items from any decoded profile (including a
     * backup/vault-restored copy). Exact normalized topic/target matching
     * only; explicit re-add clears the tombstone upstream.
     */
    fun filterTombstoned(
        profile: StoredUserProfile,
        tombstones: MenuTopicTombstones,
    ): Pair<StoredUserProfile, Int> {
        if (tombstones.isEmpty || profile.menuItems.isEmpty()) return profile to 0
        val kept = profile.menuItems.filterNot { item ->
            val labels = listOf(
                item.topic,
                item.targetHandle.removePrefix("r/").removePrefix("@"),
            )
            labels.any { label ->
                label.isNotBlank() && tombstones.matchesTopic(label)
            }
        }
        val removed = profile.menuItems.size - kept.size
        return if (removed == 0) profile to 0 else profile.copy(menuItems = kept) to removed
    }
}

@Serializable
private data class StoredTombstone(
    val topic: String = "",
    val entityIds: List<Long> = emptyList(),
    val deletedAtMs: Long = 0L,
)

/**
 * Bounded persisted tombstones of recently deleted menu topics. A tombstone
 * expires after [TTL_MS] (30 days) or immediately when the topic is explicitly
 * re-added to the menu.
 */
class MenuTopicTombstoneStore(context: Context) {
    private val prefs: SharedPreferences = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(nowMs: Long = System.currentTimeMillis()): MenuTopicTombstones {
        val live = readLive(nowMs)
        return MenuTopicTombstones(
            topics = live.mapTo(HashSet()) { it.topic },
            entityIds = live.flatMapTo(HashSet()) { it.entityIds },
        )
    }

    fun recordDeleted(
        topics: Collection<String>,
        entityIdsByTopic: Map<String, List<Long>> = emptyMap(),
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val existing = readLive(nowMs).associateBy { it.topic }.toMutableMap()
        for (raw in topics) {
            val key = normalizeMenuTopic(raw)
            if (key.isEmpty()) continue
            val ids = entityIdsByTopic[raw].orEmpty() + entityIdsByTopic[key].orEmpty()
            val prior = existing[key]
            existing[key] = StoredTombstone(
                topic = key,
                entityIds = (ids.filter { it > 0L } + prior?.entityIds.orEmpty()).distinct(),
                deletedAtMs = nowMs.coerceAtLeast(0L),
            )
        }
        persist(existing.values.sortedByDescending { it.deletedAtMs }.take(MAX_ENTRIES))
    }

    /** Explicitly re-adding a topic clears its tombstone immediately. */
    fun clearTopics(topics: Collection<String>, nowMs: Long = System.currentTimeMillis()) {
        val keys = topics.map(::normalizeMenuTopic).filter { it.isNotEmpty() }.toSet()
        if (keys.isEmpty()) return
        val live = readLive(nowMs).filterNot { it.topic in keys }
        persist(live)
    }

    private fun readLive(nowMs: Long): List<StoredTombstone> {
        val raw = prefs.getString(KEY_DATA, null) ?: return emptyList()
        val decoded = runCatching { json.decodeFromString<List<StoredTombstone>>(raw) }.getOrDefault(emptyList())
        val cutoff = nowMs.coerceAtLeast(0L) - TTL_MS
        val live = decoded.filter {
            it.topic.isNotBlank() && it.deletedAtMs > 0L && it.deletedAtMs >= cutoff
        }
        if (live.size != decoded.size) persist(live)
        return live
    }

    private fun persist(entries: Collection<StoredTombstone>) {
        val bounded = entries.take(MAX_ENTRIES)
        if (bounded.isEmpty()) {
            prefs.edit().remove(KEY_DATA).apply()
        } else {
            prefs.edit().putString(KEY_DATA, json.encodeToString(bounded.toList())).apply()
        }
    }

    companion object {
        private const val PREFS = "discovery_menu_tombstones"
        private const val KEY_DATA = "tombstones_v1"
        const val MAX_ENTRIES: Int = 200
        const val TTL_MS: Long = 30L * 24L * 60L * 60L * 1000L
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}

@Serializable
data class SeenUrlEntry(
    val url: String,
    val seenAtMs: Long,
    val source: String = "",
)

@Serializable
private data class LegacySeenUrl(val url: String, val seenAtMs: Long)

/**
 * Pure seen-URL policy: bounded rolling history (7d / 3,000 URLs) with
 * per-source metadata and a stale-recycle window.
 *
 * - Recent seen URLs and anything in the active/rejected pool are hard
 *   blockers and are never re-served during normal scrolling.
 * - When a source still has a deficit after exhausting unseen candidates,
 *   entries older than [STALE_RECYCLE_AGE_MS] that are no longer active may be
 *   recycled (oldest first) to prevent narrow-topic Refeed starvation.
 */
object SeenUrlPolicy {
    const val MAX_URLS: Int = 3000
    const val TTL_MS: Long = 7L * 24L * 60L * 60L * 1000L

    /**
     * Stale entries older than this may be recycled on a source deficit.
     * 15 min equals ~45 coalesced Refeed cycles (20 s each) and avoids the
     * premature 5-minute reuse/stale flashes on typical sessions while still
     * bounding narrow-topic deficits well inside the 7-day TTL.
     */
    const val STALE_RECYCLE_AGE_MS: Long = 15L * 60L * 1000L

    fun normalizeSource(source: String): String = when (source.trim().uppercase()) {
        "YOUTUBE", "YT" -> "YOUTUBE"
        "REDDIT" -> "REDDIT"
        "TIKTOK" -> "TIKTOK"
        "INSTAGRAM", "IG" -> "INSTAGRAM"
        "X", "TWITTER" -> "X"
        else -> source.trim().uppercase()
    }

    /** Infers platform ownership from the URL host for legacy v1 migration. */
    fun sourceOfUrl(url: String): String {
        val host = runCatching {
            java.net.URI(url.trim()).host?.lowercase().orEmpty()
        }.getOrDefault("").ifEmpty { url.lowercase() }
        return when {
            "youtube.com" in host || "youtu.be" in host -> "YOUTUBE"
            "reddit.com" in host || "redd.it" in host || "redditmedia.com" in host -> "REDDIT"
            "tiktok.com" in host -> "TIKTOK"
            "instagram.com" in host || "cdninstagram.com" in host -> "INSTAGRAM"
            "x.com" in host || "twitter.com" in host || "twimg.com" in host -> "X"
            else -> ""
        }
    }

    fun decodeV2(raw: String?, json: Json): List<SeenUrlEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<SeenUrlEntry>>(raw) }
            .getOrDefault(emptyList())
    }

    fun decodeLegacyV1(raw: String?, json: Json): List<SeenUrlEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        val legacy = runCatching { json.decodeFromString<List<LegacySeenUrl>>(raw) }
            .getOrDefault(emptyList())
        return legacy.map {
            SeenUrlEntry(
                url = it.url,
                seenAtMs = it.seenAtMs,
                source = sourceOfUrl(it.url),
            )
        }
    }

    /** Drops expired/blank entries, keeps the newest per URL, caps at [MAX_URLS]. */
    fun prune(entries: Collection<SeenUrlEntry>, nowMs: Long): List<SeenUrlEntry> {
        val cutoff = nowMs.coerceAtLeast(0L) - TTL_MS
        val latest = LinkedHashMap<String, SeenUrlEntry>()
        for (entry in entries) {
            if (entry.url.isBlank() || entry.seenAtMs < cutoff) continue
            val cleanUrl = entry.url.trim()
            val prior = latest[cleanUrl]
            if (prior == null || entry.seenAtMs >= prior.seenAtMs) {
                val source = normalizeSource(entry.source).ifEmpty { sourceOfUrl(cleanUrl) }
                latest[cleanUrl] = entry.copy(url = cleanUrl, source = source)
            }
        }
        return latest.values.sortedBy { it.seenAtMs }.takeLast(MAX_URLS)
    }

    fun record(
        existing: List<SeenUrlEntry>,
        urlToSource: Map<String, String>,
        nowMs: Long,
    ): List<SeenUrlEntry> {
        val merged = LinkedHashMap<String, SeenUrlEntry>()
        for (entry in existing) merged[entry.url] = entry
        val stamp = nowMs.coerceAtLeast(0L)
        for ((rawUrl, rawSource) in urlToSource) {
            val url = rawUrl.trim()
            if (url.isEmpty()) continue
            val prior = merged[url]
            val source = normalizeSource(rawSource).ifEmpty {
                prior?.source?.takeIf { it.isNotBlank() } ?: sourceOfUrl(url)
            }
            merged.remove(url)
            merged[url] = SeenUrlEntry(url = url, seenAtMs = stamp, source = source)
        }
        return prune(merged.values, nowMs)
    }

    /** Recent seen URLs (newer than the stale-recycle window) are always blocked. */
    fun recentSeenUrls(entries: List<SeenUrlEntry>, nowMs: Long): Set<String> {
        val cutoff = nowMs.coerceAtLeast(0L) - STALE_RECYCLE_AGE_MS
        return entries.asSequence()
            .filter { it.seenAtMs > cutoff }
            .map { it.url }
            .toHashSet()
    }

    /**
     * Stale entries eligible for deficit fallback for [source]: older than the
     * recycle window, owned by that source (or unknown legacy source), and not
     * in the hard-blocked set (active pool / rejected / staged this run).
     */
    fun staleEligible(
        entries: List<SeenUrlEntry>,
        source: String,
        nowMs: Long,
        hardBlocked: Set<String>,
    ): Map<String, Long> {
        val normalized = normalizeSource(source)
        val cutoff = nowMs.coerceAtLeast(0L) - STALE_RECYCLE_AGE_MS
        val result = LinkedHashMap<String, Long>()
        for (entry in entries) {
            if (entry.seenAtMs > cutoff) continue
            if (entry.url in hardBlocked) continue
            if (entry.source.isNotBlank() && entry.source != normalized) continue
            val prior = result[entry.url]
            if (prior == null || entry.seenAtMs < prior) result[entry.url] = entry.seenAtMs
        }
        return result
    }
}

/**
 * Bounded rolling seen-video-URL gate checked at staging for every platform,
 * preventing an exact post/video URL from recurring across consecutive Refeeds.
 * Persists v2 entries (`url`, `seenAtMs`, `source`) and migrates legacy v1 data.
 */
class SeenVideoUrlStore(context: Context) {
    private val prefs: SharedPreferences = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun loadEntries(nowMs: Long = System.currentTimeMillis()): List<SeenUrlEntry> =
        readLive(nowMs)

    fun load(nowMs: Long = System.currentTimeMillis()): Set<String> =
        readLive(nowMs).mapTo(HashSet()) { it.url }

    fun loadBySource(nowMs: Long = System.currentTimeMillis()): Map<String, Set<String>> =
        readLive(nowMs).groupBy { it.source }.mapValues { (_, list) ->
            list.mapTo(HashSet()) { it.url }
        }

    @Synchronized
    fun record(
        urls: Collection<String>,
        nowMs: Long = System.currentTimeMillis(),
        source: String = "",
    ) {
        recordWithSources(urls.associateWith { source }, nowMs)
    }

    @Synchronized
    fun recordWithSources(
        urlToSource: Map<String, String>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (urlToSource.isEmpty()) return
        val current = readLive(nowMs)
        val updated = SeenUrlPolicy.record(current, urlToSource, nowMs)
        persist(updated)
    }

    private fun readLive(nowMs: Long): List<SeenUrlEntry> {
        val hasV2 = prefs.contains(KEY_DATA_V2)
        val entries = if (hasV2) {
            SeenUrlPolicy.decodeV2(prefs.getString(KEY_DATA_V2, null), json)
        } else {
            val legacyRaw = prefs.getString(KEY_LEGACY_V1, null)
            if (!legacyRaw.isNullOrBlank()) {
                val migrated = SeenUrlPolicy.prune(
                    SeenUrlPolicy.decodeLegacyV1(legacyRaw, json),
                    nowMs,
                )
                prefs.edit()
                    .putString(KEY_DATA_V2, json.encodeToString(migrated))
                    .remove(KEY_LEGACY_V1)
                    .apply()
                return migrated
            }
            emptyList()
        }
        val pruned = SeenUrlPolicy.prune(entries, nowMs)
        if (pruned != entries) persist(pruned)
        return pruned
    }

    private fun persist(entries: List<SeenUrlEntry>) {
        prefs.edit()
            .putString(KEY_DATA_V2, json.encodeToString(entries))
            .remove(KEY_LEGACY_V1)
            .apply()
    }

    companion object {
        private const val PREFS = "discovery_seen_urls"
        private const val KEY_DATA_V2 = "seen_urls_v2"
        private const val KEY_LEGACY_V1 = "seen_urls_v1"
        const val MAX_URLS: Int = SeenUrlPolicy.MAX_URLS
        const val TTL_MS: Long = SeenUrlPolicy.TTL_MS
        const val STALE_RECYCLE_AGE_MS: Long = SeenUrlPolicy.STALE_RECYCLE_AGE_MS
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}

/** Pure staging gate for the persisted seen-video-URL store. */
object SeenUrlGate {
    fun contains(url: String, seenUrls: Collection<String>): Boolean =
        url.isNotBlank() && url in seenUrls

    fun filterFresh(
        items: List<FeedItem>,
        seenUrls: Collection<String>,
    ): List<FeedItem> = items.filter { item ->
        item.pageUrl.isNotBlank() && item.pageUrl !in seenUrls
    }

    data class StagingPartition(
        /** Unseen candidates plus explicitly prioritized stale scope items. */
        val primary: List<FeedItem>,
        /** Non-prioritized stale candidates eligible only for deficit backfill. */
        val staleFallback: List<FeedItem>,
    )

    /**
     * Splits hard-blocked-filtered candidates without truncating them first, so
     * a caller can balance the full pool per menu item before applying a quota
     * or stale fallback. Truncating in fetch order before balancing lets an
     * early, over-represented item fill the whole quota.
     */
    fun partitionForStaging(
        items: List<FeedItem>,
        hardBlocked: Set<String>,
        staleEligible: Map<String, Long>,
        prioritize: (FeedItem) -> Boolean = { it.sourceLabel.isNotBlank() },
    ): StagingPartition {
        val primary = ArrayList<FeedItem>(items.size)
        val staleFallback = ArrayList<FeedItem>()
        for (item in items) {
            val url = item.pageUrl
            if (url.isBlank() || url in hardBlocked) continue
            val stale = url in staleEligible
            if (stale && !prioritize(item)) {
                staleFallback += item
            } else {
                primary += item
            }
        }
        return StagingPartition(primary = primary, staleFallback = staleFallback)
    }

    /**
     * Fresh (unseen) items first, then eligible stale-seen items oldest-first to
     * fill any remaining deficit. Hard-blocked URLs (active pool / rejected /
     * staged this run) and URLs not in [staleEligible] are never returned.
     */
    fun selectForStaging(
        items: List<FeedItem>,
        hardBlocked: Set<String>,
        staleEligible: Map<String, Long>,
        remaining: Int,
        prioritize: (FeedItem) -> Boolean = { it.sourceLabel.isNotBlank() },
    ): List<FeedItem> {
        if (remaining <= 0) return emptyList()
        val partition = partitionForStaging(items, hardBlocked, staleEligible, prioritize)
        val result = ArrayList<FeedItem>(remaining)
        val used = HashSet<String>()
        // Pass 1: unseen candidates + explicitly prioritized scope items
        // (creator/subreddit rows keep provenance even if historically seen).
        for (item in partition.primary) {
            if (result.size >= remaining) break
            if (used.add(item.pageUrl)) result += item
        }
        // Pass 2: stale-seen fallback only when the source still has deficit.
        if (result.size < remaining && partition.staleFallback.isNotEmpty()) {
            val stale = partition.staleFallback
                .sortedBy { staleEligible[it.pageUrl] ?: Long.MAX_VALUE }
            for (item in stale) {
                if (result.size >= remaining) break
                if (used.add(item.pageUrl)) result += item
            }
        }
        return result
    }
}

/** Clears process/disk caches that may still serve deleted menu topics. */
object DiscoveryCachePurger {
    fun purgeMenuReferences(
        context: Context,
        matches: (String) -> Boolean,
    ) {
        runCatching { DiscoveryHttpCache.clear() }
        runCatching { SerpCache.clearAll() }
        runCatching { GoogleNewsDecodeCache.clear() }
        runCatching {
            context.applicationContext
                .getSharedPreferences("subreddit_match_cache", Context.MODE_PRIVATE)
                .edit()
                .clear()
                .apply()
        }
        runCatching { DiscoveryTelemetry.purgeQueries(matches) }
    }
}
