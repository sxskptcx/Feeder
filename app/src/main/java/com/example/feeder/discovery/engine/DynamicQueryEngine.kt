package com.example.feeder.discovery.engine

import com.example.feeder.discovery.TopicSuffixPolicy
import com.example.feeder.storage.FeedItem
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.random.Random

/** Classification used to decide whether static English facet words are safe to append. */
enum class TopicClass {
    /** Verified English common word/phrase (dictionary lookup succeeded). */
    COMMON,
    /** Proper noun, creator/name, foreign term or unknown single token. */
    PROPER,
    /** Non-Latin / otherwise unclassifiable text. */
    UNKNOWN,
}

object TopicClassifier {

    private val WHITESPACE = Regex("\\s+")

    /** Purely local structural classification (no network). */
    fun heuristic(topic: String): TopicClass {
        val clean = topic.trim()
        if (clean.isEmpty()) return TopicClass.UNKNOWN
        if (clean.any { it.code > 127 }) return TopicClass.PROPER
        if (clean.length > 1 && clean.drop(1).any { it.isUpperCase() }) return TopicClass.PROPER
        if (clean.length > 1 && clean.all { it.isUpperCase() || !it.isLetter() }) return TopicClass.PROPER
        if (clean.split(WHITESPACE).size > 1) {
            // Multi-word lowercase English phrase: conservative common only if
            // every token is lowercase ASCII letters.
            return if (clean.split(WHITESPACE).all { it.all { c -> c.isLetter() && c.isLowerCase() } }) {
                TopicClass.COMMON
            } else {
                TopicClass.PROPER
            }
        }
        // A capitalized single token like "Slovakia" or a mixed-case creator
        // name like "FiFqo" is never given blind English facet words.
        if (clean.first().isUpperCase()) return TopicClass.PROPER
        if (clean.any { it.isDigit() }) return TopicClass.PROPER
        // Single lowercase token: unknown until dictionary lookup says common.
        return TopicClass.UNKNOWN
    }

    /**
     * Full classification. [dictionaryCommon] is true (dictionary returned a
     * definition), false (dictionary explicitly had no entry), or null (probe
     * unavailable). Unknown lowercase tokens without a positive dictionary
     * result are treated as proper/unknown so English words are never stapled
     * onto an unfamiliar creator name like "fifqo".
     */
    fun classify(topic: String, dictionaryCommon: Boolean? = null): TopicClass {
        val base = heuristic(topic)
        if (base == TopicClass.PROPER || base == TopicClass.UNKNOWN) {
            return if (dictionaryCommon == true &&
                topic.length >= 2 &&
                topic.none { it.code > 127 } &&
                topic.trim().split(WHITESPACE).size == 1
            ) TopicClass.COMMON else base.ifUnknownThenProper()
        }
        if (base == TopicClass.COMMON) {
            // Multi-word lowercase phrase stays common unless probe says no.
            return if (dictionaryCommon == false) TopicClass.PROPER else TopicClass.COMMON
        }
        return base
    }

    private fun TopicClass.ifUnknownThenProper(): TopicClass =
        if (this == TopicClass.UNKNOWN) TopicClass.PROPER else this
}

data class QueryCandidate(
    val text: String,
    val origin: String,
    val source: String,
)

/**
 * Layered dynamic query creation for one menu topic on one platform:
 *  1. exact topic (always first),
 *  2. live autocomplete/suggestion phrases (Google + YouTube suggest),
 *  3. persisted co-occurrence terms mined from fetched titles/descriptions/hashtags,
 *  4. semantic multi-facet intent words ONLY for classified common English topics.
 *
 * Proper nouns / foreign names (FiFqo, Slovakia, …) never get blind English
 * facet suffixes; they expand through real suggested searches and mined
 * co-occurring terms instead. No gibberish/gibberish regex ever drops a valid
 * user item: any Unicode menu topic is accepted.
 */
object DynamicQueryEngine {

    const val MAX_QUERY_CHARS = 90
    private val WHITESPACE = Regex("\\s+")

