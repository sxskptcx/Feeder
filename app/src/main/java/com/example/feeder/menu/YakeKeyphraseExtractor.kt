package com.example.feeder.menu

import com.example.feeder.language.LanguageDetector
import com.example.feeder.language.LanguagePolicy
import com.example.feeder.storage.EvidencePolicy
import com.example.feeder.storage.StoredEatEvent
import java.util.Locale
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Configuration for [YakeKeyphraseExtractor].
 *
 * Defaults mirror YAKE!'s 1-3 gram window and keep position influence mild for
 * one-line feed titles so a bland opener does not beat a distinctive topic later
 * in the title.
 */
data class YakeKeyphraseConfig(
    /** Maximum candidate n-gram length (YAKE! default is 1-3 grams). */
    val maxNgramSize: Int = 3,
    /** Maximum number of keyphrases returned by one extraction. */
    val topN: Int = 10,
    /** Context window (in tokens) on each side used for WRel co-occurrence diversity. */
    val windowSize: Int = 5,
    /** Normalized Levenshtein similarity at/above which near-duplicates collapse. */
    val dedupThreshold: Double = 0.85,
    /** Optional explicit BCP-47-ish language; blank = detect from text, English fallback. */
    val languageCode: String = "",
    /** Dampens position advantage for single-sentence/short titles. */
    val shortTextPositionDampening: Boolean = true,
    /** Remaining weight of within-title position when dampening is enabled (0..1). */
    val shortTextPositionWeight: Double = 0.25,
    /** Hard cap on normalized phrase length in characters. */
    val maxPhraseChars: Int = 80,
    /** Whether single-token candidates are returned alongside multi-word phrases. */
    val includeSingleWords: Boolean = true,
    /** Maximum evidence tags folded into one [StoredEatEvent] extraction. */
    val maxTagsPerEat: Int = 12,
)

/**
 * Per-feature diagnostics for one extracted keyphrase (useful in tests/debugging).
 *
 * These are the candidate-level aggregates of the five YAKE! features. For
 * multi-word candidates [ExtractedKeyphrase.score] is the YAKE! composed score
 * over the constituent term scores, so it is not necessarily a direct
 * re-evaluation of these aggregated fields.
 */
data class KeyphraseFeatures(
    /** Capitalized mid-sentence / acronym ratio over occurrences (higher = better). */
    val wCase: Double,
    /** Position feature (lower = earlier/better). */
    val wPos: Double,
    /** Term frequency normalized by mean + std (higher = better). */
    val wFreq: Double,
    /** Context-relatedness diversity (lower = more cohesive/better). */
    val wRel: Double,
    /** Fraction of document sentences containing the phrase (higher = better). */
    val wDifSentence: Double,
    /** Raw median position before position-feature transform/dampening. */
    val rawPosition: Double,
)

/**
 * One extracted keyphrase with unambiguous ordering metadata.
 *
 * [score] is the standard YAKE! candidate score where **lower is better**.
 * [relevance] is the monotonic higher-is-better companion (`1 / (1 + score)`),
 * always in `(0, 1]`. Callers in later slices should sort by [score] ascending
 * or [relevance] descending, never the reverse.
 */
data class ExtractedKeyphrase(
    val phrase: String,
    val normalizedPhrase: String,
    val ngramSize: Int,
    /** YAKE! score; LOWER means more important. */
    val score: Double,
    /** Higher-is-better relevance in `(0, 1]`, strictly decreasing with [score]. */
    val relevance: Double,
    val frequency: Int,
    val firstSentenceIndex: Int,
    val language: String,
    val features: KeyphraseFeatures,
) {
    /** Alias for [relevance], matching the normalized higher-is-better `(0, 1]` contract. */
    val normalizedRelevance: Double get() = relevance
}

/**
 * Deterministic, pure-Kotlin YAKE! keyphrase extractor (Campos et al., 2020) with
 * short-text hardening for one-line feed titles.
 *
 * Pipeline:
 *  1. Clean URLs, bare domains, `@handles`, bracketed boilerplate (`[4K]`,
 *     `(Official Video)`) and trailing format suffixes (`Full Album`, `Gameplay`)
 *     while preserving original casing, Unicode letters/diacritics and identifier
 *     compounds (`C++`, `C#`, `v2.1`, `GC-1042`, `ps5`).
 *  2. Split into sentences (respecting abbreviations, decimals/versions and
 *     clause separators) and tokenize Unicode-aware.
 *  3. Generate contiguous 1..[YakeKeyphraseConfig.maxNgramSize] n-grams from raw
 *     sentence tokens, rejecting candidates that start/end with a stopword,
 *     bare number/year or single non-meaningful character. Interior stopwords
 *     stay intact (`Risk of Rain`, `Shadow of the Erdtree`).
 *  4. Score each term with the five YAKE! features `WCase`, `WPos`, `WFreq`,
 *     `WRel`, `WDifSentence` and the lower-is-better YAKE! term score
 *     `H = (WRel * WPos) / (WCase + WFreq / WRel + WDifSentence / WRel)`.
 *     Multi-word candidates use YAKE!'s composed candidate score over their
 *     constituent term scores (with interior stopword adjacency weights).
 *  5. Deduplicate near-identical normalized candidates with normalized
 *     Levenshtein similarity, keeping the better-ranked phrase.
 *
 * No network, no database, no Android framework calls and no new dependencies.
 */
