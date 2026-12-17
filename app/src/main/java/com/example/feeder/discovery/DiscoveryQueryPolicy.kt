package com.example.feeder.discovery

import com.example.feeder.ai.FacetState
import com.example.feeder.ai.UserImage
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredUserProfile
import kotlin.random.Random

/** One weighted text seed derived from explicit preferences. */
data class TasteSeed(
    val text: String,
    val weight: Double,
)

/**
 * Immutable preference snapshot for one discovery run (Phase 3.0d).
 *
 * Built ONLY from explicit signals: eat events, the menu learned from them and
 * the user image derived from them. Watchtime, completion, scroll depth and
 * play counts are unrepresentable here - there is no field for them.
 *
 * [subreddits], [accounts] and [creators] are real platform identities taken
 * from the evidence card of videos the user actually ate; they are the highest
 * trust hints because the platform itself supplied the name.
 */
data class DiscoveryTaste(
    val seeds: List<TasteSeed> = emptyList(),
    val subreddits: List<String> = emptyList(),
    val accounts: List<String> = emptyList(),
    val creators: List<String> = emptyList(),
) {
    val isEmpty: Boolean
        get() = seeds.isEmpty() && subreddits.isEmpty() &&
            accounts.isEmpty() && creators.isEmpty()

    /** Compact log line; never contains the full titles. */
    fun summary(): String =
        "seeds=${seeds.size} subs=${subreddits.size} accounts=${accounts.size} " +
            "creators=${creators.size}"

    companion object {
        /** Hard cap on weighted text seeds per run. */
        const val MAX_SEEDS = 32

        /** Cap on evidence-derived identities per platform. */
        const val MAX_EVIDENCE_HINTS = 8

        /** How many recent eat titles join the seed pool. */
        const val MAX_EAT_SEEDS = 24

        /** A raw eat title is weaker evidence than a menu topic or facet. */
        const val EAT_SEED_WEIGHT = 0.25

        /** AI-invented exploration queries: strong but bounded. */
        const val AI_QUERY_WEIGHT = 0.9
        const val MAX_AI_QUERIES = 16

        /** A menu item exists because the user kept it; never weight it to zero. */
        const val MENU_WEIGHT_FLOOR = 0.05

        /** Signature seeds are combinations, slightly more specific than facets. */
        const val SIGNATURE_BOOST = 1.2

        val EMPTY = DiscoveryTaste()

        /**
         * Folds the persisted profile into the bounded discovery taste.
         *
         * Suppressed (hidden / "not for me") labels are excluded everywhere,
         * including from eat titles that contain them. Blank, duplicate and
         * hostile rows are dropped by [DiscoveryQueryPolicy.cleanText].
         */
        fun from(
            profile: StoredUserProfile,
            image: UserImage,
            eats: List<StoredEatEvent>,
            aiQueries: List<String> = emptyList(),
        ): DiscoveryTaste {
            val suppressedIds = image.suppressed
                .mapNotNull { it.facetId.trim().takeIf(String::isNotEmpty) }
                .toSet()
            val suppressedLabels = image.suppressed
                .mapNotNull { DiscoveryQueryPolicy.cleanText(it.label)?.lowercase() }
                .toSet()

            fun isSuppressed(text: String): Boolean {
                val normalized = text.lowercase()
                return suppressedLabels.any { label ->
                    normalized == label ||
                        DiscoveryQueryPolicy.containsPhrase(normalized, label)
                }
            }

            val seeds = LinkedHashMap<String, TasteSeed>()
            fun addSeed(raw: String, rawWeight: Double) {
                val text = DiscoveryQueryPolicy.cleanSeed(raw) ?: return
                if (isSuppressed(text)) return
                val weight = if (rawWeight.isFinite()) rawWeight.coerceIn(0.0, 1.0) else 0.0
                if (weight <= 0.0) return
                val key = text.lowercase()
                val existing = seeds[key]
                if (existing == null || weight > existing.weight) {
                    seeds[key] = TasteSeed(text, weight)
                }
            }

            for (item in profile.menuItems) {
                if (item.id in suppressedIds) continue
                val weight = if (item.weight.isFinite()) {
                    item.weight.coerceAtLeast(MENU_WEIGHT_FLOOR)
                } else {
                    MENU_WEIGHT_FLOOR
                }
                addSeed(item.topic, weight)
            }

            val activeFacets = image.facets.filter { facet ->
                facet.state == FacetState.ACTIVE &&
                    facet.id !in suppressedIds &&
                    DiscoveryQueryPolicy.cleanText(facet.label)
                        ?.let { !isSuppressed(it) } == true
            }
            for (facet in activeFacets) addSeed(facet.label, facet.weight)

            val facetsById = image.facets.associateBy { it.id }
            for (signature in image.signatures.sortedByDescending { it.weight }.take(8)) {
                val labels = signature.facets.mapNotNull { id ->
                    facetsById[id]?.takeIf { it.state == FacetState.ACTIVE }?.label
                }
                if (labels.size < 2) continue
                addSeed(
                    labels.joinToString(" "),
                    (signature.weight * SIGNATURE_BOOST).coerceAtMost(1.0),
                )
            }

            for (query in aiQueries.take(MAX_AI_QUERIES)) {
                addSeed(query, AI_QUERY_WEIGHT)
            }

            val orderedEats = eats.sortedByDescending { it.timestamp }
            for (event in orderedEats.take(MAX_EAT_SEEDS)) {
                addSeed(event.title, EAT_SEED_WEIGHT)
            }

            // Platform names are case-insensitive: keep one spelling per
            // identity (the newest eat wins because eats are newest-first).
            val subreddits = LinkedHashMap<String, String>()
            val accounts = LinkedHashMap<String, String>()
            val creators = LinkedHashMap<String, String>()
            for (event in orderedEats) {
                val context = event.evidence?.platformContext?.trim().orEmpty()
                if (context.isEmpty()) continue
                when (event.platform.uppercase()) {
                    "REDDIT" -> DiscoveryQueryPolicy.subredditName(context)?.let {
                        if (subreddits.size < MAX_EVIDENCE_HINTS) subreddits.putIfAbsent(it.lowercase(), it)
                    }

                    "X" -> DiscoveryQueryPolicy.handleName(context)?.let {
                        if (accounts.size < MAX_EVIDENCE_HINTS) accounts.putIfAbsent(it.lowercase(), it)
                    }

                    "TIKTOK" -> DiscoveryQueryPolicy.handleName(context)?.let {
                        if (creators.size < MAX_EVIDENCE_HINTS) creators.putIfAbsent(it.lowercase(), it)
                    }
                }
            }

            return DiscoveryTaste(
                seeds = seeds.values
                    .sortedWith(compareByDescending<TasteSeed> { it.weight }.thenBy { it.text })
                    .take(MAX_SEEDS),
                subreddits = subreddits.values.toList(),
                accounts = accounts.values.toList(),
                creators = creators.values.toList(),
            )
        }
    }
}

