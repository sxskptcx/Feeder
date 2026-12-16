package com.example.feeder.ai

import com.example.feeder.storage.EmbeddingTable
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredEmbedding
import com.example.feeder.storage.StoredMenuItem

/** One vector to (re)compute: the table key, its kind, the text and a version stamp. */
data class EmbeddingJob(
    val key: String,
    val kind: String,
    val text: String,
    /** Newest evidence timestamp; a stored row older than this is stale. */
    val updatedAt: Long,
)

/**
 * Phase 3.0b - decides which vectors `feed_embeddings.json` should hold.
 *
 * Pure JVM on purpose (no ONNX, no Android): the runtime produces vectors, this
 * policy owns identity, staleness, bounds and pruning, and is fully unit-tested
 * (EmbeddingBackfillPolicyTest).
 *
 * What is embedded today:
 *  - every eat (kind `video`), keyed by its page URL, text = title, creator and
 *    the bounded evidence card (tags/categories/description);
 *  - every menu topic (kind `topic`), keyed by its menu item id, text = topic
 *    plus category.
 *
 * Invariants:
 *  - the vector space is identified by model id + dimension: rows from another
 *    model are never mixed (cosine across spaces is meaningless);
 *  - eat vectors are capped newest-first (the table is a bounded derived
 *    cache), topic vectors follow the menu (which is already bounded);
 *  - a row is re-embedded when its key is missing, the model/dim changed, or
 *    newer evidence exists (menu edit, enriched eat);
 *  - unreferenced rows are pruned, so deleting a topic or expiring old eats
 *    shrinks the table instead of leaking.
 */
object EmbeddingBackfillPolicy {

    const val KIND_VIDEO = "video"
    const val KIND_TOPIC = "topic"
    const val KIND_FACET = "facet"

    /**
     * Newest eat vectors kept. 5,000 rows x ~2 KB is roughly 10 MB, well below
     * the 32 MB document ceiling, and older eats matter less to the profile.
     */
    const val MAX_EAT_VECTORS = 5_000

    /** The model only reads 256 tokens; this bounds the stored text too. */
    const val MAX_TEXT_CHARS = 512

    fun eatKey(pageUrl: String): String = "video:$pageUrl"

    fun topicKey(menuItemId: String): String = "topic:$menuItemId"

    fun facetKey(facetId: String): String = "facet:$facetId"

    /** Text handed to the embedding model for one eat. */
    fun eatText(event: StoredEatEvent): String {
        val evidence = event.evidence
        val parts = mutableListOf<String>()
        parts += event.title
        if (event.creator.isNotBlank()) parts += "by ${event.creator}"
        if (event.platform.isNotBlank()) parts += event.platform
        evidence?.tags?.let { if (it.isNotEmpty()) parts += it.joinToString(" ") }
        evidence?.categories?.let { if (it.isNotEmpty()) parts += it.joinToString(" ") }
        evidence?.description?.let { parts += it }
        return bound(parts.joinToString(" "))
    }

    /** Text handed to the embedding model for one menu topic. */
    fun topicText(item: StoredMenuItem): String {
        val category = item.category.takeIf {
            it.isNotBlank() && !it.equals("Uncategorized", ignoreCase = true)
        }
        return bound(if (category == null) item.topic else "${item.topic} $category")
    }

    /** Text handed to the embedding model for one user-image facet. */
    fun facetText(facet: UserFacet): String = bound(facet.label)

    private fun bound(raw: String): String = raw
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(MAX_TEXT_CHARS)

    /**
     * Newest evidence for an eat: the event timestamp or a later enrichment.
     */
    fun eatUpdatedAt(event: StoredEatEvent): Long =
        maxOf(event.timestamp.coerceAtLeast(0), event.evidence?.enrichedAt ?: 0L)

    /** The work [plan] describes plus what it will leave in the table. */
    data class Plan(
        val jobs: List<EmbeddingJob>,
        val keepKeys: Set<String>,
        /** Existing rows this plan drops (unreferenced or from another model). */
        val droppedKeys: List<String>,
        val eatVectors: Int,
        val topicVectors: Int,
        val facetVectors: Int = 0,
    ) {
        val needsWrite: Boolean get() = jobs.isNotEmpty() || droppedKeys.isNotEmpty()
    }

