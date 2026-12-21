package com.example.feeder.discovery

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.example.feeder.storage.EmbeddingTable
import kotlinx.coroutines.CancellationException

/**
 * One bundled popular-subreddit row. The asset is generated at dev time from
 * the public Arctic Shift `/api/subreddits/search` index — never scraped from
 * www.reddit.com on the phone.
 */
data class SubredditEntry(
    val name: String,
    val category: String = "",
    val keywords: String = "",
) {
    val label: String get() = "$name $category $keywords".trim()
}

/** Bundled subreddit index loaded from `assets/subreddits.tsv`. */
object SubredditIndex {
    private const val ASSET = "subreddits.tsv"
    private const val TAG = "SubredditIndex"
    const val VERSION = "2026-12-21-v2"

    @Volatile
    private var cached: List<SubredditEntry> = emptyList()

    @Volatile
    private var loaded: Boolean = false

    fun parse(tsv: String): List<SubredditEntry> {
        val out = ArrayList<SubredditEntry>()
        val seen = HashSet<String>()
        for (rawLine in tsv.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val parts = line.split('\t')
            if (parts.size < 2) continue
            val name = parts.getOrNull(0)?.trim().orEmpty()
            if (name.isEmpty() || !seen.add(name.lowercase())) continue
            out += SubredditEntry(
                name = name,
                category = parts.getOrNull(1)?.trim().orEmpty(),
                keywords = parts.getOrNull(2)?.trim().orEmpty(),
            )
        }
        return out
    }

    fun init(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            cached = try {
                val text = context.applicationContext.assets.open(ASSET)
                    .bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
                parse(text)
            } catch (error: Exception) {
                Log.w(TAG, "Bundled subreddit index unavailable", error)
                emptyList()
            }
            loaded = true
            Log.i(TAG, "Loaded ${cached.size} bundled subreddits (version=$VERSION)")
        }
    }

    fun entries(): List<SubredditEntry> = cached

    fun isLoaded(): Boolean = loaded

    fun cacheVersion(): String = "$VERSION:${cached.size}"

    /** Test hook: replace the in-memory index deterministically. */
    fun replaceForTest(entries: List<SubredditEntry>) {
        synchronized(this) {
            cached = entries
            loaded = true
        }
    }
}

/** One matched subreddit with its combined lexical/semantic score. */
data class SubredditMatch(
    val entry: SubredditEntry,
    val score: Double,
    val semantic: Boolean = false,
)

/** Target menu item passed to the matcher. */
data class SubredditMenuTarget(
    val itemText: String,
    val subcategory: String = "",
    val category: String = "",
) {
    val cacheKey: String get() = "${itemText.trim().lowercase()}|${subcategory.trim().lowercase()}|${category.trim().lowercase()}"
}

data class SubredditMatchGroup(
    val target: SubredditMenuTarget,
    val matches: List<SubredditMatch>,
)

/**
 * Menu -> bundled subreddit matcher.
 *
 * Primary path is deterministic and works with AI/embeddings off: exact or
 * normalized subreddit-name matches, alias overlap and token overlap against
 * the bundled name/category/keywords. When the MiniLM embedder is ready, the
 * top lexical shortlist is re-ranked by cosine similarity (strict threshold).
 * Anything below threshold is skipped instead of pulling off-topic spam.
 */
object SubredditMatcher {
    private const val TAG = "SubredditMatcher"
    const val MAX_PER_ITEM: Int = 4
    const val DEFAULT_PER_ITEM: Int = 3
    const val MIN_LEXICAL_SCORE: Double = 0.45
    const val EMBEDDING_THRESHOLD: Double = 0.52

    private val NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")
    private val WHITESPACE = Regex("\\s+")

    private val STOP_WORDS = setOf(
        "the", "a", "an", "of", "for", "and", "or", "in", "on", "to", "at",
        "my", "your", "our", "with", "about", "best", "video", "videos",
        "clip", "clips", "short", "shorts", "compilation", "compilations",
        "highlight", "highlights", "moment", "moments", "guide", "tutorial",
        "review", "history", "gameplay", "documentary", "documentaries",
        "full", "live", "new", "top", "vs",
    )

