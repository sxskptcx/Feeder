package com.example.feeder.discovery

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.InputStream
import java.util.zip.GZIPInputStream
import kotlin.math.log10

/**
 * One bundled popular-subreddit row. The asset is generated at dev time from
 * public subreddit metadata (bundled offline index) — never
 * scraped from www.reddit.com on the phone.
 */
data class SubredditEntry(
    val name: String,
    val category: String = "",
    val keywords: String = "",
    val subscribers: Long = 0L,
    val over18: Boolean = false,
) {
    val label: String get() = "$name $category $keywords".trim()
}

/**
 * Compact, in-memory search index over the bundled subreddit asset (NO Room):
 *  - O(1) exact normalized-name lookup (`cars`, `slovakia`, `games`)
 *  - token inverted index with prefix expansion (`minecraft` -> MinecraftBuilds)
 *  - posting lists capped/sorted by subscribers so huge canonical subs never
 *    fall out of the candidate pool.
 */
class FastSubredditIndex(
    val entries: List<SubredditEntry>,
) {
    private val exactByLower: HashMap<String, Int>
    private val exactByCompact: HashMap<String, Int>
    private val postings: HashMap<String, IntArray>
    private val sortedKeys: Array<String>
    private val lowerNames: Array<String>
    private val compactNames: Array<String>

    init {
        val size = entries.size
        val lowerMap = HashMap<String, Int>(size * 2)
        val compactMap = HashMap<String, Int>(size * 2)
        val tokenMap = HashMap<String, IntBuf>(size * 4)

        fun putExact(map: HashMap<String, Int>, key: String, index: Int) {
            if (key.isEmpty()) return
            val existing = map[key]
            if (existing == null ||
                entries[index].subscribers > entries[existing].subscribers
            ) {
                map[key] = index
            }
        }

        val lowerNamesArr = arrayOfNulls<String>(size)
        val compactNamesArr = arrayOfNulls<String>(size)
        val tokenScratch = HashSet<String>(16)
        for (index in entries.indices) {
            val entry = entries[index]
            val lower = entry.name.lowercase()
            val comp = indexCompact(entry.name)
            lowerNamesArr[index] = lower
            compactNamesArr[index] = comp
            putExact(lowerMap, lower, index)
            putExact(compactMap, comp, index)
            tokenScratch.clear()
            // Index the subreddit name + compact comma-tag tokens (the asset
            // stores `category,tags... description`; indexing the long
            // description blew cold build time to 11 s on device).
            collectIndexTokens(entry.name, tokenScratch)
            collectIndexTokens(entry.category, tokenScratch)
            val tagSection = entry.keywords.substringBefore(' ', entry.keywords)
            collectIndexTokens(tagSection, tokenScratch)
            for (token in tokenScratch) {
                tokenMap.getOrPut(token) { IntBuf() }.add(index)
            }
        }
        exactByLower = lowerMap
        exactByCompact = compactMap
        val built = HashMap<String, IntArray>(tokenMap.size * 2)
        for ((token, buf) in tokenMap) {
            val raw = buf.toArray()
            if (raw.size > MAX_POSTING) {
                // Postings are capped to the highest-subscriber entries so a
                // broad token like "video" can never force a 100k-row scan.
                val top = raw.sortedByDescending { entries[it].subscribers }.take(MAX_POSTING)
                built[token] = IntArray(top.size) { top[it] }
            } else {
                built[token] = raw
            }
        }
        postings = built
        sortedKeys = built.keys.toTypedArray().apply { sort() }
        @Suppress("UNCHECKED_CAST")
        lowerNames = lowerNamesArr as Array<String>
        @Suppress("UNCHECKED_CAST")
        compactNames = compactNamesArr as Array<String>
    }

    fun lowerNameAt(index: Int): String = lowerNames[index]
    fun compactNameAt(index: Int): String = compactNames[index]

    fun indexOfExact(raw: String): Int? {
        val lower = raw.trim().lowercase()
        if (lower.isEmpty()) return null
        exactByLower[lower]?.let { return it }
        exactByCompact[indexCompact(raw)]?.let { return it }
        return null
    }

    /** Token posting list (exact token or tokens starting with [token]). */
    fun postingsForToken(token: String, maxTokens: Int = MAX_PREFIX_TOKENS): List<IntArray> {
        if (token.length < 2) return emptyList()
        val out = ArrayList<IntArray>(4)
        postings[token]?.let { out += it }
        if (token.length >= 3) {
            var lo = 0
            var hi = sortedKeys.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (sortedKeys[mid] < token) lo = mid + 1 else hi = mid
            }
            val matches = ArrayList<String>(16)
            var i = lo
            while (i < sortedKeys.size) {
                val key = sortedKeys[i]
                if (!key.startsWith(token)) break
                if (key != token) matches += key
                i++
            }
            // Prefer the shortest prefix extensions ("cat" -> "cats" before
            // "catalogue") so canonical short names stay in the candidate pool.
            matches.sortWith(compareBy<String> { it.length }.thenBy { it })
            var count = 0
            for (key in matches) {
                if (count >= maxTokens) break
                out += postings.getValue(key)
                count++
            }
        }
        return out
    }

    /** Candidate row indices for a set of query forms/tokens, bounded. */
    fun candidates(
        forms: List<String>,
        queryTokens: List<String>,
        maxCandidates: Int = MAX_CANDIDATES,
    ): IntArray {
        val seen = BooleanArray(entries.size)
        val out = IntArray(minOf(maxCandidates, entries.size * 4 + 64))
        var count = 0

        fun add(index: Int) {
            if (index < 0 || index >= entries.size || seen[index]) return
            if (count < out.size) {
                seen[index] = true
                out[count++] = index
            }
        }

        for (form in forms) {
            indexOfExact(form)?.let(::add)
            val comp = indexCompact(form)
            if (comp.isNotEmpty()) {
                postings[comp]?.let { block ->
                    for (idx in block) add(idx)
                }
            }
        }
        val lookupTokens = LinkedHashSet<String>()
        for (token in queryTokens) if (token.length >= 2) lookupTokens += token
        val formTokens = HashSet<String>(4)
        for (form in forms) {
            formTokens.clear()
            collectIndexTokens(form, formTokens)
            if (formTokens.size == 1) lookupTokens += formTokens.first()
        }
        for (token in lookupTokens) {
            for (block in postingsForToken(token)) {
                for (idx in block) {
                    add(idx)
                }
            }
        }
        if (count == 0) return IntArray(0)
        return out.copyOf(count)
    }

    private class IntBuf {
        private var data = IntArray(8)
        private var size = 0
        fun add(value: Int) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = value
        }
        fun toArray(): IntArray = data.copyOf(size)
    }

    companion object {
        const val MAX_POSTING = 80
        const val MAX_PREFIX_TOKENS = 16
        const val MAX_CANDIDATES = 112
    }
}