/**
 * Phase 3.0d - preference-aware discovery hints with a first-run fallback.
 *
 * When the taste snapshot is empty (fresh install, no eats yet) every function
 * returns the same purely random mix as before, so the first-run feed still
 * shows ALL the possibilities. Once explicit signals exist, roughly two
 * thirds of each platform's hints come from the profile and at least one slot
 * per platform stays exploratory - the epsilon principle of the README, so the
 * feed can never converge into a filter bubble.
 *
 * Pure JVM: no Android APIs, no network, no watchtime. The local LLM (3.1) can
 * later replace [youtubeQueries] and friends behind the same contract.
 */
object DiscoveryQueryPolicy {

    /** Every hint is bounded to this before it reaches a URL. */
    const val MAX_HINT_CHARS = 80

    /** One preference slot is reserved for exploration out of this many. */
    const val EXPLORATION_DIVISOR = 3

    private val TOKEN_SPLIT = Regex("[^\\p{L}\\p{N}]+")
    private val WHITESPACE = Regex("\\s+")

    private val STOP_WORDS = setOf(
        "the", "and", "for", "with", "from", "about", "into", "your", "this",
        "that", "how", "what", "why", "of", "to", "in", "on", "an", "a", "my",
        "you", "is", "it", "best", "full", "new", "old", "video", "videos",
        "clip", "clips", "short", "shorts", "part", "official",
    )

    // ------------------------------------------------------------------
    // Platform entry points
    // ------------------------------------------------------------------

    /** YouTube search queries: topic text is already a valid free-text query. */
    fun youtubeQueries(
        taste: DiscoveryTaste,
        count: Int = 3,
        random: Random = Random.Default,
    ): List<String> = compose(
        seeds = taste.seeds,
        generated = DiscoverySources.randomYouTubeQueries(count, random),
        curated = DiscoverySources.YOUTUBE_QUERIES.shuffled(random).take(1),
        count = count,
        random = random,
    )

    /** Reddit communities: eaten subreddit first, then a curated name match. */
    fun redditCommunities(
        taste: DiscoveryTaste,
        count: Int = 4,
        random: Random = Random.Default,
    ): List<String> = compose(
        seeds = platformSeeds(
            taste.seeds,
            taste.subreddits,
            DiscoverySources.REDDIT_SUBREDDITS,
            random,
        ),
        generated = DiscoverySources.randomRedditSubreddits(count, random),
        curated = DiscoverySources.REDDIT_SUBREDDITS.shuffled(random).take(2),
        count = count,
        random = random,
    )