    private val ALIASES: Map<String, List<String>> = mapOf(
        "f1" to listOf("formula1", "formula 1"),
        "formula 1" to listOf("formula1", "f1"),
        "formula1" to listOf("f1"),
        "big bang theory" to listOf("bigbangtheory"),
        "the big bang theory" to listOf("bigbangtheory"),
        "csgo" to listOf("counterstrike", "globaloffensive"),
        "counter strike" to listOf("counterstrike", "globaloffensive"),
        "counter-strike" to listOf("counterstrike", "globaloffensive"),
        "league of legends" to listOf("leagueoflegends"),
        "lol" to listOf("leagueoflegends"),
        "counter strike global offensive" to listOf("globaloffensive"),
        "pc building" to listOf("buildapc", "pcmasterrace"),
        "pc build" to listOf("buildapc", "pcmasterrace"),
        "the office" to listOf("dundermifflin", "theoffice"),
        "star wars" to listOf("starwars"),
        "star trek" to listOf("startrek"),
        "big bang" to listOf("bigbangtheory"),
        "dr who" to listOf("doctorwho"),
        "doctor who" to listOf("doctorwho"),
        "warhammer 40k" to listOf("warhammer40k"),
        "40k" to listOf("warhammer40k"),
        "dnd" to listOf("dnd", "dungeonsanddragons"),
        "dungeons and dragons" to listOf("dungeonsanddragons", "dnd"),
        "soccer" to listOf("soccer", "football"),
        "football" to listOf("soccer", "football", "nfl"),
        "fitness" to listOf("fitness", "bodybuilding", "workout"),
        "workout" to listOf("fitness", "bodybuilding", "weightroom"),
        "movies" to listOf("movies", "truefilm", "film"),
        "film" to listOf("movies", "truefilm", "film"),
        "tv" to listOf("television", "television", "tv"),
        "programming" to listOf("programming", "learnprogramming", "coding"),
        "coding" to listOf("programming", "learnprogramming", "coding"),
        "linux" to listOf("linux", "linuxmemes", "archlinux", "unixporn"),
        "opensource" to listOf("opensource", "linux", "selfhosted"),
        "diy" to listOf("diy", "woodworking", "crafts"),
        "cooking" to listOf("cooking", "food", "recipes", "foodporn", "cookingforbeginners"),
        "food" to listOf("food", "cooking", "foodporn", "recipes"),
        "space" to listOf("space", "astronomy", "spacex", "nasa"),
        "science" to listOf("science", "askscience", "physics", "chemistry"),
        "history" to listOf("history", "askhistorians", "historymemes"),
        "cars" to listOf("cars", "autos", "cartalk", "mechanicadvice"),
        "music" to listOf("music", "listentothis", "wearethemusicmakers"),
        "art" to listOf("art", "drawing", "painting", "digitalart"),
        "anime" to listOf("anime", "manga", "anime recommend"),
        "gaming" to listOf("gaming", "games", "pcgaming", "patientgamers"),
        "minecraft" to listOf("minecraft", "minecraftbuilds", "feedthebeast"),
        "chess" to listOf("chess", "chessbeginners", "chesspuzzles", "lichess"),
    )

    private fun tokens(raw: String): List<String> = raw.lowercase()
        .replace("&", " and ")
        .split(NON_ALNUM)
        .map { it.trim() }
        .filter { it.length >= 2 && it !in STOP_WORDS }

    private fun compact(raw: String): String = raw.lowercase()
        .replace("&", " and ")
        .split(NON_ALNUM)
        .filter { it.isNotEmpty() }
        .joinToString("")

    private fun meaningful(raw: String): List<String> = tokens(raw)
        .flatMap { token -> listOf(token) }
        .distinct()

