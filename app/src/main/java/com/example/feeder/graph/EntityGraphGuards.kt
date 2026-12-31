package com.example.feeder.graph

import com.example.feeder.discovery.QueryMixPolicy
import com.example.feeder.discovery.TopicSuffixPolicy
import kotlin.random.Random

/** Template ids emitted on [GraphQueryCandidate.templateId]. */
object GraphQueryTemplates {
    const val SEED_BARE = "seed_bare"
    const val SEED_SUFFIX = "seed_suffix"
    const val NEIGHBOR_BARE = "neighbor_bare"
    const val SEED_NEIGHBOR_PAIR = "seed_neighbor_pair"
    const val SIBLING_BARE = "sibling_bare"
    const val SIBLING_SUFFIX = "sibling_suffix"
    const val NEIGHBOR_SUFFIX = "neighbor_suffix"
    const val BUCKET_BARE = "bucket_bare"
    const val BUCKET_SUFFIX = "bucket_suffix"
}

/**
 * A graph-connected discovery query candidate together with its provenance.
 *
 * `hopDepth` 0 targets the matched seed entity, 1 targets an outgoing hub neighbor,
 * and 2 targets a sibling reached through that hub (`entity -> hub <- sibling`).
 */
data class GraphQueryCandidate(
    val query: String,
    val seedEntityId: Long,
    val targetEntityId: Long,
    val matchedTopic: String,
    val hopDepth: Int,
    val viaPredicate: String,
    val kind: String,
    val domain: String,
    val popularityScore: Double,
    val releaseYear: Int?,
    val source: String,
    val templateId: String,
    val popularityTier: String = "",
    val noveltyTier: String = "",
    val samplingPath: String = "",
    /** 0 for seed/bucket-fallback; hub entity id for hop1/hop2 traversal provenance. */
    val hubEntityId: Long = 0L,
    val hubName: String = "",
    /** Target entity's display name (used for cross-ID normalized-name cooldown). */
    val targetEntityName: String = "",
)

/** A traversed neighbor with hop provenance (1 = outgoing hub, 2 = sibling through hub). */
data class GraphNeighbor(
    val entity: EntityRecord,
    val hopDepth: Int,
    val viaPredicate: String,
    val weight: Double,
    val hubEntityId: Long,
    val hubName: String,
    val hubDegree: Int,
)

/** Pure text/source/predicate guards used by the graph query builder. */
object EntityQueryGuards {
    /** Predicates allowed to drive graph expansion. */
    val HIGH_SIGNAL_PREDICATES: List<String> = listOf(
        "genre",
        "developer",
        "publisher",
        "studio",
        "director",
        "author",
        "artist",
        "label",
        "series",
        "league",
        "team",
        "field",
        "network",
        "subject",
    )

    /** Noisy hub predicates: never used as default query hops (metadata only). */
    val EXCLUDED_HUB_PREDICATES: Set<String> = setOf(
        "source_host",
        "country",
        "from_area",
        "begin_area",
        "platform",
        "nationality",
        "division",
    )

    /** Raw feed/headline sources are never primary query topics. */
    val RAW_HEADLINE_SOURCES: Set<String> = setOf("hn_algolia", "hn_firebase", "arxiv")

    const val MAX_ENTITY_NAME_WORDS: Int = 5

