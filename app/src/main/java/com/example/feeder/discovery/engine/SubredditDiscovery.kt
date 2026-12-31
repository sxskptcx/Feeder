package com.example.feeder.discovery.engine

import com.example.feeder.discovery.DESKTOP_SEARCH_UA
import com.example.feeder.discovery.RedditNsfwPolicy
import com.example.feeder.discovery.SubredditEntry
import com.example.feeder.discovery.httpGetString
import com.example.feeder.discovery.httpGetYahooString
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URLEncoder
import kotlin.math.ln
import kotlin.random.Random

@Serializable
data class SubredditStat(
    val name: String,
    val attempts: Int = 0,
    val videos: Int = 0,
    val postsSeen: Int = 0,
    val yieldEwma: Double = 0.0,
    val emptyStreak: Int = 0,
    val lastFetchedAt: Long = 0L,
    val lastSort: String = "",
)

@Serializable
data class TopicSubredditCacheEntry(
    val topic: String,
    val subreddits: List<String> = emptyList(),
    val updatedAt: Long = 0L,
)

@Serializable
private data class SubredditDiscoveryDoc(
    val stats: List<SubredditStat> = emptyList(),
    val topics: List<TopicSubredditCacheEntry> = emptyList(),
)

/**
 * Persisted topic→subreddit index + actual video yield scoring. Subreddits
 * that yield no playable videos lose rank; video-rich matching subreddits are
 * cached per topic and reused across runs.
 */
class SubredditYieldStore(
    private val store: EngineKeyValueStore,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val maxStats: Int = 1200,
    private val maxTopics: Int = 200,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()

    @Volatile
    private var cachedDoc: SubredditDiscoveryDoc? = null

    @Volatile
    private var statsIndex: Map<String, SubredditStat> = emptyMap()

    private fun read(): SubredditDiscoveryDoc = synchronized(lock) {
        cachedDoc?.let { return it }
        val raw = store.getString(KEY)
        val parsed = if (raw == null) {
            SubredditDiscoveryDoc()
        } else {
            runCatching { json.decodeFromString<SubredditDiscoveryDoc>(raw) }
                .getOrDefault(SubredditDiscoveryDoc())
        }
        cachedDoc = parsed
        statsIndex = parsed.stats.associateBy { it.name }
        parsed
    }

    private fun write(doc: SubredditDiscoveryDoc) = synchronized(lock) {
        val trimmed = doc.copy(
            stats = doc.stats.sortedByDescending { it.lastFetchedAt }.take(maxStats),
            topics = doc.topics.sortedByDescending { it.updatedAt }.take(maxTopics),
        )
        cachedDoc = trimmed
        statsIndex = trimmed.stats.associateBy { it.name }
        store.putString(KEY, json.encodeToString(trimmed))
    }

    /** Test/diagnostic helper: drops the in-memory decode cache. */
    internal fun clearCacheForTest() {
        synchronized(lock) {
            cachedDoc = null
            statsIndex = emptyMap()
        }
    }

    fun stat(name: String): SubredditStat? {
        val key = normalizeSub(name)
        read() // ensure statsIndex is populated for a fresh store
        return statsIndex[key]
    }

    fun statsSnapshot(): Map<String, SubredditStat> =
        read().stats.associateBy { it.name }

    fun knownSubredditsForTopic(topic: String): List<String> {
        val key = normalizeTopic(topic)
        return read().topics.firstOrNull { it.topic == key }?.subreddits.orEmpty()
    }

    /**
     * [produced] = playable video posts accepted from this subreddit fetch,
     * [attemptedPosts] = posts scanned, [sorts] = feed requests attempted.
     */
    fun recordFetch(
        subreddit: String,
        topic: String?,
        sortsAttempted: Int,
        postsSeen: Int,
        produced: Int,
        lastSort: String,
    ) {
        val key = normalizeSub(subreddit)
        if (key.isEmpty()) return
        val now = clockMs()
        val doc = read()
        val old = doc.stats.firstOrNull { it.name == key } ?: SubredditStat(name = key)
        val videoRate = produced.toDouble() / sortsAttempted.coerceAtLeast(1)
        val ewma = if (old.attempts == 0) videoRate.coerceIn(0.0, 20.0) else {
            (old.yieldEwma * 0.55 + videoRate * 0.45).coerceIn(0.0, 20.0)
        }
        val updated = old.copy(
            attempts = old.attempts + sortsAttempted,
            videos = old.videos + produced,
            postsSeen = old.postsSeen + postsSeen,
            yieldEwma = ewma,
            emptyStreak = if (produced > 0) 0 else (old.emptyStreak + 1).coerceAtMost(20),
            lastFetchedAt = now,
            lastSort = lastSort,
        )
        val stats = doc.stats.filterNot { it.name == key }.toMutableList().apply { add(0, updated) }
        var topics = doc.topics
        if (produced > 0 && !topic.isNullOrBlank()) {
            val tk = normalizeTopic(topic)
            val existing = topics.firstOrNull { it.topic == tk }
            val merged = LinkedHashMap<String, String>()
            merged.putIfAbsent(key.lowercase(), key)
            for (s in existing?.subreddits.orEmpty()) merged.putIfAbsent(s.lowercase(), s)
            val entry = TopicSubredditCacheEntry(
                topic = tk,
                subreddits = merged.values.take(24).toList(),
                updatedAt = now,
            )
            topics = topics.filterNot { it.topic == tk }.toMutableList().apply { add(0, entry) }
        }
        write(doc.copy(stats = stats, topics = topics))
    }

    /** Bounded ranking adjustment from real video yield. */
    fun yieldAdjustment(name: String): Double {
        val stat = stat(name) ?: return 0.0
        val rate = stat.yieldEwma
        val positive = (rate / 4.0).coerceIn(0.0, 1.0) * 0.9
        val zeroPenalty = if (stat.emptyStreak > 0) {
            -minOf(0.75, 0.25 * stat.emptyStreak)
        } else 0.0
        return positive + zeroPenalty
    }

    private fun normalizeSub(raw: String) = raw.trim().removePrefix("r/").removePrefix("/r/").trim('/')
    private fun normalizeTopic(raw: String) = raw.trim().lowercase().replace(Regex("\\s+"), " ")

    companion object {
        private const val KEY = "subreddit_discovery_v2"
    }
}

