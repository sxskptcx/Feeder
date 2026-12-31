package com.example.feeder.menu

/** Why a cluster was kept or skipped by [ThemeGroundingPolicy]. */
data class GroundingDecision(
    val keep: Boolean,
    val reason: String,
)

/**
 * Deterministic corroboration gate before an auto-organize op is created
 * (Phase 6.5).
 *
 * - Multi-eat clusters (`support >= 2`) stay eligible once clean/non-generic.
 * - Single-eat Tier-2 residual clusters are never auto-added.
 * - Single-eat Tier-1 graph entities require multi-field corroboration
 *   (title + description/chapters/transcript/tags/subreddit/creator or aligned
 *   category, or a strong title-less creator+tag+category combination) or an
 *   unambiguous specific multi-word title entity without domain conflict.
 */
object ThemeGroundingPolicy {

    const val MULTI_EAT = "multi_eat"
    const val MULTI_FIELD_CORROBORATED = "multi_field_corroborated"
    const val SPECIFIC_MULTIWORD_TITLE = "specific_multiword_title"
    const val SKIPPED_SINGLE_EAT_RESIDUAL = "skipped_single_eat_residual"
    const val SKIPPED_UNCORROBORATED_SINGLE_TOKEN = "skipped_uncorroborated_single_token"
    const val SKIPPED_DESCRIPTION_ONLY = "skipped_description_only"
    const val SKIPPED_TAG_ONLY = "skipped_tag_only"
    const val SKIPPED_GENERIC_PHRASE = "skipped_generic_phrase"

    private val STRONG_NON_TITLE_SIGNALS: Set<String> = setOf(
        "category", "creator", "subreddit", "chapters", "transcript",
    )

    fun evaluate(cluster: TopicClusterResult): GroundingDecision {
        val residual = cluster.matchedEntityIds.isEmpty() && cluster.entityKinds.isEmpty()
        if (ThemeSignalPolicy.isGenericThemePhrase(cluster.topic) ||
            (residual && ThemeSignalPolicy.isGenericResidualPhrase(cluster.topic))
        ) {
            return GroundingDecision(false, SKIPPED_GENERIC_PHRASE)
        }
        if (cluster.support >= 2) {
            return GroundingDecision(true, MULTI_EAT)
        }
        if (residual) {
            return GroundingDecision(false, SKIPPED_SINGLE_EAT_RESIDUAL)
        }
        val signals = cluster.evidenceSignals.distinct()
        val hasTitle = "title" in signals
        val nonTitle = signals.filter { it != "title" }
        if (hasTitle && signals.size >= 2) {
            return GroundingDecision(true, MULTI_FIELD_CORROBORATED)
        }
        if (!hasTitle && signals.size >= 3 && nonTitle.any { it in STRONG_NON_TITLE_SIGNALS }) {
            return GroundingDecision(true, MULTI_FIELD_CORROBORATED)
        }
        if (hasTitle && signals.size == 1 &&
            cluster.specificMultiWordTitle &&
            !cluster.domainConflict
        ) {
            return GroundingDecision(true, SPECIFIC_MULTIWORD_TITLE)
        }
        if (!hasTitle) {
            if ("description" in signals) {
                return GroundingDecision(false, SKIPPED_DESCRIPTION_ONLY)
            }
            if ("tags" in signals) {
                return GroundingDecision(false, SKIPPED_TAG_ONLY)
            }
        }
        return GroundingDecision(false, SKIPPED_UNCORROBORATED_SINGLE_TOKEN)
    }

    fun isKeptReason(reason: String): Boolean =
        reason == MULTI_EAT || reason == MULTI_FIELD_CORROBORATED ||
            reason == SPECIFIC_MULTIWORD_TITLE

    fun isSkipReason(reason: String): Boolean =
        reason == SKIPPED_SINGLE_EAT_RESIDUAL ||
            reason == SKIPPED_UNCORROBORATED_SINGLE_TOKEN ||
            reason == SKIPPED_DESCRIPTION_ONLY ||
            reason == SKIPPED_TAG_ONLY ||
            reason == SKIPPED_GENERIC_PHRASE

    /**
     * True when a cluster was held back (not a kept reason and not genuine
     * junk). Held-back clusters become reviewable "From 1 video" ops so the
     * user decides (Bug 2) instead of being silently dropped.
     */
    fun isHeldReason(reason: String): Boolean =
        reason == SKIPPED_SINGLE_EAT_RESIDUAL ||
            reason == SKIPPED_UNCORROBORATED_SINGLE_TOKEN ||
            reason == SKIPPED_DESCRIPTION_ONLY ||
            reason == SKIPPED_TAG_ONLY

    /**
     * Builds a default-checked review op for a held-back (single-eat) cluster.
     * Same shape as a kept ADD/REINFORCE op but tagged with the held reason so
     * the dialog can group it under "From 1 video" and Apply treats it as an
     * ordinary user-checked op.
     */
    fun heldOp(base: CookMenuOp): CookMenuOp = base.copy(
        groundingReason = SKIPPED_SINGLE_EAT_RESIDUAL,
    )
}