    private val SHORT_FORM_FACETS = listOf(
        "clips", "shorts", "moments", "highlights", "edit", "compilation",
        "behind the scenes", "bloopers", "trend", "viral",
    )
    private val LONG_FORM_FACETS = listOf(
        "documentary", "explained", "tutorial", "guide", "review", "vlog",
        "compilation", "history", "facts", "deep dive", "4k", "shorts",
    )
    private val X_FACETS = listOf(
        "video", "clip", "highlights", "explained", "news", "thread", "moment",
    )
    private val GENERIC_FACETS = listOf(
        "clips", "highlights", "tutorial", "explained", "review", "compilation",
        "documentary", "moments", "shorts", "facts", "vlog", "behind the scenes",
    )

    fun normalizeTopic(raw: String): String =
        raw.trim().replace(WHITESPACE, " ").take(MAX_QUERY_CHARS)

    fun isAcceptableMenuTopic(raw: String): Boolean {
        val t = normalizeTopic(raw)
        if (t.length < 2) return false
        if (t.any { it.isISOControl() }) return false
        if (t.any { it in "{}[]<>\\|\"" } || t.contains("://")) return false
        return t.any { it.isLetterOrDigit() }
    }

    fun facetsFor(platform: String, topicClass: TopicClass): List<String> {
        if (topicClass != TopicClass.COMMON) return emptyList()
        return when (platform.uppercase()) {
            "TIKTOK", "INSTAGRAM" -> SHORT_FORM_FACETS
            "X" -> X_FACETS
            "YOUTUBE" -> LONG_FORM_FACETS
            "REDDIT" -> emptyList() // Reddit fetches subreddits, never post-search text
            else -> GENERIC_FACETS
        }
    }

    /** Builds the full ordered candidate list for one topic/platform. */
    fun candidates(
        topic: String,
        platform: String,
        topicClass: TopicClass,
        suggestions: List<String> = emptyList(),
        memoryTerms: List<String> = emptyList(),
        formatMix: Double = 0.5,
    ): List<QueryCandidate> {
        val cleanTopic = normalizeTopic(topic)
        if (!isAcceptableMenuTopic(cleanTopic)) return emptyList()
        val platformUpper = platform.uppercase()
        val out = LinkedHashMap<String, QueryCandidate>()
        fun add(text: String, origin: String, source: String) {
            val clean = normalizeTopic(text)
            if (clean.length < 2 || clean.length > MAX_QUERY_CHARS) return
            if (!isAcceptableMenuTopic(clean)) return
            val key = clean.lowercase()
            if (!out.containsKey(key)) out[key] = QueryCandidate(clean, origin, source)
        }
        fun addFormatted(suffix: String, origin: String, source: String) {
            val s = normalizeTopic(suffix)
            if (s.isEmpty()) return
            val combined = if (cleanTopic.lowercase().contains(s.lowercase())) cleanTopic else "$cleanTopic $s"
            add(combined, origin, source)
        }

        // 1. Exact topic always available and first.
        add(cleanTopic, "exact", "exact")

        // 2. Live suggestions (already relevance-filtered by the suggest client).
        for (s in suggestions) add(s, "suggest", "suggest")

        // 3. Mined co-occurrence memory.
        for (term in memoryTerms) addFormatted(term, "memory", "memory")

        // 4. Facets only for verified common English topics.
        val facets = facetsFor(platformUpper, topicClass)
        if (facets.isNotEmpty()) {
            val format = if (formatMix.isFinite()) formatMix.coerceIn(0.0, 1.0) else 0.5
            val ordered = when {
                platformUpper in setOf("TIKTOK", "INSTAGRAM", "X") -> facets
                format >= 0.65 -> facets
                format <= 0.35 -> facets.reversed()
                else -> facets
            }
            for (f in ordered) addFormatted(f, "facet", "facet")
        }
        return out.values.toList()
    }