private fun indexCompact(raw: String): String {
    val out = StringBuilder(raw.length)
    for (ch in raw) {
        if (ch.isLetterOrDigit()) out.append(ch.lowercaseChar())
    }
    return out.toString()
}

/**
 * Manual CamelCase-aware tokenizer (no regex allocations): "MinecraftBuilds"
 * yields minecraft/builds, "formula1" stays formula1, stop punctuation splits.
 */
private fun collectIndexTokens(raw: String, out: MutableSet<String>) {
    val n = raw.length
    var i = 0
    while (i < n) {
        while (i < n && !raw[i].isLetterOrDigit()) i++
        if (i >= n) break
        val start = i
        var prevLower = false
        while (i < n) {
            val ch = raw[i]
            if (!ch.isLetterOrDigit()) break
            if (ch.isUpperCase() && prevLower) break
            prevLower = ch.isLowerCase()
            i++
        }
        if (i - start >= 2) {
            out.add(raw.substring(start, i).lowercase())
        }
    }
}

/** Bundled subreddit index loaded from `assets/subreddits_index.bin` (gzip TSV). */
object SubredditIndex {
    private const val ASSET = "subreddits_index.bin"
    private const val TAG = "SubredditIndex"
    const val VERSION = "2026-12-21-v3"

    @Volatile
    private var cached: List<SubredditEntry> = emptyList()