    private val MULTI_SPACE = Regex("\\s+")
    private val BRACKETED = Regex("[\\[(]([^\\])]*)[\\])]")
    private val EDITION_KEYWORDS = Regex(
        "(?i)\\b(remaster(?:ed)?|deluxe|ultimate|complete|special|expanded|anniversary|" +
            "collector'?s?|limited|bonus|original\\s+soundtrack|soundtrack|motion\\s+picture|" +
            "ost|ep|single|live|acoustic|mono|stereo|explicit|clean|reissue|edition|version|" +
            "chart|billboard|disambiguation|lp|album)\\b",
    )
    private val YEAR_IN_BRACKETS = Regex("^(19|20)\\d{2}$")
    private const val EDITION_BODY =
        "remaster(?:ed)?(?:\\s+\\d{4})?|deluxe(?:\\s+(?:edition|version))?|" +
            "ultimate(?:\\s+edition)?|complete(?:\\s+edition)?|" +
            "special(?:\\s+edition)?|expanded(?:\\s+edition)?|" +
            "anniversary(?:\\s+edition)?|collector'?s?\\s+edition|" +
            "limited(?:\\s+edition)?|bonus(?:\\s+(?:track|version))?|" +
            "original\\s+soundtrack|soundtrack|motion\\s+picture|ost|ep|" +
            "reissue|edition|explicit|clean(?:\\s+version)?|mono|stereo"
    private val TRAILING_DASH_JUNK = Regex(
        "(?i)\\s*[-–—]\\s*(?:$EDITION_BODY|single|lp|live|acoustic)$",
    )
    private val TRAILING_WORD_JUNK = Regex(
        "(?i)\\s+(?:$EDITION_BODY)$",
    )
    private val URL_SCHEME = Regex("(?i)(https?://|www\\.)")
    private val HOSTNAME_LIKE = Regex("(?i)^[a-z0-9][a-z0-9-]*(\\.[a-z0-9][a-z0-9-]*)+$")
    private val DOMAIN_IN_TEXT = Regex(
        "(?i)\\b[a-z0-9][a-z0-9-]*\\.(?:com|org|net|io|dev|app|ai|co|tv|me|gg|" +
            "info|edu|gov|uk|de|fr|jp|ru|pl|online|site|xyz|ly|be|us|ca)\\b",
    )
    private val PUNCTUATION_RUN = Regex("[!?*#@~^_=+`$%]{2,}|\\.{2,}")
    private val BARE_YEAR = Regex("^(?:19|20)\\d{2}$")
    private val RAW_ID = Regex("(?i)^(?:[a-z]{1,4}\\d{4,}|q\\d{2,}|[a-z]+[-_]\\d{5,})$")
    private val WORD_SPLIT = Regex("[^\\p{L}\\p{N}']+")
    private val TRAILING_ARTICLE = Regex("(?i)\\s+(?:a|an|the|of|and|or)$")
    private val BROKEN_CONTRACTION = Regex("\\b([A-Za-z]+)\\s+([tTsSdDmM])\\b")

    private val stripCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val queryableBaseCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val queryPhraseCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val urlOrDomainCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val bareYearOrCodeCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val punctuationSpamCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val screenCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val nonEnglishCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private const val MAX_GUARD_CACHE = 40_000

    /** Drops query-guard caches on memory pressure. */
    fun clearCaches() {
        stripCache.clear()
        queryableBaseCache.clear()
        queryPhraseCache.clear()
        urlOrDomainCache.clear()
        bareYearOrCodeCache.clear()
        punctuationSpamCache.clear()
        screenCache.clear()
        nonEnglishCache.clear()
        wordCountCache.clear()
    }

    fun stripEditionJunk(raw: String): String {
        if (raw.isEmpty()) return ""
        stripCache[raw]?.let { return it }
        val computed = stripEditionJunkUncached(raw)
        if (stripCache.size < MAX_GUARD_CACHE) stripCache.putIfAbsent(raw, computed)
        return computed
    }

    private fun stripEditionJunkUncached(raw: String): String {
        var text = EntityTextPolicy.collapseWhitespace(raw).trim()
        if (text.isEmpty()) return ""
        // Remove benign edition/soundtrack/disambiguation parentheticals in a loop.
        if (text.indexOf('(') >= 0 || text.indexOf('[') >= 0) {
            var bracketChanged = true
            while (bracketChanged) {
                bracketChanged = false
                val next = BRACKETED.replace(text) { match ->
                    val inner = match.groupValues[1].trim()
                    if (EDITION_KEYWORDS.containsMatchIn(inner) || YEAR_IN_BRACKETS.matches(inner)) {
                        bracketChanged = true
                        " "
                    } else {
                        match.value
                    }
                }
                text = EntityTextPolicy.collapseWhitespace(next).trim()
                if (text.isEmpty()) return EntityTextPolicy.collapseWhitespace(raw).trim()
            }
        }
        // Remove trailing "- EP", "Deluxe Edition", "(Remastered)"-style junk.
        // Dash forms may carry single/live/acoustic markers; bare word forms stay
        // conservative so real short titles ("The Album", "Live") are not mangled.
        var changed = true
        while (changed) {
            changed = false
            val next = TRAILING_DASH_JUNK.replace(text, "")
                .let { TRAILING_WORD_JUNK.replace(it, "") }
                .let { EntityTextPolicy.collapseWhitespace(it) }
                .trim()
            if (next.isNotEmpty() && next != text) {
                text = next
                changed = true
            }
        }
        var stripped = text.trimEnd('-', '–', '—', ':', ',').trim()
        // Never leave dangling articles/conjunctions after edition stripping.
        val lastSpace = stripped.lastIndexOf(' ')
        if (lastSpace > 0) {
            val tail = stripped.substring(lastSpace + 1).lowercase()
            if (tail == "a" || tail == "an" || tail == "the" || tail == "of" ||
                tail == "and" || tail == "or"
            ) {
                stripped = stripped.substring(0, lastSpace).trim()
            }
        }
        // Repair broken whitespace-apostrophe contractions from legacy data.
        if (stripped.contains(' ')) {
            val parts = stripped.split(' ')
            var contractFixed = false
            val rebuilt = StringBuilder(stripped.length)
            var i = 0
            while (i < parts.size) {
                val part = parts[i]
                if (i + 1 < parts.size && part.isNotEmpty() &&
                    part.all { it.isLetter() } &&
                    parts[i + 1].length == 1 && parts[i + 1][0].lowercaseChar() in "tsdm"
                ) {
                    if (rebuilt.isNotEmpty()) rebuilt.append(' ')
                    rebuilt.append(part).append('\'').append(parts[i + 1])
                    contractFixed = true
                    i += 2
                } else {
                    if (rebuilt.isNotEmpty()) rebuilt.append(' ')
                    rebuilt.append(part)
                    i++
                }
            }
            if (contractFixed) stripped = rebuilt.toString()
        }
        return stripped.ifEmpty { EntityTextPolicy.collapseWhitespace(raw).trim() }
    }

