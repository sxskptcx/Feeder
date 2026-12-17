package com.example.feeder.ai

/**
 * Phase 3.1d - one cleanup pass after a cook.
 *
 * The heuristic engine writes one facet per n-gram, so a few dozen eats leave
 * hundreds of one-off labels ("https", "think", language names). The model's
 * narrative is the product; the image should not carry all that noise into the
 * next prompt. This pass keeps:
 *  - facets the model touched (modelWeight > 0),
 *  - facets with real repeated evidence (at least two eats),
 *  - facets the user renamed/edited,
 * and drops everything else. Suppressions, distributions, length stats,
 * languages, platforms, the eat cursor and the summary are preserved.
 */
object ProfileCleanupPolicy {

    const val MIN_EVIDENCE_EATS: Int = 2

    data class Result(
        val image: UserImage,
        val kept: Int = 0,
        val dropped: Int = 0,
    )

    fun afterCook(
        image: UserImage,
        nowMs: Long = System.currentTimeMillis(),
    ): Result {
        val base = UserImagePolicy.sanitize(image)
        val kept = base.facets.filter {
            it.modelWeight > 0.0 ||
                it.userEdited ||
                it.eats >= MIN_EVIDENCE_EATS
        }
        val cleaned = UserImagePolicy.sanitize(
            base.copy(
                facets = kept,
                generation = base.generation + 1,
                updatedAt = nowMs.coerceAtLeast(0),
            ),
        )
        return Result(
            image = cleaned,
            kept = cleaned.facets.size,
            dropped = (base.facets.size - cleaned.facets.size).coerceAtLeast(0),
        )
    }
}