    /**
     * @param menuUpdatedAt `user_menu.json` lastUpdated: a topic label or
     *   category edit bumps it, so topic vectors are refreshed.
     * @param facets active facets of `user_image.json`; they become
     *   `facet:<id>` rows so the semantic profile can name an interest.
     * @param imageUpdatedAt `user_image.json` updatedAt: a rename or merge
     *   bumps it, so facet vectors are refreshed.
     */
    fun plan(
        eats: List<StoredEatEvent>,
        menuItems: List<StoredMenuItem>,
        menuUpdatedAt: Long,
        existing: List<StoredEmbedding>,
        modelId: String,
        dim: Int,
        maxEatVectors: Int = MAX_EAT_VECTORS,
        facets: List<UserFacet> = emptyList(),
        imageUpdatedAt: Long = 0,
    ): Plan {
        if (modelId.isBlank() || dim <= 0) {
            return Plan(emptyList(), emptySet(), existing.map { it.key }, 0, 0)
        }

        // Newest event per page URL; duplicate eats never produce two vectors.
        val eatByKey = LinkedHashMap<String, EmbeddingJob>()
        for (event in eats) {
            if (event.pageUrl.isBlank()) continue
            val key = eatKey(event.pageUrl)
            val job = EmbeddingJob(
                key = key,
                kind = KIND_VIDEO,
                text = eatText(event),
                updatedAt = eatUpdatedAt(event),
            )
            val previous = eatByKey[key]
            if (previous == null || job.updatedAt >= previous.updatedAt) eatByKey[key] = job
        }
        val keptEatJobs = eatByKey.values
            .sortedWith(compareByDescending<EmbeddingJob> { it.updatedAt }.thenBy { it.key })
            .take(maxEatVectors.coerceAtLeast(0))

        val topicJobs = menuItems
            .filter { it.id.isNotBlank() }
            .distinctBy { topicKey(it.id) }
            .mapNotNull { item ->
                val text = topicText(item)
                if (text.isBlank()) null
                else EmbeddingJob(
                    key = topicKey(item.id),
                    kind = KIND_TOPIC,
                    text = text,
                    updatedAt = maxOf(menuUpdatedAt.coerceAtLeast(0), item.lastEaten.coerceAtLeast(0)),
                )
            }

        val byKey = existing.mapNotNull { row -> row.key.takeIf { it.isNotBlank() }?.let { it to row } }
            .toMap()
        val facetJobs = facets
            .filter { it.id.isNotBlank() && it.state == FacetState.ACTIVE }
            .distinctBy { facetKey(it.id) }
            .mapNotNull { facet ->
                val text = facetText(facet)
                if (text.isBlank()) {
                    null
                } else {
                    EmbeddingJob(
                        key = facetKey(facet.id),
                        kind = KIND_FACET,
                        text = text,
                        updatedAt = maxOf(
                            imageUpdatedAt.coerceAtLeast(0),
                            facet.lastSeen.coerceAtLeast(0),
                        ),
                    )
                }
            }
        val jobs = (keptEatJobs + topicJobs + facetJobs).filter { job ->
            val row = byKey[job.key]
            row == null || row.model != modelId || row.dim != dim || row.updatedAt < job.updatedAt
        }

        val keepKeys = LinkedHashSet<String>(keptEatJobs.size + topicJobs.size + facetJobs.size)
        keptEatJobs.mapTo(keepKeys) { it.key }
        topicJobs.mapTo(keepKeys) { it.key }
        facetJobs.mapTo(keepKeys) { it.key }
        // Rows from another model/dim on a kept key are "refreshed" (they are
        // jobs), so only unreferenced keys count as dropped here.
        val droppedKeys = existing
            .filter { it.key !in keepKeys }
            .map { it.key }
            .distinct()

        return Plan(
            jobs = jobs,
            keepKeys = keepKeys,
            droppedKeys = droppedKeys,
            eatVectors = keptEatJobs.size,
            topicVectors = topicJobs.size,
            facetVectors = facetJobs.size,
        )
    }

    /**
     * Applies the computed [vectors] to the table: keeps only rows from the
     * same vector space, upserts each valid vector, then prunes everything the
     * plan no longer references.
     */
    fun integrate(
        existing: List<StoredEmbedding>,
        plan: Plan,
        vectors: Map<String, FloatArray>,
        modelId: String,
        dim: Int,
    ): List<StoredEmbedding> {
        var rows = existing.filter { it.model == modelId && it.dim == dim }
        for (job in plan.jobs) {
            val vector = vectors[job.key] ?: continue
            if (vector.size != dim || vector.any { !it.isFinite() }) continue
            rows = EmbeddingTable.upsert(
                rows,
                StoredEmbedding(
                    key = job.key,
                    kind = job.kind,
                    model = modelId,
                    dim = dim,
                    vector = EmbeddingTable.encodeVector(vector),
                    updatedAt = job.updatedAt,
                ),
            )
        }
        return EmbeddingTable.prune(rows, keepKeys = plan.keepKeys)
    }
}