    private val STOP_WORDS = setOf(
        "the", "and", "for", "with", "from", "that", "this", "your", "you",
        "are", "was", "were", "how", "why", "what", "best", "top", "video",
        "videos", "shorts", "short", "clip", "clips", "official", "new",
        "watch", "full", "part", "episode", "live", "vs", "feat", "ft",
        "subscribe", "like", "comment", "share", "more", "about", "its",
        "his", "her", "their", "our", "not", "but", "all", "can", "will",
        "just", "one", "two", "get", "got", "make", "made", "out", "off",
    )

    private val TOKEN_RE = Regex("[\\p{L}\\p{N}_]{3,24}")
    private val HASHTAG_RE = Regex("#([\\p{L}\\p{N}_]{3,24})")

    /** Extracts co-occurring terms/hashtags from fetched metadata. */
    fun mineTerms(topic: String, items: List<FeedItem>, limit: Int = 12): List<String> {
        if (items.isEmpty()) return emptyList()
        val topicTokens = TOKEN_RE.findAll(topic.lowercase()).map { it.value }.toSet()
        val scores = LinkedHashMap<String, Int>()
        fun bump(raw: String, weight: Int) {
            val t = raw.lowercase().trim('_')
            if (t.length !in 3..24) return
            if (t in topicTokens || t in STOP_WORDS) return
            if (t.all { it.isDigit() }) return
            if (t in FACET_WORDS) return
            if (topic.lowercase().contains(t) && t.length >= 3) return
            scores[t] = (scores[t] ?: 0) + weight
        }
        for (item in items) {
            val text = listOf(item.title, item.description).joinToString(" ")
            for (m in HASHTAG_RE.findAll(text)) bump(m.groupValues[1], 3)
            for (m in TOKEN_RE.findAll(text)) bump(m.value, 1)
            // Creator names are useful co-occurrence signals too (e.g. collab).
            val creator = item.creator.removePrefix("@").removePrefix("u/")
            if (creator.isNotBlank() && !creator.contains(' ')) bump(creator, 2)
        }
        return scores.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(limit)
            .map { it.key }
    }

    private val FACET_WORDS: Set<String> = (
        SHORT_FORM_FACETS + LONG_FORM_FACETS + X_FACETS + GENERIC_FACETS
        ).flatMap { it.split(' ') }.toSet() + setOf("tiktok", "youtube", "instagram", "reddit")

    /** Deterministic ordering for one selection pass. */
    fun orderCandidates(
        candidates: List<QueryCandidate>,
        random: Random,
        keepExactFirst: Boolean = true,
    ): List<QueryCandidate> {
        if (candidates.isEmpty()) return emptyList()
        val exact = candidates.filter { it.origin == "exact" }
        val rest = candidates.filterNot { it.origin == "exact" }
        val grouped = rest.groupBy { it.origin }
        val origins = grouped.keys.shuffled(random)
        val queues = origins.map { grouped.getValue(it).shuffled(random).toMutableList() }
        val merged = ArrayList<QueryCandidate>(candidates.size)
        while (queues.any { it.isNotEmpty() }) {
            for (q in queues) if (q.isNotEmpty()) merged += q.removeAt(0)
        }
        return if (keepExactFirst) exact + merged else (exact + merged).shuffled(random)
    }
}

/** Simple persistence contract so pure tests can use an in-memory backend. */
interface EngineKeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
}

class InMemoryEngineKeyValueStore : EngineKeyValueStore {
    private val map = HashMap<String, String>()
    override fun getString(key: String): String? = map[key]
    override fun putString(key: String, value: String) { map[key] = value }
}

class SharedPrefsEngineKeyValueStore(
    private val prefs: android.content.SharedPreferences,
) : EngineKeyValueStore {
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }
}

@Serializable
data class TopicMemoryEntry(
    val topic: String,
    val suggestions: List<String> = emptyList(),
    val terms: List<String> = emptyList(),
    val commonWord: Boolean? = null,
    val suggestedAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val hits: Int = 0,
    /** Cache schema version for suggestions; older cached drift is refreshed once. */
    val suggestVersion: Int = 0,
    /** Last dictionary probe attempt time (also caches offline/timeout failures). */
    val probeAtMs: Long = 0L,
)