    private val CURLY_APOSTROPHE = Regex("[\u2018\u2019\u02BC]")
    private val WIRE_PUNCT = Regex("[^\\p{L}\\p{N}\\s'\\-\\.]")
    private val SPACES = Regex("\\s+")
    private val FOREIGN_STOP_WORDS: Set<String> = setOf(
        "wahrheit", "oder", "pflicht", "nicht", "avec", "pour", "muy", "não", "nao", "nach",
        "über", "uber", "était", "etait", "sont", "mejores", "melhores", "desde", "hasta",
        "ventana", "amore", "amour", "vive", "détail", "detail", "società", "societa",
        "calcistica", "hola", "buenos", "buenas", "bonjour", "merci", "noche", "corazón",
        "corazon", "música", "musica", "canción", "cancion", "sueño", "sueno", "coeur", "rêve",
        "reve", "giorno", "notte", "domani", "perché", "perche", "anche", "della", "delle",
        "degli", "molto", "tutto", "questa", "questo", "il", "lo", "gli", "una", "uno", "les",
        "des", "une", "dans", "avec", "sans", "pourquoi", "comment", "quand", "très", "tres",
        "também", "tambem", "você", "voce", "não", "está", "estao", "são", "sao", "accro",
        "jueding", "hulin", "zui", "qiang", "shengji", "xiao", "xia", "jiao", "jiang", "jiong",
        "zhong", "guo", "qiu", "huan", "zhang", "zhao", "zhou", "zhu", "zhi", "zhe", "chen",
        "cheng", "wang", "weng", "feng", "sheng", "ming", "ting", "ying", "yong",
    )

    private val FOREIGN_STOP = Regex(
        "(?i)(?:^|\\s)(wahrheit|oder|pflicht|nicht|avec|pour|muy|não|nao|nach|über|uber|était|etait|sont|" +
            "mejores|melhores|desde|hasta|ventana|amore|amour|vive|détail|detail|società|societa|" +
            "calcistica|hola|buenos|buenas|bonjour|merci|noche|corazón|corazon|música|musica|canción|" +
            "cancion|sueño|sueno|coeur|rêve|reve|giorno|notte|domani|perché|perche|anche|della|delle|" +
            "degli|molto|tutto|questa|questo|il|lo|gli|una|uno|les|des|une|dans|avec|sans|pourquoi|" +
            "comment|quand|très|tres|também|tambem|você|voce|não|está|estao|são|sao|" +
            "accro|jueding|hulin|zui|qiang|shengji|xiao|xia|jiao|jiang|jiong|zhong|guo|qiu|huan|zhang|zhao|zhou|zhu|" +
            "zhi|zhe|chen|cheng|wang|weng|feng|sheng|ming|ting|ying|yong)(?:$|\\s)",
    )
    private val FOREIGN_ELISION = Regex("(?i)(?:^|\\s)(?:l|d|j|c|n|s|qu)'[\\p{L}]")
    private val NON_ASCII_LATIN = Regex("[\\u00C0-\\u024F]")
    private val ROMANIZED_FOREIGN = Regex(
        "(?i)(?:^|\\s)(?:zh|ky[auo]|gy[auo]|tsu|dzu|([a-z]{3,4})\\1(?:$|\\s)|" +
            "[a-z]*ou[a-z]*ou[a-z]*|[a-z]*q(?!u)[a-z]*|x(?:i|u|iao|ia|in|x|ue|uan)[a-z]*|" +
            "jue[a-z]*|zh[a-z]+|yi|wu|yu)(?:$|\\s)",
    )
    private val MIXED_SCRIPT = Regex(".*[\\p{IsLatin}].*[\\p{IsCyrillic}\\p{IsGreek}\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsArabic}\\p{IsHebrew}\\p{IsHangul}\\p{IsDevanagari}].*|.*[\\p{IsCyrillic}\\p{IsGreek}\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsArabic}\\p{IsHebrew}\\p{IsHangul}\\p{IsDevanagari}].*[\\p{IsLatin}].*")
    private val TEST_OR_CODE = Regex("(?i)^(?:test|demo|sample|example)[-_ ]|\\blorem\\b|\\b\\d{4,}\\b")
    private val NSFW_TERMS = Regex("(?i)\\b(?:bigger book of breasts|sexual quest|porn|nsfw|onlyfans|hentai|big breasts|naked|nude|sex tape|erotic)\\b")
    private val ACADEMIC_TERMS = Regex("(?i)\\b(?:journal of|proceedings of|transactions on|conservation and biology|bibliography of|herpetological\\b)")