    /** Direct (literal) normalized forms for one menu target. */
    private fun directForms(target: SubredditMenuTarget): List<String> {
        val out = LinkedHashSet<String>()
        for (part in listOf(target.itemText, target.subcategory).map { it.trim() }) {
            if (part.isEmpty()) continue
            val base = part.lowercase()
            out += base
            compact(base).takeIf { it.isNotEmpty() }?.let { out += it }
        }
        return out.toList()
    }

    /** Alias forms (never rank above a direct exact match). */
    private fun aliasForms(target: SubredditMenuTarget, direct: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        val rawParts = listOf(target.itemText, target.subcategory)
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
        for (base in rawParts + direct) {
            ALIASES[base]?.forEach { alias ->
                out += alias.lowercase()
                compact(alias).takeIf { it.isNotEmpty() }?.let { out += it }
            }
            ALIASES[compact(base)]?.forEach { alias ->
                out += alias.lowercase()
                compact(alias).takeIf { it.isNotEmpty() }?.let { out += it }
            }
        }
        val combined = rawParts.joinToString(" ")
        ALIASES[combined]?.forEach { alias ->
            out += alias.lowercase()
            compact(alias).takeIf { it.isNotEmpty() }?.let { out += it }
        }
        out -= direct.toSet()
        return out.toList()
    }

    private data class QueryProfile(
        val directForms: List<String>,
        val aliasForms: List<String>,
        val forms: List<String>,
        val directSet: Set<String>,
        val tokens: List<String>,
        val compactSet: Set<String>,
        val category: String,
    )

    private fun profileOf(target: SubredditMenuTarget): QueryProfile {
        val direct = directForms(target)
        val aliases = aliasForms(target, direct)
        val forms = (direct + aliases).distinct()
        val toks = (listOf(target.itemText, target.subcategory))
            .flatMap { tokens(it) }
            .distinct()
        return QueryProfile(
            directForms = direct,
            aliasForms = aliases,
            forms = forms,
            directSet = direct.toSet(),
            tokens = toks,
            compactSet = forms.map { compact(it) }.filter { it.isNotEmpty() }.toSet(),
            category = target.category.trim(),
        )
    }

    private fun canonicalCompact(raw: String): String {
        val base = compact(raw)
        if (base.isEmpty()) return ""
        val aliases = ALIASES[base] ?: ALIASES[raw.lowercase().trim()]
        return aliases?.map { compact(it) }?.firstOrNull { it.isNotEmpty() } ?: base
    }

    /** Pure lexical score for one entry (0 = no signal). */
    fun lexicalScore(target: SubredditMenuTarget, entry: SubredditEntry): Double {
        val profile = profileOf(target)
        return lexicalScore(profile, entry)
    }