    /** X accounts: eaten handle first, then a curated account match. */
    fun xAccounts(
        taste: DiscoveryTaste,
        count: Int = 3,
        random: Random = Random.Default,
    ): List<String> = compose(
        seeds = platformSeeds(
            taste.seeds,
            taste.accounts,
            DiscoverySources.X_ACCOUNTS,
            random,
        ),
        generated = DiscoverySources.randomXAccounts(count, random),
        curated = DiscoverySources.X_ACCOUNTS.shuffled(random).take(2),
        count = count,
        random = random,
    )

    /** Instagram search tags: the topic phrase is usable as search text. */
    fun instagramTags(
        taste: DiscoveryTaste,
        count: Int = 2,
        random: Random = Random.Default,
    ): List<String> = compose(
        seeds = taste.seeds,
        generated = DiscoverySources.randomInstagramTags(count, random),
        curated = DiscoverySources.INSTAGRAM_TAGS.shuffled(random).take(1),
        count = count,
        random = random,
    )

    /** TikTok creators: eaten creator first, then a curated creator match. */
    fun tiktokCreators(
        taste: DiscoveryTaste,
        count: Int = 2,
        random: Random = Random.Default,
    ): List<String> = compose(
        seeds = platformSeeds(
            taste.seeds,
            taste.creators,
            DiscoverySources.TIKTOK_USERS,
            random,
        ),
        generated = DiscoverySources.randomTikTokUsers(count, random),
        curated = DiscoverySources.TIKTOK_USERS.shuffled(random).take(1),
        count = count,
        random = random,
    )

    // ------------------------------------------------------------------
    // Shared composition
    // ------------------------------------------------------------------

    /**
     * Fills [count] distinct hints: preference-weighted seeds first, an
     * exploration floor from the generated + curated pools, then a top-up from
     * the union (so an empty taste is exactly the old random behaviour and a
     * short seed list still returns a full batch).
     */
    private fun compose(
        seeds: List<TasteSeed>,
        generated: List<String>,
        curated: List<String>,
        count: Int,
        random: Random,
    ): List<String> {
        if (count <= 0) return emptyList()
        val exploration = if (count <= 1) 0 else maxOf(1, count / EXPLORATION_DIVISOR)
        val preferenceSlots = count - exploration

        val out = LinkedHashSet<String>()
        fun add(raw: String?) {
            val cleaned = cleanHint(raw) ?: return
            if (out.none { it.equals(cleaned, ignoreCase = true) }) out += cleaned
        }

        for (hint in weightedPick(seeds, preferenceSlots, random)) add(hint)

        val generatedShuffled = generated.shuffled(random)
        val curatedShuffled = curated.shuffled(random)
        val explore = ArrayList<String>()
        if (exploration >= 2) {
            generatedShuffled.firstOrNull()?.let(explore::add)
            curatedShuffled.firstOrNull()?.let(explore::add)
        } else if (exploration == 1) {
            if (random.nextBoolean()) generatedShuffled.firstOrNull()?.let(explore::add)
            else curatedShuffled.firstOrNull()?.let(explore::add)
        }
        for (hint in generatedShuffled + curatedShuffled) {
            if (explore.size >= exploration) break
            if (explore.none { it.equals(hint, ignoreCase = true) }) explore += hint
        }
        for (hint in explore) add(hint)

        for (hint in generatedShuffled + curatedShuffled) {
            if (out.size >= count) break
            add(hint)
        }
        return out.toList().take(count)
    }

    /** Weighted draw without replacement; hostile weights are ignored. */
    private fun weightedPick(seeds: List<TasteSeed>, count: Int, random: Random): List<String> {
        if (count <= 0) return emptyList()
        val pool = seeds
            .filter { it.text.isNotBlank() && it.weight.isFinite() && it.weight > 0.0 }
            .distinctBy { it.text.lowercase() }
            .toMutableList()
        val out = ArrayList<String>(minOf(count, pool.size))
        repeat(count) {
            if (pool.isEmpty()) return@repeat
            var total = 0.0
            for (seed in pool) total += seed.weight
            if (total <= 0.0) return@repeat
            var draw = random.nextDouble(total)
            var index = pool.lastIndex
            for (i in pool.indices) {
                draw -= pool[i].weight
                if (draw <= 0.0) {
                    index = i
                    break
                }
            }
            out += pool.removeAt(index).text
        }
        return out
    }