    /**
     * Common English nouns/verbs/adjectives that collide with generic entity
     * names ("Logic", "Max", "Panic", "Pop", "XD", "Home", "Love", ...).
     * A one-word generic homograph is never a useful discovery topic; it is
     * screened from entity seeds/queries while keeping multi-word fallback
     * topics such as "home canning" intact.
     */
    val GENERIC_HOMOGRAPH_WORDS: Set<String> = setOf(
        "logic", "max", "panic", "pop", "xd", "nothing", "something", "anything",
        "everything", "random", "unknown", "test", "demo", "sample", "example",
        "one", "next", "alone", "never", "again", "all", "any", "some", "none",
        "yes", "true", "false", "error", "null", "status", "support", "general",
        "free", "now", "here", "there", "what", "when", "where", "why", "how",
        "who", "this", "that", "these", "those", "it", "its", "he", "she", "they",
        "we", "you", "i", "me", "my", "your", "our", "his", "her", "their", "them",
        "us", "am", "is", "are", "was", "were", "be", "been", "being", "do", "does",
        "did", "done", "have", "has", "had", "will", "would", "shall", "should",
        "can", "could", "may", "might", "must", "today", "tonight", "tomorrow",
        "yesterday", "morning", "evening", "summer", "winter", "spring", "autumn",
        "fall", "north", "south", "east", "west",
    )

    /**
     * Lowercase wire query preserving searchable punctuation (apostrophes,
     * in-word hyphens, decimal points) so "Pandora's Tower", "A-10 Attack",
     * "Charlotte's Foot", "We Shouldn’t Party" and "24.000 Baci" survive.
     */
    fun toQueryPhrase(raw: String): String {
        if (raw.isEmpty()) return ""
        queryPhraseCache[raw]?.let { return it }
        val stripped = stripEditionJunk(raw)
        val out = StringBuilder(stripped.length)
        for (c in stripped) {
            val normalized = when (c) {
                '\u2018', '\u2019', '\u02BC' -> '\''
                else -> c
            }
            if (normalized == '\'' || normalized == '-' || normalized == '.' ||
                normalized == ' ' || normalized == '\t' || normalized == '\n' ||
                normalized == '\r' || normalized == '\u000B' || normalized == '\u000C' ||
                normalized.isLetterOrDigit()
            ) {
                out.append(normalized)
            } else {
                out.append(' ')
            }
        }
        val wired = EntityTextPolicy.collapseWhitespace(out.toString())
            .trim()
            .trim('-', '.')
            .lowercase()
        if (queryPhraseCache.size < MAX_GUARD_CACHE) queryPhraseCache.putIfAbsent(raw, wired)
        return wired
    }

    fun looksNonEnglish(text: String): Boolean {
        if (text.isEmpty()) return false
        nonEnglishCache[text]?.let { return it }
        val result = FOREIGN_STOP.containsMatchIn(text) ||
            FOREIGN_ELISION.containsMatchIn(text) ||
            ROMANIZED_FOREIGN.containsMatchIn(text) ||
            NON_ASCII_LATIN.containsMatchIn(text) ||
            hasNonLatinScript(text)
        if (nonEnglishCache.size < MAX_GUARD_CACHE) nonEnglishCache.putIfAbsent(text, result)
        return result
    }

