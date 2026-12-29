package com.example.feeder.menu

import com.example.feeder.discovery.QueryMixPolicy
import com.example.feeder.discovery.TopicSuffixPolicy
import com.example.feeder.graph.EntityKinds
import com.example.feeder.graph.EntityLinker
import com.example.feeder.graph.EntityQueryGuards
import com.example.feeder.graph.LinkedEntity
import com.example.feeder.preference.MenuMatcher
import com.example.feeder.storage.EvidencePolicy
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/** Provenance tags for a clustered topic. */
object TopicClusterProvenance {
    const val GRAPH_ENTITY = "graph_entity"
    const val YAKE_TFIDF = "yake_tfidf"
    const val MERGED = "merged"
}

/** Thresholds and bounds for [TopicClusteringEngine]. */
data class TopicClusteringConfig(
    /** Maximum ranked clusters returned in one run. */
    val maxClusters: Int = 64,
    /** Minimum confidence for a linked graph entity to anchor a tier-1 cluster. */
    val minPrimaryEntityConfidence: Double = 0.45,
    /** Cosine threshold for eat-level near-duplicate title vectors. */
    val duplicateCosineThreshold: Double = 0.84,
    /** Residual TF-IDF cosine threshold for unlinked eats. */
    val residualCosineThreshold: Double = 0.42,
    /** Minimum YAKE! relevance for a linked eat to contribute a residual phrase. */
    val linkedResidualMinRelevance: Double = 0.58,
    /** Minimum distinct evidence units for a linked-eat residual phrase cluster. */
    val minLinkedResidualSupport: Int = 2,
)

/** One stored eat paired with precomputed 4.1 links and 4.2 YAKE! keyphrases. */
data class TopicClusteringItem(
    val event: StoredEatEvent,
    val linkedEntities: List<LinkedEntity> = emptyList(),
    val keyphrases: List<ExtractedKeyphrase> = emptyList(),
)

/** Compact batch diagnostics for one clustering run. */
data class TopicClusteringDiagnostics(
    val filteredBlacklistEats: Int = 0,
    val filteredBlacklistTopics: Int = 0,
    val mergedDuplicates: Int = 0,
    val collapsedAliases: Int = 0,
    val tutorialEatsTagged: Int = 0,
)

/** One deterministic ranked topic cluster. */
data class TopicClusterResult(
    val topic: String,
    val normalizedTopic: String,
    val category: String,
    val subcategory: String?,
    val support: Int,
    val weight: Double,
    val matchedEntityIds: List<Long>,
    val aliases: List<String>,
    val sourceEatIds: List<String>,
    val provenance: String,
    val protectedMatch: Boolean,
    /** Independent fields this cluster's topic/entity was observed in (Phase 6.5). */
    val evidenceSignals: List<String> = emptyList(),
    /** Entity kinds linked in this cluster (empty for residual/Tier-2). */
    val entityKinds: List<String> = emptyList(),
    /** True when a single-eat title contains a specific unambiguous multi-word entity. */
    val specificMultiWordTitle: Boolean = false,
    /** True when the platform/subreddit domain conflicts with the linked entity kind. */
    val domainConflict: Boolean = false,
)

/** Batch clustering output: ranked clusters plus diagnostics. */
data class TopicClusteringResult(
    val clusters: List<TopicClusterResult>,
    val diagnostics: TopicClusteringDiagnostics,
) {
    val filteredBlacklistEats: Int get() = diagnostics.filteredBlacklistEats
    val filteredBlacklistTopics: Int get() = diagnostics.filteredBlacklistTopics
    val mergedDuplicates: Int get() = diagnostics.mergedDuplicates
    val collapsedAliases: Int get() = diagnostics.collapsedAliases
    val tutorialEatsTagged: Int get() = diagnostics.tutorialEatsTagged
}

/**
 * Deterministic graph + TF-IDF topic clustering for the AI-free Cook pipeline.
 *
 * Pipeline:
 *  1. Hard blacklist filtering over eat title/tags/description/keyphrases/links.
 *  2. Near-duplicate eat collapse using normalized title Jaccard + batch TF-IDF
 *     cosine plus creator/duration/entity-overlap hints.
 *  3. Tier 1 graph-entity anchored clusters (grouped by linked entity id, then
 *     merged through canonical alias/prefix matches).
 *  4. Tier 2 residual TF-IDF + YAKE! phrase clusters for unlinked eats and
 *     non-subsumed high-signal keyphrases.
 *  5. Deterministic textual merge reusing [MenuRebuildPolicy] `matches`,
 *     `mergeItems`, `dedupeForSanitize` and [MenuTopicPolicy]/[LabelPolicy].
 *  6. Category/subcategory inference via [TopicSuffixPolicy.normalizeCategory],
 *     [MenuRebuildPolicy.normalizeCategory], protected row preservation, and
 *     final hard blacklist/subcategory invariants.
 *
 * Pure JVM, no network, no schema changes, no new dependencies.
 */
class TopicClusteringEngine(
    val config: TopicClusteringConfig = TopicClusteringConfig(),
    private val extractor: YakeKeyphraseExtractor = YakeKeyphraseExtractor(
        YakeKeyphraseConfig(topN = 10),
    ),
) {
    /**
     * Orchestration convenience: runs 4.1 [EntityLinker], 4.2 [YakeKeyphraseExtractor]
     * and clustering deterministically over [events].
     */
    fun cluster(
        events: List<StoredEatEvent>,
        linker: EntityLinker,
        menuItems: List<StoredMenuItem> = emptyList(),
        blacklist: Collection<String> = emptyList(),
    ): TopicClusteringResult {
        val items = if (events.isEmpty()) {
            emptyList()
        } else {
            val links = linker.linkEatBatch(events)
            val phrases = extractor.extractFromEatBatch(events)
            events.mapIndexed { index, event ->
                TopicClusteringItem(
                    event = event,
                    linkedEntities = links[index],
                    keyphrases = phrases[index],
                )
            }
        }
        return clusterItems(items, menuItems, blacklist)
    }

    /** Pure in-memory clustering over precomputed links/keyphrases (no SQLite needed). */
    fun clusterItems(
        items: List<TopicClusteringItem>,
        menuItems: List<StoredMenuItem> = emptyList(),
        blacklist: Collection<String> = emptyList(),
    ): TopicClusteringResult {
        if (items.isEmpty()) {
            return TopicClusteringResult(emptyList(), TopicClusteringDiagnostics())
        }
        return ClusterRun(config, menuItems, BlacklistMatcher(blacklist)).execute(items)
    }
}

// ----------------------------------------------------------------------------
// Implementation
// ----------------------------------------------------------------------------

private val CLUSTER_WHITESPACE = Regex("\\s+")
private val CLUSTER_NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")

private fun normalizeKey(raw: String): String =
    LabelPolicy.canonicalLabel(raw)
        .replace(CLUSTER_NON_ALNUM, " ")
        .replace(CLUSTER_WHITESPACE, " ")
        .trim()

private fun stemKey(raw: String): String =
    MenuTopicPolicy.stemPhrase(normalizeKey(raw))

private class BlacklistMatcher(raw: Collection<String>) {
    private val terms: List<String> = BlacklistPolicy.sanitize(raw)
        .map { normalizeKey(it) }
        .filter { it.isNotEmpty() }
        .distinct()

    fun isActive(): Boolean = terms.isNotEmpty()

    fun matches(raw: String): Boolean {
        if (terms.isEmpty()) return false
        val text = normalizeKey(raw)
        if (text.isEmpty()) return false
        return terms.any { term -> MenuMatcher.containsWord(text, term) }
    }

    fun matchesAny(values: Iterable<String>): Boolean = values.any(::matches)
}

private class MutableCounters {
    var filteredBlacklistEats: Int = 0
    var filteredBlacklistTopics: Int = 0
    var mergedDuplicates: Int = 0
    var collapsedAliases: Int = 0
    var tutorialEatsTagged: Int = 0

    fun snapshot(): TopicClusteringDiagnostics = TopicClusteringDiagnostics(
        filteredBlacklistEats = filteredBlacklistEats,
        filteredBlacklistTopics = filteredBlacklistTopics,
        mergedDuplicates = mergedDuplicates,
        collapsedAliases = collapsedAliases,
        tutorialEatsTagged = tutorialEatsTagged,
    )
}