data class SubredditCandidate(
    val name: String,
    val subscribers: Long,
    val over18: Boolean,
    val score: Double,
    val source: String,
)

/**
 * Topic → subreddit discovery. Combines:
 *  - lexical matching over the bundled 138k-row subreddit index (name,
 *    camelCase tokens, full keywords/description text, category),
 *  - persisted per-topic discovered-subreddit cache,
 *  - real video-yield scoring (empty/text-only subs sink),
 *  - live search-engine subreddit mentions from the device.
 */
object SubredditDiscovery {

    private val STOP = setOf(
        "the", "and", "for", "with", "from", "that", "this", "your", "you",
        "are", "was", "were", "how", "why", "what", "best", "top", "video",
        "videos", "subreddit", "subreddits", "reddit", "r", "a", "an", "of",
        "in", "on", "to", "is", "it", "my", "me", "new", "all",
    )
    private val TOKEN = Regex("[\\p{L}\\p{N}]{2,}")
    private val CAMEL = Regex("(?<=[a-z0-9])(?=[A-Z])")

    fun tokens(text: String): List<String> =
        TOKEN.findAll(text.lowercase()).map { it.value }.filter { it !in STOP }.distinct().toList()

    private fun nameTokens(name: String): Set<String> {
        val split = name.replace(CAMEL, " ").replace('_', ' ').lowercase()
        return TOKEN.findAll(split).map { it.value }.toSet()
    }

    private fun compact(text: String): String = text.lowercase().filter { it.isLetterOrDigit() }

    /**
     * Bounded candidate prefilter over the bundled FastSubredditIndex so a
     * topic never scans all 138k rows on-device. Returns at most [maxCandidates]
     * relevant rows (category/name/tag matches), then [rank] scores only them.
     */
    fun prefilter(
        fast: com.example.feeder.discovery.FastSubredditIndex,
        entries: List<SubredditEntry>,
        topic: String,
        maxCandidates: Int = 320,
    ): List<SubredditEntry> {
        val toks = tokens(topic)
        if (toks.isEmpty()) return emptyList()
        val forms = LinkedHashSet<String>()
        forms += topic.trim()
        forms += toks
        forms += toks.joinToString("")
        val idx = fast.candidates(forms.toList(), toks, maxCandidates = maxCandidates)
        val out = ArrayList<SubredditEntry>(idx.size)
        for (i in idx) entries.getOrNull(i)?.let { out += it }
        return out
    }

