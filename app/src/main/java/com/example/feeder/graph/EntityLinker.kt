package com.example.feeder.graph

import androidx.sqlite.SQLiteException
import com.example.feeder.discovery.QueryMixPolicy
import com.example.feeder.menu.ThemeSignalPolicy
import com.example.feeder.preference.MenuMatcher
import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.EvidencePolicy
import com.example.feeder.storage.StoredEatEvent
import kotlinx.coroutines.CancellationException

/** Provenance labels for where a linked entity's span was found. */
object EntityLinkSources {
    const val TITLE = "title"
    const val EVIDENCE = "evidence"
    const val CREATOR = "creator"
    const val SUBREDDIT = "subreddit"
    const val TAG = "tag"
    const val DESCRIPTION = "description"
    const val CHAPTERS = "chapters"
    const val TRANSCRIPT = "transcript"
}

/** How strongly a linked entity's surface span matched its graph record. */
object EntityLinkMatchTypes {
    const val EXACT_NAME = "exact_name"
    const val EXACT_ALIAS = "exact_alias"
    const val FTS_PHRASE = "fts_phrase"
    const val FTS_TOKENS = "fts_tokens"
}

/**
 * Typed eat/metadata input for [EntityLinker].
 *
 * The explicit fields cover feed metadata and evidence cards; [fromEat] maps a persisted
 * [StoredEatEvent] (including its optional [EatEvidence]) without changing the storage schema.
 */
data class EntityLinkInput(
    val title: String = "",
    val creator: String = "",
    val channel: String = "",
    val platform: String = "",
    val source: String = "",
    val subreddit: String = "",
    val container: String = "",
    val hashtags: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val description: String = "",
    val snippet: String = "",
    val chapters: List<String> = emptyList(),
    val transcriptSnippet: String = "",
    val categories: List<String> = emptyList(),
    val evidence: EatEvidence? = null,
    val pageUrl: String = "",
) {
    companion object {
        /** Maps one stored eat event (and its optional evidence card) into linker input. */
        fun fromEat(event: StoredEatEvent, source: String = ""): EntityLinkInput {
            val evidence = event.evidence
            val identity = EvidencePolicy.platformIdentity(event.pageUrl)
            val context = evidence?.platformContext?.takeIf { it.isNotBlank() } ?: identity.context
            val subreddit = when {
                context.startsWith("r/", ignoreCase = true) -> context
                event.platform.equals("REDDIT", ignoreCase = true) && context.isNotBlank() -> context
                else -> ""
            }
            val hashtags = EvidencePolicy.hashtags(
                "${event.title}\n${evidence?.description.orEmpty()}",
            )
            return EntityLinkInput(
                title = event.title,
                creator = event.creator,
                platform = event.platform,
                source = source,
                subreddit = subreddit,
                container = context,
                hashtags = hashtags,
                tags = evidence?.tags.orEmpty(),
                description = evidence?.description.orEmpty(),
                chapters = evidence?.chapters.orEmpty(),
                transcriptSnippet = evidence?.transcriptSnippet.orEmpty(),
                categories = evidence?.categories.orEmpty(),
                evidence = evidence,
                pageUrl = event.pageUrl,
            )
        }
    }
}

/** One graph entity linked from an eat, with ranked confidence and provenance. */
data class LinkedEntity(
    val entityId: Long,
    val name: String,
    val normalizedName: String,
    val kind: String,
    val domain: String,
    val categories: List<String>,
    val popularityScore: Double,
    val releaseYear: Int?,
    val source: String,
    val matchedSpan: String,
    val matchSource: String,
    val matchType: String,
    val confidence: Double,
    val scoreBreakdown: Map<String, Double>,
)

/** Threshold and bound knobs for [EntityLinker]. */
data class EntityLinkerConfig(
    val minConfidence: Double = 0.45,
    val singleTokenMinConfidence: Double = 0.60,
    val maxResultsPerInput: Int = 8,
    val maxSpansPerInput: Int = 128,
    val exactLookupLimit: Int = 32,
    val ftsLookupLimit: Int = 16,
)

/**
 * Deterministic, pure-read eat/evidence -> graph entity linker over [EntityGraphCore].
 *
 * The linker issues only indexed exact `normalized_name` lookups and FTS5 `searchEntities`
 * queries (same stable `CROSS JOIN` plan as Phase 3.1/3.2), caches identical normalized
 * lookups inside one [linkBatch] call, bounds spans/results, excludes raw news/headline
 * and URL/domain entities, boosts exact name/alias matches far above BM25, and uses
 * lightweight metadata/evidence context cues only for deterministic kind disambiguation.
 *
 * Missing, closed, uninitialized or empty databases return empty lists cleanly
 * (`SQLiteException` is caught; `CancellationException` is always rethrown).
 */