    @Volatile
    private var fastIndex: FastSubredditIndex? = null

    @Volatile
    private var loaded: Boolean = false

    @Volatile
    private var loadStarted: Boolean = false

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun parse(tsv: String): List<SubredditEntry> = parseLines(tsv.lineSequence())

    fun parseLines(lines: Sequence<String>): List<SubredditEntry> {
        val out = ArrayList<SubredditEntry>(140_000)
        val seen = HashSet<String>(200_000)
        for (rawLine in lines) {
            var line = rawLine
            if (line.endsWith("\r")) line = line.substring(0, line.length - 1)
            if (line.isEmpty() || line[0] == '#') continue
            val t1 = line.indexOf('\t')
            if (t1 <= 0) continue
            val t2 = line.indexOf('\t', t1 + 1)
            if (t2 < 0) continue
            val t3 = line.indexOf('\t', t2 + 1)
            val t4 = if (t3 >= 0) line.indexOf('\t', t3 + 1) else -1
            val name = line.substring(0, t1)
            val lower = name.lowercase()
            if (!seen.add(lower)) continue
            val category = line.substring(t1 + 1, t2)
            val keywords = if (t3 >= 0) line.substring(t2 + 1, t3) else line.substring(t2 + 1)
            val subscribers = if (t3 >= 0) {
                val end = if (t4 >= 0) t4 else line.length
                line.substring(t3 + 1, end).toLongOrNull() ?: 0L
            } else 0L
            val over18 = if (t4 >= 0) {
                val flag = line.substring(t4 + 1)
                flag == "1" || flag.equals("true", ignoreCase = true)
            } else false
            out += SubredditEntry(
                name = name,
                category = category,
                keywords = keywords,
                subscribers = subscribers.coerceAtLeast(0L),
                over18 = over18,
            )
        }
        return out
    }

    /**
     * Loads + indexes the bundled asset. Safe to call from any thread: on the
     * main thread it defers the work to IO and returns immediately; background
     * callers (DiscoveryWorker) get a synchronous load.
     */
    fun init(context: Context) {
        if (loaded) return
        if (Looper.myLooper() == Looper.getMainLooper() && Looper.getMainLooper() != null) {
            initAsync(context)
            return
        }
        synchronized(this) {
            if (loaded) return
            val startedAt = SystemClock.elapsedRealtime()
            val runtime = Runtime.getRuntime()
            val heapBeforeKb = ((runtime.totalMemory() - runtime.freeMemory()) / 1024L)
            val parsed = try {
                val raw = context.applicationContext.assets.open(ASSET)
                // Gzip payload stored under a non-.gz suffix (Android asset
                // merger would transparently decompress a *.gz asset and
                // bloat the APK with the 18 MB raw TSV).
                val buffered = java.io.BufferedInputStream(raw, 1 shl 15)
                buffered.mark(2)
                val b0 = buffered.read()
                val b1 = buffered.read()
                buffered.reset()
                val stream: InputStream = if (b0 == 0x1f && b1 == 0x8b) {
                    GZIPInputStream(buffered, 1 shl 15)
                } else {
                    buffered
                }
                stream.bufferedReader(Charsets.UTF_8).use { reader ->
                    parseLines(reader.lineSequence())
                }
            } catch (error: Exception) {
                Log.w(TAG, "Bundled subreddit index unavailable", error)
                emptyList()
            }
            cached = parsed
            val parseMs = SystemClock.elapsedRealtime() - startedAt
            val indexAt = SystemClock.elapsedRealtime()
            fastIndex = FastSubredditIndex(parsed)
            val indexMs = SystemClock.elapsedRealtime() - indexAt
            loaded = true
            val heapAfterKb = ((runtime.totalMemory() - runtime.freeMemory()) / 1024L)
            Log.i(
                TAG,
                "Loaded ${parsed.size} bundled subreddits (version=$VERSION, " +
                    "sfw=${parsed.count { !it.over18 }}, nsfw=${parsed.count { it.over18 }}, " +
                    "parseMs=$parseMs indexMs=$indexMs totalMs=${parseMs + indexMs} " +
                    "heapDeltaKb=${heapAfterKb - heapBeforeKb})",
            )
        }
    }