    /**
     * Fast linear prefilter over parsed entries (no full inverted-index build).
     * Case-insensitive substring scanning is allocation-free and finds name,
     * category and full keywords/description matches for the topic tokens.
     */
    fun prefilterScan(
        entries: List<SubredditEntry>,
        topic: String,
        maxCandidates: Int = 420,
    ): List<SubredditEntry> {
        val toks = tokens(topic)
        if (toks.isEmpty()) return emptyList()
        val cleanTopic = topic.trim()
        val compactTopic = compact(cleanTopic)
        val scored = ArrayList<Pair<SubredditEntry, Double>>(256)
        for (entry in entries) {
            val name = entry.name
            val nameLower = name.lowercase()
            val compactName = compact(name)
            val catLower = entry.category.lowercase()
            val tagsLower = entry.keywords.substringBefore(' ').lowercase()
            var score = 0.0
            if (nameLower == cleanTopic.lowercase() || compactName == compactTopic) {
                score += 8.0
            } else if (compactTopic.isNotEmpty() && compactName.startsWith(compactTopic)) {
                score += 5.5
            } else if (toks.any { nameLower.contains(it) }) {
                score += 4.0
            }
            if (catLower.equals(cleanTopic, ignoreCase = true)) {
                score += 3.2
            } else if (toks.any { catLower.contains(it) }) {
                score += 1.4
            }
            if (toks.any { tagsLower.contains(it) }) score += 1.8
            if (score <= 0.0) continue
            if (entry.subscribers > 0) {
                score += ln(1.0 + entry.subscribers.toDouble()) / ln(10.0) * 0.35
            }
            scored += entry to score
        }
        scored.sortByDescending { it.second }
        return scored.take(maxCandidates).map { it.first }
    }

    /** True when an indexed subreddit is lexically relevant to the topic. */
    fun entryMatchesTopic(entry: SubredditEntry, topic: String): Boolean {
        val toks = tokens(topic)
        if (toks.isEmpty()) return false
        val nameLower = entry.name.lowercase()
        if (toks.any { nameLower.contains(it) }) return true
        val catLower = entry.category.lowercase()
        if (catLower.equals(topic.trim(), ignoreCase = true) || toks.any { catLower.contains(it) }) return true
        val tagsLower = entry.keywords.substringBefore(' ').lowercase()
        return toks.any { tagsLower.contains(it) }
    }