class EntityLinker(
    private val core: EntityGraphCore,
    private val config: EntityLinkerConfig = EntityLinkerConfig(),
) {

    /** Links one typed input to ranked graph entities. */
    fun link(
        input: EntityLinkInput,
        minConfidence: Double = config.minConfidence,
        maxResults: Int = config.maxResultsPerInput,
    ): List<LinkedEntity> =
        linkAll(listOf(input), LookupCache(), minConfidence, maxResults).firstOrNull().orEmpty()

    /** Links one stored eat event using [EntityLinkInput.fromEat]. */
    fun linkEat(
        event: StoredEatEvent,
        source: String = "",
        minConfidence: Double = config.minConfidence,
        maxResults: Int = config.maxResultsPerInput,
    ): List<LinkedEntity> =
        link(EntityLinkInput.fromEat(event, source), minConfidence, maxResults)

    /** Links a batch, sharing normalized lookup caches across all inputs. */
    fun linkBatch(
        inputs: List<EntityLinkInput>,
        minConfidence: Double = config.minConfidence,
        maxResults: Int = config.maxResultsPerInput,
    ): List<List<LinkedEntity>> {
        if (inputs.isEmpty()) return emptyList()
        return linkAll(inputs, LookupCache(), minConfidence, maxResults)
    }

    /** Links a batch of stored eat events, sharing one lookup cache. */
    fun linkEatBatch(
        events: List<StoredEatEvent>,
        source: String = "",
        minConfidence: Double = config.minConfidence,
        maxResults: Int = config.maxResultsPerInput,
    ): List<List<LinkedEntity>> =
        linkBatch(events.map { EntityLinkInput.fromEat(it, source) }, minConfidence, maxResults)

    private fun linkAll(
        inputs: List<EntityLinkInput>,
        cache: LookupCache,
        minConfidence: Double,
        maxResults: Int,
    ): List<List<LinkedEntity>> {
        if (inputs.isEmpty()) return emptyList()
        return try {
            if (!core.hasEntities()) return List(inputs.size) { emptyList() }
            val threshold = minConfidence.coerceIn(0.0, 0.99)
            val cap = maxResults.coerceIn(1, 32)
            inputs.map { input -> linkOne(input, cache, threshold, cap) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SQLiteException) {
            List(inputs.size) { emptyList() }
        } catch (_: Exception) {
            // Closed/unready host or driver state: callers get a clean empty result.
            List(inputs.size) { emptyList() }
        }
    }

    private fun linkOne(
        input: EntityLinkInput,
        cache: LookupCache,
        minConfidence: Double,
        maxResults: Int,
    ): List<LinkedEntity> {
        val chunks = buildChunks(input)
        if (chunks.isEmpty()) return emptyList()
        val noisyInput = isNoisyInput(input)
        val context = buildContext(input)
        val spans = extractSpans(chunks).take(config.maxSpansPerInput.coerceAtLeast(1))
        if (spans.isEmpty()) return emptyList()

        val covered = HashMap<SegmentKey, MutableList<IntRange>>()
        val accumulators = LinkedHashMap<Long, EntityAccumulator>()

        for (span in spans) {
            // Descriptions/snippets/transcripts are a fallback enrichment source:
            // once the title, tags, chapters, creator or subreddit produced a
            // grounded link we skip these extra FTS lookups (their context cues
            // were already applied), so description-only clauses can never
            // replace a valid title topic.
            if (
                (span.source == EntityLinkSources.DESCRIPTION ||
                    span.source == EntityLinkSources.TRANSCRIPT) &&
                accumulators.isNotEmpty()
            ) {
                continue
            }
            val key = SegmentKey(span.chunkIndex, span.segmentIndex)
            val range = span.start until span.endExclusive
            val ranges = covered[key]
            if (ranges != null && ranges.any { existing ->
                    existing.first <= range.last && range.first <= existing.last
                }
            ) {
                continue
            }

            val hits = evaluateSpan(span, context, noisyInput, cache, minConfidence)
            if (hits.isEmpty()) continue
            rangesOrCreate(covered, key) += range
            for (hit in hits) {
                accumulators[hit.entity.id]?.let { accumulator ->
                    accumulator.ingest(hit)
                } ?: run {
                    accumulators[hit.entity.id] = EntityAccumulator(hit)
                }
            }
        }

        if (accumulators.isEmpty()) return emptyList()
        val linked = accumulators.values.map { it.toLinkedEntity() }
        val sorted = linked.sortedWith(
            compareByDescending<LinkedEntity> { it.confidence }
                .thenByDescending { it.popularityScore }
                .thenBy { it.name.lowercase() }
                .thenBy { it.kind }
                .thenBy { it.entityId },
        )
        return sorted
            .filter { it.confidence >= minConfidence }
            .distinctBy { it.normalizedName }
            .take(maxResults)
    }

    private fun rangesOrCreate(
        covered: HashMap<SegmentKey, MutableList<IntRange>>,
        key: SegmentKey,
    ): MutableList<IntRange> = covered.getOrPut(key) { ArrayList() }

    private fun evaluateSpan(
        span: SpanCandidate,
        context: ContextSignals,
        noisyInput: Boolean,
        cache: LookupCache,
        minConfidence: Double,
    ): List<ScoredHit> {
        val phrase = span.phrase
        val single = span.tokens.size == 1
        if (ThemeSignalPolicy.isClickbaitPhrase(phrase) ||
            ThemeSignalPolicy.isGenericThemePhrase(phrase)
        ) {
            return emptyList()
        }
        val exact = lookupExact(cache, phrase)
        val hits = ArrayList<ScoredHit>()
        val ambiguityKinds = exact.mapTo(HashSet()) { it.kind }

        if (exact.isNotEmpty()) {
            for (entity in exact) {
                if (!isLinkableEntity(entity)) continue
                if (repeatsPartialSpan(span.tokens, entity, cache)) continue
                scoreHit(
                    entity = entity,
                    span = span,
                    matchSource = span.source,
                    matchType = EntityLinkMatchTypes.EXACT_NAME,
                    bm25 = 0.0,
                    context = context,
                    noisyInput = noisyInput,
                    minConfidence = minConfidence,
                    ambiguityKinds = ambiguityKinds,
                )?.let { hits += it }
            }
            if (hits.isNotEmpty() || exact.isNotEmpty()) return hits
        }

        // FTS5 fallback. Single-token spans only accept an exact alias match; this prevents
        // common words ("ring", "world", ...) from prefix-matching obscure multi-word entities.
        // Dangling function/qualifier words at either edge would turn partial phrases like
        // "blade of"/"the outer"/"new map" into accidental entity titles, so skip them.
        if (!single && span.tokens.first() in DANGLING_EDGE_TOKENS) return emptyList()
        if (!single && span.tokens.last() in DANGLING_EDGE_TOKENS) return emptyList()
        // Generic/clickbait title phrases must never trigger FTS phrase collisions;
        // with a strong domain context a specific multi-word entity such as
        // "Go Programming" stays linkable.
        if (ThemeSignalPolicy.isCommonPhraseForFts(span.tokens) &&
            context.kindScores.isEmpty()
        ) {
            return emptyList()
        }

        val ftsMatches = lookupFts(cache, phrase)
        val ftsKinds = ftsMatches.mapTo(HashSet()) { it.entity.kind }
        for (match in ftsMatches) {
            val entity = match.entity
            if (!isLinkableEntity(entity)) continue
            if (repeatsPartialSpan(span.tokens, entity, cache)) continue
            val aliasPhrases = cache.aliasPhrases(entity)
            val exactAlias = aliasPhrases.any { it == phrase }
            val matchType: String
            if (single) {
                if (!exactAlias) continue
                matchType = EntityLinkMatchTypes.EXACT_ALIAS
            } else {
                val nameTokens = cache.nameTokens(entity)
                val aliasTokenLists = cache.aliasTokenLists(entity)
                val queryTokens = span.tokens
                val nameOrAliasHasAllTokens = tokenCoverage(nameTokens, queryTokens) ||
                    aliasTokenLists.any { tokenCoverage(it, queryTokens) }
                if (!nameOrAliasHasAllTokens) continue
                matchType = when {
                    exactAlias -> EntityLinkMatchTypes.EXACT_ALIAS
                    containsPhrase(nameTokens, queryTokens) ||
                        aliasTokenLists.any { containsPhrase(it, queryTokens) } ->
                        EntityLinkMatchTypes.FTS_PHRASE
                    else -> EntityLinkMatchTypes.FTS_TOKENS
                }
            }
            scoreHit(
                entity = entity,
                span = span,
                matchSource = span.source,
                matchType = matchType,
                bm25 = match.bm25,
                context = context,
                noisyInput = noisyInput,
                minConfidence = minConfidence,
                ambiguityKinds = ftsKinds,
            )?.let { hits += it }
        }
        return hits
    }

    /**
     * Guards partial repeated-syllable collisions such as span "ga ga" matching
     * the five-token album name "Ga Ga Ga Ga Ga".
     */
    private fun repeatsPartialSpan(
        tokens: List<String>,
        entity: EntityRecord,
        cache: LookupCache,
    ): Boolean {
        if (tokens.size < 2 || tokens.distinct().size != 1) return false
        val entityTokens = cache.nameTokens(entity)
        return entityTokens.size > tokens.size &&
            entityTokens.distinct().size == 1 &&
            entityTokens.firstOrNull() == tokens.first()
    }

    private fun scoreHit(
        entity: EntityRecord,
        span: SpanCandidate,
        matchSource: String,
        matchType: String,
        bm25: Double,
        context: ContextSignals,
        noisyInput: Boolean,
        minConfidence: Double,
        ambiguityKinds: Set<String>,
    ): ScoredHit? {
        val single = span.tokens.size == 1
        if (single && matchType !in setOf(
                EntityLinkMatchTypes.EXACT_NAME,
                EntityLinkMatchTypes.EXACT_ALIAS,
            )
        ) {
            return null
        }
        if (noisyInput && matchType == EntityLinkMatchTypes.FTS_TOKENS) return null
        if (single &&
            entity.kind == EntityKinds.CREATOR &&
            ThemeSignalPolicy.isGenericActivityEntity(entity.name)
        ) {
            return null
        }
        // Creator handling is a disambiguation/secondary cue, never a blind menu source.
        if (matchSource == EntityLinkSources.CREATOR && entity.kind !in CREATOR_MATCH_KINDS) {
            return null
        }

        val base = when (matchType) {
            EntityLinkMatchTypes.EXACT_NAME -> if (single) 0.42 else 0.58
            EntityLinkMatchTypes.EXACT_ALIAS -> if (single) 0.38 else 0.52
            EntityLinkMatchTypes.FTS_PHRASE -> 0.40
            else -> 0.26
        }
        val sourceBonus = when (matchSource) {
            EntityLinkSources.TITLE -> 0.16
            EntityLinkSources.TAG -> 0.12
            EntityLinkSources.CHAPTERS -> 0.12
            EntityLinkSources.EVIDENCE -> 0.10
            EntityLinkSources.CREATOR -> 0.08
            EntityLinkSources.SUBREDDIT -> 0.07
            EntityLinkSources.DESCRIPTION -> 0.06
            EntityLinkSources.TRANSCRIPT -> 0.06
            else -> 0.05
        }
        val popularity = entity.popularity.coerceIn(0.0, 1.0) * 0.10
        val specificity = if (single) 0.0 else (span.tokens.size - 1).coerceAtMost(4) * 0.015
        val cueScore = context.scoreFor(entity.kind)
        val hasContext = context.kindScores.isNotEmpty()
        val domainCorroborated = cueScore > 0.0
        val creatorMatch = context.creatorKey.isNotEmpty() && (
            entity.normalizedName == context.creatorKey ||
                context.creatorKey.startsWith("${entity.normalizedName} ")
            )
        val yearMatch = entity.releaseYear != null && entity.releaseYear in context.titleYears
        val domainConflict = context.subreddits.any { subreddit ->
            ThemeSignalPolicy.subredditKindConflict(subreddit, entity.kind)
        }
        val commonSingle = single && ThemeSignalPolicy.isCommonWordToken(span.phrase)
        val tagCorroborated = single && run {
            val key = ThemeSignalPolicy.normalize(span.phrase)
            key.isNotEmpty() && key in context.tagKeys
        }
        if (commonSingle && !domainCorroborated && !creatorMatch && !yearMatch) {
            return null
        }
        // A common single word buried inside a longer phrase ("Animal Well",
        // "Minecraft Castle ...") must not match a random standalone entity
        // unless it is also corroborated by an exact tag.
        if (commonSingle && !span.standalone && !tagCorroborated) {
            return null
        }
        // Hashtag-only entity matches must never create themes on their own.
        if (matchSource == EntityLinkSources.TAG && single && commonSingle) return null

        // With an established domain context, an entity kind that conflicts
        // with it ("Battle Royale" film inside a gaming video) is rejected.
        if (hasContext && cueScore <= 0.0) {
            return null
        }
        val contextBonus = if (cueScore > 0.0) (cueScore * 0.06).coerceAtMost(0.12) else 0.0
        val contextMismatch = if (
            hasContext &&
            cueScore <= 0.0 &&
            matchSource != EntityLinkSources.TAG &&
            matchSource != EntityLinkSources.EVIDENCE &&
            matchSource != EntityLinkSources.CREATOR &&
            matchSource != EntityLinkSources.SUBREDDIT
        ) {
            -0.12
        } else {
            0.0
        }
        val creatorBonus = if (creatorMatch && matchSource != EntityLinkSources.CREATOR) 0.05 else 0.0
        val yearBonus = if (yearMatch) 0.05 else 0.0
        val ambiguityPenalty = if (
            single &&
            ambiguityKinds.size >= 2 &&
            !domainCorroborated
        ) {
            -0.03
        } else {
            0.0
        }
        val domainConflictPenalty = if (domainConflict) -0.10 else 0.0
        val bm25Contribution = if (
            matchType == EntityLinkMatchTypes.FTS_PHRASE ||
            matchType == EntityLinkMatchTypes.FTS_TOKENS
        ) {
            ((-bm25).coerceIn(0.0, 20.0) * 0.0015).coerceAtMost(0.03)
        } else {
            0.0
        }
        val noisyPenalty = if (noisyInput) -0.06 else 0.0
        val raw = base + sourceBonus + popularity + specificity + contextBonus +
            contextMismatch + creatorBonus + yearBonus + ambiguityPenalty +
            domainConflictPenalty + bm25Contribution + noisyPenalty
        val confidence = raw.coerceIn(0.0, 0.99)

        val effectiveMin = maxOf(
            minConfidence,
            if (single) config.singleTokenMinConfidence else minConfidence,
            if (matchType == EntityLinkMatchTypes.FTS_TOKENS) 0.50 else 0.0,
            if (noisyInput) minConfidence + 0.08 else 0.0,
            if (single && commonSingle) config.singleTokenMinConfidence + 0.02 else 0.0,
        )
        if (confidence < effectiveMin) return null
        if (single && entity.popularity < 0.08 && contextBonus <= 0.0) return null
        if (single && domainConflict && !creatorMatch && !yearMatch) return null

        val breakdown = LinkedHashMap<String, Double>()
        breakdown["base"] = base
        breakdown["source"] = sourceBonus
        breakdown["popularity"] = popularity
        if (specificity != 0.0) breakdown["specificity"] = specificity
        if (contextBonus != 0.0) breakdown["context"] = contextBonus
        if (contextMismatch != 0.0) breakdown["contextMismatch"] = contextMismatch
        if (creatorBonus != 0.0) breakdown["creatorMatch"] = creatorBonus
        if (yearBonus != 0.0) breakdown["yearMatch"] = yearBonus
        if (ambiguityPenalty != 0.0) breakdown["ambiguity"] = ambiguityPenalty
        if (domainConflictPenalty != 0.0) breakdown["domainConflict"] = domainConflictPenalty
        if (bm25Contribution != 0.0) breakdown["bm25"] = bm25Contribution
        if (noisyPenalty != 0.0) breakdown["noisySource"] = noisyPenalty

        return ScoredHit(
            entity = entity,
            span = span.phrase,
            matchSource = matchSource,
            matchType = matchType,
            wordCount = span.tokens.size,
            confidence = confidence,
            breakdown = breakdown,
        )
    }

    private fun isLinkableEntity(entity: EntityRecord): Boolean {
        if (EntityQueryGuards.isRawHeadlineSource(entity.source)) return false
        val rawName = entity.name.trim()
        if (rawName.isEmpty()) return false
        if (EntityQueryGuards.isUrlOrDomain(rawName)) return false
        if (EntityQueryGuards.hasPunctuationSpam(rawName)) return false
        if (EntityQueryGuards.looksLikeBareYearOrCode(rawName)) return false
        val stripped = EntityQueryGuards.stripEditionJunk(rawName)
        if (EntityQueryGuards.isUrlOrDomain(stripped)) return false
        val phrase = EntityTextPolicy.normalizeName(stripped)
        if (phrase.isEmpty()) return false
        val words = EntityQueryGuards.wordCount(phrase)
        if (words <= 0 || words > MAX_LINKABLE_ENTITY_WORDS) return false
        if (!QueryMixPolicy.isPlausibleQuery(phrase)) return false
        if (entity.kind == EntityKinds.CREATOR &&
            ThemeSignalPolicy.isGenericActivityEntity(entity.name)
        ) {
            return false
        }
        return true
    }

    private fun lookupExact(cache: LookupCache, phrase: String): List<EntityRecord> =
        cache.exact.getOrPut(phrase) {
            core.entitiesByNormalizedName(phrase, limit = config.exactLookupLimit)
        }

    private fun lookupFts(cache: LookupCache, phrase: String): List<EntityMatch> =
        cache.fts.getOrPut(phrase) {
            core.searchEntities(phrase, limit = config.ftsLookupLimit)
        }

    private fun isNoisyInput(input: EntityLinkInput): Boolean {
        if (EntityQueryGuards.isRawHeadlineSource(input.source)) return true
        val pageUrl = input.pageUrl.lowercase()
        return pageUrl.contains("news.ycombinator.com") || pageUrl.contains("arxiv.org")
    }

    // ------------------------------------------------------------------
    // Input chunking and span extraction
    // ------------------------------------------------------------------

    private fun buildChunks(input: EntityLinkInput): List<TextChunk> {
        val chunks = ArrayList<TextChunk>()

        fun add(
            source: String,
            text: String,
            maxSpans: Int,
            mode: SpanMode = SpanMode.NGRAMS,
            minWords: Int = 1,
        ) {
            if (text.isNotBlank()) chunks += TextChunk(source, text, maxSpans, mode, minWords)
        }

        add(EntityLinkSources.TITLE, ThemeSignalPolicy.stripAllHashtags(input.title), TITLE_SPAN_CAP)

        val seenTags = HashSet<String>()
        fun addTag(raw: String) {
            val cleaned = raw.trim().removePrefix("#").trim()
            if (cleaned.isEmpty()) return
            if (ThemeSignalPolicy.isLowSignalTag(cleaned)) return
            val key = EntityTextPolicy.normalizeName(cleaned)
            if (key.isNotEmpty() && seenTags.add(key)) {
                add(EntityLinkSources.TAG, cleaned, TAG_SPAN_CAP, SpanMode.FULL_ONLY)
            }
        }
        input.tags.forEach(::addTag)
        input.hashtags.forEach(::addTag)
        input.evidence?.tags.orEmpty().forEach(::addTag)

        val cleanedCreator = ThemeSignalPolicy.cleanCreatorName(input.creator)
        add(EntityLinkSources.CREATOR, cleanedCreator, CREATOR_SPAN_CAP, SpanMode.FULL_ONLY, 2)
        val cleanedChannel = ThemeSignalPolicy.cleanCreatorName(input.channel)
        if (distinctNormalizedText(cleanedChannel, cleanedCreator)) {
            add(EntityLinkSources.CREATOR, cleanedChannel, CREATOR_SPAN_CAP, SpanMode.FULL_ONLY, 2)
        }

        val identityContext = runCatching {
            EvidencePolicy.platformIdentity(input.pageUrl).context
        }.getOrNull().orEmpty()
        val seenSubreddits = HashSet<String>()
        fun addSubreddit(raw: String) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return
            val cleaned = trimmed.removePrefix("r/").removePrefix("R/").trim()
            if (cleaned.isEmpty()) return
            if (ThemeSignalPolicy.isMetaSubreddit(cleaned)) return
            val key = EntityTextPolicy.normalizeName(cleaned)
            if (key.isNotEmpty() && seenSubreddits.add(key)) {
                add(EntityLinkSources.SUBREDDIT, cleaned, SUBREDDIT_SPAN_CAP, SpanMode.FULL_ONLY)
            }
        }
        if (input.subreddit.isNotBlank()) {
            addSubreddit(input.subreddit)
        } else if (input.platform.equals("REDDIT", ignoreCase = true)) {
            addSubreddit(input.container)
            if (identityContext.startsWith("r/", ignoreCase = true)) addSubreddit(identityContext)
        }
        val evidenceContext = input.evidence?.platformContext.orEmpty()
        if (evidenceContext.startsWith("r/", ignoreCase = true)) addSubreddit(evidenceContext)

        val chapters = (input.chapters + input.evidence?.chapters.orEmpty())
            .map { ThemeSignalPolicy.stripAllHashtags(it) }
            .filter { it.isNotBlank() }
            .distinctBy { it.lowercase() }
        if (chapters.isNotEmpty()) {
            add(
                EntityLinkSources.CHAPTERS,
                chapters.joinToString("\n"),
                CHAPTERS_SPAN_CAP,
                SpanMode.NGRAMS,
                minWords = 1,
            )
        }

        val seenDescription = HashSet<String>()
        fun addDescription(source: String, raw: String) {
            if (raw.isBlank()) return
            val cleaned = ThemeSignalPolicy.stripAllHashtags(raw)
            val key = EntityTextPolicy.normalizeName(cleaned.take(600))
            if (key.isNotEmpty() && seenDescription.add(key)) {
                add(
                    source,
                    cleaned,
                    DESCRIPTION_SPAN_CAP,
                    SpanMode.NGRAMS,
                    minWords = 2,
                )
            }
        }
        addDescription(EntityLinkSources.DESCRIPTION, input.description)
        addDescription(EntityLinkSources.DESCRIPTION, input.snippet)
        addDescription(EntityLinkSources.DESCRIPTION, input.evidence?.description.orEmpty())
        addDescription(
            EntityLinkSources.TRANSCRIPT,
            (input.transcriptSnippet.ifBlank { input.evidence?.transcriptSnippet.orEmpty() }).take(600),
        )

        val evidence = input.evidence
        if (evidence != null) {
            val nonRedditContext = evidenceContext.takeIf {
                it.isNotBlank() && !it.startsWith("r/", ignoreCase = true)
            }
            if (nonRedditContext != null) {
                add(EntityLinkSources.EVIDENCE, nonRedditContext, EVIDENCE_SPAN_CAP, SpanMode.FULL_ONLY)
            }
            for ((key, value) in evidence.platformExtras) {
                if (value.isNotBlank() && !isMetaExtraKey(key)) {
                    add(EntityLinkSources.EVIDENCE, value, EVIDENCE_SPAN_CAP, SpanMode.FULL_ONLY)
                }
            }
        }
        return chunks
    }

    private fun isMetaExtraKey(key: String): Boolean {
        val clean = key.trim().lowercase()
        return clean in META_EXTRA_KEYS
    }

    private enum class SpanMode { NGRAMS, FULL_ONLY }

    private data class TextChunk(
        val source: String,
        val text: String,
        val maxSpans: Int,
        val mode: SpanMode,
        val minWords: Int,
    )

    private data class SpanCandidate(
        val phrase: String,
        val tokens: List<String>,
        val source: String,
        val chunkIndex: Int,
        val segmentIndex: Int,
        val start: Int,
        val endExclusive: Int,
        val wordCount: Int,
        val standalone: Boolean,
    )

    private data class SegmentKey(val chunkIndex: Int, val segmentIndex: Int)

    private fun extractSpans(chunks: List<TextChunk>): List<SpanCandidate> {
        val all = ArrayList<SpanCandidate>()
        for ((chunkIndex, chunk) in chunks.withIndex()) {
            val masked = maskUrlsAndDomains(chunk.text)
            if (masked.isBlank()) continue
            val segments = SEGMENT_SPLIT.split(masked)
            val chunkSpans = ArrayList<SpanCandidate>()
            for ((segmentIndex, segment) in segments.withIndex()) {
                if (segment.isBlank()) continue
                val normalized = EntityTextPolicy.normalizeName(segment)
                if (normalized.isEmpty()) continue
                val tokens = normalized.split(' ')
                    .filter { it.isNotEmpty() }
                    .take(MAX_SEGMENT_TOKENS)
                if (tokens.isEmpty()) continue
                if (chunk.mode == SpanMode.FULL_ONLY) {
                    if (tokens.size in chunk.minWords..MAX_SPAN_WORDS) {
                        val phrase = tokens.joinToString(" ")
                        if (isCandidateSpan(tokens, phrase)) {
                            chunkSpans += SpanCandidate(
                                phrase = phrase,
                                tokens = tokens,
                                source = chunk.source,
                                chunkIndex = chunkIndex,
                                segmentIndex = segmentIndex,
                                start = 0,
                                endExclusive = tokens.size,
                                wordCount = tokens.size,
                                standalone = isStandaloneToken(tokens, 0),
                            )
                        }
                    }
                    continue
                }
                val maxWords = minOf(MAX_SPAN_WORDS, tokens.size)
                val minWords = chunk.minWords.coerceAtLeast(1)
                for (length in maxWords downTo minWords) {
                    for (start in 0..(tokens.size - length)) {
                        val end = start + length
                        val spanTokens = tokens.subList(start, end)
                        val phrase = spanTokens.joinToString(" ")
                        if (!isCandidateSpan(spanTokens, phrase)) continue
                        chunkSpans += SpanCandidate(
                            phrase = phrase,
                            tokens = spanTokens,
                            source = chunk.source,
                            chunkIndex = chunkIndex,
                            segmentIndex = segmentIndex,
                            start = start,
                            endExclusive = end,
                            wordCount = length,
                            standalone = length == 1 && isStandaloneToken(tokens, start),
                        )
                    }
                }
            }
            if (chunkSpans.isEmpty()) continue
            val perChunkCap = chunk.maxSpans.coerceAtLeast(1)
            val capped = chunkSpans.sortedWith(
                compareByDescending<SpanCandidate> { it.wordCount }
                    .thenBy { it.segmentIndex }
                    .thenBy { it.start }
                    .thenBy { it.phrase },
            ).take(perChunkCap)
            all += capped
        }
        return all.sortedWith(
            compareBy<SpanCandidate> { sourcePriority(it.source) }
                .thenByDescending { it.wordCount }
                .thenBy { it.chunkIndex }
                .thenBy { it.segmentIndex }
                .thenBy { it.start }
                .thenBy { it.phrase },
        )
    }

    private fun isStandaloneToken(tokens: List<String>, index: Int): Boolean {
        fun isContent(token: String?): Boolean {
            if (token == null) return false
            if (token in NOISE_TOKENS || token in DANGLING_EDGE_TOKENS) return false
            if (token.all { it.isDigit() }) return false
            if (ThemeSignalPolicy.isPlatformNoiseToken(token)) return false
            return true
        }
        val previous = tokens.getOrNull(index - 1)
        val next = tokens.getOrNull(index + 1)
        return !isContent(previous) && !isContent(next)
    }

    private fun isCandidateSpan(tokens: List<String>, phrase: String): Boolean {
        if (phrase.isEmpty() || phrase.length > EntityTextPolicy.MAX_NAME_CHARS) return false
        if (EntityQueryGuards.isUrlOrDomain(phrase)) return false
        if (EntityQueryGuards.looksLikeBareYearOrCode(phrase)) return false
        if (tokens.size == 1) {
            val token = tokens[0]
            if (token.length < 3) return false
            // Pure function/format words are hard noise; other common words stay
            // candidate spans so the grounded single-token scorer can accept
            // contextual cases ("Drive (2011)", "Rust in 100 Seconds", "Queen")
            // while rejecting uncorroborated collisions.
            if (token in NOISE_TOKENS) return false
            if (token.any { it.isDigit() } && token.any { it.isLetter() }) return false
            if (token.none { it.isLetter() }) return false
            return QueryMixPolicy.isPlausibleQuery(phrase)
        }
        val contentTokens = tokens.filter { token ->
            token !in NOISE_TOKENS && !token.all { it.isDigit() }
        }
        if (contentTokens.isEmpty()) return false
        if (contentTokens.all { it.length <= 1 }) return false
        return QueryMixPolicy.isPlausibleQuery(phrase)
    }

    // ------------------------------------------------------------------
    // Context cues (kind disambiguation only; never invents links)
    // ------------------------------------------------------------------

    private data class ContextSignals(
        val kindScores: Map<String, Double>,
        val titleYears: Set<Int> = emptySet(),
        val creatorKey: String = "",
        val subreddits: List<String> = emptyList(),
        val tagKeys: Set<String> = emptySet(),
    ) {
        fun scoreFor(kind: String): Double = kindScores[kind] ?: 0.0
    }

    private fun buildContext(input: EntityLinkInput): ContextSignals {
        val scores = HashMap<String, Double>()
        fun boost(kind: String, weight: Double) {
            scores[kind] = (scores[kind] ?: 0.0) + weight
        }

        val categories = input.categories + input.evidence?.categories.orEmpty()
        for (rawCategory in categories) {
            val category = rawCategory.trim()
            if (category.isEmpty()) continue
            val preferred = EntityDomainPolicy.preferredKindsFor(category)
            if (preferred.isNotEmpty()) {
                for (kind in preferred) boost(kind, CATEGORY_WEIGHT)
            } else {
                val lower = category.lowercase()
                when {
                    lower.contains("howto") || lower.contains("how to") || lower.contains("style") ->
                        boost(EntityKinds.TECH, 0.6)
                    lower.contains("anime") ->
                        boost(EntityKinds.ANIME, 0.8)
                    lower.contains("music") -> {
                        boost(EntityKinds.MUSIC_ARTIST, CATEGORY_WEIGHT)
                        boost(EntityKinds.ALBUM, CATEGORY_WEIGHT)
                    }
                    lower.contains("game") -> boost(EntityKinds.GAME, CATEGORY_WEIGHT)
                    lower.contains("book") || lower.contains("literature") ->
                        boost(EntityKinds.BOOK, CATEGORY_WEIGHT)
                }
            }
            for (kind in ALL_KINDS) {
                if (ThemeSignalPolicy.categoryAlignsWithKind(category, kind)) {
                    boost(kind, CATEGORY_WEIGHT * 0.8)
                }
            }
        }

        val rawSubreddits = buildList {
            if (input.subreddit.isNotBlank()) add(input.subreddit)
            if (input.container.isNotBlank()) add(input.container)
            input.evidence?.platformContext?.takeIf { it.isNotBlank() }?.let(::add)
            val identityContext = runCatching {
                EvidencePolicy.platformIdentity(input.pageUrl).context
            }.getOrNull().orEmpty()
            if (identityContext.isNotBlank()) add(identityContext)
        }
        val subreddits = rawSubreddits
            .map { ThemeSignalPolicy.normalizeSubreddit(it) }
            .filter { it.isNotBlank() && !ThemeSignalPolicy.isMetaSubreddit(it) }
            .distinctBy { it.lowercase() }

        val nonSpamTags = buildList {
            input.tags.forEach { if (!ThemeSignalPolicy.isPlatformSpamTag(it)) add(it) }
            input.hashtags.forEach { if (!ThemeSignalPolicy.isPlatformSpamTag(it)) add(it) }
            input.evidence?.tags.orEmpty().forEach {
                if (!ThemeSignalPolicy.isPlatformSpamTag(it)) add(it)
            }
        }

        val text = buildString {
            append(ThemeSignalPolicy.stripAllHashtags(input.title)).append(' ')
            append(ThemeSignalPolicy.stripAllHashtags(input.description)).append(' ')
            append(ThemeSignalPolicy.stripAllHashtags(input.snippet)).append(' ')
            append(ThemeSignalPolicy.stripAllHashtags(input.chapters.joinToString(" "))).append(' ')
            append(
                ThemeSignalPolicy.stripAllHashtags(
                    input.transcriptSnippet.ifBlank {
                        input.evidence?.transcriptSnippet.orEmpty()
                    },
                ),
            ).append(' ')
            nonSpamTags.forEach { append(it).append(' ') }
            subreddits.forEach { append(it).append(' ') }
            input.evidence?.description?.let {
                append(ThemeSignalPolicy.stripAllHashtags(it)).append(' ')
            }
            input.evidence?.chapters.orEmpty().forEach {
                append(ThemeSignalPolicy.stripAllHashtags(it)).append(' ')
            }
            input.evidence?.platformContext?.let { append(it).append(' ') }
            input.evidence?.platformExtras?.values?.forEach { append(it).append(' ') }
        }.lowercase()

        for ((kind, cues) in KIND_CUES) {
            for (cue in cues) {
                if (MenuMatcher.containsWord(text, cue)) boost(kind, KEYWORD_CUE_WEIGHT)
            }
        }

        for (subreddit in subreddits) {
            val lower = subreddit.lowercase()
            for ((kind, cues) in SUBREDDIT_CUES) {
                if (cues.any { cue -> MenuMatcher.containsWord(lower, cue) || lower.contains(cue) }) {
                    boost(kind, SUBREDDIT_CUE_WEIGHT)
                }
            }
        }

        val titleYears = TITLE_YEAR_REGEX.findAll(input.title)
            .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
            .toSet()
        val creatorKey = EntityTextPolicy.normalizeName(
            ThemeSignalPolicy.cleanCreatorName(input.creator),
        )
        val tagKeys = (input.tags + input.hashtags + input.evidence?.tags.orEmpty())
            .asSequence()
            .map { ThemeSignalPolicy.normalize(it.removePrefix("#")) }
            .filter { it.isNotEmpty() && !ThemeSignalPolicy.isPlatformSpamTag(it) }
            .toSet()
        return ContextSignals(
            kindScores = scores,
            titleYears = titleYears,
            creatorKey = creatorKey,
            subreddits = subreddits,
            tagKeys = tagKeys,
        )
    }

    // ------------------------------------------------------------------
    // Accumulation, dedupe and result building
    // ------------------------------------------------------------------

    private data class ScoredHit(
        val entity: EntityRecord,
        val span: String,
        val matchSource: String,
        val matchType: String,
        val wordCount: Int,
        val confidence: Double,
        val breakdown: Map<String, Double>,
    )

    private inner class EntityAccumulator(first: ScoredHit) {
        private var best: ScoredHit = first
        private val sources = LinkedHashSet<String>().apply { add(first.matchSource) }
        private val matchTypes = LinkedHashSet<String>().apply { add(first.matchType) }

        fun ingest(hit: ScoredHit) {
            sources += hit.matchSource
            matchTypes += hit.matchType
            if (HIT_COMPARATOR.compare(hit, best) < 0) {
                best = hit
            }
        }

        fun toLinkedEntity(): LinkedEntity {
            val multiSourceBonus = if (sources.size > 1) {
                (0.025 * (sources.size - 1)).coerceAtMost(0.05)
            } else {
                0.0
            }
            val confidence = (best.confidence + multiSourceBonus).coerceIn(0.0, 0.99)
            val breakdown = LinkedHashMap(best.breakdown)
            if (multiSourceBonus > 0.0) breakdown["multiSource"] = multiSourceBonus
            val entity = best.entity
            return LinkedEntity(
                entityId = entity.id,
                name = entity.name,
                normalizedName = entity.normalizedName,
                kind = entity.kind,
                domain = EntityDomainPolicy.domainFor(entity),
                categories = entity.categories,
                popularityScore = entity.popularity.coerceIn(0.0, 1.0),
                releaseYear = entity.releaseYear,
                source = entity.source,
                matchedSpan = best.span,
                matchSource = best.matchSource,
                matchType = best.matchType,
                confidence = confidence,
                scoreBreakdown = breakdown,
            )
        }
    }

    private class LookupCache {
        val exact = HashMap<String, List<EntityRecord>>()
        val fts = HashMap<String, List<EntityMatch>>()
        private val nameTokens = HashMap<Long, List<String>>()
        private val aliasPhrases = HashMap<Long, List<String>>()
        private val aliasTokenLists = HashMap<Long, List<List<String>>>()

        fun nameTokens(entity: EntityRecord): List<String> =
            nameTokens.getOrPut(entity.id) {
                EntityTextPolicy.normalizeName(entity.normalizedName)
                    .split(' ')
                    .filter { it.isNotEmpty() }
            }

        fun aliasPhrases(entity: EntityRecord): List<String> =
            aliasPhrases.getOrPut(entity.id) {
                entity.aliases.asSequence()
                    .flatMap { alias ->
                        sequenceOf(
                            EntityTextPolicy.normalizeName(alias),
                            EntityTextPolicy.normalizeName(EntityQueryGuards.stripEditionJunk(alias)),
                        )
                    }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .toList()
            }

        fun aliasTokenLists(entity: EntityRecord): List<List<String>> =
            aliasTokenLists.getOrPut(entity.id) {
                aliasPhrases(entity).map { phrase ->
                    phrase.split(' ').filter { it.isNotEmpty() }
                }
            }
    }

    private companion object {
        fun distinctNormalizedText(a: String, b: String): Boolean {
            val left = EntityTextPolicy.normalizeName(a)
            val right = EntityTextPolicy.normalizeName(b)
            return a.isNotBlank() && left.isNotEmpty() && left != right
        }
        const val MAX_SPAN_WORDS: Int = 5
        const val MAX_LINKABLE_ENTITY_WORDS: Int = 12
        const val MAX_SEGMENT_TOKENS: Int = 16

        const val TITLE_SPAN_CAP: Int = 48
        const val TAG_SPAN_CAP: Int = 8
        const val CREATOR_SPAN_CAP: Int = 12
        const val SUBREDDIT_SPAN_CAP: Int = 8
        const val DESCRIPTION_SPAN_CAP: Int = 36
        const val EVIDENCE_SPAN_CAP: Int = 12
        const val CHAPTERS_SPAN_CAP: Int = 24
        const val TRANSCRIPT_SPAN_CAP: Int = 24

        val TITLE_YEAR_REGEX = Regex("(?<!\\d)((?:19|20)\\d{2})(?!\\d)")
        val ALL_KINDS: List<String> = listOf(
            EntityKinds.GAME, EntityKinds.MUSIC_ARTIST, EntityKinds.ALBUM,
            EntityKinds.TV_SHOW, EntityKinds.FILM, EntityKinds.ANIME, EntityKinds.BOOK,
            EntityKinds.ATHLETE, EntityKinds.TEAM, EntityKinds.CREATOR, EntityKinds.TECH,
            EntityKinds.SCIENCE, EntityKinds.HISTORY, EntityKinds.PLACE, EntityKinds.TOPIC,
        )

        const val CATEGORY_WEIGHT: Double = 1.0
        const val KEYWORD_CUE_WEIGHT: Double = 0.7
        const val SUBREDDIT_CUE_WEIGHT: Double = 1.2

        val HIT_COMPARATOR: Comparator<ScoredHit> = compareBy(
            { -it.confidence },
            { sourcePriority(it.matchSource) },
            { -it.wordCount },
            { matchTypePriority(it.matchType) },
            { it.span },
            { it.entity.id },
        )

        fun sourcePriority(source: String): Int = when (source) {
            EntityLinkSources.TITLE -> 0
            EntityLinkSources.TAG -> 1
            EntityLinkSources.CHAPTERS -> 2
            EntityLinkSources.EVIDENCE -> 3
            EntityLinkSources.CREATOR -> 4
            EntityLinkSources.SUBREDDIT -> 5
            EntityLinkSources.DESCRIPTION -> 6
            EntityLinkSources.TRANSCRIPT -> 7
            else -> 8
        }

        fun matchTypePriority(matchType: String): Int = when (matchType) {
            EntityLinkMatchTypes.EXACT_NAME -> 0
            EntityLinkMatchTypes.EXACT_ALIAS -> 1
            EntityLinkMatchTypes.FTS_PHRASE -> 2
            else -> 3
        }

        val META_EXTRA_KEYS: Set<String> = setOf(
            "platform", "source", "enrichment", "id", "url", "handle", "lang", "language",
        )

        val CREATOR_MATCH_KINDS: Set<String> = setOf(
            EntityKinds.CREATOR,
            EntityKinds.MUSIC_ARTIST,
        )

        val URL_PATTERN = Regex("(?i)(?:https?://|www\\.)\\S+")
        val DOMAIN_PATTERN = Regex(
            "(?i)\\b[a-z0-9][a-z0-9-]*(?:\\.[a-z0-9][a-z0-9-]*)*\\." +
                "(?:com|org|net|io|dev|app|ai|co|tv|me|gg|info|edu|gov|uk|de|fr|jp|ru|pl|" +
                "online|site|xyz|ly|be|us|ca|so|sh|to|cc|link|pro|tech|store|science|blog|" +
                "news|wiki|world|game|games|fm|mil|int)\\b(?:/\\S*)?",
        )
        val SEGMENT_SPLIT = Regex(
            """\s+[-–—]\s+|\s*\|\s*|\r?\n+|;\s*|!+|\.\s+|\s+/\s+""",
        )

        fun maskUrlsAndDomains(raw: String): String =
            DOMAIN_PATTERN.replace(
                URL_PATTERN.replace(raw, " | "),
                " | ",
            )

        fun containsPhrase(haystack: List<String>, needle: List<String>): Boolean {
            if (needle.isEmpty() || needle.size > haystack.size) return false
            outer@ for (start in 0..(haystack.size - needle.size)) {
                for (offset in needle.indices) {
                    if (haystack[start + offset] != needle[offset]) continue@outer
                }
                return true
            }
            return false
        }

        fun tokenCoverage(tokens: List<String>, queryTokens: List<String>): Boolean =
            queryTokens.all { queryToken -> tokens.any { token -> token == queryToken } }

        val DANGLING_EDGE_TOKENS: Set<String> = setOf(
            "a", "an", "the", "and", "or", "but", "if", "then", "else", "of", "to", "in",
            "on", "at", "by", "for", "with", "from", "as", "into", "onto", "over", "under",
            "about", "above", "after", "before", "between", "during", "through", "without",
            "within", "along", "across", "around", "against", "upon", "is", "are", "was",
            "were", "be", "been", "being", "am", "do", "does", "did", "done", "have", "has",
            "had", "having", "will", "would", "shall", "should", "can", "could", "may",
            "might", "must", "i", "me", "my", "mine", "we", "us", "our", "ours", "you",
            "your", "yours", "he", "him", "his", "she", "her", "hers", "it", "its", "they",
            "them", "their", "theirs", "this", "that", "these", "those", "who", "whom",
            "whose", "which", "what", "when", "where", "why", "how", "all", "any", "both",
            "each", "few", "more", "most", "other", "some", "such", "no", "nor", "not",
            "only", "own", "same", "so", "than", "too", "very", "just", "also", "new",
            "old", "first", "last", "next", "best", "top", "good", "great", "bad", "big",
            "small", "little", "long", "short", "high", "low", "hot", "cold", "fast",
            "slow", "easy", "hard", "right", "left", "up", "down", "out", "off", "again",
            "once", "here", "there", "ever", "never", "always", "now", "still", "even",
            "much", "many", "lot", "s", "t", "official", "full", "live", "best", "hidden",
            "secret", "secrets", "early", "classic", "classics", "original", "real",
            "true", "reviewing", "watch", "watching", "get", "getting", "make", "making",
        )

        val NOISE_TOKENS: Set<String> = setOf(
            // Function words.
            "a", "an", "the", "and", "or", "but", "if", "then", "else", "of", "to", "in",
            "on", "at", "by", "for", "with", "from", "as", "into", "onto", "over", "under",
            "about", "above", "after", "before", "between", "during", "through", "without",
            "within", "along", "across", "around", "against", "upon", "is", "are", "was",
            "were", "be", "been", "being", "am", "do", "does", "did", "done", "have", "has",
            "had", "having", "will", "would", "shall", "should", "can", "could", "may",
            "might", "must", "i", "me", "my", "mine", "we", "us", "our", "ours", "you",
            "your", "yours", "he", "him", "his", "she", "her", "hers", "it", "its", "they",
            "them", "their", "theirs", "this", "that", "these", "those", "who", "whom",
            "whose", "which", "what", "when", "where", "why", "how", "all", "any", "both",
            "each", "few", "more", "most", "other", "some", "such", "no", "nor", "not",
            "only", "own", "same", "so", "than", "too", "very", "just", "also", "new",
            "old", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
            "ten", "first", "second", "third", "last", "next", "best", "top", "good",
            "great", "bad", "worst", "big", "small", "little", "long", "short", "high",
            "low", "hot", "cold", "fast", "slow", "easy", "easily", "hard", "right", "left",
            "up", "down", "out", "off", "again", "further", "once", "here", "there", "ever",
            "never", "always", "now", "still", "even", "much", "many", "lot", "s", "t",
            "you're", "it's", "let's", "lets",
            // Video/feed/format boilerplate.
            "official", "video", "videos", "audio", "music", "song", "songs", "track",
            "tracks", "lyrics", "lyric", "hd", "4k", "8k", "1080p", "720p", "60fps",
            "trailer", "teaser", "clip", "clips", "shorts", "short", "reel", "reels",
            "stream", "streaming", "livestream", "live", "concert", "performance",
            "session", "sessions", "album", "albums", "ep", "single", "lp", "ost",
            "soundtrack", "remix", "remastered", "remaster", "deluxe", "edition",
            "version", "cover", "karaoke", "instrumental", "mix", "mashup", "beat",
            "beats", "beatmaking", "gameplay", "walkthrough", "playthrough", "letsplay",
            "play", "gaming", "game", "games", "gamer", "tutorial", "tutorials", "guide",
            "guides", "review", "reviews", "reaction", "reactions", "highlights",
            "highlight", "compilation", "compilations", "bestof", "explained", "explainer",
            "story", "stories", "storytime", "lore", "theory", "theories", "analysis",
            "essay", "deep", "dive", "breakdown", "recap", "update", "updates", "news",
            "speculation", "leak", "leaks", "rumor", "rumors", "release", "date", "dates",
            "announcement", "announced", "reveal", "premiere", "exclusive", "early",
            "access", "part", "episode", "episodes", "season", "seasons", "chapter",
            "chapters", "series", "finale", "final", "end", "ending", "endings", "full",
            "complete", "entire", "whole", "movie", "movies", "film", "films", "tv",
            "show", "shows", "anime", "manga", "opening", "scene", "scenes", "moments",
            "behind", "making", "interview", "podcast", "vlog", "day", "life", "daily",
            "weekly", "hit", "hits", "boss", "bosses", "fight", "fights", "run", "runs",
            "mode", "modes", "speedrun", "speedruns", "world", "record", "records",
            "survival", "hardcore", "creative", "adventure", "perfection", "farm",
            "farmtour", "build", "builds", "building", "timelapse", "tour", "tours",
            "manual", "secrets", "secret", "hidden", "missed", "beat", "beating",
            "strategy", "tips", "tricks", "beginner", "beginners", "advanced", "pro",
            "vs", "versus", "feat", "ft", "featuring", "prod", "produced", "starring",
            "presents", "presented", "channel", "subscribe", "like", "comment", "comments",
            "share", "patreon", "sponsor", "sponsored", "merch", "giveaway",
            "officialvideo", "officialaudio", "musicvideo", "lyricvideo", "fullalbum",
            "fullmovie", "fullgameplay", "fullplaythrough", "sped", "slowed", "reverb",
            "nightcore", "8d", "bassboosted", "meme", "memes", "funny", "comedy", "drama",
            "romance", "action", "scifi", "fantasy", "horror", "thriller", "documentary",
            "family", "scripted", "steam", "pc", "windows", "playstation", "xbox",
            "nintendo", "switch", "mobile", "android", "ios", "console", "multiplayer",
            "singleplayer", "coop", "pvp", "pve", "dlc", "patch", "mod", "mods",
            "modded", "vanilla", "endo", "overview", "introduction", "intro", "outro",
            "tribute", "edition", "liveversion", "acoustic", "piano", "guitar", "remake",
            "original", "classic", "classics", "new", "update", "version", "mix", "dj",
            "set", "session", "radio", "edit", "extended", "short", "clip",
            "ambient",
            // Domain/URL fragments.
            "http", "https", "www", "com", "org", "net", "io", "dev", "app", "ai", "co",
            "tv", "me", "gg", "info", "edu", "gov", "uk", "de", "fr", "jp", "ru", "pl",
            "online", "site", "xyz", "ly", "be", "us", "ca", "so", "sh", "cc", "link",
            "pro", "tech", "store", "science", "blog", "wiki", "world", "mobile", "html",
            "php", "asp", "js", "css", "sql", "api",
        )

        val GENERIC_SINGLE_TOKENS: Set<String> = NOISE_TOKENS + setOf(
            "space", "well", "ring", "earth", "fire", "water", "wind", "sun", "moon",
            "star", "stars", "sky", "sea", "ocean", "river", "lake", "mountain", "tree",
            "trees", "flower", "flowers", "animal", "animals", "dog", "dogs", "cat",
            "cats", "bird", "birds", "fish", "man", "men", "woman", "women", "boy", "boys",
            "girl", "girls", "king", "queen", "prince", "princess", "hero", "heroes",
            "love", "time", "night", "home", "house", "road", "city", "town", "country",
            "state", "place", "thing", "things", "people", "person", "friend", "friends",
            "family", "school", "work", "job", "money", "power", "war", "peace", "death",
            "dead", "dark", "light", "black", "white", "red", "blue", "green", "yellow",
            "gold", "silver", "iron", "steel", "stone", "rock", "paper", "glass", "book",
            "books", "art", "design", "style", "food", "cooking", "cook", "kitchen",
            "travel", "nature", "technology", "history", "sport", "sports", "soccer",
            "football", "baseball", "basketball", "tennis", "golf", "boxing", "chess",
            "poker", "magic", "dream", "dreams", "mind", "soul", "heart", "blood", "head",
            "hand", "eye", "eyes", "face", "voice", "sound", "noise", "signal", "line",
            "lines", "point", "points", "edge", "center", "middle", "side", "front",
            "back", "open", "close", "start", "stop", "begin", "finish", "lost", "found",
            "find", "search", "look", "watch", "see", "feel", "know", "think", "want",
            "need", "make", "take", "give", "get", "go", "come", "say", "tell", "ask",
            "answer", "call", "talk", "speak", "read", "write", "draw", "paint", "sing",
            "dance", "walk", "jump", "fly", "swim", "drive", "ride", "eat", "drink",
            "sleep", "wake", "wait", "stay", "leave", "move", "turn", "change", "grow",
            "break", "fix", "cut", "push", "pull", "hold", "keep", "let", "put", "set",
            "hide", "shut", "try", "use", "help", "die", "win", "lose", "buy", "sell",
            "pay", "cost", "send", "receive", "bring", "carry", "drop", "pick", "throw",
            "catch", "miss", "pass", "fail", "succeed", "endless", "synergy", "victory",
            "royale", "surprise", "storytime", "speculation", "perfection", "timelapse",
            "hardcore", "manual", "secrets", "secret", "hidden", "missed", "supernova",
            "ambient", "universe", "galaxy", "planet", "planets", "cosmos", "energy",
            "matter", "system", "systems", "data", "code", "coding", "programming",
            "rust", "linux", "python", "kotlin", "java", "javascript", "software",
            "computer", "computers", "machine", "machines", "tool", "tools", "thing",
            "simple", "complex", "modern", "future", "past", "present", "moment",
            "silence", "echo", "wave", "waves", "field", "fields", "forest", "hill",
            "hills", "valley", "desert", "island", "islands", "garden", "park", "street",
            "bridge", "tower", "castle", "temple", "palace", "village", "market", "shop",
            "store", "station", "train", "car", "cars", "plane", "ship", "boat", "bike",
            "ball", "team", "teams", "player", "players", "coach", "league", "cup",
            "match", "matches", "goal", "goals", "score", "win", "wins", "loss", "draw",
            "season", "final", "finals", "playoffs", "championship", "champion",
        )

        val KIND_CUES: Map<String, List<String>> = mapOf(
            EntityKinds.GAME to listOf(
                "gameplay", "walkthrough", "playthrough", "lets play", "speedrun",
                "boss fight", "roguelike", "metroidvania", "deckbuilder", "survival",
                "creative mode", "early access", "steam", "dlc", "patch notes", "fps",
                "rpg", "mmo", "esports", "game", "games", "gaming", "nintendo",
                "playstation", "xbox", "gacha", "victory royale",
            ),
            EntityKinds.MUSIC_ARTIST to listOf(
                "music", "music artist", "band", "artist", "concert", "live in",
                "live at", "tour", "single", "ep", "lp", "album", "song", "track",
                "beat", "mix", "remix", "producer", "dj", "psych rock", "rock", "jazz",
                "ambient", "electronic", "indie", "metal", "punk", "hip hop", "rap",
                "classical", "orchestra", "symphony", "label", "spotify", "soundcloud",
                "bandcamp", "music video", "official audio",
            ),
            EntityKinds.ALBUM to listOf(
                "album", "full album", "ep", "single", "lp", "ost", "soundtrack",
                "original soundtrack", "mixtape", "record", "tracklist",
            ),
            EntityKinds.TV_SHOW to listOf(
                "episode", "season", "s01", "s1", "series", "tv show", "tv series",
                "finale", "pilot", "recap", "sitcom", "ep", "streaming series",
            ),
            EntityKinds.FILM to listOf(
                "film", "movie", "movies", "trailer", "teaser", "cinema", "director",
                "scene", "scenes", "ending", "short film", "documentary", "box office",
            ),
            EntityKinds.ANIME to listOf(
                "anime", "amv", "manga", "opening", "ova", "subbed", "dubbed", "shonen",
                "isekai", "waifu", "anime opening",
            ),
            EntityKinds.BOOK to listOf(
                "book", "novel", "audiobook", "author", "literature", "reading",
                "poetry", "memoir", "fiction", "nonfiction",
            ),
            EntityKinds.TECH to listOf(
                "tutorial", "coding", "programming", "code", "developer", "software",
                "rust", "linux", "python", "kotlin", "java", "javascript", "typescript",
                "compiler", "database", "sql", "sqlite", "framework", "github", "git",
                "docker", "kubernetes", "api", "devops", "terminal", "command line",
                "bash", "hardware", "cpu", "gpu", "android", "web dev", "machine learning",
            ),
            EntityKinds.SCIENCE to listOf(
                "science", "physics", "chemistry", "biology", "math", "mathematics",
                "astronomy", "quantum", "research", "experiment", "equation", "cosmos",
                "planet", "neuroscience", "genetics", "climate",
            ),
            EntityKinds.HISTORY to listOf(
                "history", "historical", "ancient", "medieval", "empire", "revolution",
                "civilization", "archaeology",
            ),
            EntityKinds.CREATOR to listOf(
                "interview", "behind the scenes", "making of", "vlog", "podcast",
                "creator", "streamer", "youtuber",
            ),
            EntityKinds.TEAM to listOf(
                "team", "league", "match", "club", "roster", "playoffs", "championship",
                "vs", "versus",
            ),
            EntityKinds.ATHLETE to listOf(
                "player", "athlete", "highlights", "goals", "career", "training",
            ),
        )

        val SUBREDDIT_CUES: Map<String, List<String>> = mapOf(
            EntityKinds.GAME to listOf(
                "gaming", "games", "game", "elden", "minecraft", "fortnite", "balatro",
                "gacha", "hollowknight", "indiegames", "pcgaming", "steam", "nintendo",
                "playstation", "xbox",
            ),
            EntityKinds.MUSIC_ARTIST to listOf(
                "music", "listentothis", "letstalkmusic", "indieheads", "ambient",
                "jazz", "electronic", "hiphop", "vinyl",
            ),
            EntityKinds.ALBUM to listOf("music", "album", "vinyl"),
            EntityKinds.TV_SHOW to listOf("television", "tv", "netflix", "hbo", "binge"),
            EntityKinds.FILM to listOf("movies", "movie", "film", "cinema", "flicks"),
            EntityKinds.ANIME to listOf("anime", "manga", "animesuggest"),
            EntityKinds.BOOK to listOf("books", "book", "literature", "suggestmeabook",
                "writing", "reading"),
            EntityKinds.SCIENCE to listOf("science", "physics", "astronomy", "biology",
                "chemistry"),
            EntityKinds.TECH to listOf("technology", "programming", "linux", "rust",
                "coding", "python", "sqlite", "compsci"),
            EntityKinds.HISTORY to listOf("history", "ancient", "historymemes"),
            EntityKinds.ATHLETE to listOf(
                "bouldering", "climbing", "climbharder", "running", "fitness",
                "bodybuilding", "weightroom", "swimming", "cycling", "sports",
            ),
            EntityKinds.TEAM to listOf(
                "soccer", "football", "nba", "nfl", "baseball", "hockey", "tennis",
                "formula1", "sports", "premierleague",
            ),
            EntityKinds.TOPIC to listOf(
                "painting", "drawing", "sketch", "watercolor", "art", "artists",
                "illustration", "sculpture", "crafts", "woodworking", "knitting",
                "pottery", "origami", "bookbinding",
            ),
        )
    }
}