@Serializable
private data class TopicMemoryDocument(
    val entries: List<TopicMemoryEntry> = emptyList(),
)

/**
 * Bounded persisted topic memory: live suggestions, dictionary classification
 * cache and co-occurrence terms. Never stores unbounded crawls.
 */
class TopicMemoryStore(
    private val store: EngineKeyValueStore,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val maxTopics: Int = 250,
    private val maxSuggestions: Int = 40,
    private val maxTerms: Int = 60,
    private val suggestTtlMs: Long = 6L * 60L * 60L * 1000L,
    private val dictionaryProbeTtlMs: Long = 60L * 60L * 1000L,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()

    private fun key(topic: String): String =
        topic.trim().lowercase().replace(Regex("\\s+"), " ")

    private fun read(): MutableList<TopicMemoryEntry> = synchronized(lock) {
        val raw = store.getString(KEY) ?: return mutableListOf()
        runCatching {
            json.decodeFromString<TopicMemoryDocument>(raw).entries.toMutableList()
        }.getOrDefault(mutableListOf())
    }

    private fun write(entries: List<TopicMemoryEntry>) = synchronized(lock) {
        val trimmed = entries.sortedByDescending { it.updatedAtMs }.take(maxTopics)
        store.putString(KEY, json.encodeToString(TopicMemoryDocument(trimmed)))
    }

    fun snapshot(topic: String): TopicMemoryEntry = synchronized(lock) {
        read().firstOrNull { it.topic == key(topic) }
            ?: TopicMemoryEntry(topic = key(topic))
    }

    fun needsSuggestions(topic: String): Boolean = synchronized(lock) {
        val entry = snapshot(topic)
        if (entry.suggestVersion < SUGGEST_CACHE_VERSION) return true
        if (entry.suggestedAtMs <= 0L) return true
        // Failed/offline suggestion fetches are cached too (empty list +
        // timestamp) so they do not hammer the network on every run.
        clockMs() - entry.suggestedAtMs > suggestTtlMs
    }

    /** True when a dictionary probe should be attempted (never-probed or stale). */
    fun needsDictionaryProbe(topic: String): Boolean = synchronized(lock) {
        val entry = snapshot(topic)
        if (entry.commonWord != null) return false
        val at = entry.probeAtMs
        if (at <= 0L) true else clockMs() - at > dictionaryProbeTtlMs
    }

    fun recordSuggestions(topic: String, suggestions: List<String>) = synchronized(lock) {
        val k = key(topic)
        if (k.isEmpty()) return@synchronized
        val now = clockMs()
        val entries = read()
        val existing = entries.firstOrNull { it.topic == k }
        val merged = LinkedHashMap<String, String>()
        val previous = if ((existing?.suggestVersion ?: 0) >= SUGGEST_CACHE_VERSION) {
            existing?.suggestions.orEmpty()
        } else {
            // Old cached suggestions may contain drift from the loose
            // anywhere-substring filter; replace them on first refresh.
            emptyList()
        }
        for (s in previous + suggestions) {
            val clean = s.trim().take(DynamicQueryEngine.MAX_QUERY_CHARS)
            if (clean.length >= 2) merged.putIfAbsent(clean.lowercase(), clean)
        }
        val updated = (existing ?: TopicMemoryEntry(topic = k)).copy(
            suggestions = merged.values.take(maxSuggestions),
            suggestedAtMs = now,
            updatedAtMs = now,
            suggestVersion = SUGGEST_CACHE_VERSION,
        )
        entries.removeAll { it.topic == k }
        entries.add(0, updated)
        write(entries)
    }

    /** Records a dictionary classification attempt; null failures are cached too. */
    fun recordDictionaryProbe(topic: String, common: Boolean?) = synchronized(lock) {
        val k = key(topic)
        if (k.isEmpty()) return@synchronized
        val now = clockMs()
        val entries = read()
        val existing = entries.firstOrNull { it.topic == k }
        val updated = (existing ?: TopicMemoryEntry(topic = k)).copy(
            commonWord = common ?: existing?.commonWord,
            probeAtMs = now,
            updatedAtMs = now,
        )
        entries.removeAll { it.topic == k }
        entries.add(0, updated)
        write(entries)
    }

    fun setCommonWord(topic: String, common: Boolean?) = synchronized(lock) {
        val k = key(topic)
        if (k.isEmpty() || common == null) return@synchronized
        val now = clockMs()
        val entries = read()
        val existing = entries.firstOrNull { it.topic == k }
        val updated = (existing ?: TopicMemoryEntry(topic = k)).copy(
            commonWord = common,
            probeAtMs = now,
            updatedAtMs = now,
        )
        entries.removeAll { it.topic == k }
        entries.add(0, updated)
        write(entries)
    }

    fun rememberItems(topic: String, items: List<FeedItem>) = synchronized(lock) {
        val k = key(topic)
        if (k.isEmpty() || items.isEmpty()) return@synchronized
        val mined = DynamicQueryEngine.mineTerms(topic, items)
        if (mined.isEmpty()) return@synchronized
        val now = clockMs()
        val entries = read()
        val existing = entries.firstOrNull { it.topic == k }
        val terms = LinkedHashMap<String, String>()
        // Newly mined terms first, then previous terms (bounded).
        for (t in mined + existing?.terms.orEmpty()) {
            val clean = t.trim().lowercase()
            if (clean.length in 3..24) terms.putIfAbsent(clean, clean)
        }
        val updated = (existing ?: TopicMemoryEntry(topic = k)).copy(
            terms = terms.values.take(maxTerms).toList(),
            updatedAtMs = now,
            hits = (existing?.hits ?: 0) + items.size,
        )
        entries.removeAll { it.topic == k }
        entries.add(0, updated)
        write(entries)
    }

    companion object {
        private const val KEY = "topic_memory_v2"
        const val SUGGEST_CACHE_VERSION = 2
    }
}