    /** Pure ranking over [entries]; caller passes persisted stats/cache. */
    fun rank(
        entries: List<SubredditEntry>,
        topic: String,
        allowNsfw: Boolean,
        stats: SubredditYieldStore,
        knownFromTopic: List<String> = emptyList(),
        limit: Int = 28,
    ): List<SubredditCandidate> {
        val cleanTopic = topic.trim()
        if (cleanTopic.isEmpty()) return emptyList()
        val topicLower = cleanTopic.lowercase()
        val topicTokens = tokens(cleanTopic)
        if (topicTokens.isEmpty()) return emptyList()
        val topicCompact = compact(cleanTopic)
        val topicPhrase = topicLower.replace(Regex("\\s+"), " ")
        val out = ArrayList<SubredditCandidate>(limit)
        for (entry in entries) {
            if (!allowNsfw && (entry.over18 || RedditNsfwPolicy.isKnownNsfwSubreddit(entry.name))) continue
            val nameLower = entry.name.lowercase()
            val nameComp = compact(entry.name)
            val nameToks = nameTokens(entry.name)
            val categoryLower = entry.category.lowercase()
            val keywordsLower = entry.keywords.lowercase()
            val keywordTokens = TOKEN.findAll(keywordsLower).map { it.value }.toSet()
            var score = 0.0
            var matched = false
            if (nameLower == topicLower || nameComp == topicCompact) {
                score += 4.2; matched = true
            }
            if (nameComp.startsWith(topicCompact) && nameComp != topicCompact) {
                score += 2.6; matched = true
            }
            if (nameToks.any { it == topicLower || it in topicTokens }) {
                score += 1.8; matched = true
            }
            if (nameToks.containsAll(topicTokens)) score += 0.8
            if (keywordsLower.contains(topicPhrase)) {
                score += 1.25; matched = true
            } else if (topicTokens.all { it in keywordTokens }) {
                score += 0.85; matched = true
            } else if (topicTokens.any { it in keywordTokens }) {
                score += 0.45; matched = true
            }
            if (categoryLower == topicLower) {
                score += 0.9; matched = true
            } else if (topicTokens.any { it in categoryLower }) {
                score += 0.3; matched = true
            }
            if (!matched) continue
            if (entry.subscribers > 0) {
                score += (ln(1.0 + entry.subscribers.toDouble()) / ln(10.0)) * 0.09
            }
            score += stats.yieldAdjustment(entry.name)
            if (knownFromTopic.any { it.equals(entry.name, ignoreCase = true) }) {
                score += 0.55
            }
            out += SubredditCandidate(entry.name, entry.subscribers, entry.over18, score, "lexical")
        }
        // Add live/cached names not present in the bundled index (or filtered).
        for (name in knownFromTopic) {
            if (out.any { it.name.equals(name, ignoreCase = true) }) continue
            if (!allowNsfw && RedditNsfwPolicy.isKnownNsfwSubreddit(name)) continue
            val stat = stats.stat(name)
            val fee = if ((stat?.videos ?: 0) > 0) 2.2 else 0.6
            out += SubredditCandidate(name, 0, RedditNsfwPolicy.isKnownNsfwSubreddit(name), fee, "cache")
        }
        return out.sortedWith(
            compareByDescending<SubredditCandidate> { it.score }
                .thenByDescending { it.subscribers }
                .thenBy { it.name.lowercase() },
        ).take(limit)
    }

    private val REDDIT_SUB_URL_RE = Regex("""reddit\.com/r/([A-Za-z0-9_]{2,21})""", RegexOption.IGNORE_CASE)

    /** Extracts subreddit names mentioned by live video search results. */
    fun extractSubredditMentions(html: String, limit: Int = 8): List<String> {
        val out = LinkedHashMap<String, String>()
        for (m in REDDIT_SUB_URL_RE.findAll(html)) {
            val name = m.groupValues[1]
            if (name.lowercase() in setOf("all", "popular", "randnsfw", "public")) continue
            out.putIfAbsent(name.lowercase(), name)
            if (out.size >= limit) break
        }
        return out.values.toList()
    }

    /** Live discovery from search-engine video results: `reddit <topic>`. */
    suspend fun discoverLive(
        topic: String,
        allowNsfw: Boolean,
    ): List<String> = coroutineScope {
        val encoded = URLEncoder.encode("reddit $topic", "UTF-8")
        val yahoo = async {
            runCatching {
                val html = httpGetYahooString(
                    url = "https://video.search.yahoo.com/search/video?p=$encoded",
                    accept = "text/html",
                    connectTimeoutMs = 2500,
                    readTimeoutMs = 4000,
                    userAgent = DESKTOP_SEARCH_UA,
                    allowProxy = true,
                )
                extractSubredditMentions(html)
            }.getOrDefault(emptyList())
        }
        val bing = async {
            runCatching {
                val html = httpGetString(
                    url = "https://www.bing.com/videos/search?q=" +
                        URLEncoder.encode("reddit $topic", "UTF-8") + "&first=1",
                    accept = "text/html",
                    connectTimeoutMs = 2500,
                    readTimeoutMs = 4000,
                    userAgent = DESKTOP_SEARCH_UA,
                )
                extractSubredditMentions(html)
            }.getOrDefault(emptyList())
        }
        val merged = LinkedHashMap<String, String>()
        for (name in yahoo.await() + bing.await()) {
            if (!allowNsfw && RedditNsfwPolicy.isKnownNsfwSubreddit(name)) continue
            merged.putIfAbsent(name.lowercase(), name)
        }
        merged.values.take(8).toList()
    }
}