class YakeKeyphraseExtractor(
    val config: YakeKeyphraseConfig = YakeKeyphraseConfig(),
) {

    /** Extracts ranked keyphrases from one text. */
    fun extract(
        text: String,
        languageCode: String? = null,
    ): List<ExtractedKeyphrase> =
        extractInternal(text, languageCode ?: config.languageCode)

    /**
     * Combines an eat's title, description/evidence snippet, evidence tags and
     * hashtags, plus an optional container/subreddit into one document.
     *
     * Creator names are intentionally not folded in (so a creator cannot flood
     * the topic list); duplicate tags are collapsed and boilerplate suffixes are
     * stripped before extraction.
     */
    fun extractFromEat(
        event: StoredEatEvent,
        container: String = "",
    ): List<ExtractedKeyphrase> {
        val evidence = event.evidence
        fun cleanEatText(raw: String): String =
            ThemeSignalPolicy.stripPromoBoilerplate(
                ThemeSignalPolicy.stripClickbaitPhrases(
                    ThemeSignalPolicy.stripAllHashtags(raw),
                ),
            )
        val title = cleanEatText(event.title).trim()
        val description = cleanEatText(evidence?.description.orEmpty()).trim()
        val chapters = evidence?.chapters.orEmpty()
            .map { cleanEatText(it).trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase(Locale.ROOT) }
        val transcript = cleanEatText(evidence?.transcriptSnippet.orEmpty()).trim()
        val tags = LinkedHashSet<String>()
        fun addMeaningfulTag(raw: String) {
            val cleaned = raw.trim().removePrefix("#").trim()
            if (cleaned.isEmpty() || ThemeSignalPolicy.isLowSignalTag(cleaned)) return
            addTag(tags, cleaned)
        }
        evidence?.tags.orEmpty().forEach(::addMeaningfulTag)
        ThemeSignalPolicy.extractMeaningfulHashtags(event.title)
            .forEach(::addMeaningfulTag)
        ThemeSignalPolicy.extractMeaningfulHashtags(evidence?.description.orEmpty())
            .forEach(::addMeaningfulTag)
        val resolvedContainer = resolveContainer(event, container)

        val parts = ArrayList<String>(6)
        if (title.isNotEmpty()) parts += title
        if (chapters.isNotEmpty()) parts += chapters.joinToString(" | ")
        if (transcript.isNotEmpty()) parts += transcript
        if (description.isNotEmpty()) parts += description
        if (resolvedContainer.isNotEmpty()) parts += resolvedContainer
        // Raw hashtags sit last and spam/broad tags were filtered above so they
        // can never dominate keyphrase ranking.
        if (tags.isNotEmpty()) {
            parts += tags.take(config.maxTagsPerEat.coerceAtLeast(0)).joinToString(" | ")
        }

        val languageHint = config.languageCode.ifBlank { evidence?.language.orEmpty() }
        return extractInternal(parts.joinToString("\n"), languageHint, filterPlatformNoise = true)
    }

    /** Batch helper; preserves input order and shares no mutable state. */
    fun extractBatch(
        texts: List<String>,
        languageCode: String? = null,
    ): List<List<ExtractedKeyphrase>> =
        texts.map { extract(it, languageCode) }

    /** Batch helper for stored eat events; preserves input order. */
    fun extractFromEatBatch(events: List<StoredEatEvent>): List<List<ExtractedKeyphrase>> =
        events.map { extractFromEat(it) }

    // ------------------------------------------------------------------
    // Main pipeline
    // ------------------------------------------------------------------

    private fun extractInternal(
        rawText: String,
        languageOverride: String,
        filterPlatformNoise: Boolean = false,
    ): List<ExtractedKeyphrase> {
        if (rawText.isBlank()) return emptyList()
        val language = resolveLanguage(rawText, languageOverride)
        val stopwords = STOPWORDS[language].orEmpty()
        val sentences = prepareSentences(rawText, stopwords, filterPlatformNoise)
        if (sentences.isEmpty()) return emptyList()

        val totalSentences = sentences.size
        val termStats = computeTermStats(sentences)
        val totalTokens = sentences.sumOf { it.tokens.size }
        val uniqueTerms = termStats.size.coerceAtLeast(1)
        val meanTf = totalTokens.toDouble() / uniqueTerms.toDouble()
        var variance = 0.0
        for (stats in termStats.values) {
            val delta = stats.tf - meanTf
            variance += delta * delta
        }
        val stdTf = sqrt(variance / uniqueTerms.toDouble())
        val freqDenominator = (meanTf + stdTf).coerceAtLeast(1e-9)

        val termScores = computeTermScores(
            sentences = sentences,
            termStats = termStats,
            freqDenominator = freqDenominator,
            totalSentences = totalSentences,
        )
        val bigramCounts = buildBigramCounts(sentences)
        val candidates = generateCandidates(sentences, stopwords)
        if (candidates.isEmpty()) return emptyList()

        val scored = ArrayList<ExtractedKeyphrase>(candidates.size)
        for (state in candidates.values) {
            val wRel = candidateWRel(state, config.windowSize.coerceAtLeast(1))
            val wCase = candidateWCase(state, termStats, stopwords)
            val wFreq = state.occurrences.size.toDouble() / freqDenominator
            val wDifSentence = state.sentenceIndices.size.toDouble() / totalSentences.toDouble()
            val rawPosition = median(state.occurrences.map { it.position })
            val wPos = positionFeature(
                rawPosition = rawPosition,
                sentenceCount = totalSentences,
                dampening = config.shortTextPositionDampening,
                weight = config.shortTextPositionWeight,
            )
            val denominator = (
                wCase + (wFreq / wRel) + (wDifSentence / wRel)
            ).coerceAtLeast(1e-9)
            val score = if (state.ngramSize == 1) {
                termScores[state.normalized]?.score ?: ((wRel * wPos) / denominator)
            } else {
                composedScore(
                    state = state,
                    termScores = termScores,
                    termStats = termStats,
                    bigramCounts = bigramCounts,
                    stopwords = stopwords,
                )
            }
            val relevance = relevanceFromScore(score)
            scored += ExtractedKeyphrase(
                phrase = state.phrase,
                normalizedPhrase = state.normalized,
                ngramSize = state.ngramSize,
                score = score,
                relevance = relevance,
                frequency = state.occurrences.size,
                firstSentenceIndex = state.sentenceIndices.minOrNull() ?: 0,
                language = language,
                features = KeyphraseFeatures(
                    wCase = wCase,
                    wPos = wPos,
                    wFreq = wFreq,
                    wRel = wRel,
                    wDifSentence = wDifSentence,
                    rawPosition = rawPosition,
                ),
            )
        }

        val ordered = scored.sortedWith(KEYPHRASE_ORDER)
        val topN = config.topN
        if (topN <= 0) return emptyList()
        val selected = ArrayList<ExtractedKeyphrase>(minOf(topN, ordered.size))
        for (candidate in ordered) {
            if (selected.size >= topN) break
            val duplicate = selected.any { kept ->
                normalizedLevenshteinSimilarity(candidate.normalizedPhrase, kept.normalizedPhrase) >=
                    config.dedupThreshold
            }
            if (!duplicate) selected += candidate
        }
        return selected
    }

    private fun resolveLanguage(text: String, override: String): String {
        val explicit = LanguagePolicy.normalizeCode(override)
        if (explicit.isNotEmpty()) return explicit
        val detected = LanguagePolicy.normalizeCode(LanguageDetector.detect(text))
        return detected.ifEmpty { DEFAULT_LANGUAGE }
    }

    private fun addTag(target: MutableSet<String>, raw: String) {
        val cleaned = raw.trim().removePrefix("#").trim()
        if (cleaned.isEmpty()) return
        if (target.size >= config.maxTagsPerEat.coerceAtLeast(0)) return
        val key = cleaned.lowercase(Locale.ROOT)
        if (target.none { it.lowercase(Locale.ROOT) == key }) target += cleaned
    }

    private fun resolveContainer(event: StoredEatEvent, explicit: String): String {
        fun cleanContainer(raw: String): String {
            val name = raw.trim().removePrefix("r/").removePrefix("R/").trim()
            if (name.isEmpty() || ThemeSignalPolicy.isMetaSubreddit(name)) return ""
            return name
        }
        if (explicit.isNotBlank()) return cleanContainer(explicit)
        val evidence = event.evidence
        val context = evidence?.platformContext?.trim().orEmpty()
        if (context.startsWith("r/", ignoreCase = true)) {
            return cleanContainer(context.drop(2))
        }
        if (event.platform.equals("REDDIT", ignoreCase = true) && SUBREDDIT_NAME.matches(context)) {
            return cleanContainer(context)
        }
        val extra = evidence?.platformExtras.orEmpty().entries
            .firstOrNull { it.key.equals("subreddit", ignoreCase = true) }
            ?.value
            ?.trim()
            .orEmpty()
        return cleanContainer(extra)
    }

    // ------------------------------------------------------------------
    // Sentences, tokens, preprocessing
    // ------------------------------------------------------------------

    private data class RawToken(
        val surface: String,
        val normalized: String,
        val isAcronym: Boolean,
    )

    private data class Token(
        val surface: String,
        val normalized: String,
        val isAcronym: Boolean,
        val isProperNoun: Boolean,
        val isStopword: Boolean,
    )

    private data class Sentence(
        val index: Int,
        val tokens: List<Token>,
    )

    private fun prepareSentences(
        rawText: String,
        stopwords: Set<String>,
        filterPlatformNoise: Boolean = false,
    ): List<Sentence> {
        val cleaned = preClean(rawText)
        val sentenceStrings = splitSentences(cleaned)
        val sentences = ArrayList<Sentence>(sentenceStrings.size)
        for (sentenceText in sentenceStrings) {
            val rawTokens = tokenize(sentenceText)
            if (rawTokens.isEmpty()) continue
            val collapsed = ArrayList<RawToken>(rawTokens.size)
            for (raw in rawTokens) {
                if (filterPlatformNoise && isPlatformNoiseToken(raw.normalized)) continue
                if (collapsed.lastOrNull()?.normalized != raw.normalized) collapsed += raw
            }
            if (collapsed.isEmpty()) continue
            val tokens = collapsed.mapIndexed { index, raw ->
                Token(
                    surface = raw.surface,
                    normalized = raw.normalized,
                    isAcronym = raw.isAcronym,
                    isProperNoun = isProperNoun(raw.surface, index),
                    isStopword = raw.normalized in stopwords || raw.normalized in FORMAT_NOISE,
                )
            }
            sentences += Sentence(sentences.size, tokens)
        }
        return sentences
    }

    private fun isPlatformNoiseToken(normalized: String): Boolean =
        ThemeSignalPolicy.isPlatformNoiseToken(normalized) ||
            ThemeSignalPolicy.isMetaSubredditToken(normalized) ||
            normalized in CTA_NOISE_TOKENS

    private fun preClean(raw: String): String {
        var text = raw.replace("\r\n", "\n").replace('\r', '\n')
        text = URL_REGEX.replace(text, " ")
        text = WWW_REGEX.replace(text, " ")
        text = DOMAIN_REGEX.replace(text, " ")
        text = HANDLE_REGEX.replace(text, " ")
        text = BRACKET_REGEX.replace(text) { match ->
            val inner = match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
            val words = BASIC_WORD_REGEX.findAll(inner)
                .map { it.value.lowercase(Locale.ROOT) }
                .toList()
            if (words.isNotEmpty() && words.all { it in BRACKET_BOILERPLATE }) " " else match.value
        }
        return text
    }

    private fun splitSentences(text: String): List<String> {
        val result = ArrayList<String>()
        val current = StringBuilder()
        fun flush() {
            val cleaned = stripTrailingBoilerplate(current.toString().trim())
            if (cleaned.isNotEmpty()) result += cleaned
            current.setLength(0)
        }

        var index = 0
        while (index < text.length) {
            val char = text[index]
            when {
                char == '\n' || char == '|' || char == ';' -> {
                    flush()
                    index++
                }
                char == ':' -> {
                    if (index + 1 < text.length && text[index + 1].isWhitespace()) {
                        flush()
                    } else {
                        current.append(char)
                    }
                    index++
                }
                char == '—' || char == '–' || char == '-' -> {
                    if (isSpacedSeparator(text, index)) {
                        flush()
                    } else {
                        current.append(char)
                    }
                    index++
                }
                char == '.' || char == '!' || char == '?' ||
                    char == '。' || char == '！' || char == '？' -> {
                    when {
                        char == '.' && isNonBoundaryDot(text, index) -> {
                            current.append(char)
                            index++
                        }
                        char == '.' && index + 1 < text.length && text[index + 1] == '.' -> {
                            // Ellipsis: wait for the final period before splitting.
                            current.append(char)
                            index++
                        }
                        else -> {
                            var next = index + 1
                            while (next < text.length &&
                                (text[next] == char ||
                                    (char == '.' && text[next] == '.'))
                            ) {
                                next++
                            }
                            flush()
                            index = next
                        }
                    }
                }
                else -> {
                    current.append(char)
                    index++
                }
            }
        }
        flush()
        return result
    }

    private fun isSpacedSeparator(text: String, index: Int): Boolean {
        val before = index > 0 && text[index - 1].isWhitespace()
        val after = index + 1 < text.length && text[index + 1].isWhitespace()
        return before && after
    }

    private fun isNonBoundaryDot(text: String, index: Int): Boolean {
        if (index > 0 && text[index - 1] == '.') return true
        if (index + 1 < text.length && text[index + 1] == '.') return true
        // Decimals/versions (6.5, v2.1) and unspaced dotted tokens.
        if (index + 1 < text.length && (text[index + 1].isLetterOrDigit() || text[index + 1] == '’')) {
            return true
        }
        if (index > 0 && text[index - 1].isDigit() && index + 1 < text.length && text[index + 1].isDigit()) {
            return true
        }
        // Abbreviations and initials before the dot.
        var start = index - 1
        while (start >= 0 && (text[start].isLetter() || text[start] == '.')) start--
        val token = text.substring(start + 1, index).trim('.')
        if (token.isEmpty()) return false
        val lower = token.lowercase(Locale.ROOT)
        if (lower in ABBREVIATIONS) return true
        if (token.length == 1 && token[0].isLetter()) return true
        if (token.contains('.') && token.all { it.isLetter() || it == '.' }) return true
        return false
    }

    private fun stripTrailingBoilerplate(raw: String): String {
        var text = raw.trim().trimEnd('.', ',', ';', ':', '-', '—', '–', '|', ' ')
        var changed = true
        while (changed && text.isNotEmpty()) {
            changed = false
            val lower = text.lowercase(Locale.ROOT)
            for (phrase in TRAILING_BOILERPLATE) {
                if (lower == phrase) {
                    text = ""
                    changed = true
                    break
                }
                if (lower.endsWith(" $phrase")) {
                    text = text.dropLast(phrase.length + 1)
                        .trimEnd('.', ',', ';', ':', '-', '—', '–', '|', ' ')
                    changed = true
                    break
                }
            }
        }
        return text
    }

    private fun tokenize(sentence: String): List<RawToken> {
        val result = ArrayList<RawToken>()
        for (match in TOKEN_REGEX.findAll(sentence)) {
            var surface = match.value
            if (surface.startsWith("#") && surface.length > 1) surface = surface.substring(1)
            if (surface.isEmpty()) continue
            if (isAllCjk(surface) && surface.codePointCount(0, surface.length) > 1) {
                var offset = 0
                while (offset < surface.length) {
                    val codePoint = surface.codePointAt(offset)
                    val part = String(Character.toChars(codePoint))
                    result += makeRawToken(part)
                    offset += Character.charCount(codePoint)
                }
            } else {
                result += makeRawToken(surface)
            }
        }
        return result
    }

    private fun makeRawToken(surface: String): RawToken {
        val normalized = surface.replace('’', '\'').lowercase(Locale.ROOT)
        val letters = surface.filter { it.isLetter() }
        val isAcronym = letters.length >= 2 && letters.all { it.isUpperCase() }
        return RawToken(surface = surface, normalized = normalized, isAcronym = isAcronym)
    }

    private fun isProperNoun(surface: String, tokenIndex: Int): Boolean {
        if (tokenIndex == 0) return false
        val first = surface.firstOrNull() ?: return false
        if (!first.isUpperCase()) return false
        if (surface.none { it.isLowerCase() }) return false
        return surface.any { it.isLetter() }
    }

    // ------------------------------------------------------------------
    // Candidate generation
    // ------------------------------------------------------------------

    private class TermStats {
        var tf: Int = 0
        var properCount: Int = 0
        var acronymCount: Int = 0
        val occurrences: MutableList<Pair<Sentence, Int>> = ArrayList()
    }

    private data class TermScore(
        val score: Double,
        val wCase: Double,
        val wPos: Double,
        val wFreq: Double,
        val wRel: Double,
        val wDifSentence: Double,
    )

    private data class CandidateOccurrence(
        val sentence: Sentence,
        val start: Int,
        val length: Int,
        val position: Double,
    )

    private class CandidateState(
        val normalized: String,
        val phrase: String,
        val ngramSize: Int,
        val termKeys: List<String>,
        val occurrences: MutableList<CandidateOccurrence> = ArrayList(),
        val sentenceIndices: MutableSet<Int> = LinkedHashSet(),
    )

    private fun computeTermStats(sentences: List<Sentence>): Map<String, TermStats> {
        val stats = HashMap<String, TermStats>()
        for (sentence in sentences) {
            for ((tokenIndex, token) in sentence.tokens.withIndex()) {
                val term = stats.getOrPut(token.normalized) { TermStats() }
                term.tf++
                if (token.isAcronym) term.acronymCount++
                if (token.isProperNoun) term.properCount++
                term.occurrences += sentence to tokenIndex
            }
        }
        return stats
    }

    private fun computeTermScores(
        sentences: List<Sentence>,
        termStats: Map<String, TermStats>,
        freqDenominator: Double,
        totalSentences: Int,
    ): Map<String, TermScore> {
        val result = HashMap<String, TermScore>(termStats.size)
        val windowSize = config.windowSize.coerceAtLeast(1)
        for ((key, stats) in termStats) {
            if (stats.tf <= 0) continue
            val occurrences = stats.occurrences.map { (sentence, tokenIndex) ->
                val denom = (sentence.tokens.size - 1).coerceAtLeast(1)
                CandidateOccurrence(
                    sentence = sentence,
                    start = tokenIndex,
                    length = 1,
                    position = sentence.index +
                        if (sentence.tokens.size <= 1) 0.0 else tokenIndex.toDouble() / denom,
                )
            }
            val sentenceIndices = occurrences.mapTo(LinkedHashSet()) { it.sentence.index }
            val wRel = contextWRel(occurrences, windowSize)
            val wCase = (stats.properCount + stats.acronymCount).toDouble() / stats.tf
            val wFreq = stats.tf.toDouble() / freqDenominator
            val wDifSentence = sentenceIndices.size.toDouble() / totalSentences
            val rawPosition = median(occurrences.map { it.position })
            val wPos = positionFeature(
                rawPosition = rawPosition,
                sentenceCount = totalSentences,
                dampening = config.shortTextPositionDampening,
                weight = config.shortTextPositionWeight,
            )
            val denominator = (wCase + wFreq / wRel + wDifSentence / wRel).coerceAtLeast(1e-9)
            val score = (wRel * wPos) / denominator
            result[key] = TermScore(
                score = score,
                wCase = wCase,
                wPos = wPos,
                wFreq = wFreq,
                wRel = wRel,
                wDifSentence = wDifSentence,
            )
        }
        return result
    }

    private fun buildBigramCounts(sentences: List<Sentence>): Map<String, Int> {
        val counts = HashMap<String, Int>()
        for (sentence in sentences) {
            val tokens = sentence.tokens
            for (index in 0 until tokens.size - 1) {
                val key = bigramKey(tokens[index].normalized, tokens[index + 1].normalized)
                counts[key] = (counts[key] ?: 0) + 1
            }
        }
        return counts
    }

    private fun bigramKey(left: String, right: String): String = "$left\u0000$right"

    private fun composedScore(
        state: CandidateState,
        termScores: Map<String, TermScore>,
        termStats: Map<String, TermStats>,
        bigramCounts: Map<String, Int>,
        stopwords: Set<String>,
    ): Double {
        var sumH = 0.0
        var prodH = 1.0
        val keys = state.termKeys
        for (index in keys.indices) {
            val key = keys[index]
            val stopword = key in stopwords || key in FORMAT_NOISE
            if (!stopword) {
                val termScore = termScores[key]?.score ?: continue
                sumH += termScore
                prodH *= termScore
            } else {
                var probability = 1.0
                if (index > 0) {
                    val previous = keys[index - 1]
                    val previousTf = termStats[previous]?.tf?.coerceAtLeast(1) ?: 1
                    val edge = bigramCounts[bigramKey(previous, key)] ?: 0
                    probability *= edge.toDouble() / previousTf.toDouble()
                } else {
                    probability = 0.0
                }
                if (index < keys.lastIndex) {
                    val next = keys[index + 1]
                    val nextTf = termStats[next]?.tf?.coerceAtLeast(1) ?: 1
                    val edge = bigramCounts[bigramKey(key, next)] ?: 0
                    probability *= edge.toDouble() / nextTf.toDouble()
                } else {
                    probability = 0.0
                }
                val adjustment = 1.0 - probability.coerceIn(0.0, 1.0)
                prodH *= 1.0 + adjustment
                sumH -= adjustment
            }
        }
        val tf = state.occurrences.size.coerceAtLeast(1).toDouble()
        return prodH / ((sumH + 1.0).coerceAtLeast(1e-9) * tf)
    }

    private fun generateCandidates(
        sentences: List<Sentence>,
        stopwords: Set<String>,
    ): Map<String, CandidateState> {
        val maxNgramSize = config.maxNgramSize.coerceIn(1, 6)
        val maxChars = config.maxPhraseChars.coerceAtLeast(1)
        val candidates = LinkedHashMap<String, CandidateState>()
        for (sentence in sentences) {
            val tokens = sentence.tokens
            val sentenceLength = tokens.size
            for (start in tokens.indices) {
                val maxLength = minOf(maxNgramSize, sentenceLength - start)
                for (length in 1..maxLength) {
                    if (length == 1 && !config.includeSingleWords) continue
                    val end = start + length
                    val slice = tokens.subList(start, end)
                    if (!isValidCandidate(slice, stopwords, maxChars)) continue
                    val normalized = slice.joinToString(" ") { it.normalized }
                    if (normalized.length > maxChars) continue
                    val phrase = slice.joinToString(" ") { it.surface }
                    val position = if (sentenceLength <= 1) {
                        0.0
                    } else {
                        start.toDouble() / (sentenceLength - 1).toDouble()
                    }
                    val state = candidates.getOrPut(normalized) {
                        CandidateState(
                            normalized = normalized,
                            phrase = phrase,
                            ngramSize = length,
                            termKeys = slice.map { it.normalized },
                        )
                    }
                    state.occurrences += CandidateOccurrence(
                        sentence = sentence,
                        start = start,
                        length = length,
                        position = sentence.index + position,
                    )
                    state.sentenceIndices += sentence.index
                }
            }
        }
        return candidates
    }

    private fun isValidCandidate(
        slice: List<Token>,
        stopwords: Set<String>,
        maxChars: Int,
    ): Boolean {
        val first = slice.first()
        val last = slice.last()
        if (isEdgeInvalid(first, stopwords)) return false
        if (isEdgeInvalid(last, stopwords)) return false
        if (slice.none { token -> token.normalized.any { it.isLetter() } }) return false
        if (slice.all { it.isStopword }) return false
        val normalizedLength = slice.sumOf { it.normalized.length } + (slice.size - 1)
        if (normalizedLength > maxChars) return false
        return true
    }

    private fun isEdgeInvalid(token: Token, stopwords: Set<String>): Boolean {
        val normalized = token.normalized
        if (normalized in stopwords || normalized in FORMAT_NOISE) return true
        if (normalized in EMPTY_EDGE_TOKENS) return true
        if (BARE_NUMBER_REGEX.matches(normalized)) return true
        if (normalized.length == 1 && !isCjkChar(normalized[0])) return true
        if (normalized.none { it.isLetter() }) return true
        return false
    }

    private fun candidateWCase(
        state: CandidateState,
        termStats: Map<String, TermStats>,
        stopwords: Set<String>,
    ): Double {
        val contentKeys = state.termKeys.filter { it !in stopwords && it !in FORMAT_NOISE }
        val keys = if (contentKeys.isNotEmpty()) contentKeys else state.termKeys
        if (keys.isEmpty()) return 0.0
        var total = 0.0
        for (key in keys) {
            val stats = termStats[key] ?: continue
            if (stats.tf <= 0) continue
            total += (stats.properCount + stats.acronymCount).toDouble() / stats.tf.toDouble()
        }
        return (total / keys.size.toDouble()).coerceIn(0.0, 1.0)
    }

    private fun candidateWRel(state: CandidateState, windowSize: Int): Double =
        contextWRel(state.occurrences, windowSize)

    private fun contextWRel(
        occurrences: List<CandidateOccurrence>,
        windowSize: Int,
    ): Double {
        if (occurrences.isEmpty()) return 1.0
        val leftSet = HashSet<String>()
        val rightSet = HashSet<String>()
        var leftTotal = 0
        var rightTotal = 0
        for (occurrence in occurrences) {
            val tokens = occurrence.sentence.tokens
            val start = occurrence.start
            val end = occurrence.start + occurrence.length
            val leftStart = maxOf(0, start - windowSize)
            for (index in leftStart until start) {
                leftSet += tokens[index].normalized
                leftTotal++
            }
            val rightEnd = minOf(tokens.size, end + windowSize)
            for (index in end until rightEnd) {
                rightSet += tokens[index].normalized
                rightTotal++
            }
        }
        // Diversity is measured as the fraction of distinct neighbors on each
        // side. A side with no context gets a neutral 0.5 so sentence-initial
        // phrases are not artificially rewarded for having no left context.
        val leftDiversity = if (leftTotal == 0) {
            0.5
        } else {
            leftSet.size.toDouble() / leftTotal.toDouble()
        }
        val rightDiversity = if (rightTotal == 0) {
            0.5
        } else {
            rightSet.size.toDouble() / rightTotal.toDouble()
        }
        return 1.0 + (leftDiversity + rightDiversity) / 2.0
    }

    private fun positionFeature(
        rawPosition: Double,
        sentenceCount: Int,
        dampening: Boolean,
        weight: Double,
    ): Double {
        val effective = if (sentenceCount <= 1 && dampening) {
            val clampedWeight = weight.coerceIn(0.0, 1.0)
            0.5 + (rawPosition - 0.5) * clampedWeight
        } else {
            rawPosition
        }
        val inner = ln(3.0 + effective.coerceAtLeast(0.0))
        return ln(inner).coerceAtLeast(1e-9)
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) {
            sorted[middle]
        } else {
            (sorted[middle - 1] + sorted[middle]) / 2.0
        }
    }

    companion object {
        const val DEFAULT_LANGUAGE: String = "en"

        /**
         * Higher-is-better monotonic companion to the lower-is-better YAKE! score.
         * Strictly decreasing and always in `(0, 1]` for positive scores.
         */
        fun relevanceFromScore(score: Double): Double {
            if (!score.isFinite() || score <= 0.0) return 1.0
            return 1.0 / (1.0 + score)
        }

        /** Normalized Levenshtein similarity in `0.0..1.0` (1.0 = identical). */
        fun normalizedLevenshteinSimilarity(a: String, b: String): Double {
            if (a == b) return 1.0
            val maxLength = maxOf(a.length, b.length)
            if (maxLength == 0) return 0.0
            val distance = levenshteinDistance(a, b)
            return (1.0 - distance.toDouble() / maxLength.toDouble()).coerceIn(0.0, 1.0)
        }

        private fun levenshteinDistance(a: String, b: String): Int {
            if (a.isEmpty()) return b.length
            if (b.isEmpty()) return a.length
            var previous = IntArray(b.length + 1) { it }
            var current = IntArray(b.length + 1)
            for (i in 1..a.length) {
                current[0] = i
                val aChar = a[i - 1]
                for (j in 1..b.length) {
                    val cost = if (aChar == b[j - 1]) 0 else 1
                    current[j] = minOf(
                        current[j - 1] + 1,
                        previous[j] + 1,
                        previous[j - 1] + cost,
                    )
                }
                val swap = previous
                previous = current
                current = swap
            }
            return previous[b.length]
        }

        private val KEYPHRASE_ORDER: Comparator<ExtractedKeyphrase> = compareBy(
            { it.score },
            { -it.frequency },
            { -it.ngramSize },
            { it.normalizedPhrase },
        )

        private val SUBREDDIT_NAME = Regex("^[A-Za-z0-9_]{2,32}$")
        private val CTA_NOISE_TOKENS: Set<String> = setOf(
            "subscribe", "subscribed", "giveaway", "promocode", "sponsored",
            "patreon", "notifications", "clickbait", "notclickbait", "fyp",
            "foryou", "foryoupage", "viral", "slay", "fr", "frfr", "pov", "til",
            "shorts", "reels", "trending", "explore",
        )
        private val BARE_NUMBER_REGEX = Regex("^[0-9]+(?:[.,:/-][0-9]+)*$")
        private val EMPTY_EDGE_TOKENS = setOf("_", "+", "#", "-", ".", "'")

        // ------------------------------------------------------------------
        // Preprocessing patterns
        // ------------------------------------------------------------------

        private val URL_REGEX = Regex("(?i)\\b(?:https?://|ftp://)\\S+")
        private val WWW_REGEX = Regex("(?i)\\bwww\\.\\S+")
        private val DOMAIN_REGEX = Regex(
            "(?i)\\b[a-z0-9][a-z0-9-]*(?:\\.[a-z0-9][a-z0-9-]*)+\\." +
                "(?:com|org|net|io|dev|app|ai|co|tv|me|gg|info|edu|gov|uk|de|fr|jp|ru|pl|" +
                "online|site|xyz|ly|be|us|ca|so|sh|to|cc|link|pro|tech|store|science|blog|" +
                "news|wiki|world|game|games|fm|mil|int)\\b(?:/\\S*)?",
        )
        private val HANDLE_REGEX = Regex("(?<![\\p{L}\\p{N}_])@[\\p{L}\\p{N}_]+")
        private val BRACKET_REGEX = Regex("\\(([^)]*)\\)|\\[([^\\]]*)\\]|\\{([^}]*)\\}|【([^】]*)】")
        private val BASIC_WORD_REGEX = Regex("[\\p{L}\\p{N}]+")
        private val TOKEN_REGEX = Regex(
            "[#]?[\\p{L}\\p{M}\\p{N}]+(?:[.'’\\-][\\p{L}\\p{M}\\p{N}]+)*(?:[+#]+)?",
        )

        private val ABBREVIATIONS: Set<String> = setOf(
            "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "vs", "etc", "eg", "ie",
            "no", "fig", "vol", "ch", "approx", "dept", "inc", "ltd", "co", "u.s", "u.k",
            "e.g", "i.e", "a.m", "p.m", "ph.d", "mt", "ft", "ave", "blvd", "rd", "jan",
            "feb", "mar", "apr", "jun", "jul", "aug", "sep", "sept", "oct", "nov", "dec",
        )

        private val BRACKET_BOILERPLATE: Set<String> = setOf(
            "official", "video", "music", "audio", "lyric", "lyrics", "hd", "4k", "8k",
            "1080p", "720p", "60fps", "full", "album", "ep", "single", "live",
            "performance", "remastered", "remaster", "mv", "m/v", "320kbps", "clip",
            "trailer", "teaser", "hq", "high", "quality", "explicit", "version",
        )

        private val TRAILING_BOILERPLATE: List<String> = listOf(
            "official music video",
            "official lyric video",
            "official video",
            "official audio",
            "music video",
            "lyric video",
            "lyrics video",
            "full album",
            "full episode",
            "full gameplay",
            "full playthrough",
            "full movie",
            "full story",
            "full video",
            "full run",
            "in 4k",
            "in hd",
            "let's play",
            "lets play",
            "1080p", "720p", "60fps", "4k", "8k", "hd",
            "official", "gameplay", "walkthrough", "playthrough", "tutorial",
            "guide", "review", "reaction", "highlights", "compilation",
            "trailer", "teaser", "explained", "storytime", "remastered",
            "remaster", "audio", "video", "tour", "run",
        ).sortedByDescending { it.length }

        /** Format/boilerplate tokens rejected at candidate edges (kept only if interior). */
        private val FORMAT_NOISE: Set<String> = setOf(
            "official", "video", "videos", "audio", "lyric", "lyrics", "hd", "4k", "8k",
            "1080p", "720p", "60fps", "trailer", "teaser", "clip", "clips", "shorts",
            "gameplay", "walkthrough", "playthrough", "letsplay", "tutorial", "tutorials",
            "guide", "guides", "review", "reviews", "reaction", "highlights", "compilation",
            "explained", "storytime", "story", "stories", "episode", "episodes",
            "remastered", "remaster", "full", "album", "albums", "tour", "tours",
            "run", "runs",
        )

        private fun isCjkChar(char: Char): Boolean {
            val code = char.code
            return code in 0x3040..0x30FF ||
                code in 0x3400..0x4DBF ||
                code in 0x4E00..0x9FFF ||
                code in 0xAC00..0xD7AF ||
                code in 0x1100..0x11FF
        }

        private fun isAllCjk(text: String): Boolean {
            if (text.isEmpty()) return false
            var offset = 0
            while (offset < text.length) {
                val cp = text.codePointAt(offset)
                val isCjk = when (cp) {
                    in 0x3040..0x30FF,
                    in 0x3400..0x4DBF,
                    in 0x4E00..0x9FFF,
                    in 0xAC00..0xD7AF,
                    in 0x1100..0x11FF,
                    in 0x20000..0x2FA1F,
                    -> true
                    else -> false
                }
                if (!isCjk) return false
                offset += Character.charCount(cp)
            }
            return true
        }

        // ------------------------------------------------------------------
        // Compact offline stopword sets for core LanguageCatalog languages.
        // Unsupported languages fall back to an empty set; YAKE!'s WRel
        // co-occurrence signal still separates topics from common words.
        // ------------------------------------------------------------------

        private val STOPWORDS: Map<String, Set<String>> = mapOf(
            "en" to setOf(
                "a", "an", "the", "and", "or", "but", "if", "then", "else", "of", "to", "in",
                "on", "at", "by", "for", "with", "from", "as", "into", "onto", "over", "under",
                "about", "above", "after", "before", "between", "during", "through", "without",
                "within", "along", "across", "around", "against", "upon", "is", "are", "was",
                "were", "be", "been", "being", "am", "do", "does", "did", "done", "have",
                "has", "had", "having", "will", "would", "shall", "should", "can", "could",
                "may", "might", "must", "i", "me", "my", "mine", "we", "us", "our", "ours",
                "you", "your", "yours", "he", "him", "his", "she", "her", "hers", "it", "its",
                "they", "them", "their", "theirs", "this", "that", "these", "those", "who",
                "whom", "whose", "which", "what", "when", "where", "why", "how", "all", "any",
                "both", "each", "few", "more", "most", "other", "some", "such", "no", "nor",
                "not", "only", "own", "same", "so", "than", "too", "very", "just", "also",
                "s", "t", "you're", "it's", "let's", "lets", "vs", "versus", "via", "per",
            ),
            "sk" to setOf(
                "a", "i", "v", "vo", "na", "do", "od", "po", "pod", "pre", "s", "sa", "z",
                "zo", "že", "je", "sú", "bol", "bola", "bolo", "byť", "nie", "to", "ten",
                "tá", "tie", "tento", "táto", "toto", "ja", "ty", "on", "ona", "my", "vy",
                "oni", "ako", "čo", "kto", "kde", "kedy", "prečo", "lebo", "ale", "alebo",
                "tiež", "ešte", "už", "len", "veľmi", "najlepšie", "najlepší", "momenty",
                "všetkých", "ktoré", "ktorý", "ktorá", "jeho", "jej", "ich", "aj", "by",
                "som", "si", "sme", "ste", "však", "preto",
            ),
            "cs" to setOf(
                "a", "i", "v", "ve", "na", "do", "od", "po", "pod", "pro", "s", "se", "z",
                "ze", "že", "je", "jsou", "byl", "byla", "bylo", "být", "není", "to", "ten",
                "ta", "ty", "tento", "tato", "toto", "já", "ty", "on", "ona", "my", "vy",
                "oni", "jak", "co", "kdo", "kde", "kdy", "proč", "protože", "ale", "nebo",
                "také", "ještě", "už", "jen", "velmi", "nejlepší", "momenty", "sezóny",
                "této", "postavit", "které", "který", "která", "jeho", "její", "jejich",
                "také", "však", "proto",
            ),
            "de" to setOf(
                "der", "die", "das", "den", "dem", "des", "und", "ist", "sind", "war",
                "waren", "nicht", "ein", "eine", "einen", "einem", "einer", "eines", "mit",
                "für", "auf", "aus", "bei", "nach", "von", "zu", "zum", "zur", "im", "am",
                "beim", "vom", "ich", "du", "er", "sie", "es", "wir", "ihr", "mein", "dein",
                "sehr", "wie", "was", "wer", "wo", "wann", "warum", "aber", "oder", "auch",
                "noch", "nur", "schon", "jetzt", "immer", "mehr", "als", "man", "sich",
                "wird", "werden", "wurde", "haben", "hat", "hatte", "kann", "können",
                "muss", "sollen", "dass", "ob", "wenn", "weil", "um", "bis", "durch",
                "gegen", "ohne", "unter", "über", "vor", "zwischen", "seit", "während",
                "wegen", "trotz",
            ),
            "es" to setOf(
                "el", "la", "los", "las", "un", "una", "unos", "unas", "que", "de", "del",
                "y", "e", "o", "u", "en", "por", "con", "para", "mi", "mis", "tu", "tus",
                "su", "sus", "es", "son", "está", "están", "era", "fue", "ser", "como",
                "pero", "más", "muy", "también", "cuando", "donde", "porque", "este", "esta",
                "estos", "estas", "ese", "esa", "hay", "no", "sí", "al", "lo", "le", "les",
                "se", "me", "te", "nos", "os", "mejores", "momentos", "temporada", "a",
                "ellos", "ellas", "nosotros", "vosotros", "yo", "tú", "él", "ella", "cual",
                "quien", "sin", "sobre", "entre", "hasta", "desde", "hacia", "durante",
                "contra", "según", "tampoco", "ya", "solo", "sólo", "todo", "todos", "toda",
                "todas", "otro", "otra", "otros", "otras", "mismo", "misma", "cada", "algo",
                "nada", "nadie", "alguien", "cualquier",
            ),
            "fr" to setOf(
                "le", "la", "les", "un", "une", "des", "du", "de", "et", "est", "sont",
                "était", "être", "pour", "dans", "que", "qui", "quoi", "pas", "je", "tu",
                "il", "elle", "on", "nous", "vous", "ils", "elles", "avec", "sans", "sur",
                "sous", "au", "aux", "ce", "cette", "ces", "mais", "ou", "où", "comment",
                "pourquoi", "quand", "très", "plus", "mon", "ma", "mes", "ton", "ta", "tes",
                "son", "sa", "ses", "meilleures", "meilleur", "meilleure", "meilleurs",
                "astuces", "amis", "à", "se", "ne", "ça", "cela", "ceci", "leur", "leurs",
                "nos", "vos", "notre", "votre", "aussi", "comme", "encore", "déjà",
                "toujours", "jamais", "bien", "tout", "tous", "toute", "toutes", "autre",
                "autres", "même", "mêmes", "entre", "vers", "chez", "par", "avant", "après",
                "pendant", "depuis", "si", "non", "oui",
            ),
            "pl" to setOf(
                "i", "w", "we", "na", "z", "ze", "do", "od", "po", "pod", "nad", "dla",
                "o", "a", "ale", "lub", "że", "jest", "są", "był", "była", "było", "być",
                "nie", "się", "to", "ten", "ta", "te", "ci", "my", "wy", "oni", "on",
                "ona", "ja", "ty", "mój", "moja", "twój", "jak", "co", "kto", "gdzie",
                "kiedy", "dlaczego", "bardzo", "też", "jeszcze", "już", "tylko", "przez",
                "przy", "między", "najlepsze", "momenty", "tego", "wszystkich", "za", "ku",
                "podczas", "oraz", "albo", "czy", "taka", "takie", "tacy", "który", "która",
                "które", "których", "gdy", "gdyż", "bo", "więc", "aby", "żeby", "jeśli",
                "jeżeli", "tak", "taki", "także", "również", "wiele", "kilka", "jeden",
                "dwa", "trzy",
            ),
            "it" to setOf(
                "il", "lo", "la", "i", "gli", "le", "un", "uno", "una", "che", "di",
                "del", "della", "dei", "delle", "e", "è", "sono", "era", "per", "con",
                "non", "in", "su", "sul", "sulla", "da", "dal", "dalla", "al", "alla",
                "ai", "alle", "questo", "questa", "questi", "queste", "come", "ma", "più",
                "molto", "anche", "quando", "dove", "perché", "mio", "mia", "tuo", "tua",
                "suo", "sua", "noi", "voi", "loro", "migliori", "momenti", "stagione",
            ),
            "pt" to setOf(
                "o", "a", "os", "as", "um", "uma", "uns", "umas", "que", "de", "do", "da",
                "dos", "das", "e", "em", "no", "na", "nos", "nas", "para", "com", "por",
                "pelo", "pela", "não", "meu", "minha", "seu", "sua", "é", "são", "era",
                "foi", "ser", "como", "mas", "mais", "muito", "também", "quando", "onde",
                "porque", "este", "esta", "isso", "isto", "ao", "aos", "à", "às", "se",
                "me", "te", "melhores", "momentos", "temporada",
            ),
            "nl" to setOf(
                "de", "het", "een", "en", "van", "is", "zijn", "was", "waren", "dat", "die",
                "op", "te", "ik", "je", "jij", "hij", "zij", "ze", "wij", "we", "jullie",
                "niet", "met", "voor", "naar", "bij", "aan", "uit", "om", "als", "maar",
                "of", "ook", "nog", "wel", "geen", "wat", "wie", "waar", "wanneer", "waarom",
                "hoe", "mijn", "jouw", "deze", "dit", "beste", "seizoen", "vrienden",
            ),
        )
    }
}