    private fun lexicalScore(profile: QueryProfile, entry: SubredditEntry): Double {
        val entryNameLower = entry.name.lowercase()
        val entryCompact = compact(entry.name)
        val entryCanonical = canonicalCompact(entry.name)
        val nameTokens = meaningful(entry.name)
        val keywordsLower = entry.keywords.lowercase()
        val keywordTokens = tokens(entry.keywords)
        val categoryLower = entry.category.lowercase()
        val categoryTokens = tokens(entry.category)

        var best = 0.0
        for (form in profile.forms) {
            val formCompact = compact(form)
            val formCanonical = canonicalCompact(form)
            if (formCompact.isEmpty()) continue
            val direct = form in profile.directSet
            if (formCompact == entryCompact || formCompact == entryNameLower ||
                (!direct && formCanonical.isNotEmpty() &&
                    formCanonical == entryCanonical)
            ) {
                // Alias exact matches still clear the threshold but never beat
                // a direct normalized match (e.g. Formula 1 -> r/formula1 > r/F1).
                best = maxOf(best, if (direct) 1.0 else 0.95)
                continue
            }
            // Prefix/contains on compact name handles r/MinecraftBuilds for
            // "Minecraft" and r/formula1point5 for "Formula 1".
            if (entryCompact.length >= 4 && formCompact.length >= 4) {
                val ceiling = if (direct) 1.0 else 0.88
                if (entryCompact.startsWith(formCompact)) best = maxOf(best, minOf(0.86, ceiling))
                else if (formCompact.startsWith(entryCompact)) best = maxOf(best, minOf(0.82, ceiling))
                else if (entryCompact.contains(formCompact)) best = maxOf(best, minOf(0.78, ceiling))
            }
        }
        // Token containment in the subreddit name (covers "chess tactics" ->
        // r/chesspuzzles, "street food" -> r/streetfood, etc.).
        val queryTokens = profile.tokens.filter { it.length >= 3 }
        if (queryTokens.isNotEmpty()) {
            val nameHits = queryTokens.count { token ->
                nameTokens.any { it == token } || entryNameLower.contains(token)
            }
            if (nameHits > 0) {
                val coverage = nameHits.toDouble() / queryTokens.size.toDouble()
                val score = when {
                    coverage >= 0.999 -> 0.84
                    coverage >= 0.5 -> 0.55 + 0.25 * coverage
                    else -> 0.42 + 0.18 * coverage
                }
                best = maxOf(best, score)
            }
        }
        // Keyword/description and category signals help broad-topic matches
        // when the subreddit name differs from the menu label. Kept below the
        // strict acceptance threshold unless combined with a name signal.
        if (queryTokens.isNotEmpty()) {
            val keywordHits = queryTokens.count { token ->
                keywordTokens.any { it == token } || keywordsLower.contains(token)
            }
            val categoryHits = queryTokens.count { token ->
                categoryTokens.any { it == token } ||
                    categoryLower.contains(token)
            }
            val tagSignal = (keywordHits.toDouble() / queryTokens.size) * 0.22 +
                (categoryHits.toDouble() / queryTokens.size) * 0.12
            best = maxOf(best, minOf(0.44, tagSignal))
            // Category-only exact matches (e.g. menu item "Formula 1" and
            // category "Formula 1") are a strong signal.
            if (entry.category.isNotBlank() && profile.category.isNotEmpty() &&
                entry.category.equals(profile.category, ignoreCase = true)
            ) {
                // Only lift category matches when the menu item itself names
                // the category (avoids matching r/gaming for every Gaming item).
                val categoryWords = tokens(profile.category)
                if (categoryWords.isNotEmpty() &&
                    categoryWords.all { word ->
                        profile.tokens.any { it == word } ||
                            profile.forms.any { it.contains(word) }
                    }
                ) {
                    best = maxOf(best, 0.72)
                }
            }
        }
        return best.coerceIn(0.0, 1.0)
    }