    /** Evidence identities first, then curated names matched from the seeds. */
    private fun platformSeeds(
        seeds: List<TasteSeed>,
        evidence: List<String>,
        curatedPool: List<String>,
        random: Random,
    ): List<TasteSeed> {
        val out = LinkedHashMap<String, TasteSeed>()
        for (name in evidence) {
            val cleaned = cleanHint(name) ?: continue
            out.putIfAbsent(cleaned.lowercase(), TasteSeed(cleaned, 1.0))
        }
        for (seed in seeds) {
            for (match in matchCurated(seed.text, curatedPool, random)) {
                val key = match.lowercase()
                val weight = (seed.weight * 0.8).coerceIn(0.05, 1.0)
                val existing = out[key]
                if (existing == null || weight > existing.weight) {
                    out[key] = TasteSeed(match, weight)
                }
            }
        }
        return out.values.toList()
    }

    /** Best-scoring curated names for one seed; at most two per seed. */
    private fun matchCurated(text: String, pool: List<String>, random: Random): List<String> {
        val tokens = tokenize(text)
        if (tokens.isEmpty()) return emptyList()
        var bestScore = 0
        var best = emptyList<String>()
        for (candidate in pool) {
            val normalized = normalizeName(candidate)
            if (normalized.isEmpty()) continue
            var score = 0
            for (token in tokens) {
                if (normalized == token) score += 3
                else if (normalized.contains(token)) score += 1
            }
            if (score <= 0) continue
            if (score > bestScore) {
                bestScore = score
                best = listOf(candidate)
            } else if (score == bestScore) {
                best = best + candidate
            }
        }
        if (bestScore <= 0) return emptyList()
        return best.distinct().shuffled(random).take(2)
    }

    // ------------------------------------------------------------------
    // Text hygiene (also used by DiscoveryTaste.from)
    // ------------------------------------------------------------------

    /** Collapses whitespace, removes control characters and bounds length. */
    fun cleanText(raw: String, maxChars: Int = MAX_HINT_CHARS): String? {
        if (raw.isEmpty()) return null
        val builder = StringBuilder(minOf(raw.length, maxChars * 2))
        var lastWasSpace = false
        for (ch in raw) {
            if (ch.isWhitespace() || Character.isISOControl(ch)) {
                if (!lastWasSpace) {
                    builder.append(' ')
                    lastWasSpace = true
                }
            } else {
                builder.append(ch)
                lastWasSpace = false
            }
        }
        val cleaned = safeTake(builder.toString().trim(), maxChars).trim()
        return cleaned.ifEmpty { null }
    }

    /** [cleanText] plus leading r/ @ # noise removal; used for seed text. */
    fun cleanSeed(raw: String): String? {
        var text = cleanText(raw) ?: return null
        while (true) {
            text = when {
                text.startsWith("r/", ignoreCase = true) -> text.substring(2)
                text.startsWith("@") || text.startsWith("#") -> text.substring(1)
                else -> return text.trim().ifEmpty { null }
            }.trim()
        }
    }

    /** Normalizes a Reddit evidence context ("r/rainworld") to a subreddit. */
    fun subredditName(raw: String): String? {
        var text = raw.trim()
        if (text.startsWith("/")) text = text.substring(1)
        if (text.startsWith("r/", ignoreCase = true)) text = text.substring(2)
        text = text.trim().removeSuffix("/")
        if (text.isEmpty() || text.length > 32) return null
        if (!text.all { it.isLetterOrDigit() || it == '_' }) return null
        return text
    }

    /** Normalizes an "@handle" evidence context to the bare handle. */
    fun handleName(raw: String): String? {
        var text = raw.trim()
        while (text.startsWith("@")) text = text.substring(1)
        text = text.trim()
        if (text.isEmpty() || text.length > 30) return null
        if (!text.all { it.isLetterOrDigit() || it == '_' || it == '.' || it == '-' }) return null
        return text
    }

    /** Whole-word/phrase containment on already-lowercased text. */
    fun containsPhrase(text: String, phrase: String): Boolean {
        if (phrase.isEmpty()) return false
        var index = text.indexOf(phrase)
        while (index >= 0) {
            val beforeOk = index == 0 || !text[index - 1].isLetterOrDigit()
            val end = index + phrase.length
            val afterOk = end == text.length || !text[end].isLetterOrDigit()
            if (beforeOk && afterOk) return true
            index = text.indexOf(phrase, index + 1)
        }
        return false
    }

    private fun cleanHint(raw: String?): String? {
        if (raw == null) return null
        val cleaned = cleanText(raw) ?: return null
        return cleaned
            .replace(WHITESPACE, " ")
            .trim()
            .ifEmpty { null }
    }

    private fun tokenize(text: String): List<String> =
        text.lowercase()
            .split(TOKEN_SPLIT)
            .filter { it.length >= 3 && it !in STOP_WORDS }
            .distinct()

    private fun normalizeName(raw: String): String =
        raw.lowercase().filter { it.isLetterOrDigit() }

    private fun safeTake(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        var end = maxChars
        if (Character.isHighSurrogate(text[end - 1])) end -= 1
        return text.substring(0, end)
    }
}