private class ClusterRun(
    private val config: TopicClusteringConfig,
    menuItems: List<StoredMenuItem>,
    private val blacklist: BlacklistMatcher,
) {
    private val counters = MutableCounters()
    private val protectedTopicRows: List<StoredMenuItem> = menuItems.filter {
        MenuPolicy.isProtected(it) && it.kind == com.example.feeder.storage.MenuItemKind.TOPIC
    }

    fun execute(rawItems: List<TopicClusteringItem>): TopicClusteringResult {
        // 1. Hard eat-level blacklist filter + deterministic preprocessing.
        val survivors = ArrayList<PreparedItem>(rawItems.size)
        rawItems.forEachIndexed { index, item ->
            if (eatMatchesBlacklist(item)) {
                counters.filteredBlacklistEats++
                return@forEachIndexed
            }
            survivors += PreparedItem(index, item)
        }
        if (survivors.isEmpty()) {
            return TopicClusteringResult(emptyList(), counters.snapshot())
        }
        survivors.sortWith(
            compareBy<PreparedItem> { it.item.event.timestamp }
                .thenBy { it.item.event.videoId }
                .thenBy { it.item.event.title }
                .thenBy { it.index },
        )
        for (prepared in survivors) {
            if (isTutorialEat(prepared.item)) counters.tutorialEatsTagged++
        }

        // 2. Eat-level near-duplicate collapse.
        val dedupeVectors = titleTfIdfVectors(survivors.map { titleDedupeTokens(it.item.event.title) })
        val duplicateGroups = duplicateGroups(survivors, dedupeVectors)
        val units = duplicateGroups.mapIndexed { groupIndex, group ->
            buildEvidenceUnit(groupIndex, group)
        }
        counters.mergedDuplicates = survivors.size - units.size

        // 3. Tier 1: graph-entity anchored clusters.
        val anchorByUnit = LinkedHashMap<String, LinkedEntity?>()
        val graphClusters = LinkedHashMap<Long, RawCluster>()
        val linkedResidualSignals = ArrayList<ResidualSignal>()
        val unlinkedUnits = ArrayList<EvidenceUnit>()

        for (unit in units) {
            val anchor = selectPrimaryLink(unit.linkedEntities)?.takeIf {
                isValidTopicLabel(cleanGraphLabel(it.name))
            }
            anchorByUnit[unit.key] = anchor
            if (anchor != null) {
                val cluster = graphClusters.getOrPut(anchor.entityId) {
                    RawCluster(
                        topic = cleanGraphLabel(anchor.name),
                        provenance = TopicClusterProvenance.GRAPH_ENTITY,
                        includesGraphEntity = true,
                    )
                }
                addUnitToCluster(cluster, unit, anchor)
                // High-signal YAKE! phrases not already subsumed by the linked entity.
                for (signal in residualPhrasesForUnit(unit, linked = true)) {
                    linkedResidualSignals += signal
                }
            } else {
                unlinkedUnits += unit
            }
        }

        for (cluster in graphClusters.values) refineGraphClusterTopic(cluster)

        val rawClusters = ArrayList<RawCluster>()
        rawClusters += graphClusters.values
            .sortedWith(compareBy<RawCluster> { normalizeKey(it.topic) }.thenBy { it.units.keys.first() })

        // 4. Tier 2: residual TF-IDF + YAKE! clustering.
        val residualVectors = residualTfIdfVectors(units)
        rawClusters += buildUnlinkedResidualClusters(unlinkedUnits, residualVectors)
        rawClusters += buildLinkedResidualClusters(linkedResidualSignals)

        // 5. Deterministic textual/alias merge pass. Protected rows are matched
        // after merging so they always keep the user's exact label/category.
        val merged = mergeTextually(rawClusters)
        val protectedCombined = combineSameProtectedMatches(merged)

        // 6. Finalize categories/subcategories, protected preservation and hard blacklist.
        val finalized = ArrayList<TopicClusterResult>(protectedCombined.size)
        for (cluster in protectedCombined) {
            finalizeCluster(cluster)?.let { result ->
                if (isClusterBlacklisted(result)) {
                    counters.filteredBlacklistTopics++
                } else {
                    finalized += result
                }
            }
        }
        finalized.sortWith(
            compareByDescending<TopicClusterResult> { it.weight }
                .thenByDescending { it.support }
                .thenByDescending { it.protectedMatch }
                .thenBy { it.normalizedTopic }
                .thenBy { it.topic },
        )
        val limited = finalized.take(config.maxClusters.coerceAtLeast(1))
        return TopicClusteringResult(limited, counters.snapshot())
    }

    // ------------------------------------------------------------------
    // Input prep, blacklist and tutorial tagging
    // ------------------------------------------------------------------

    private class PreparedItem(
        val index: Int,
        val item: TopicClusteringItem,
    ) {
        val event: StoredEatEvent get() = item.event
    }

    private fun eatMatchesBlacklist(item: TopicClusteringItem): Boolean {
        if (!blacklist.isActive()) return false
        val event = item.event
        if (blacklist.matches(event.title)) return true
        val evidence = event.evidence
        if (evidence != null) {
            if (blacklist.matches(evidence.description)) return true
            if (blacklist.matchesAny(evidence.tags)) return true
            if (blacklist.matches(evidence.platformContext)) return true
            if (blacklist.matchesAny(evidence.platformExtras.values)) return true
        }
        for (phrase in item.keyphrases) {
            if (blacklist.matches(phrase.phrase) || blacklist.matches(phrase.normalizedPhrase)) {
                return true
            }
        }
        for (link in item.linkedEntities) {
            if (blacklist.matches(link.name) ||
                blacklist.matches(link.normalizedName) ||
                blacklist.matches(link.matchedSpan)
            ) {
                return true
            }
        }
        return false
    }

    private fun isTutorialEat(item: TopicClusteringItem): Boolean {
        val event = item.event
        val keys = ArrayList<String>(4)
        keys += normalizeKey(event.title)
        event.evidence?.tags.orEmpty().forEach { keys += normalizeKey(it) }
        event.evidence?.categories.orEmpty().forEach { keys += normalizeKey(it) }
        for (key in keys) {
            if (key.isEmpty()) continue
            if (key.contains("howto") || key.contains("how to")) return true
            if (MenuMatcher.containsWord(key, "tutorial") ||
                MenuMatcher.containsWord(key, "tutorials") ||
                MenuMatcher.containsWord(key, "guide") ||
                MenuMatcher.containsWord(key, "guides") ||
                MenuMatcher.containsWord(key, "walkthrough") ||
                MenuMatcher.containsWord(key, "playthrough")
            ) {
                return true
            }
        }
        return false
    }

    // ------------------------------------------------------------------
    // Eat near-duplicate detection (title Jaccard + TF-IDF cosine + hints)
    // ------------------------------------------------------------------

    private fun titleDedupeTokens(title: String): List<String> =
        normalizeKey(title)
            .split(' ')
            .filter { it.isNotEmpty() && it !in STOP_WORDS && it !in FORMAT_NOISE }
            .distinct()

    private fun titleTfIdfVectors(tokenLists: List<List<String>>): List<Map<String, Double>> =
        tfIdfVectors(tokenLists)

    private fun duplicateGroups(
        items: List<PreparedItem>,
        vectors: List<Map<String, Double>>,
    ): List<List<PreparedItem>> {
        val parent = IntArray(items.size) { it }
        fun find(x: Int): Int {
            var current = x
            while (parent[current] != current) {
                parent[current] = parent[parent[current]]
                current = parent[current]
            }
            return current
        }
        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) {
                if (ra < rb) parent[rb] = ra else parent[ra] = rb
            }
        }

        val tokenSets = items.map { titleDedupeTokens(it.event.title).toSet() }
        val titleKeys = items.map { normalizeKey(it.event.title) }
        val creatorKeys = items.map { normalizeKey(it.event.creator) }
        val durations = items.map { it.event.evidence?.durationSec?.coerceAtLeast(0) ?: 0 }

        for (i in items.indices) {
            for (j in i + 1 until items.size) {
                val sameTitle = titleKeys[i].isNotEmpty() && titleKeys[i] == titleKeys[j]
                val jaccard = jaccard(tokenSets[i], tokenSets[j])
                val cosine = cosine(vectors[i], vectors[j])
                val entityOverlap = sharedEntityIds(items[i].item, items[j].item)
                val creatorSame = creatorKeys[i].isNotEmpty() && creatorKeys[i] == creatorKeys[j]
                val durationSame = durations[i] > 0 && durations[i] == durations[j]
                val numberedVariant = numberedPrefixVariant(
                    titleDedupeTokens(items[i].event.title),
                    titleDedupeTokens(items[j].event.title),
                )
                val duplicate = when {
                    sameTitle -> true
                    numberedVariant && jaccard >= 0.55 -> true
                    jaccard >= 0.85 && (entityOverlap || creatorSame || durationSame) -> true
                    cosine >= config.duplicateCosineThreshold &&
                        entityOverlap &&
                        jaccard >= config.duplicateCosineThreshold -> true
                    cosine >= 0.90 &&
                        (creatorSame || durationSame || numberedVariant) &&
                        jaccard >= 0.55 -> true
                    entityOverlap && creatorSame && durationSame && jaccard >= 0.35 -> true
                    else -> false
                }
                if (duplicate) union(i, j)
            }
        }
        return items.indices
            .groupBy { find(it) }
            .toSortedMap()
            .values
            .map { indices -> indices.sorted().map { items[it] } }
    }

    private fun numberedPrefixVariant(first: List<String>, second: List<String>): Boolean {
        if (first.size < 2 || second.size < 2) return false
        val shorter = if (first.size <= second.size) first else second
        val longer = if (first.size <= second.size) second else first
        if (shorter.size == longer.size) return false
        for (index in shorter.indices) {
            if (shorter[index] != longer[index]) return false
        }
        val extra = longer.drop(shorter.size)
        return extra.isNotEmpty() && extra.all { token -> token.all(Char::isDigit) }
    }

    private class EvidenceUnit(
        val key: String,
        val representative: PreparedItem,
        val items: List<PreparedItem>,
        val sourceEatIds: List<String>,
        val linkedEntities: List<LinkedEntity>,
        val keyphrases: List<ExtractedKeyphrase>,
        val isTutorial: Boolean,
    ) {
        val event: StoredEatEvent get() = representative.event
    }

    private fun buildEvidenceUnit(groupIndex: Int, group: List<PreparedItem>): EvidenceUnit {
        val representative = group.first()
        val allVideoIds = group.map { prepared ->
            prepared.event.videoId.ifBlank { "eat_${prepared.index}" }
        }.distinct()
        val linksById = LinkedHashMap<Long, LinkedEntity>()
        for (prepared in group) {
            for (link in prepared.item.linkedEntities) {
                val existing = linksById[link.entityId]
                if (existing == null || link.confidence > existing.confidence) {
                    linksById[link.entityId] = link
                }
            }
        }
        val links = linksById.values.sortedWith(
            compareByDescending<LinkedEntity> { it.confidence }
                .thenBy { it.normalizedName }
                .thenBy { it.kind }
                .thenBy { it.entityId },
        )
        val phrasesByKey = LinkedHashMap<String, ExtractedKeyphrase>()
        for (prepared in group) {
            for (kp in prepared.item.keyphrases) {
                val key = normalizeKey(kp.normalizedPhrase.ifBlank { kp.phrase })
                if (key.isEmpty()) continue
                val existing = phrasesByKey[key]
                if (existing == null || kp.score < existing.score) phrasesByKey[key] = kp
            }
        }
        val phrases = phrasesByKey.values.sortedWith(
            compareBy<ExtractedKeyphrase> { it.score }
                .thenByDescending { it.frequency }
                .thenBy { it.normalizedPhrase },
        )
        return EvidenceUnit(
            key = "unit_${groupIndex}_${representative.event.videoId.ifBlank { representative.index.toString() }}",
            representative = representative,
            items = group,
            sourceEatIds = allVideoIds.sorted(),
            linkedEntities = links,
            keyphrases = phrases,
            isTutorial = group.any { isTutorialEat(it.item) },
        )
    }

    // ------------------------------------------------------------------
    // Tier 1: graph-entity anchoring
    // ------------------------------------------------------------------

    private fun selectPrimaryLink(links: List<LinkedEntity>): LinkedEntity? {
        val candidates = links.filter {
            it.confidence >= config.minPrimaryEntityConfidence &&
                it.name.isNotBlank() &&
                !EntityQueryGuards.isUrlOrDomain(it.name) &&
                !EntityQueryGuards.looksLikeBareYearOrCode(it.name)
        }
        if (candidates.isEmpty()) return null
        val maxConfidence = candidates.maxOf { it.confidence }
        val artists = candidates.filter {
            it.kind == EntityKinds.MUSIC_ARTIST &&
                it.confidence >= maxOf(config.minPrimaryEntityConfidence, maxConfidence - 0.30)
        }
        val pool = if (artists.isNotEmpty()) artists else candidates
        return pool.sortedWith(
            compareByDescending<LinkedEntity> { it.confidence + kindPriority(it.kind) }
                .thenByDescending { it.confidence }
                .thenBy { it.normalizedName }
                .thenBy { it.kind }
                .thenBy { it.entityId },
        ).first()
    }

    private fun kindPriority(kind: String): Double = when (kind) {
        EntityKinds.GAME,
        EntityKinds.MUSIC_ARTIST,
        EntityKinds.TV_SHOW,
        EntityKinds.FILM,
        EntityKinds.ANIME,
        EntityKinds.BOOK,
        EntityKinds.ATHLETE,
        EntityKinds.TEAM,
        EntityKinds.TECH,
        EntityKinds.SCIENCE,
        EntityKinds.HISTORY,
        -> 0.04
        EntityKinds.CREATOR,
        EntityKinds.ALBUM,
        -> 0.02
        EntityKinds.PLACE -> 0.0
        EntityKinds.TOPIC -> -0.02
        else -> -0.04
    }

    private fun cleanGraphLabel(raw: String): String {
        val stripped = EntityQueryGuards.stripEditionJunk(raw)
        val cleaned = MenuPolicy.normalizeTopic(stripped.ifBlank { raw })
        return displayCase(cleaned)
    }

    private fun displayCase(raw: String): String {
        val letters = raw.filter { it.isLetter() }
        if (letters.isEmpty() || letters.any { it.isLowerCase() }) return raw
        return raw.split(' ').joinToString(" ") { token ->
            val trimmed = token.trim(',', '.', ':', ';')
            val suffix = token.substring(trimmed.length)
            val display = when {
                trimmed.isEmpty() -> token
                trimmed.all { it.isDigit() } -> trimmed
                trimmed in ROMAN_NUMERALS -> trimmed
                else -> trimmed.lowercase(Locale.ROOT)
                    .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() } +
                    suffix
            }
            display
        }
    }

    private fun refineGraphClusterTopic(cluster: RawCluster) {
        val currentKey = normalizeKey(cluster.topic)
        if (currentKey.isEmpty()) return
        val anchorKinds = cluster.anchorLinks.map { it.kind }.toSet()
        val candidates = ArrayList<Pair<String, String>>()
        for (link in cluster.allLinks().filter { it.kind in anchorKinds }) {
            val nameLabel = cleanGraphLabel(link.name)
            if (isValidTopicLabel(nameLabel)) {
                candidates += nameLabel to normalizeKey(nameLabel)
            }
            val spanTokens = normalizeKey(link.matchedSpan)
                .split(' ')
                .filter { it.isNotEmpty() }
            if (spanTokens.size >= 2 &&
                spanTokens.none { it.length == 1 } &&
                spanTokens.any { it.length >= 3 }
            ) {
                val spanLabel = spanTokens.joinToString(" ") { token ->
                    when {
                        token.uppercase(Locale.ROOT) in ROMAN_NUMERALS -> token.uppercase(Locale.ROOT)
                        token.all { it.isDigit() } -> token
                        else -> token.replaceFirstChar { it.titlecase(Locale.ROOT) }
                    }
                }
                if (isValidTopicLabel(spanLabel)) {
                    candidates += spanLabel to normalizeKey(spanLabel)
                }
            }
        }
        val shorterVariants = candidates.filter { (_, key) ->
            key.length >= 2 && key != currentKey && currentKey.startsWith("$key ")
        }
        val best = shorterVariants.sortedWith(
            compareBy<Pair<String, String>> { it.second.split(' ').size }
                .thenBy { it.second.length }
                .thenBy { it.first.lowercase(Locale.ROOT) },
        ).firstOrNull()
        if (best != null) cluster.topic = best.first
    }

    // ------------------------------------------------------------------
    // Tier 2: residual candidates + TF-IDF
    // ------------------------------------------------------------------

    private class ResidualCandidate(
        val label: String,
        val relevance: Double,
        val ngramSize: Int,
        val rank: Int,
    )

    private class ResidualSignal(
        val unit: EvidenceUnit,
        val candidate: ResidualCandidate,
    ) {
        val labelKey: String get() = normalizeKey(candidate.label)
    }

    private fun subsumedByLinks(label: String, links: List<LinkedEntity>): Boolean {
        val labelTokens = normalizeKey(label).split(' ').filter { it.isNotEmpty() }
        if (labelTokens.isEmpty()) return false
        val labelKey = normalizeKey(label)
        for (link in links) {
            val names = listOf(link.name, link.normalizedName, link.matchedSpan)
            for (name in names) {
                val nameKey = normalizeKey(cleanGraphLabel(name).ifBlank { name })
                if (nameKey.isEmpty()) continue
                val nameTokens = nameKey.split(' ').filter { it.isNotEmpty() }
                if (labelKey == nameKey) return true
                if (MenuTopicPolicy.sameInterest(label, name)) return true
                if (labelTokens.all { it in nameTokens } || nameTokens.all { it in labelTokens }) return true
                val meaningfulLabel = labelTokens.filter {
                    it.length >= 4 && it !in STOP_WORDS && it !in FORMAT_NOISE
                }
                val meaningfulName = nameTokens.filter {
                    it.length >= 4 && it !in STOP_WORDS && it !in FORMAT_NOISE
                }
                if (meaningfulLabel.any { it in meaningfulName }) return true
                if (MenuMatcher.containsWord(labelKey, nameKey) || MenuMatcher.containsWord(nameKey, labelKey)) {
                    return true
                }
            }
        }
        return false
    }

    private fun residualTfIdfVectors(units: List<EvidenceUnit>): Map<String, Map<String, Double>> {
        val tokenLists = units.map { residualDocTokens(it) }
        val vectors = tfIdfVectors(tokenLists)
        val result = HashMap<String, Map<String, Double>>(units.size)
        units.forEachIndexed { index, unit -> result[unit.key] = vectors[index] }
        return result
    }

    private fun residualDocTokens(unit: EvidenceUnit): List<String> {
        val tokens = ArrayList<String>()
        fun addText(text: String) {
            if (text.isBlank()) return
            val words = normalizeKey(ThemeSignalPolicy.stripAllHashtags(text))
                .split(' ')
                .filter { it.isNotEmpty() && it !in STOP_WORDS && it !in FORMAT_NOISE }
                .filter { !ThemeSignalPolicy.isPlatformNoiseToken(it) && !ThemeSignalPolicy.isMetaSubredditToken(it) }
            for (word in words) tokens += "u:$word"
            for (index in 0 until words.size - 1) {
                tokens += "b:${words[index]} ${words[index + 1]}"
            }
        }
        for (prepared in unit.items) {
            val event = prepared.event
            addText(event.title)
            val evidence = event.evidence
            evidence?.tags.orEmpty().forEach(::addText)
            prepared.item.keyphrases.forEach { addText(it.phrase) }
        }
        return tokens
    }

    private fun buildUnlinkedResidualClusters(
        unlinkedUnits: List<EvidenceUnit>,
        vectors: Map<String, Map<String, Double>>,
    ): List<RawCluster> {
        if (unlinkedUnits.isEmpty()) return emptyList()
        val candidatesByUnit = unlinkedUnits.associate { unit ->
            unit.key to residualPhrasesForUnit(unit, linked = false)
        }
        val parent = IntArray(unlinkedUnits.size) { it }
        fun find(x: Int): Int {
            var current = x
            while (parent[current] != current) {
                parent[current] = parent[parent[current]]
                current = parent[current]
            }
            return current
        }
        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) {
                if (ra < rb) parent[rb] = ra else parent[ra] = rb
            }
        }
        for (i in unlinkedUnits.indices) {
            val unitI = unlinkedUnits[i]
            val signalsI = candidatesByUnit.getValue(unitI.key)
            for (j in i + 1 until unlinkedUnits.size) {
                val unitJ = unlinkedUnits[j]
                val signalsJ = candidatesByUnit.getValue(unitJ.key)
                val sharedPhrase = signalsI.any { a ->
                    signalsJ.any { b -> sameResidualLabel(a.candidate.label, b.candidate.label) }
                }
                val cosine = cosine(
                    vectors[unitI.key].orEmpty(),
                    vectors[unitJ.key].orEmpty(),
                )
                val sharedToken = residualTokenOverlap(unitI, unitJ) > 0.0
                if (sharedPhrase || (cosine >= config.residualCosineThreshold && sharedToken)) {
                    union(i, j)
                }
            }
        }
        val groups = unlinkedUnits.indices.groupBy { find(it) }.toSortedMap().values
        val out = ArrayList<RawCluster>()
        for (indices in groups) {
            val groupUnits = indices.map { unlinkedUnits[it] }
            val allSignals = groupUnits.flatMap { candidatesByUnit.getValue(it.key) }
            val label = chooseResidualLabel(allSignals) ?: continue
            val cluster = RawCluster(
                topic = label,
                provenance = TopicClusterProvenance.YAKE_TFIDF,
                includesGraphEntity = false,
            )
            for (unit in groupUnits) addUnitToCluster(cluster, unit, null)
            for (signal in allSignals) {
                cluster.residualPhrases += ResidualPhrase(
                    label = signal.candidate.label,
                    relevance = signal.candidate.relevance,
                    unitKey = signal.unit.key,
                )
            }
            out += cluster
        }
        return out
    }

    private fun residualTokenOverlap(a: EvidenceUnit, b: EvidenceUnit): Double {
        val tokensA = residualDocTokens(a).map { it.removePrefix("u:").removePrefix("b:") }
            .flatMap { it.split(' ') }
            .filter { !it.startsWith("u:") && !it.startsWith("b:") }
            .toSet()
        val tokensB = residualDocTokens(b).map { it.removePrefix("u:").removePrefix("b:") }
            .flatMap { it.split(' ') }
            .filter { !it.startsWith("u:") && !it.startsWith("b:") }
            .toSet()
        return jaccard(tokensA, tokensB)
    }

    private fun buildLinkedResidualClusters(signals: List<ResidualSignal>): List<RawCluster> {
        if (signals.isEmpty()) return emptyList()
        val sorted = signals.sortedWith(
            compareBy<ResidualSignal> { normalizeKey(it.candidate.label) }
                .thenBy { it.unit.key }
                .thenBy { it.candidate.rank },
        )
        val parent = IntArray(sorted.size) { it }
        fun find(x: Int): Int {
            var current = x
            while (parent[current] != current) {
                parent[current] = parent[parent[current]]
                current = parent[current]
            }
            return current
        }
        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) {
                if (ra < rb) parent[rb] = ra else parent[ra] = rb
            }
        }
        for (i in sorted.indices) {
            for (j in i + 1 until sorted.size) {
                if (sameResidualLabel(sorted[i].candidate.label, sorted[j].candidate.label)) {
                    union(i, j)
                }
            }
        }
        val out = ArrayList<RawCluster>()
        for (indices in sorted.indices.groupBy { find(it) }.toSortedMap().values) {
            val group = indices.map { sorted[it] }
            val distinctUnits = group.map { it.unit.key }.distinct()
            if (distinctUnits.size < config.minLinkedResidualSupport.coerceAtLeast(1)) continue
            val label = chooseResidualLabel(group) ?: continue
            val cluster = RawCluster(
                topic = label,
                provenance = TopicClusterProvenance.YAKE_TFIDF,
                includesGraphEntity = false,
            )
            for (signal in group) {
                addUnitToCluster(cluster, signal.unit, null)
                cluster.residualPhrases += ResidualPhrase(
                    label = signal.candidate.label,
                    relevance = signal.candidate.relevance,
                    unitKey = signal.unit.key,
                )
            }
            out += cluster
        }
        return out
    }

    private class ResidualPhrase(
        val label: String,
        val relevance: Double,
        val unitKey: String,
    )

    private fun chooseResidualLabel(signals: List<ResidualSignal>): String? {
        if (signals.isEmpty()) return null
        val grouped = LinkedHashMap<String, MutableList<ResidualSignal>>()
        for (signal in signals) {
            val key = normalizeKey(signal.candidate.label)
            if (key.isEmpty()) continue
            grouped.getOrPut(key) { ArrayList() } += signal
        }
        val ranked = grouped.entries.map { (key, group) ->
            val distinctUnits = group.map { it.unit.key }.distinct().size
            val maxRelevance = group.maxOf { it.candidate.relevance }
            val avgRankBonus = group.map { 1.0 / (it.candidate.rank + 1.0) }.average()
            val phraseLength = key.split(' ').size
            val lengthBonus = when (phraseLength) {
                1 -> 0.05
                2, 3 -> 0.15
                else -> 0.0
            }
            Triple(key, group, distinctUnits * 2.0 + maxRelevance + avgRankBonus + lengthBonus)
        }.sortedWith(
            compareByDescending<Triple<String, MutableList<ResidualSignal>, Double>> { it.third }
                .thenBy { it.first.length }
                .thenBy { it.first },
        )
        for ((_, group, _) in ranked) {
            val surface = group
                .sortedWith(
                    compareByDescending<ResidualSignal> { it.candidate.relevance }
                        .thenBy { it.candidate.rank }
                        .thenBy { normalizeKey(it.candidate.label) },
                )
                .first()
                .candidate
                .label
            val cleaned = cleanResidualLabel(surface) ?: continue
            if (!isValidTopicLabel(cleaned)) continue
            return cleaned
        }
        return null
    }

    private fun sameResidualLabel(a: String, b: String): Boolean {
        val keyA = normalizeKey(a)
        val keyB = normalizeKey(b)
        if (keyA.isEmpty() || keyB.isEmpty()) return false
        if (keyA == keyB) return true
        if (stemKey(a) == stemKey(b)) return true
        if (MenuTopicPolicy.sameInterest(a, b)) {
            val tokensA = keyA.split(' ')
            val tokensB = keyB.split(' ')
            val minTokens = minOf(tokensA.size, tokensB.size)
            if (minTokens >= 2 && meaningfulResidualTokens(a).any { it in meaningfulResidualTokens(b) }) {
                return true
            }
        }
        return false
    }

    private fun meaningfulResidualTokens(raw: String): Set<String> =
        normalizeKey(raw).split(' ')
            .filter { it.length >= 3 }
            .filter { it !in STOP_WORDS && it !in FORMAT_NOISE }
            .filter { !it.all { ch -> ch.isDigit() } }
            .filter { !ThemeSignalPolicy.isCommonWordToken(it) }
            .filter { !ThemeSignalPolicy.isPlatformNoiseToken(it) }
            .filter { !ThemeSignalPolicy.isMetaSubredditToken(it) }
            .toSet()

    private fun residualPhrasesForUnit(unit: EvidenceUnit, linked: Boolean): List<ResidualSignal> {
        val candidates = ArrayList<ResidualCandidate>()
        val seen = HashSet<String>()
        unit.keyphrases.forEachIndexed { rank, kp ->
            if (linked && kp.relevance < config.linkedResidualMinRelevance) return@forEachIndexed
            val label = cleanResidualLabel(kp.phrase) ?: return@forEachIndexed
            if (linked && subsumedByLinks(label, unit.linkedEntities)) return@forEachIndexed
            if (linked && normalizeKey(label) in ENTITY_GENERIC_LABELS) return@forEachIndexed
            val key = stemKey(label)
            if (!seen.add(key)) return@forEachIndexed
            candidates += ResidualCandidate(
                label = label,
                relevance = kp.relevance.coerceIn(0.0, 1.0),
                ngramSize = kp.ngramSize,
                rank = rank,
            )
        }
        if (candidates.isEmpty() && !linked) {
            val titleLabel = cleanResidualLabel(unit.event.title)
            if (titleLabel != null) {
                candidates += ResidualCandidate(
                    label = titleLabel,
                    relevance = 0.4,
                    ngramSize = normalizeKey(titleLabel).split(' ').size,
                    rank = Int.MAX_VALUE / 2,
                )
            }
        }
        return candidates.map { ResidualSignal(unit, it) }
    }

    // ------------------------------------------------------------------
    // Raw cluster model, textual merge and protected rows
    // ------------------------------------------------------------------

    private class RawCluster(
        var topic: String,
        var provenance: String,
        var includesGraphEntity: Boolean,
        val units: LinkedHashMap<String, EvidenceUnit> = LinkedHashMap(),
        val anchorLinks: MutableList<LinkedEntity> = ArrayList(),
        val aliases: LinkedHashSet<String> = LinkedHashSet(),
        val residualPhrases: MutableList<ResidualPhrase> = ArrayList(),
    ) {
        fun allLinks(): List<LinkedEntity> {
            val byId = LinkedHashMap<Long, LinkedEntity>()
            val ordered = ArrayList<LinkedEntity>()
            for (unit in units.values) ordered += unit.linkedEntities
            ordered += anchorLinks
            for (link in ordered) {
                val existing = byId[link.entityId]
                if (existing == null || link.confidence > existing.confidence) {
                    byId[link.entityId] = link
                }
            }
            return byId.values.sortedWith(
                compareByDescending<LinkedEntity> { it.confidence }
                    .thenBy { it.normalizedName }
                    .thenBy { it.entityId },
            )
        }

        fun sourceEatIds(): List<String> =
            units.values.flatMap { it.sourceEatIds }.distinct().sorted()

        fun evidenceConfidence(): Double {
            val anchor = anchorLinks.maxOfOrNull { it.confidence }
            if (anchor != null) return anchor
            val residual = residualPhrases.maxOfOrNull { it.relevance }
            return residual ?: 0.5
        }

        fun toSyntheticItem(id: String): StoredMenuItem = StoredMenuItem(
            id = id,
            topic = topic,
            weight = 1.0,
            source = "AI",
            aliases = aliases.toList(),
            category = "",
            subcategory = "",
            support = units.size,
            locked = false,
        )
    }

    private fun addUnitToCluster(cluster: RawCluster, unit: EvidenceUnit, anchor: LinkedEntity?) {
        if (!cluster.units.containsKey(unit.key)) {
            cluster.units[unit.key] = unit
        }
        if (anchor != null && cluster.anchorLinks.none { it.entityId == anchor.entityId }) {
            cluster.anchorLinks += anchor
        }
    }

    private fun mergeTextually(initial: List<RawCluster>): List<RawCluster> {
        var clusters = initial.toList()
        var changed = true
        var iteration = 0
        while (changed && iteration < 24) {
            changed = false
            iteration++
            val ordered = clusters.sortedWith(
                compareBy<RawCluster> { normalizeKey(it.topic) }
                    .thenBy { it.provenance }
                    .thenBy { it.units.keys.minOrNull().orEmpty() },
            )
            val out = ArrayList<RawCluster>(ordered.size)
            for (cluster in ordered) {
                val index = out.indexOfFirst { existing -> canMergeTextually(existing, cluster) }
                if (index >= 0) {
                    out[index] = combineRawClusters(out[index], cluster)
                    changed = true
                } else {
                    out += cluster
                }
            }
            clusters = out
        }
        return clusters
    }

    private fun canMergeTextually(a: RawCluster, b: RawCluster): Boolean {
        val keyA = normalizeKey(a.topic)
        val keyB = normalizeKey(b.topic)
        if (keyA.isEmpty() || keyB.isEmpty()) return false
        if (keyA == keyB) return true
        val stemA = stemKey(a.topic)
        val stemB = stemKey(b.topic)
        if (stemA.isNotEmpty() && stemA == stemB) return true
        val tokensA = keyA.split(' ')
        val tokensB = keyB.split(' ')
        val minTokens = minOf(tokensA.size, tokensB.size)
        if (a.includesGraphEntity && b.includesGraphEntity) {
            if (minTokens < 2) return false
            if (tokenPrefixMatch(tokensA, tokensB) || tokenPrefixMatch(tokensB, tokensA)) return true
            return MenuMatcher.containsWord(keyA, keyB) || MenuMatcher.containsWord(keyB, keyA)
        }
        // Never fold a residual/keyphrase cluster into a linked graph entity
        // (or vice versa): unrelated thin eats must stay held/separate.
        if (a.includesGraphEntity != b.includesGraphEntity) return false
        val syntheticA = a.toSyntheticItem("merge_a")
        val syntheticB = b.toSyntheticItem("merge_b")
        val matched = MenuRebuildPolicy.matches(syntheticA, b.topic, "") ||
            MenuRebuildPolicy.matches(syntheticB, a.topic, "")
        if (!matched) return false
        if (minTokens < 2) {
            val shorterKey = if (tokensA.size <= tokensB.size) keyA else keyB
            val longerKey = if (tokensA.size <= tokensB.size) keyB else keyA
            if (!(longerKey == shorterKey || longerKey.startsWith("$shorterKey "))) return false
        }
        return true
    }

    private fun tokenPrefixMatch(shorter: List<String>, longer: List<String>): Boolean {
        if (shorter.isEmpty() || shorter.size >= longer.size) return false
        for (index in shorter.indices) {
            if (shorter[index] != longer[index]) return false
        }
        return true
    }

    private fun combineRawClusters(a: RawCluster, b: RawCluster): RawCluster {
        val syntheticA = a.toSyntheticItem("merge_a")
        val syntheticB = b.toSyntheticItem("merge_b")
        val mergedSynthetic = run {
            val profile = StoredUserProfile(menuItems = listOf(syntheticA, syntheticB))
            val deduped = MenuRebuildPolicy.dedupeForSanitize(profile)
            deduped.menuItems.singleOrNull() ?: MenuRebuildPolicy.mergeItems(syntheticA, syntheticB)
        }
        val topic = chooseMergedTopic(a, b)
        val out = RawCluster(
            topic = topic,
            provenance = TopicClusterProvenance.MERGED,
            includesGraphEntity = a.includesGraphEntity || b.includesGraphEntity,
        )
        for ((key, unit) in a.units) out.units.putIfAbsent(key, unit)
        for ((key, unit) in b.units) out.units.putIfAbsent(key, unit)
        for (link in a.anchorLinks + b.anchorLinks) {
            if (out.anchorLinks.none { it.entityId == link.entityId }) out.anchorLinks += link
        }
        for (alias in a.aliases) out.aliases += alias
        for (alias in b.aliases) out.aliases += alias
        for (alias in mergedSynthetic.aliases) out.aliases += alias
        for (candidate in listOf(a.topic, b.topic)) {
            if (normalizeKey(candidate) != normalizeKey(topic)) out.aliases += candidate
        }
        val residualKeys = HashSet<String>()
        for (phrase in a.residualPhrases + b.residualPhrases) {
            val key = normalizeKey(phrase.label)
            if (residualKeys.add(key)) out.residualPhrases += phrase
        }
        return out
    }

    private fun chooseMergedTopic(a: RawCluster, b: RawCluster): String {
        val keyA = normalizeKey(a.topic)
        val keyB = normalizeKey(b.topic)
        if (keyA == keyB) {
            return when {
                a.includesGraphEntity && !b.includesGraphEntity -> a.topic
                b.includesGraphEntity && !a.includesGraphEntity -> b.topic
                a.topic.length <= b.topic.length -> a.topic
                else -> b.topic
            }
        }
        if (isShorterPrefixOf(a.topic, b.topic)) return a.topic
        if (isShorterPrefixOf(b.topic, a.topic)) return b.topic
        if (a.includesGraphEntity != b.includesGraphEntity) {
            return if (a.includesGraphEntity) a.topic else b.topic
        }
        if (a.units.size != b.units.size) {
            return if (a.units.size > b.units.size) a.topic else b.topic
        }
        if (a.topic.length != b.topic.length) {
            return if (a.topic.length < b.topic.length) a.topic else b.topic
        }
        return if (keyA <= keyB) a.topic else b.topic
    }

    private fun isShorterPrefixOf(shorter: String, longer: String): Boolean {
        val keyShort = normalizeKey(shorter)
        val keyLong = normalizeKey(longer)
        if (keyShort.isEmpty() || keyShort == keyLong) return false
        if (!keyLong.startsWith("$keyShort ")) return false
        // Avoid collapsing a one-letter acronym unless it is at least 2 chars.
        return keyShort.length >= 2
    }

    private fun combineSameProtectedMatches(clusters: List<RawCluster>): List<RawCluster> {
        if (protectedTopicRows.isEmpty()) return clusters
        val assigned = ArrayList<Pair<RawCluster, StoredMenuItem?>>()
        for (cluster in clusters) {
            val match = findProtectedMatch(cluster)
            if (match == null) {
                assigned += cluster to null
                continue
            }
            val existingIndex = assigned.indexOfFirst { it.second?.id == match.id }
            if (existingIndex >= 0) {
                assigned[existingIndex] = combineRawClusters(assigned[existingIndex].first, cluster) to match
            } else {
                assigned += cluster to match
            }
        }
        return assigned.map { it.first }
    }

    private fun findProtectedMatch(cluster: RawCluster): StoredMenuItem? {
        if (protectedTopicRows.isEmpty()) return null
        val provisional = ProvisionalLabels(
            topic = cluster.topic,
            normalized = normalizeKey(cluster.topic),
            category = inferCategory(cluster, cluster.topic),
            subcategory = inferSubcategory(cluster, cluster.topic, inferCategory(cluster, cluster.topic)),
            aliases = collectRawAliases(cluster),
        )
        val candidates = ArrayList<Pair<StoredMenuItem, Int>>()
        for (item in protectedTopicRows) {
            val itemLabels = listOf(item.topic) + item.aliases
            val exactTopic = normalizeKey(item.topic) == provisional.normalized
            val matchedByPrimary = MenuRebuildPolicy.matches(
                item,
                provisional.topic,
                provisional.subcategory.orEmpty(),
            )
            val matchedByAlias = itemLabels.any { protectedLabel ->
                provisional.aliases.any { alias ->
                    MenuTopicPolicy.sameInterest(protectedLabel, alias) &&
                        (LabelPolicy.canonicalLabel(item.subcategory).isEmpty() ||
                            provisional.subcategory.isNullOrBlank() ||
                            LabelPolicy.canonicalLabel(item.subcategory) ==
                            LabelPolicy.canonicalLabel(provisional.subcategory.orEmpty()))
                }
            }
            if (matchedByPrimary || matchedByAlias) {
                val score = when {
                    exactTopic -> 3
                    matchedByPrimary -> 2
                    else -> 1
                }
                candidates += item to score
            }
        }
        return candidates.sortedWith(
            compareByDescending<Pair<StoredMenuItem, Int>> { it.second }
                .thenBy { it.first.topic.lowercase(Locale.ROOT) }
                .thenBy { it.first.id },
        ).firstOrNull()?.first
    }

    private class ProvisionalLabels(
        val topic: String,
        val normalized: String,
        val category: String,
        val subcategory: String?,
        val aliases: List<String>,
    )

    private fun finalizeCluster(cluster: RawCluster): TopicClusterResult? {
        val protected = findProtectedMatch(cluster)
        val baseTopic = if (protected != null) {
            MenuPolicy.normalizeTopic(protected.topic)
        } else {
            MenuPolicy.normalizeTopic(cluster.topic)
        }
        if (baseTopic.isEmpty()) return null
        if (protected == null && !isValidTopicLabel(baseTopic)) return null

        val provisionalCategory = inferCategory(cluster, baseTopic)
        val rawCategory = if (protected != null) {
            protected.category.trim()
        } else {
            provisionalCategory
        }
        val category = if (protected != null) {
            rawCategory
        } else {
            val resolved = canonicalizeCategory(rawCategory, baseTopic)
                .ifBlank { MenuPolicy.UNCATEGORIZED_LABEL }
            when {
                !blacklist.matches(resolved) -> resolved
                !blacklist.matches(MenuPolicy.UNCATEGORIZED_LABEL) -> MenuPolicy.UNCATEGORIZED_LABEL
                else -> ""
            }
        }

        val rawSubcategory = if (protected != null) {
            protected.subcategory.trim()
        } else {
            inferSubcategory(cluster, baseTopic, category) ?: ""
        }
        val subcategory = sanitizeSubcategory(rawSubcategory, baseTopic, category)

        val rawAliases = ArrayList<String>()
        if (protected != null) rawAliases += protected.aliases
        rawAliases += collectRawAliases(cluster)
        val (aliases, collapsed) = collapseAliases(rawAliases, baseTopic)
        counters.collapsedAliases += collapsed

        val support = cluster.units.size.coerceAtLeast(1)
        val confidence = cluster.evidenceConfidence().coerceIn(0.0, 1.0)
        val supportFactor = 1.0 - exp(-support.toDouble() / 2.0)
        var weight = (
            0.28 +
                0.38 * confidence +
                0.22 * supportFactor +
                if (cluster.includesGraphEntity) 0.08 else 0.0
            ).coerceIn(0.0, 1.0)
        if (protected != null && protected.weight.isFinite()) {
            weight = maxOf(weight, protected.weight.coerceIn(0.0, 1.0))
        }
        val matchedEntityIds = cluster.allLinks().map { it.entityId }.distinct().sorted()
        val sourceEatIds = cluster.sourceEatIds()
        val assessment = assessCluster(cluster, baseTopic)
        return TopicClusterResult(
            topic = baseTopic,
            normalizedTopic = LabelPolicy.canonicalLabel(baseTopic),
            category = category,
            subcategory = subcategory,
            support = support,
            weight = weight,
            matchedEntityIds = matchedEntityIds,
            aliases = aliases,
            sourceEatIds = sourceEatIds,
            provenance = resolveFinalProvenance(cluster),
            protectedMatch = protected != null,
            evidenceSignals = assessment.signals,
            entityKinds = assessment.kinds,
            specificMultiWordTitle = assessment.specificMultiWordTitle,
            domainConflict = assessment.domainConflict,
        )
    }

    private class ClusterAssessment(
        val signals: List<String>,
        val kinds: List<String>,
        val specificMultiWordTitle: Boolean,
        val domainConflict: Boolean,
    )

    private fun assessCluster(cluster: RawCluster, baseTopic: String): ClusterAssessment {
        val links = cluster.allLinks()
        val kinds = links.map { it.kind }.distinct().sorted()
        val targets = LinkedHashSet<String>()
        fun addTarget(raw: String) {
            val key = normalizeKey(raw)
            if (key.isNotEmpty()) targets += key
        }
        addTarget(baseTopic)
        for (link in links) {
            addTarget(link.name)
            addTarget(link.matchedSpan)
            addTarget(link.normalizedName)
        }
        val targetTokenLists = targets.map { it.split(' ').filter { token -> token.isNotEmpty() } }
            .filter { it.isNotEmpty() }
        val targetCompact = targets.map { it.replace(" ", "") }
            .filter { it.length >= 3 }

        fun matchesText(normalizedText: String): Boolean {
            if (normalizedText.isEmpty()) return false
            val textTokens = normalizedText.split(' ').filter { it.isNotEmpty() }
            if (textTokens.isEmpty()) return false
            for (needle in targetTokenLists) {
                if (ThemeSignalPolicy.containsPhraseTokens(textTokens, needle)) return true
            }
            return false
        }

        fun matchesCompact(raw: String): Boolean {
            val compact = normalizeKey(raw).replace(" ", "")
            if (compact.length < 3) return false
            return targetCompact.any { target ->
                compact == target || compact.contains(target)
            }
        }

        var titleSignal = false
        var descriptionSignal = false
        var chaptersSignal = false
        var transcriptSignal = false
        var tagsSignal = false
        var subredditSignal = false
        var creatorSignal = false
        var categorySignal = false
        val subreddits = LinkedHashSet<String>()

        for (unit in cluster.units.values) {
            for (prepared in unit.items) {
                val event = prepared.event
                val evidence = event.evidence
                val titleNorm = normalizeKey(ThemeSignalPolicy.stripAllHashtags(event.title))
                if (!titleSignal && matchesText(titleNorm)) titleSignal = true

                val descText = ThemeSignalPolicy.stripAllHashtags(evidence?.description.orEmpty())
                val descNorm = normalizeKey(descText)
                if (!descriptionSignal && descNorm.isNotEmpty() && descNorm != titleNorm &&
                    matchesText(descNorm)
                ) {
                    descriptionSignal = true
                }

                val chaptersText = evidence?.chapters.orEmpty().joinToString(" ")
                val chaptersNorm = normalizeKey(ThemeSignalPolicy.stripAllHashtags(chaptersText))
                if (!chaptersSignal && chaptersNorm.isNotEmpty() && matchesText(chaptersNorm)) {
                    chaptersSignal = true
                }

                val transcriptNorm = normalizeKey(
                    ThemeSignalPolicy.stripAllHashtags(evidence?.transcriptSnippet.orEmpty()),
                )
                if (!transcriptSignal && transcriptNorm.isNotEmpty() &&
                    transcriptNorm != titleNorm && transcriptNorm != descNorm &&
                    matchesText(transcriptNorm)
                ) {
                    transcriptSignal = true
                }

                if (!tagsSignal) {
                    val tagValues = LinkedHashSet<String>()
                    evidence?.tags.orEmpty().forEach {
                        if (!ThemeSignalPolicy.isLowSignalTag(it)) tagValues += it
                    }
                    ThemeSignalPolicy.extractMeaningfulHashtags(event.title)
                        .forEach { tagValues += it }
                    ThemeSignalPolicy.extractMeaningfulHashtags(evidence?.description.orEmpty())
                        .forEach { tagValues += it }
                    if (tagValues.any { tag -> matchesCompact(tag) }) tagsSignal = true
                }

                if (!creatorSignal) {
                    val creator = ThemeSignalPolicy.cleanCreatorName(event.creator)
                    val creatorNorm = normalizeKey(creator)
                    if (creatorNorm.isNotEmpty() &&
                        (matchesText(creatorNorm) || matchesCompact(creator))
                    ) {
                        creatorSignal = true
                    }
                }

                val context = evidence?.platformContext?.takeIf { it.isNotBlank() }
                    ?: EvidencePolicy.platformIdentity(event.pageUrl).context
                if (context.startsWith("r/", ignoreCase = true)) {
                    val sub = ThemeSignalPolicy.normalizeSubreddit(context)
                    if (sub.isNotEmpty() && !ThemeSignalPolicy.isMetaSubreddit(sub)) {
                        subreddits += sub
                        if (!subredditSignal && matchesCompact(sub)) subredditSignal = true
                    }
                }

                if (!categorySignal && kinds.isNotEmpty()) {
                    val categories = evidence?.categories.orEmpty()
                    if (categories.any { raw ->
                            kinds.any { kind -> ThemeSignalPolicy.categoryAlignsWithKind(raw, kind) }
                        }
                    ) {
                        categorySignal = true
                    }
                }
            }
        }

        val signals = ArrayList<String>(8)
        if (titleSignal) signals += "title"
        if (descriptionSignal) signals += "description"
        if (chaptersSignal) signals += "chapters"
        if (transcriptSignal) signals += "transcript"
        if (tagsSignal) signals += "tags"
        if (subredditSignal) signals += "subreddit"
        if (creatorSignal) signals += "creator"
        if (categorySignal) signals += "category"

        val domainConflict = kinds.any { kind ->
            subreddits.any { sub -> ThemeSignalPolicy.subredditKindConflict(sub, kind) }
        }
        val topicTokens = normalizeKey(cluster.topic).split(' ').filter { it.isNotEmpty() }
        val specificMultiWordTitle = titleSignal && topicTokens.size >= 2 &&
            topicTokens.any { it.length >= 4 } &&
            !ThemeSignalPolicy.isGenericThemePhrase(cluster.topic) &&
            !domainConflict

        return ClusterAssessment(
            signals = signals,
            kinds = kinds,
            specificMultiWordTitle = specificMultiWordTitle,
            domainConflict = domainConflict,
        )
    }

    private fun resolveFinalProvenance(cluster: RawCluster): String = when {
        cluster.provenance == TopicClusterProvenance.MERGED -> TopicClusterProvenance.MERGED
        cluster.includesGraphEntity -> TopicClusterProvenance.GRAPH_ENTITY
        else -> TopicClusterProvenance.YAKE_TFIDF
    }

    private fun collectRawAliases(cluster: RawCluster): List<String> {
        val out = ArrayList<String>()
        out += cluster.aliases
        for (link in cluster.allLinks()) {
            if (link.matchedSpan.isNotBlank()) out += link.matchedSpan
            if (link.name.isNotBlank()) out += link.name
        }
        for (phrase in cluster.residualPhrases) out += phrase.label
        return out
    }

    private fun collapseAliases(raw: List<String>, topic: String): Pair<List<String>, Int> {
        val topicKey = normalizeKey(topic)
        val seen = HashSet<String>()
        val kept = ArrayList<String>()
        var collapsed = 0
        for (candidate in raw) {
            val cleaned = MenuPolicy.normalizeTopic(candidate)
            if (cleaned.isEmpty() || !isValidAlias(cleaned)) {
                collapsed++
                continue
            }
            val key = normalizeKey(cleaned)
            if (key == topicKey || !seen.add(key)) {
                collapsed++
                continue
            }
            kept += cleaned
        }
        val sanitized = MenuPolicy.sanitizeAliases(kept, topic)
        collapsed += (kept.size - sanitized.size).coerceAtLeast(0)
        return sanitized to collapsed
    }

    private fun isValidAlias(raw: String): Boolean {
        val clean = raw.trim()
        if (clean.length < 2 || clean.length > MenuPolicy.MAX_TOPIC_LENGTH) return false
        if (clean.count { it.isLetter() } < 2) return false
        if (EntityQueryGuards.isUrlOrDomain(clean)) return false
        if (EntityQueryGuards.looksLikeBareYearOrCode(clean)) return false
        if (EntityQueryGuards.hasPunctuationSpam(clean)) return false
        if (!QueryMixPolicy.isPlausibleQuery(clean)) return false
        val tokens = normalizeKey(clean).split(' ').filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return false
        if (tokens.all { it in TOPIC_REJECT_TOKENS || it in STOP_WORDS }) return false
        return true
    }

    private fun isClusterBlacklisted(result: TopicClusterResult): Boolean {
        if (!blacklist.isActive()) return false
        if (blacklist.matches(result.topic) || blacklist.matches(result.normalizedTopic)) return true
        if (result.aliases.any(blacklist::matches)) return true
        if (result.subcategory != null && blacklist.matches(result.subcategory)) return true
        return false
    }

    // ------------------------------------------------------------------
    // Category + subcategory hierarchy inference
    // ------------------------------------------------------------------

    private fun inferCategory(cluster: RawCluster, topic: String): String {
        // 2. Linked graph entity domain/kind.
        val entityScores = LinkedHashMap<String, Double>()
        val orderedLinks = cluster.anchorLinks + cluster.allLinks()
        val seenLinkIds = HashSet<Long>()
        for (link in orderedLinks) {
            if (!seenLinkIds.add(link.entityId)) continue
            val raw = entityCategoryRaw(link) ?: continue
            val canonical = canonicalizeCategory(raw, topic)
            if (canonical.isEmpty()) continue
            val weight = link.confidence +
                if (cluster.anchorLinks.any { it.entityId == link.entityId }) 0.5 else 0.0
            entityScores[canonical] = (entityScores[canonical] ?: 0.0) + weight
        }
        if (entityScores.isNotEmpty()) {
            return entityScores.entries.sortedWith(
                compareByDescending<Map.Entry<String, Double>> { it.value }
                    .thenBy { categoryOrder(it.key) }
                    .thenBy { it.key },
            ).first().key
        }

        // 3. High-confidence relation/hub cue is handled by kind/domain above and
        // by inferSubcategory (album -> artist). Never use noisy hub predicates.

        // 4. Eat evidence categories (ignore generic Howto & Style / Entertainment).
        val evidenceScores = LinkedHashMap<String, Double>()
        for (unit in cluster.units.values) {
            for (prepared in unit.items) {
                val categories = prepared.event.evidence?.categories.orEmpty()
                for (raw in categories) {
                    val canonical = canonicalizeEvidenceCategory(raw, topic) ?: continue
                    evidenceScores[canonical] = (evidenceScores[canonical] ?: 0.0) + 1.0
                }
            }
        }
        if (evidenceScores.isNotEmpty()) {
            return evidenceScores.entries.sortedWith(
                compareByDescending<Map.Entry<String, Double>> { it.value }
                    .thenBy { categoryOrder(it.key) }
                    .thenBy { it.key },
            ).first().key
        }

        // 5. Lexical MenuTopicPolicy/TopicSuffixPolicy/FallbackQueryPolicy fallback.
        val lexical = TopicSuffixPolicy.resolveCategory(
            "",
            MenuTopicPolicy.canonicalize(topic),
        ) ?: return MenuPolicy.UNCATEGORIZED_LABEL
        return canonicalizeCategory(lexical, topic).ifBlank { MenuPolicy.UNCATEGORIZED_LABEL }
    }

    private fun entityCategoryRaw(link: LinkedEntity): String? = when (link.kind) {
        EntityKinds.GAME -> "Gaming"
        EntityKinds.MUSIC_ARTIST, EntityKinds.ALBUM -> "Music"
        EntityKinds.TV_SHOW, EntityKinds.FILM -> "Film & TV"
        EntityKinds.ANIME -> "Anime"
        EntityKinds.BOOK -> "Books & Words"
        EntityKinds.ATHLETE, EntityKinds.TEAM -> "Sports & Movement"
        EntityKinds.SCIENCE -> "Science"
        EntityKinds.TECH -> "Tech"
        EntityKinds.HISTORY -> "History"
        EntityKinds.PLACE -> "Travel & Places"
        EntityKinds.CREATOR -> link.domain
        EntityKinds.TOPIC -> if (link.source.equals("open_library", ignoreCase = true)) {
            "Topics"
        } else {
            link.domain
        }
        else -> link.domain
    }

    private fun canonicalizeCategory(raw: String, topic: String): String {
        val cleanRaw = raw.trim()
        if (cleanRaw.isEmpty()) return ""
        val normalizedKeyRaw = normalizeKey(cleanRaw)
        if (normalizedKeyRaw in FORBIDDEN_HUB_TERMS || normalizedKeyRaw in NOISY_EVIDENCE_CATEGORIES) {
            return ""
        }
        val normalized = TopicSuffixPolicy.normalizeCategory(cleanRaw)
        val canonical = normalized ?: when (normalizedKeyRaw) {
            "anime" -> "Anime"
            "creators" -> "Creators"
            "general" -> "General"
            "topics" -> "Topics"
            else -> return ""
        }
        val cleaned = MenuRebuildPolicy.normalizeCategory(canonical, topic)
        if (cleaned.isEmpty()) return ""
        if (normalizeKey(cleaned) in FORBIDDEN_HUB_TERMS) return ""
        return cleaned
    }

    private fun canonicalizeEvidenceCategory(raw: String, topic: String): String? {
        val key = normalizeKey(raw)
        if (key.isEmpty()) return null
        if (key in NOISY_EVIDENCE_CATEGORIES) return null
        val normalized = TopicSuffixPolicy.normalizeCategory(raw) ?: return null
        return canonicalizeCategory(normalized, topic).ifBlank { null }
    }

    private fun categoryOrder(category: String): Int {
        val index = CATEGORY_PRIORITY.indexOf(category)
        return if (index >= 0) index else CATEGORY_PRIORITY.size
    }

    private fun inferSubcategory(cluster: RawCluster, topic: String, category: String): String? {
        // Album -> artist parent/subcategory when unambiguous via linked artist.
        val hasAlbumAnchor = cluster.anchorLinks.any { it.kind == EntityKinds.ALBUM } ||
            (cluster.anchorLinks.isEmpty() && cluster.allLinks().any { it.kind == EntityKinds.ALBUM })
        if (hasAlbumAnchor) {
            val artist = cluster.allLinks()
                .filter { it.kind == EntityKinds.MUSIC_ARTIST }
                .sortedWith(
                    compareByDescending<LinkedEntity> { it.confidence }
                        .thenBy { it.normalizedName }
                        .thenBy { it.entityId },
                )
                .firstOrNull()
            if (artist != null) {
                sanitizeSubcategory(cleanGraphLabel(artist.name), topic, category)?.let { return it }
            }
            // No artist entity in the seed: use an unambiguous creator that
            // appears verbatim in the title ("Artist - Album" uploads).
            val creatorCandidates = LinkedHashMap<String, String>()
            for (unit in cluster.units.values) {
                for (prepared in unit.items) {
                    val creator = prepared.event.creator.trim()
                    val creatorKey = normalizeKey(creator)
                    if (creatorKey.isEmpty() || creatorKey.split(' ').size < 2) continue
                    if (!MenuMatcher.containsWord(normalizeKey(prepared.event.title), creatorKey)) continue
                    creatorCandidates.putIfAbsent(creatorKey, creator)
                }
            }
            if (creatorCandidates.size == 1) {
                sanitizeSubcategory(creatorCandidates.values.first(), topic, category)?.let { return it }
            }
        }

        // Unambiguous linked entity category cue (single remaining genre/franchise-like label).
        val categories = LinkedHashSet<String>()
        val links = if (cluster.anchorLinks.isNotEmpty()) {
            cluster.anchorLinks + cluster.allLinks()
        } else {
            cluster.allLinks()
        }
        for (link in links) {
            for (rawCategory in link.categories) {
                if (!isSubcategoryCandidate(rawCategory, topic, category)) continue
                categories += MenuPolicy.normalizeTopic(rawCategory)
            }
        }
        if (categories.size == 1) {
            return sanitizeSubcategory(categories.first(), topic, category)
        }
        return null
    }

    private fun isSubcategoryCandidate(raw: String, topic: String, category: String): Boolean {
        val clean = raw.trim()
        if (clean.isEmpty()) return false
        val key = normalizeKey(clean)
        if (key.isEmpty()) return false
        if (key in FORBIDDEN_HUB_TERMS || key in NOISY_EVIDENCE_CATEGORIES) return false
        if (key in META_CATEGORY_TERMS) return false
        if (MenuRebuildPolicy.isGenericSubcategory(clean)) return false
        if (normalizeKey(topic) == key || normalizeKey(category) == key) return false
        // Domain-level category labels are not subcategories.
        if (TopicSuffixPolicy.normalizeCategory(clean) != null) return false
        val normalized = MenuRebuildPolicy.normalizeCategory(clean, topic)
        if (normalized.isEmpty()) return false
        if (!isValidTopicLabel(normalized)) return false
        return true
    }

    private fun sanitizeSubcategory(raw: String, topic: String, category: String): String? {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) return null
        val normalized = MenuRebuildPolicy.normalizeCategory(cleaned, topic)
        if (normalized.isEmpty()) return null
        val key = normalizeKey(normalized)
        if (key.isEmpty()) return null
        if (key == normalizeKey(topic) || key == normalizeKey(category)) return null
        if (key in FORBIDDEN_HUB_TERMS || key in NOISY_EVIDENCE_CATEGORIES) return null
        if (key in META_CATEGORY_TERMS) return null
        if (MenuRebuildPolicy.isGenericSubcategory(normalized)) return null
        if (TopicSuffixPolicy.normalizeCategory(normalized) != null &&
            normalizeKey(normalized) == normalizeKey(category)
        ) {
            return null
        }
        if (!isValidTopicLabel(normalized)) return null
        return normalized.take(MenuPolicy.MAX_CATEGORY_LENGTH).trim().ifEmpty { null }
    }

    // ------------------------------------------------------------------
    // Topic-label validation and shared helpers
    // ------------------------------------------------------------------

    private fun cleanResidualLabel(raw: String): String? {
        val normalized = MenuPolicy.normalizeTopic(raw)
        if (normalized.isEmpty()) return null
        val canonicalized = MenuPolicy.normalizeTopic(MenuTopicPolicy.canonicalize(normalized))
        val cleaned = canonicalized.ifBlank { normalized }
        return if (isValidResidualTopicLabel(cleaned)) cleaned else null
    }

    private fun isValidResidualTopicLabel(raw: String): Boolean {
        if (!isValidTopicLabel(raw)) return false
        val tokens = normalizeKey(raw).split(' ').filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return false
        if (tokens.any { it in STRICT_RESIDUAL_REJECT_TOKENS }) return false
        if (ThemeSignalPolicy.isGenericResidualPhrase(raw)) return false
        if (tokens.any { ThemeSignalPolicy.isPlatformNoiseToken(it) }) return false
        return true
    }

    private fun isValidTopicLabel(raw: String): Boolean {
        val clean = MenuPolicy.normalizeTopic(raw).trimEnd('.', ',', ';', ':')
        if (clean.length < 2 || clean.length > MenuPolicy.MAX_TOPIC_LENGTH) return false
        if (clean.count { it.isLetter() } < 2) return false
        if (EntityQueryGuards.isUrlOrDomain(clean)) return false
        if (EntityQueryGuards.looksLikeBareYearOrCode(clean)) return false
        if (EntityQueryGuards.hasPunctuationSpam(clean)) return false
        if (!QueryMixPolicy.isPlausibleQuery(clean)) return false
        if (ThemeSignalPolicy.isGenericThemePhrase(clean)) return false
        val key = normalizeKey(clean)
        val tokens = key.split(' ').filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return false
        if (tokens.any { it in URL_TOKENS }) return false
        if (tokens.all { it in TOPIC_REJECT_TOKENS || it in STOP_WORDS }) return false
        if (key in JUNK_TOPIC_PHRASES) return false
        if (key.startsWith("how to ") || key.contains(" how to ") || key == "how to") return false
        if (key in FORBIDDEN_HUB_TERMS) return false
        if (key.split(' ').first() in QUESTION_STARTERS) return false
        return true
    }

    private fun tfIdfVectors(tokenLists: List<List<String>>): List<Map<String, Double>> {
        if (tokenLists.isEmpty()) return emptyList()
        val docCount = tokenLists.size
        val documentFrequency = HashMap<String, Int>()
        for (tokens in tokenLists) {
            for (token in tokens.toSet()) {
                documentFrequency[token] = (documentFrequency[token] ?: 0) + 1
            }
        }
        val idf = HashMap<String, Double>(documentFrequency.size)
        for ((token, df) in documentFrequency) {
            idf[token] = ln((docCount + 1.0) / (df + 1.0)) + 1.0
        }
        return tokenLists.map { tokens ->
            if (tokens.isEmpty()) {
                emptyMap()
            } else {
                val tf = HashMap<String, Int>()
                for (token in tokens) tf[token] = (tf[token] ?: 0) + 1
                val weights = HashMap<String, Double>(tf.size)
                var normSquared = 0.0
                for ((token, count) in tf) {
                    val weight = count.toDouble() * (idf[token] ?: 1.0)
                    weights[token] = weight
                    normSquared += weight * weight
                }
                val norm = sqrt(normSquared)
                if (norm <= 0.0) {
                    emptyMap()
                } else {
                    weights.mapValues { (_, value) -> value / norm }
                }
            }
        }
    }

    private fun cosine(a: Map<String, Double>, b: Map<String, Double>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val smaller = if (a.size <= b.size) a else b
        val larger = if (a.size <= b.size) b else a
        var dot = 0.0
        for ((key, value) in smaller) {
            val other = larger[key] ?: continue
            dot += value * other
        }
        return dot.coerceIn(0.0, 1.0)
    }

    private fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var intersection = 0
        val smaller = if (a.size <= b.size) a else b
        val larger = if (a.size <= b.size) b else a
        for (value in smaller) if (value in larger) intersection++
        if (intersection == 0) return 0.0
        val union = a.size + b.size - intersection
        return intersection.toDouble() / union.toDouble()
    }

    private fun sharedEntityIds(a: TopicClusteringItem, b: TopicClusteringItem): Boolean {
        if (a.linkedEntities.isEmpty() || b.linkedEntities.isEmpty()) return false
        val ids = a.linkedEntities.mapTo(HashSet()) { it.entityId }
        return b.linkedEntities.any { it.entityId in ids }
    }

    companion object {
        private val URL_TOKENS: Set<String> = setOf(
            "http", "https", "www", "com", "org", "net", "html", "php", "asp",
        )

        private val STOP_WORDS: Set<String> = setOf(
            "a", "an", "the", "and", "or", "but", "if", "then", "else", "of", "to",
            "in", "on", "at", "by", "for", "with", "from", "as", "into", "onto", "over",
            "under", "about", "above", "after", "before", "between", "during", "through",
            "without", "within", "along", "across", "around", "against", "upon", "is",
            "are", "was", "were", "be", "been", "being", "am", "do", "does", "did", "done",
            "have", "has", "had", "having", "will", "would", "shall", "should", "can",
            "could", "may", "might", "must", "i", "me", "my", "mine", "we", "us", "our",
            "ours", "you", "your", "yours", "he", "him", "his", "she", "her", "hers",
            "it", "its", "they", "them", "their", "theirs", "this", "that", "these",
            "those", "who", "whom", "whose", "which", "what", "when", "where", "why",
            "how", "all", "any", "both", "each", "few", "more", "most", "other", "some",
            "such", "no", "nor", "not", "only", "own", "same", "so", "than", "too", "very",
            "just", "also", "s", "t", "vs", "versus", "via", "per",
        )

        private val QUESTION_STARTERS: Set<String> = setOf(
            "how", "why", "what", "when", "where", "who", "which", "can", "could",
            "should", "would", "will", "do", "does", "did", "is", "are", "was", "were",
        )

        private val FORMAT_NOISE: Set<String> = setOf(
            "official", "video", "videos", "audio", "lyric", "lyrics", "hd", "4k", "8k",
            "1080p", "720p", "60fps", "trailer", "teaser", "clip", "clips", "shorts",
            "short", "stream", "streaming", "livestream", "live", "concert", "performance",
            "session", "sessions", "gameplay", "walkthrough", "playthrough", "letsplay",
            "tutorial", "tutorials", "guide", "guides", "review", "reviews", "reaction",
            "reactions", "highlights", "highlight", "compilation", "compilations",
            "explained", "explainer", "story", "stories", "storytime", "lore", "theory",
            "theories", "analysis", "essay", "deep", "dive", "breakdown", "recap", "update",
            "updates", "news", "speculation", "release", "date", "dates", "leak", "leaks",
            "rumor", "rumors", "announcement", "announced", "reveal", "premiere",
            "exclusive", "early", "access", "part", "episode", "episodes", "season",
            "seasons", "chapter", "chapters", "series", "finale", "final", "end", "ending",
            "endings", "full", "complete", "entire", "whole", "album", "albums", "ep",
            "single", "lp", "ost", "soundtrack", "remix", "remastered", "remaster",
            "deluxe", "edition", "version", "cover", "instrumental", "mix", "mashup",
            "run", "runs", "mode", "modes", "speedrun", "speedruns", "tour", "tours",
            "manual", "secrets", "secret", "hidden", "missed", "surprise", "new",
            "perfection", "farmtour", "synergy", "endless", "victory", "royale",
            "original", "classic", "classics", "music",
        )

        private val STRICT_RESIDUAL_REJECT_TOKENS: Set<String> = setOf(
            "tutorial", "tutorials", "guide", "guides", "how", "to", "howto", "full",
            "album", "albums", "explained", "review", "reviews", "live", "gameplay",
            "walkthrough", "playthrough", "highlights", "reaction", "reactions",
            "trailer", "teaser", "official", "video", "videos", "audio", "episode",
            "episodes", "part", "parts", "chapter", "chapters", "season", "seasons",
            "series", "update", "updates", "news", "speculation", "release", "date",
            "dates", "leak", "leaks", "rumor", "rumors", "story", "stories", "missed",
            "endless", "synergy", "mode", "modes", "run", "runs", "short", "shorts",
            "clip", "clips", "stream", "streams", "compilation", "speedrun", "course",
            "hidden", "secrets", "secret", "manual", "surprise", "new", "ever", "long",
            "while", "once", "you", "your", "the", "this", "that", "her", "his", "it",
        )

        private val TOPIC_REJECT_TOKENS: Set<String> = FORMAT_NOISE + STOP_WORDS + setOf(
            "tutorial", "tutorials", "guide", "guides", "how", "to", "howto", "full",
            "album", "albums", "explained", "story", "stories", "missed", "review",
            "reviews", "live", "gameplay", "walkthrough", "playthrough", "highlights",
            "reaction", "reactions", "trailer", "teaser", "official", "video", "videos",
            "audio", "episode", "episodes", "part", "parts", "chapter", "chapters",
            "season", "seasons", "series", "update", "updates", "news", "compilation",
            "clip", "clips", "short", "shorts", "stream", "streams", "edition", "deluxe",
            "remaster", "remastered", "version", "original", "classic", "classics",
            "ultimate", "complete", "special", "expanded", "anniversary", "explicit",
            "bonus", "reissue", "soundtrack", "ost", "single", "ep", "lp", "instrumental",
            "karaoke", "cover", "remix", "mashup", "extended", "edit", "radio", "hd", "4k",
            "1080p", "720p", "60fps", "you", "your", "the", "story", "missed", "howto",
            "beat", "beating", "easily", "step", "steps", "beginner", "beginners",
            "advanced", "tips", "tricks", "why", "what", "when", "where", "who", "which",
            "for", "with", "from", "about", "into", "over", "under", "and", "or",
        )

        private val JUNK_TOPIC_PHRASES: Set<String> = setOf(
            "tutorial", "tutorials", "guide", "guides", "how to", "howto", "full album",
            "album", "explained", "story missed", "the story you missed", "story",
            "review", "reviews", "live", "gameplay", "walkthrough", "playthrough",
            "highlights", "reaction", "update", "news", "trailer", "teaser", "official video",
            "official audio", "music video", "full story", "full episode", "full gameplay",
            "full movie", "episode", "part", "clip", "clips", "compilation", "boss fight",
            "no hit", "world record", "speedrun", "deep dive", "analysis", "essay",
            "secrets", "hidden secrets", "release date", "release date speculation",
            "date speculation", "endless synergy", "synergy build", "mode balatro",
            "endless mode balatro",
        )

        private val NOISY_EVIDENCE_CATEGORIES: Set<String> = setOf(
            "howto style", "how to style", "howto and style", "how to and style",
            "entertainment", "people blogs", "people and blogs", "news politics",
            "news and politics",
        )

        private val FORBIDDEN_HUB_TERMS: Set<String> = setOf(
            "source host", "country", "from area", "begin area", "platform",
            "nationality", "division", "sourcehost", "fromarea", "beginarea",
        )

        private val META_CATEGORY_TERMS: Set<String> = setOf(
            "artist", "artists", "band", "game", "games", "album", "albums", "film",
            "films", "movie", "movies", "tv", "tv show", "tv shows", "tv series",
            "series", "book", "books", "author", "creator", "creators", "media",
            "genre", "person", "people", "topic", "topics", "general", "other",
            "music", "gaming", "anime", "sport", "sports", "science", "tech",
            "history", "entertainment", "education", "content", "video", "videos",
            "uncategorized", "unknown", "none", "n a", "gameplay", "review", "tutorial",
            "guide", "compilation", "highlights", "live", "stream", "podcast",
            "steam", "windows", "pc", "playstation", "xbox", "nintendo", "switch",
            "mobile", "android", "ios", "console", "linux", "mac", "macos",
            "epic games store", "gog", "itch io", "web", "browser", "online",
            "multiplayer", "singleplayer", "early access", "source host", "country",
            "from area", "begin area", "platform", "nationality", "division",
        )

        private val ROMAN_NUMERALS: Set<String> = setOf(
            "I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X",
        )

        private val ENTITY_GENERIC_LABELS: Set<String> = META_CATEGORY_TERMS + FORBIDDEN_HUB_TERMS

        private val CATEGORY_PRIORITY: List<String> = listOf(
            "Gaming", "Music", "Film & TV", "Anime", "Books & Words",
            "Sports & Movement", "Science", "Tech", "History", "Travel & Places",
            "Creators", "Topics", "General",
        )
    }
}