    /**
     * Re-ranks the lexical shortlist with MiniLM cosine similarity when an
     * embedder is available. [embedder] returns null when the model is absent.
     */
    suspend fun match(
        entries: List<SubredditEntry>,
        target: SubredditMenuTarget,
        limit: Int = DEFAULT_PER_ITEM,
        embedder: (suspend (List<String>) -> List<FloatArray>?)? = null,
    ): List<SubredditMatch> {
        val cap = limit.coerceIn(1, MAX_PER_ITEM)
        if (entries.isEmpty() || target.itemText.isBlank()) return emptyList()
        val profile = profileOf(target)
        val scored = entries.map { entry -> entry to lexicalScore(profile, entry) }
            .filter { (_, score) -> score > 0.05 }
            .sortedWith(compareByDescending<Pair<SubredditEntry, Double>> { it.second }
                .thenBy { it.first.name.lowercase() })
        val shortlist = scored.take(32)
        val byName = LinkedHashMap<String, SubredditMatch>()
        for ((entry, score) in shortlist) {
            if (score >= MIN_LEXICAL_SCORE) {
                byName[entry.name.lowercase()] = SubredditMatch(entry, score, semantic = false)
            }
        }
        // Exact/normalized/alias matches are already strong: stay on the fast
        // deterministic lexical path and avoid loading/blocking on MiniLM.
        val hasStrongLexical = shortlist.any { it.second >= 0.85 }
        if (embedder != null && shortlist.isNotEmpty() && !hasStrongLexical) {
            val texts = listOf(target.itemText.trim()) + shortlist.map { it.first.label.take(220) }
            val vectors = try {
                embedder(texts)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Subreddit embedding rerank failed; lexical only", error)
                null
            }
            if (vectors != null && vectors.size == texts.size) {
                val queryVector = vectors.firstOrNull()
                if (queryVector != null && queryVector.isNotEmpty()) {
                    for ((index, pair) in shortlist.withIndex()) {
                        val vector = vectors.getOrNull(index + 1) ?: continue
                        if (vector.isEmpty()) continue
                        val cosine = EmbeddingTable.cosine(queryVector, vector)
                        if (cosine >= EMBEDDING_THRESHOLD) {
                            val (entry, lexical) = pair
                            val key = entry.name.lowercase()
                            val combined = maxOf(lexical, cosine)
                            val existing = byName[key]
                            if (existing == null || combined > existing.score) {
                                byName[key] = SubredditMatch(
                                    entry = entry,
                                    score = combined,
                                    semantic = existing?.semantic ?: (lexical < MIN_LEXICAL_SCORE),
                                )
                            }
                        }
                    }
                }
            }
        }
        return byName.values
            .filter { it.score >= MIN_LEXICAL_SCORE }
            .sortedWith(
                compareByDescending<SubredditMatch> { it.score }
                    .thenBy { it.entry.name.lowercase() },
            )
            .take(cap)
    }

    /**
     * Matches every active menu item and splits unique subreddits fairly
     * across ALL items (first-come by score per item; a subreddit already
     * taken by an earlier item is skipped so item #1 cannot consume the pool).
     */
    suspend fun matchMenu(
        entries: List<SubredditEntry>,
        targets: List<SubredditMenuTarget>,
        perItem: Int = DEFAULT_PER_ITEM,
        embedder: (suspend (List<String>) -> List<FloatArray>?)? = null,
    ): List<SubredditMatchGroup> {
        if (targets.isEmpty() || entries.isEmpty()) return emptyList()
        val used = HashSet<String>()
        val groups = ArrayList<SubredditMatchGroup>()
        for (target in targets) {
            val candidates = match(entries, target, limit = MAX_PER_ITEM, embedder = embedder)
            val unique = candidates.filter { used.add(it.entry.name.lowercase()) }.take(perItem)
            if (unique.isNotEmpty()) {
                groups += SubredditMatchGroup(target, unique)
            }
        }
        return groups
    }
}

/** Small persistent cache of matched subreddits per menu item + index version. */
class SubredditMatchCache(context: Context) {
    private val prefs: SharedPreferences = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun get(version: String, key: String, validNames: Set<String>): List<SubredditEntry>? {
        if (prefs.getString(KEY_VERSION, null) != version) return null
        val raw = prefs.getString("m|${key.hashCode()}", null) ?: return null
        if (raw.isBlank()) return null
        val names = raw.split('\t').map { it.trim() }.filter { it.isNotEmpty() }
        if (names.isEmpty()) return null
        val entries = SubredditIndex.entries().associateBy { it.name.lowercase() }
        val out = ArrayList<SubredditEntry>()
        for (name in names) {
            if (name.lowercase() !in validNames) return null
            out += entries[name.lowercase()] ?: SubredditEntry(name)
        }
        return out
    }

    fun put(version: String, key: String, matches: List<SubredditEntry>) {
        val edit = prefs.edit()
        if (prefs.getString(KEY_VERSION, null) != version) {
            edit.clear().putString(KEY_VERSION, version)
        }
        edit.putString("m|${key.hashCode()}", matches.joinToString("\t") { it.name })
            .apply()
    }

    companion object {
        private const val PREFS = "subreddit_match_cache"
        private const val KEY_VERSION = "index_version"
    }
}