    private fun hasForeignElision(lower: String): Boolean {
        var i = 0
        while (i < lower.length) {
            val c = lower[i]
            if (c == '\'') {
                val prevStart = if (i >= 2 && lower[i - 1] == 'u' && lower[i - 2] == 'q') i - 2 else i - 1
                if (prevStart >= 0 && lower[prevStart] in "ldjcnsq" &&
                    (prevStart == 0 || lower[prevStart - 1].isWhitespace()) &&
                    i + 1 < lower.length && lower[i + 1].isLetter()
                ) {
                    return true
                }
            }
            i++
        }
        return false
    }

    private fun hasRomanizedForeign(lower: String): Boolean {
        // Fast majority path: ASCII Latin words with no pinyin-like digraphs/patterns.
        if (lower.any { it.code > 127 }) return ROMANIZED_FOREIGN.containsMatchIn(lower)
        if (lower.indexOf('q') >= 0 && lower.indexOf("qu") < 0) return true
        val tokens = EntityTextPolicy.tokenList(lower)
        for (token in tokens) {
            if (token.length >= 2 && (
                    token == "yi" || token == "wu" || token == "yu" ||
                        token.startsWith("zh") || token.startsWith("jue") ||
                        token.startsWith("xiao") || token.startsWith("xin") ||
                        token.startsWith("xia") || token.startsWith("xue") ||
                        token.startsWith("xua") || token.startsWith("xui") ||
                        token.startsWith("zh")
                    )
            ) {
                return true
            }
            if (token.length >= 6 && token.substring(0, 3) == token.substring(3, 6)) return true
        }
        return false
    }

    /**
     * Pre-7.5b non-English check kept for deterministic fallback selection
     * compatibility: the frozen pure-fallback benchmark must stay byte-identical.
     */
    private val FOREIGN_STOP_LEGACY = Regex(
        "(?i)(?:^|\\s)(wahrheit|oder|pflicht|nicht|avec|pour|muy|não|nach|über|était|sont|mejores|melhores|" +
            "desde|hasta|ventana|amore|amour|vive|détail|società|calcistica|hola|buenos|bonjour|merci|" +
            "noche|corazón|corazon|música|musica|canción|cancion|sueño|coeur|rêve|reve|amour|" +
            "giorno|notte|domani|perché|perche|anche|della|delle|degli|molto|tutto|questa|questo)(?:$|\\s)",
    )

    fun looksNonEnglishLegacy(text: String): Boolean =
        FOREIGN_STOP_LEGACY.containsMatchIn(text) ||
            FOREIGN_ELISION.containsMatchIn(text) ||
            hasNonLatinScript(text)