    /** Non-blocking preload for UI/app-start callers. */
    fun initAsync(context: Context) {
        if (loaded || loadStarted) return
        loadStarted = true
        val app = context.applicationContext
        ioScope.launch {
            try {
                init(app)
            } finally {
                loadStarted = false
            }
        }
    }

    fun entries(): List<SubredditEntry> = cached

    fun fastIndex(): FastSubredditIndex? = fastIndex?.takeIf { loaded }

    fun isLoaded(): Boolean = loaded

    fun cacheVersion(): String = "$VERSION:${cached.size}"

    /** Test hook: replace the in-memory index deterministically. */
    fun replaceForTest(entries: List<SubredditEntry>) {
        synchronized(this) {
            cached = entries
            fastIndex = FastSubredditIndex(entries)
            loaded = true
        }
    }
}

/** One matched subreddit with its lexical score. */
data class SubredditMatch(
    val entry: SubredditEntry,
    val score: Double,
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
 * Primary path is deterministic: exact or
 * normalized subreddit-name matches via an O(1) hash lookup, alias overlap and
 * token-overlap against an inverted index. Only a bounded candidate pool
 * (a few hundred hits, capped top ~25) is scored, so 100k+ rows stay instant.
 * Subscriber-count ranking (`0.03 * log10(1 + subscribers)`) is folded into
 * the score and tie-breaking so canonical communities (r/cars, r/Games,
 * r/Slovakia) outrank tiny clones. Within the high-confidence lexical tier
 * (exact_name / exact_alias / prefix, lexical >= 0.86) a candidate that has at
 * least `5x` the subscribers of the best exact-name candidate receives a
 * `+0.25` dominance bonus, so established communities with a suffix/alias
 * (r/FortNiteBR over r/FORTnITE, r/apexlegends over r/apex,
 * r/GlobalOffensive over r/counterstrike) win without inflating partial-token
 * matches. Entirely deterministic and lexical.
 */
object SubredditMatcher {
    private const val TAG = "SubredditMatcher"
    const val MAX_PER_ITEM: Int = 4
    const val DEFAULT_PER_ITEM: Int = 3
    const val MIN_LEXICAL_SCORE: Double = 0.45
    const val SUBSCRIBER_BOOST_SCALE: Double = 0.03
    const val HIGH_CONFIDENCE_LEXICAL: Double = 0.86
    const val DOMINANCE_SUBSCRIBER_RATIO: Double = 5.0
    const val DOMINANCE_BONUS: Double = 0.25
    private const val EXACT_NAME_LEXICAL: Double = 0.999
    const val SHORTLIST_SIZE: Int = 25

    private val NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")

    private val STOP_WORDS = setOf(
        "the", "a", "an", "of", "for", "and", "or", "in", "on", "to", "at",
        "my", "your", "our", "with", "about", "best", "video", "videos",
        "is", "it", "be", "by", "as", "if", "no", "so", "up", "we", "he",
        "me", "us", "do", "am",
        "clip", "clips", "short", "shorts", "compilation", "compilations",
        "highlight", "highlights", "moment", "moments", "guide", "tutorial",
        "review", "history", "gameplay", "documentary", "documentaries",
        "full", "live", "new", "top", "vs", "edit", "edits", "4k", "hd",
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
        "go" to listOf("golang", "gogame"),
    )

    /** Stable fast index for the current bundled list (test lists build on demand). */
    @Volatile
    private var cachedIndexEntries: List<SubredditEntry>? = null

    @Volatile
    private var cachedIndex: FastSubredditIndex? = null

    private fun indexFor(entries: List<SubredditEntry>): FastSubredditIndex {
        if (entries === SubredditIndex.entries()) {
            SubredditIndex.fastIndex()?.let { return it }
        }
        val existing = cachedIndex
        if (existing != null && cachedIndexEntries === entries) return existing
        val built = FastSubredditIndex(entries)
        cachedIndexEntries = entries
        cachedIndex = built
        return built
    }

    private fun tokens(raw: String): List<String> = raw.lowercase()
        .replace("&", " and ")
        .split(NON_ALNUM)
        .map { it.trim() }
        .filter { it.length >= 2 && it !in STOP_WORDS }

    private fun compact(raw: String): String {
        val out = StringBuilder(raw.length)
        for (ch in raw) {
            if (ch == '&') {
                out.append("and")
            } else if (ch.isLetterOrDigit()) {
                out.append(ch.lowercaseChar())
            }
        }
        return out.toString()
    }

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

    private data class FormInfo(
        val raw: String,
        val compact: String,
        val canonical: String,
        val direct: Boolean,
    )

    private data class QueryProfile(
        val directForms: List<String>,
        val aliasForms: List<String>,
        val forms: List<String>,
        val formInfos: List<FormInfo>,
        val directSet: Set<String>,
        val tokens: List<String>,
        val longTokens: List<String>,
        val compactSet: Set<String>,
        val category: String,
    )

    private fun profileOf(target: SubredditMenuTarget): QueryProfile {
        val direct = directForms(target)
        val aliases = aliasForms(target, direct)
        val forms = (direct + aliases).distinct()
        val directSet = direct.toSet()
        val infos = forms.map { form ->
            val comp = compact(form)
            FormInfo(
                raw = form,
                compact = comp,
                canonical = canonicalCompact(form),
                direct = form in directSet,
            )
        }
        val toks = (listOf(target.itemText, target.subcategory))
            .flatMap { tokens(it) }
            .distinct()
        return QueryProfile(
            directForms = direct,
            aliasForms = aliases,
            forms = forms,
            formInfos = infos,
            directSet = directSet,
            tokens = toks,
            longTokens = toks.filter { it.length >= 3 },
            compactSet = infos.map { it.compact }.filter { it.isNotEmpty() }.toSet(),
            category = target.category.trim(),
        )
    }

    private fun canonicalCompact(raw: String): String {
        val base = compact(raw)
        if (base.isEmpty()) return ""
        val aliases = ALIASES[base] ?: ALIASES[raw.lowercase().trim()]
        return aliases?.firstOrNull()?.let { compact(it) }.orEmpty().ifEmpty { base }
    }

    /** Pure lexical score for one entry (0 = no signal). */
    fun lexicalScore(target: SubredditMenuTarget, entry: SubredditEntry): Double {
        val profile = profileOf(target)
        return lexicalScore(profile, entry)
    }

    /** Subscriber-count ranking signal: 0 for test/legacy rows, ~0.2 for r/cars. */
    fun subscriberBoost(entry: SubredditEntry): Double {
        val subs = entry.subscribers.coerceAtLeast(0L)
        if (subs <= 0L) return 0.0
        return SUBSCRIBER_BOOST_SCALE * log10(1.0 + subs.toDouble())
    }

    /**
     * Ratio-gated tie-break for the high-confidence lexical tier. A candidate
     * that is exact_alias or prefix (lexical >= 0.86 but not exact_name) and
     * has at least `DOMINANCE_SUBSCRIBER_RATIO` (5x) the subscribers of the
     * best exact_name candidate receives a flat `DOMINANCE_BONUS` (+0.25).
     * Partial-token/tag/category matches (lexical <= 0.84) never receive it.
     */
    fun dominanceBonus(
        lexical: Double,
        subscribers: Long,
        bestExactNameSubscribers: Long,
    ): Double {
        if (subscribers <= 0L || bestExactNameSubscribers <= 0L) return 0.0
        if (lexical < HIGH_CONFIDENCE_LEXICAL || lexical >= EXACT_NAME_LEXICAL) return 0.0
        val ratio = subscribers.toDouble() / bestExactNameSubscribers.toDouble()
        return if (ratio >= DOMINANCE_SUBSCRIBER_RATIO) DOMINANCE_BONUS else 0.0
    }

    private fun lexicalScore(
        profile: QueryProfile,
        entry: SubredditEntry,
    ): Double = lexicalScore(
        profile = profile,
        entry = entry,
        entryLower = entry.name.lowercase(),
        entryCompact = compact(entry.name),
    )

    private fun lexicalScore(
        profile: QueryProfile,
        entry: SubredditEntry,
        entryLower: String,
        entryCompact: String,
    ): Double {
        val nameAliases = ALIASES[entryCompact]
        val entryCanonical = if (nameAliases.isNullOrEmpty()) {
            entryCompact
        } else {
            compact(nameAliases.first())
        }

        var best = 0.0
        for (info in profile.formInfos) {
            val formCompact = info.compact
            if (formCompact.length < 2) continue
            if (formCompact == entryCompact ||
                info.compact == entryLower ||
                (!info.direct && info.canonical.isNotEmpty() &&
                    info.canonical == entryCanonical)
            ) {
                best = maxOf(best, if (info.direct) 1.0 else 0.95)
                continue
            }
            if (entryCompact.length >= 4 && formCompact.length >= 4) {
                val ceiling = if (info.direct) 1.0 else 0.88
                if (entryCompact.startsWith(formCompact)) best = maxOf(best, minOf(0.86, ceiling))
                else if (formCompact.startsWith(entryCompact)) best = maxOf(best, minOf(0.82, ceiling))
                else if (entryCompact.contains(formCompact)) best = maxOf(best, minOf(0.78, ceiling))
            }
        }
        // 2-letter tokens may only match an exact compact name or exact alias;
        // partial substring/tag/prefix scoring stays gated at length >= 3.
        for (token in profile.tokens) {
            if (token.length != 2) continue
            val matchesEntry = token == entryLower ||
                token == entryCompact ||
                token == entryCanonical ||
                nameAliases?.any { alias -> compact(alias) == token } == true
            if (matchesEntry) best = maxOf(best, 0.84)
        }
        val queryTokens = profile.longTokens
        if (queryTokens.isNotEmpty()) {
            val nameHits = queryTokens.count { token ->
                entryLower.contains(token)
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
            val keywordHits = queryTokens.count { token ->
                entry.keywords.contains(token, ignoreCase = true)
            }
            val categoryHits = queryTokens.count { token ->
                entry.category.contains(token, ignoreCase = true)
            }
            val tagSignal = (keywordHits.toDouble() / queryTokens.size) * 0.22 +
                (categoryHits.toDouble() / queryTokens.size) * 0.12
            best = maxOf(best, minOf(0.44, tagSignal))
            if (entry.category.isNotBlank() && profile.category.isNotEmpty() &&
                entry.category.equals(profile.category, ignoreCase = true)
            ) {
                val categoryWords = tokens(profile.category)
                if (categoryWords.isNotEmpty() &&
                    categoryWords.all { word ->
                        profile.tokens.any { it == word } ||
                            profile.forms.any { it.contains(word, ignoreCase = true) }
                    }
                ) {
                    best = maxOf(best, 0.72)
                }
            }
        }
        return best.coerceIn(0.0, 1.0)
    }

    private data class ScoredEntry(
        val entry: SubredditEntry,
        val base: Double,
        val combined: Double,
    )

    suspend fun match(
        entries: List<SubredditEntry>,
        target: SubredditMenuTarget,
        limit: Int = DEFAULT_PER_ITEM,
        allowNsfw: Boolean = true,
    ): List<SubredditMatch> {
        val cap = limit.coerceIn(1, MAX_PER_ITEM)
        if (entries.isEmpty() || target.itemText.isBlank()) return emptyList()
        val matchStartedAtNs = System.nanoTime()
        val profile = profileOf(target)
        val index = indexFor(entries)
        val candidateIds = index.candidates(profile.forms, profile.tokens)
        val prelim = ArrayList<ScoredEntry>(candidateIds.size)
        var bestExactNameSubscribers = 0L
        for (id in candidateIds) {
            val entry = entries[id]
            if (!allowNsfw && (
                    entry.over18 || RedditNsfwPolicy.isKnownNsfwSubreddit(entry.name)
                    )
            ) {
                continue
            }
            val lexical = lexicalScore(
                profile = profile,
                entry = entry,
                entryLower = index.lowerNameAt(id),
                entryCompact = index.compactNameAt(id),
            )
            if (lexical <= 0.05) continue
            if (lexical >= EXACT_NAME_LEXICAL && entry.subscribers > bestExactNameSubscribers) {
                bestExactNameSubscribers = entry.subscribers
            }
            prelim += ScoredEntry(
                entry = entry,
                base = lexical,
                combined = 0.0,
            )
        }
        val scored = ArrayList<ScoredEntry>(prelim.size)
        for (item in prelim) {
            val combined = (
                item.base +
                    subscriberBoost(item.entry) +
                    dominanceBonus(item.base, item.entry.subscribers, bestExactNameSubscribers)
                ).coerceAtLeast(0.0)
            scored += item.copy(combined = combined)
        }
        scored.sortWith(
            compareByDescending<ScoredEntry> { it.combined }
                .thenByDescending { it.entry.subscribers }
                .thenBy { it.entry.name.lowercase() },
        )
        val shortlist = scored.take(SHORTLIST_SIZE)
        val byName = LinkedHashMap<String, SubredditMatch>()
        for (item in shortlist) {
            if (item.base >= MIN_LEXICAL_SCORE) {
                byName[item.entry.name.lowercase()] = SubredditMatch(
                    entry = item.entry,
                    score = item.combined,
                )
            }
        }
        val result = byName.values
            .sortedWith(
                compareByDescending<SubredditMatch> { it.score }
                    .thenByDescending { it.entry.subscribers }
                    .thenBy { it.entry.name.lowercase() },
            )
            .take(cap)
        if (entries.size >= 10_000) {
            try {
                Log.i(
                    TAG,
                    "match target=\"${target.itemText}\" candidates=${candidateIds.size} " +
                        "results=${result.size} ms=${(System.nanoTime() - matchStartedAtNs) / 1_000_000L} " +
                        "top=${result.joinToString(",") { "r/${it.entry.name}" }.take(120)}",
                )
            } catch (_: Throwable) {
                // android.util.Log is a no-op stub in plain JVM unit tests.
            }
        }
        return result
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
        allowNsfw: Boolean = true,
    ): List<SubredditMatchGroup> {
        if (targets.isEmpty() || entries.isEmpty()) return emptyList()
        val used = HashSet<String>()
        val groups = ArrayList<SubredditMatchGroup>()
        for (target in targets) {
            val candidates = match(
                entries = entries,
                target = target,
                limit = MAX_PER_ITEM,
                allowNsfw = allowNsfw,
            )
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