@Serializable
private data class QueryRotationDocument(
    val lastUsed: Map<String, Long> = emptyMap(),
)

/** Persists least-recently-used query rotation per platform/topic/query. */
class QueryRotationStore(
    private val store: EngineKeyValueStore,
    private val maxEntries: Int = 4000,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private var cache: MutableMap<String, Long>? = null

    private fun load(): MutableMap<String, Long> = synchronized(lock) {
        cache?.let { return it }
        val raw = store.getString(KEY)
        val decoded = raw?.let {
            runCatching { json.decodeFromString<QueryRotationDocument>(it).lastUsed }.getOrNull()
        } ?: emptyMap()
        val map = LinkedHashMap<String, Long>(decoded)
        cache = map
        map
    }

    private fun persist(map: Map<String, Long>) = synchronized(lock) {
        val trimmed = if (map.size <= maxEntries) map else {
            map.entries.sortedByDescending { it.value }.take(maxEntries)
                .associateTo(LinkedHashMap()) { it.key to it.value }
        }
        cache = LinkedHashMap(trimmed)
        store.putString(KEY, json.encodeToString(QueryRotationDocument(trimmed)))
    }

    fun lastUsed(key: String): Long = synchronized(lock) {
        load()[key] ?: 0L
    }

    fun snapshot(): Map<String, Long> = synchronized(lock) {
        load().toMap()
    }

    fun markUsed(keys: Collection<String>, nowMs: Long) {
        if (keys.isEmpty()) return
        synchronized(lock) {
            val map = load()
            for (key in keys) map[key] = nowMs
            persist(map)
        }
    }

    companion object {
        private const val KEY = "query_rotation_v2"
        fun key(platform: String, menuItemId: String, query: String): String {
            val q = query.trim().lowercase().replace(Regex("\\s+"), " ")
            return "${platform.uppercase()}|$menuItemId|$q"
        }
    }
}