    fun isMixedScript(text: String): Boolean {
        var sawLatin = false
        var sawOther = false
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (!Character.isLetter(cp)) continue
            when (Character.UnicodeScript.of(cp)) {
                Character.UnicodeScript.LATIN -> sawLatin = true
                Character.UnicodeScript.CYRILLIC,
                Character.UnicodeScript.GREEK,
                Character.UnicodeScript.HAN,
                Character.UnicodeScript.HIRAGANA,
                Character.UnicodeScript.KATAKANA,
                Character.UnicodeScript.ARABIC,
                Character.UnicodeScript.HEBREW,
                Character.UnicodeScript.HANGUL,
                Character.UnicodeScript.DEVANAGARI,
                -> sawOther = true
                else -> Unit
            }
            if (sawLatin && sawOther) return true
        }
        return false
    }

    fun hasNonLatinScript(text: String): Boolean =
        text.any { ch -> ch.isLetter() && ch.code > 0x024F }

    fun isTestOrCodeJunk(text: String): Boolean = TEST_OR_CODE.containsMatchIn(text)
    fun isNsfwQuery(text: String): Boolean = NSFW_TERMS.containsMatchIn(text)
    fun isAcademicQuery(text: String): Boolean = ACADEMIC_TERMS.containsMatchIn(text)

    /** True when the entity/query name is a single generic-noun homograph. */
    fun isGenericHomographName(raw: String): Boolean {
        val key = EntityTextPolicy.normalizeName(stripEditionJunk(raw))
        return key.isNotEmpty() && key in GENERIC_HOMOGRAPH_WORDS
    }

    /**
     * True when a generated wire query is junk/unsafe/non-target-language.
     * [menuOwned] marks the user's own Menu topic/combos as proper nouns so
     * language heuristics (e.g. a name containing "q" not followed by "u")
     * cannot drop an enabled menu item; junk/NSFW/blacklist safety still runs.
     */
    fun screenGeneratedQuery(
        query: String,
        allowedLanguages: Collection<String> = emptyList(),
        menuOwned: Boolean = false,
    ): Boolean {
        val cacheKey = (if (allowedLanguages.isEmpty()) query else
            allowedLanguages.joinToString(",") + "\u001f" + query) +
            if (menuOwned) "\u001fmenu" else ""
        screenCache[cacheKey]?.let { return it }
        val screened = screenGeneratedQueryUncached(query, allowedLanguages, menuOwned)
        if (screenCache.size < MAX_GUARD_CACHE) screenCache.putIfAbsent(cacheKey, screened)
        return screened
    }

    private fun screenGeneratedQueryUncached(
        query: String,
        allowedLanguages: Collection<String>,
        menuOwned: Boolean = false,
    ): Boolean {
        val clean = query.trim()
        if (clean.isEmpty()) return false
        if (hasNonLatinScript(clean)) {
            if (isMixedScript(clean)) return false
            if (allowedLanguages.isEmpty() ||
                allowedLanguages.all { it == "en" || it.startsWith("en-") }
            ) return false
        }
        if (TEST_OR_CODE.containsMatchIn(clean)) return false
        if (NSFW_TERMS.containsMatchIn(clean)) return false
        if (ACADEMIC_TERMS.containsMatchIn(clean)) return false
        if (isGenericHomographName(clean)) return false
        if (clean.none { it.isLetter() }) return false
        val allowed = allowedLanguages
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
        // The default feed profile ("all languages" / empty list) still generates
        // English discovery queries; only an explicit non-English language filter
        // opts into foreign-language seeding. Screen accented Latin, romanized
        // pinyin/Asian tokens and non-Latin scripts before wire emission.
        val englishOnly = allowed.isEmpty() || allowed.all { it == "en" || it.startsWith("en-") }
        if (!menuOwned) {
            if (englishOnly) {
                if (FOREIGN_STOP.containsMatchIn(clean)) return false
                if (FOREIGN_ELISION.containsMatchIn(clean)) return false
                if (NON_ASCII_LATIN.containsMatchIn(clean)) return false
                if (ROMANIZED_FOREIGN.containsMatchIn(clean)) return false
                if (hasNonLatinScript(clean)) return false
            } else if (!com.example.feeder.language.LanguagePolicy.allowsText(clean, allowed)) {
                return false
            }
        }
        return true
    }

    private val NSFW_TERM_LIST: List<String> = listOf(
        "bigger book of breasts", "sexual quest", "porn", "nsfw", "onlyfans", "hentai",
        "big breasts", "naked", "nude", "sex tape", "erotic",
    )
    private val ACADEMIC_TERM_LIST: List<String> = listOf(
        "journal of", "proceedings of", "transactions on", "conservation and biology",
        "bibliography of", "herpetological",
    )

    private fun containsAnyTerm(lower: String, terms: List<String>): Boolean {
        for (term in terms) {
            var from = 0
            while (true) {
                val idx = lower.indexOf(term, from)
                if (idx < 0) break
                val beforeOk = idx == 0 || !lower[idx - 1].isLetterOrDigit()
                val after = idx + term.length
                val afterOk = after >= lower.length || !lower[after].isLetterOrDigit()
                if (beforeOk && afterOk) return true
                from = idx + 1
            }
        }
        return false
    }

    private fun looksLikeTestOrCode(lower: String): Boolean {
        for (prefix in listOf("test", "demo", "sample", "example")) {
            if (lower.startsWith(prefix) && lower.length > prefix.length &&
                lower[prefix.length] in "-_ "
            ) return true
        }
        // \blorem\b
        var from = 0
        while (true) {
            val idx = lower.indexOf("lorem", from)
            if (idx < 0) break
            val beforeOk = idx == 0 || !lower[idx - 1].isLetterOrDigit()
            val after = idx + 5
            val afterOk = after >= lower.length || !lower[after].isLetterOrDigit()
            if (beforeOk && afterOk) return true
            from = idx + 5
        }
        // \b\d{4,}\b
        var i = 0
        while (i < lower.length) {
            if (lower[i].isDigit()) {
                val start = i
                while (i < lower.length && lower[i].isDigit()) i++
                val beforeOk = start == 0 || !lower[start - 1].isLetterOrDigit()
                val afterOk = i >= lower.length || !lower[i].isLetterOrDigit()
                if (i - start >= 4 && beforeOk && afterOk) return true
            } else {
                i++
            }
        }
        return false
    }

    fun isRawHeadlineSource(source: String): Boolean =
        source.trim().lowercase() in RAW_HEADLINE_SOURCES

    fun isUrlOrDomain(raw: String): Boolean {
        urlOrDomainCache[raw]?.let { return it }
        val text = raw.trim()
        val result = if (text.isEmpty()) {
            false
        } else {
            URL_SCHEME.containsMatchIn(text) ||
                HOSTNAME_LIKE.matches(text) ||
                DOMAIN_IN_TEXT.containsMatchIn(text)
        }
        if (urlOrDomainCache.size < MAX_GUARD_CACHE) urlOrDomainCache.putIfAbsent(raw, result)
        return result
    }

    fun hasPunctuationSpam(raw: String): Boolean {
        punctuationSpamCache[raw]?.let { return it }
        val text = raw.trim()
        val result = if (text.isEmpty()) {
            true
        } else if (text.any { it == '\n' || it == '\r' || it == '\t' }) {
            true
        } else if (PUNCTUATION_RUN.containsMatchIn(text)) {
            true
        } else {
            val lettersOrDigits = text.count { it.isLetterOrDigit() }
            if (lettersOrDigits == 0) {
                true
            } else {
                val symbols = text.count { !it.isLetterOrDigit() && !it.isWhitespace() }
                symbols >= 4 && symbols * 2 >= text.length
            }
        }
        if (punctuationSpamCache.size < MAX_GUARD_CACHE) punctuationSpamCache.putIfAbsent(raw, result)
        return result
    }

    fun looksLikeBareYearOrCode(raw: String): Boolean {
        bareYearOrCodeCache[raw]?.let { return it }
        val phrase = EntityTextPolicy.normalizeName(stripEditionJunk(raw))
        val result = if (phrase.isEmpty()) {
            true
        } else if (BARE_YEAR.matches(phrase)) {
            true
        } else if (phrase.all { it.isDigit() }) {
            true
        } else {
            val compact = raw.trim()
            if (RAW_ID.matches(compact)) {
                true
            } else {
                compact.none { it.isWhitespace() } &&
                    compact.any { it.isDigit() } &&
                    compact.count { it.isDigit() } >= 4 &&
                    compact.length <= 12
            }
        }
        if (bareYearOrCodeCache.size < MAX_GUARD_CACHE) bareYearOrCodeCache.putIfAbsent(raw, result)
        return result
    }

    private val wordCountCache = java.util.concurrent.ConcurrentHashMap<String, Int>()

    fun wordCount(text: String): Int {
        if (text.length <= 200) {
            wordCountCache[text]?.let { return it }
            val count = EntityTextPolicy.tokenCount(text, allowApostrophe = true)
            if (wordCountCache.size < 40_000) wordCountCache.putIfAbsent(text, count)
            return count
        }
        return EntityTextPolicy.tokenCount(text, allowApostrophe = true)
    }

    /**
     * True when [entity] is clean enough to be a primary query topic (seed or target).
     * Rejects raw HN/arXiv entities, URLs/domains, years/raw ids, punctuation spam,
     * overly long titles and implausible/gibberish strings.
     */
    fun isQueryableEntity(
        entity: EntityRecord,
        disallowedNormalizedNames: Set<String> = emptySet(),
    ): Boolean {
        val cacheKey = entity.source + '\u001f' + entity.name + '\u001f' + entity.normalizedName
        val base = queryableBaseCache[cacheKey] ?: run {
            val ok = isQueryableEntityBase(entity)
            if (queryableBaseCache.size < MAX_GUARD_CACHE) {
                queryableBaseCache.putIfAbsent(cacheKey, ok)
            }
            ok
        }
        if (!base) return false
        if (disallowedNormalizedNames.isEmpty()) return true
        val phrase = toQueryPhrase(entity.name)
        if (phrase in disallowedNormalizedNames) return false
        if (entity.normalizedName in disallowedNormalizedNames) return false
        return true
    }

    private fun isQueryableEntityBase(entity: EntityRecord): Boolean {
        if (isRawHeadlineSource(entity.source)) return false
        val rawName = entity.name.trim()
        if (rawName.isEmpty()) return false
        if (isUrlOrDomain(rawName)) return false
        if (hasPunctuationSpam(rawName)) return false
        if (looksLikeBareYearOrCode(rawName)) return false
        val stripped = stripEditionJunk(rawName)
        if (isUrlOrDomain(stripped)) return false
        val phrase = toQueryPhrase(rawName)
        if (phrase.isEmpty()) return false
        if (isTestOrCodeJunk(phrase) || isNsfwQuery(phrase) || isAcademicQuery(phrase)) return false
        if (isGenericHomographName(phrase)) return false
        val words = wordCount(phrase)
        if (words <= 0 || words > MAX_ENTITY_NAME_WORDS) return false
        if (!QueryMixPolicy.isPlausibleQuery(phrase)) return false
        return true
    }
}

