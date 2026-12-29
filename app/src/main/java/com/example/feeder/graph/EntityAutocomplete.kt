package com.example.feeder.graph

import androidx.sqlite.SQLiteException
import com.example.feeder.discovery.QueryMixPolicy
import com.example.feeder.discovery.TopicSuffixPolicy
import com.example.feeder.menu.MenuRebuildPolicy
import com.example.feeder.menu.MenuTopicPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Match provenance for one menu-topic autocomplete suggestion. */
object EntityAutocompleteMatchTypes {
    const val EXACT_NAME = "exact_name"
    const val EXACT_ALIAS = "exact_alias"
    const val PREFIX = "prefix"
    const val TOKEN = "token"
}

/** One ranked pure-read entity suggestion for menu topic add/edit. */
data class EntitySuggestion(
    val entityId: Long,
    val name: String,
    val kind: String,
    val domain: String,
    val suggestedCategory: String,
    val releaseYear: Int?,
    val popularityScore: Double,
    val source: String,
    val matchType: String,
)

/** Bounds for live typing over the 402k-entity graph. */
data class EntityAutocompleteConfig(
    val defaultLimit: Int = 8,
    val maxLimit: Int = 10,
    val exactLookupLimit: Int = 16,
    val ftsCandidateLimit: Int = 48,
)

/**
 * Pure-read FTS5 entity autocomplete over [EntityGraphCore].
 *
 * - Uses only the indexed exact `normalized_name` lookup and the stable
 *   FTS5 `CROSS JOIN` [EntityGraphCore.searchEntities] plan.
 * - Rejects raw HN/arXiv headline rows, URLs/domains, bare years/IDs and
 *   punctuation junk, and dedupes by `(normalizedName, kind)`.
 * - Boosts exact name/alias matches above prefix/token/BM25 matches.
 * - Never creates or initializes a database; callers pass an existing core
 *   (or [EntityGraphDatabaseHolder.existingOrNull]) and all work runs on
 *   [Dispatchers.IO]. `SQLiteException`/closed-DB failures return an empty
 *   list; [CancellationException] is always rethrown.
 */