/** Kind/category -> domain/suffix category mapping shared by query generation. */
object EntityDomainPolicy {
    private val domainCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun clearCaches() {
        domainCache.clear()
    }

    fun domainFor(entity: EntityRecord): String {
        val cacheKey = entity.kind + '\u001f' + entity.categories.joinToString(",")
        domainCache[cacheKey]?.let { return it }
        val computed = domainForUncached(entity)
        if (domainCache.size < 10_000) domainCache.putIfAbsent(cacheKey, computed)
        return computed
    }

    private fun domainForUncached(entity: EntityRecord): String {
        val cats = entity.categories.map { it.lowercase() }
        fun hasAny(vararg keys: String): Boolean =
            keys.any { key -> cats.any { it.contains(key) } }

        return when (entity.kind) {
            EntityKinds.GAME -> "Gaming"
            EntityKinds.MUSIC_ARTIST, EntityKinds.ALBUM -> "Music"
            EntityKinds.TV_SHOW, EntityKinds.FILM, EntityKinds.ANIME -> "Film & TV"
            EntityKinds.BOOK -> "Books & Words"
            EntityKinds.ATHLETE, EntityKinds.TEAM -> "Sports & Movement"
            EntityKinds.SCIENCE -> "Science"
            EntityKinds.TECH -> "Tech"
            EntityKinds.HISTORY -> "History"
            EntityKinds.PLACE -> "Travel & Places"
            EntityKinds.CREATOR -> when {
                hasAny("music") -> "Music"
                hasAny("game") -> "Gaming"
                hasAny("anime", "tv", "film") -> "Film & TV"
                hasAny("book") -> "Books & Words"
                hasAny("sport") -> "Sports & Movement"
                hasAny("science") -> "Science"
                hasAny("tech", "programming") -> "Tech"
                hasAny("history") -> "History"
                else -> "Creators"
            }
            EntityKinds.TOPIC -> when {
                hasAny("music") -> "Music"
                hasAny("game") -> "Gaming"
                hasAny("anime", "tv", "film") -> "Film & TV"
                hasAny("book") -> "Books & Words"
                hasAny("sport") -> "Sports & Movement"
                hasAny("science") -> "Science"
                hasAny("tech", "programming") -> "Tech"
                hasAny("history") -> "History"
                hasAny("place") -> "Travel & Places"
                else -> "Topics"
            }
            else -> "General"
        }
    }

    fun preferredKindsFor(category: String): List<String> {
        val raw = EntityTextPolicy.collapseWhitespace(category.trim().lowercase())
        if (raw.isEmpty()) return emptyList()
        val canonical = TopicSuffixPolicy.normalizeCategory(raw) ?: raw
        return when (canonical.lowercase()) {
            "gaming", "games", "game", "video games", "esports" -> listOf(EntityKinds.GAME)
            "music" -> listOf(EntityKinds.MUSIC_ARTIST, EntityKinds.ALBUM)
            "film & tv", "movies & tv", "tv & film", "film", "tv", "movies", "cinema" ->
                listOf(EntityKinds.TV_SHOW, EntityKinds.FILM, EntityKinds.ANIME)
            "books & words", "books", "literature", "writing", "anime" ->
                if (canonical.lowercase() == "anime") {
                    listOf(EntityKinds.ANIME, EntityKinds.TV_SHOW, EntityKinds.FILM)
                } else {
                    listOf(EntityKinds.BOOK)
                }
            "sports & movement", "sports", "sport", "movement", "outdoors", "outdoor" ->
                listOf(EntityKinds.TEAM, EntityKinds.ATHLETE)
            "science", "everyday physics", "astronomy", "food science" ->
                listOf(EntityKinds.SCIENCE, EntityKinds.TECH)
            "tech", "engineering", "electronics", "programming", "computers", "technology",
            "tech & gadgets", "gadgets", "machines & workshop" ->
                listOf(EntityKinds.TECH, EntityKinds.CREATOR)
            "history", "geography", "archaeology" ->
                listOf(EntityKinds.HISTORY, EntityKinds.PLACE, EntityKinds.TOPIC)
            "travel & places", "travel", "places" ->
                listOf(EntityKinds.PLACE, EntityKinds.TOPIC)
            "creators", "creators / people", "people" -> listOf(EntityKinds.CREATOR)
            "topics" -> listOf(EntityKinds.TOPIC)
            else -> emptyList()
        }
    }
}