class EntityAutocomplete(
    private val openCore: suspend () -> EntityGraphCore?,
    private val config: EntityAutocompleteConfig = EntityAutocompleteConfig(),
) {
    constructor(core: EntityGraphCore) : this(openCore = { core })

    constructor(holder: EntityGraphDatabaseHolder) : this(
        openCore = { holder.existingOrNull()?.core },
    )

    suspend fun suggest(
        query: String,
        limit: Int = config.defaultLimit,
    ): List<EntitySuggestion> = withContext(Dispatchers.IO) {
        if (!isEligibleQuery(query)) return@withContext emptyList()
        try {
            val core = openCore() ?: return@withContext emptyList()
            if (!core.hasEntities()) return@withContext emptyList()
            suggestFromCore(core, query, limit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SQLiteException) {
            emptyList()
        } catch (_: Exception) {
            // Closed/unready driver state: free-text typing must keep working.
            emptyList()
        }
    }

    private fun isEligibleQuery(raw: String): Boolean {
        val cleaned = raw.trim().replace(MULTI_SPACE, " ")
        if (cleaned.length < MIN_QUERY_CHARS) return false
        if (EntityQueryGuards.isUrlOrDomain(cleaned)) return false
        if (EntityQueryGuards.hasPunctuationSpam(cleaned)) return false
        if (EntityQueryGuards.looksLikeBareYearOrCode(cleaned)) return false
        return EntityTextPolicy.normalizeName(cleaned).length >= MIN_QUERY_CHARS
    }

    private fun suggestFromCore(
        core: EntityGraphCore,
        query: String,
        limit: Int,
    ): List<EntitySuggestion> {
        val cap = limit.coerceIn(1, config.maxLimit)
        val rawQuery = query.trim().replace(MULTI_SPACE, " ")
        val cleanedQuery = EntityQueryGuards.stripEditionJunk(rawQuery)
            .ifBlank { rawQuery }
        val normalizedQuery = EntityTextPolicy.normalizeName(cleanedQuery)
        val queryTokens = normalizedQuery.split(' ').filter { it.isNotEmpty() }
        if (queryTokens.isEmpty()) return emptyList()

        val candidates = LinkedHashMap<Long, Candidate>()
        fun ingest(entity: EntityRecord, bm25: Double?) {
            val previous = candidates[entity.id]
            if (previous == null) {
                candidates[entity.id] = Candidate(entity, bm25)
            } else if (bm25 != null) {
                val existingBm25 = previous.bm25
                if (existingBm25 == null || bm25 < existingBm25) {
                    previous.bm25 = bm25
                }
            }
        }

        for (entity in core.entitiesByNormalizedName(normalizedQuery, config.exactLookupLimit)) {
            ingest(entity, null)
        }
        val ftsLimit = maxOf(cap * 4, config.ftsCandidateLimit)
        for (match in core.searchEntities(cleanedQuery, limit = ftsLimit)) {
            ingest(match.entity, match.bm25)
        }

        val deduped = LinkedHashMap<Pair<String, String>, ScoredSuggestion>()
        for (candidate in candidates.values) {
            val entity = candidate.entity
            if (!isSuggestionCandidate(entity)) continue
            val scored = scoreCandidate(
                entity = entity,
                normalizedQuery = normalizedQuery,
                queryTokens = queryTokens,
                bm25 = candidate.bm25,
            )
            val key = entity.normalizedName to entity.kind
            val existing = deduped[key]
            if (existing == null || SCORE_ORDER.compare(scored, existing) < 0) {
                deduped[key] = scored
            }
        }

        return deduped.values
            .sortedWith(
                compareByDescending<ScoredSuggestion> { it.score }
                    .thenByDescending { it.entity.popularity }
                    .thenBy { it.entity.name.lowercase() }
                    .thenBy { it.entity.kind }
                    .thenBy { it.entity.id },
            )
            .take(cap)
            .map { toSuggestion(it) }
    }

    private data class Candidate(
        val entity: EntityRecord,
        var bm25: Double?,
    )

    private data class ScoredSuggestion(
        val entity: EntityRecord,
        val matchType: String,
        val score: Double,
    )

    private fun toSuggestion(scored: ScoredSuggestion): EntitySuggestion {
        val entity = scored.entity
        val domain = EntityDomainPolicy.domainFor(entity)
        return EntitySuggestion(
            entityId = entity.id,
            name = entity.name,
            kind = entity.kind,
            domain = domain,
            suggestedCategory = suggestedCategory(entity, domain),
            releaseYear = entity.releaseYear,
            popularityScore = entity.popularity.coerceIn(0.0, 1.0),
            source = entity.source,
            matchType = scored.matchType,
        )
    }

    private fun scoreCandidate(
        entity: EntityRecord,
        normalizedQuery: String,
        queryTokens: List<String>,
        bm25: Double?,
    ): ScoredSuggestion {
        val cleanName = EntityTextPolicy.normalizeName(
            EntityQueryGuards.stripEditionJunk(entity.name),
        )
        val nameTokens = cleanName.split(' ').filter { it.isNotEmpty() }
        val aliasPhrases = aliasPhrases(entity)
        val exactName = cleanName == normalizedQuery || entity.normalizedName == normalizedQuery
        val exactAlias = !exactName && aliasPhrases.any { it == normalizedQuery }
        val aliasPrefix = !exactName && !exactAlias && aliasPhrases.any { alias ->
            alias.startsWith(normalizedQuery) || aliasTokenPrefix(alias, queryTokens)
        }
        val namePrefix = !exactName && (
            cleanName.startsWith(normalizedQuery) ||
                nameTokens.firstOrNull()?.startsWith(normalizedQuery) == true
            )
        val matchedQueryTokens = queryTokens.count { queryToken ->
            nameTokens.any { token -> token == queryToken || token.startsWith(queryToken) } ||
                aliasPhrases.any { alias ->
                    val aliasTokens = alias.split(' ')
                    aliasTokens.any { token -> token == queryToken || token.startsWith(queryToken) }
                }
        }
        val coverage = matchedQueryTokens.toDouble() / queryTokens.size.coerceAtLeast(1)
        val precision = if (nameTokens.isEmpty()) {
            0.0
        } else {
            queryTokens.count { queryToken ->
                nameTokens.any { token -> token == queryToken || token.startsWith(queryToken) }
            }.toDouble() / nameTokens.size.coerceAtLeast(1)
        }
        val tokenScore = 0.7 * coverage + 0.3 * precision
        val matchType = when {
            exactName -> EntityAutocompleteMatchTypes.EXACT_NAME
            exactAlias -> EntityAutocompleteMatchTypes.EXACT_ALIAS
            namePrefix || aliasPrefix -> EntityAutocompleteMatchTypes.PREFIX
            else -> EntityAutocompleteMatchTypes.TOKEN
        }
        val kindWeight = KIND_WEIGHTS[entity.kind] ?: 0.5
        val bm25Bonus = bm25?.let { -it }?.coerceIn(0.0, 50.0) ?: 0.0
        val score = when (matchType) {
            EntityAutocompleteMatchTypes.EXACT_NAME -> 1_000.0
            EntityAutocompleteMatchTypes.EXACT_ALIAS -> 700.0
            EntityAutocompleteMatchTypes.PREFIX -> 180.0
            else -> 10.0
        } +
            tokenScore * 120.0 +
            kindWeight * 15.0 +
            entity.popularity.coerceIn(0.0, 1.0) * 40.0 +
            bm25Bonus * 0.2
        return ScoredSuggestion(entity, matchType, score)
    }

    private fun aliasPhrases(entity: EntityRecord): List<String> =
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

    private fun aliasTokenPrefix(alias: String, queryTokens: List<String>): Boolean {
        if (queryTokens.size != 1) return false
        val aliasTokens = alias.split(' ').filter { it.isNotEmpty() }
        return aliasTokens.firstOrNull()?.startsWith(queryTokens.single()) == true
    }

    private fun isSuggestionCandidate(entity: EntityRecord): Boolean {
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
        if (words !in 1..MAX_SUGGESTION_WORDS) return false
        if (!QueryMixPolicy.isPlausibleQuery(phrase)) return false
        return true
    }

    private fun suggestedCategory(entity: EntityRecord, domain: String): String {
        val raw = when (entity.kind) {
            EntityKinds.GAME -> "Gaming"
            EntityKinds.MUSIC_ARTIST, EntityKinds.ALBUM -> "Music"
            EntityKinds.TV_SHOW, EntityKinds.FILM, EntityKinds.ANIME -> "Film & TV"
            EntityKinds.BOOK -> "Books & Words"
            EntityKinds.ATHLETE, EntityKinds.TEAM -> "Sports & Movement"
            EntityKinds.SCIENCE -> "Science"
            EntityKinds.TECH -> "Tech"
            EntityKinds.HISTORY -> "History"
            EntityKinds.PLACE -> "Travel & Places"
            EntityKinds.CREATOR -> domain
            else -> domain
        }
        val canonical = TopicSuffixPolicy.normalizeCategory(raw) ?: when (raw.lowercase()) {
            "creators" -> "Creators"
            "topics" -> "Topics"
            "general" -> "General"
            else -> raw
        }
        val topic = MenuTopicPolicy.canonicalize(entity.name)
        return MenuRebuildPolicy.normalizeCategory(
            MenuTopicPolicy.canonicalize(canonical),
            topic,
        )
    }

    private companion object {
        const val MIN_QUERY_CHARS: Int = 2
        const val MAX_SUGGESTION_WORDS: Int = 8
        val MULTI_SPACE = Regex("\\s+")

        val SCORE_ORDER: Comparator<ScoredSuggestion> = compareByDescending<ScoredSuggestion> { it.score }
            .thenByDescending { it.entity.popularity }
            .thenBy { it.entity.name.lowercase() }
            .thenBy { it.entity.kind }
            .thenBy { it.entity.id }

        val KIND_WEIGHTS: Map<String, Double> = mapOf(
            EntityKinds.GAME to 1.0,
            EntityKinds.MUSIC_ARTIST to 1.0,
            EntityKinds.TV_SHOW to 1.0,
            EntityKinds.FILM to 1.0,
            EntityKinds.ANIME to 1.0,
            EntityKinds.BOOK to 1.0,
            EntityKinds.ATHLETE to 0.95,
            EntityKinds.TEAM to 0.95,
            EntityKinds.ALBUM to 0.85,
            EntityKinds.TECH to 0.80,
            EntityKinds.SCIENCE to 0.80,
            EntityKinds.HISTORY to 0.80,
            EntityKinds.PLACE to 0.70,
            EntityKinds.CREATOR to 0.60,
            EntityKinds.TOPIC to 0.55,
            EntityKinds.OTHER to 0.40,
        )
    }
}
