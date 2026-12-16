package com.example.feeder.ai

import com.example.feeder.storage.StoredUserProfile

/**
 * One finished cook, held in memory until the user accepts or rejects it.
 * Nothing in the profile or menu changes while it is being reviewed.
 */
data class CookProposal(
    val id: String,
    val trigger: String,
    val startedAt: Long,
    val finishedAt: Long,
    val eats: Int,
    val batches: Int,
    val modelId: String,
    val promptIds: List<String>,
    val narrative: String,
    val profileBefore: UserImage,
    val profileAfter: UserImage,
    val profileChanges: List<String>,
    val profileSkipped: List<String>,
    val menuBefore: StoredUserProfile,
    val menuOutput: MenuRebuildOutput?,
    val menuPlan: MenuRebuildPolicy.Result?,
    val menuSkipped: List<String>,
) {
    val millis: Long get() = (finishedAt - startedAt).coerceAtLeast(0)
}

/**
 * What the user chose in the review screen. The defaults accept everything,
 * but only explicitly accepted topics are applied.
 */
data class CookReview(
    val acceptProfile: Boolean = true,
    val acceptedTopics: Set<String> = emptySet(),
    val categoryOverrides: Map<String, String> = emptyMap(),
    val summaryOverride: String? = null,
)

/** Result of accepting (part of) a reviewed cook. */
data class CookApplyResult(
    val profileApplied: Boolean = false,
    val profileStale: Boolean = false,
    val menu: MenuRebuildPolicy.Result? = null,
    val message: String = "",
)

/** Pure rules turning a reviewed proposal into what gets committed. */
object CookReviewPolicy {

    /** All topics of the proposal, e.g. to initialize the checkboxes. */
    fun allTopics(proposal: CookProposal): Set<String> =
        proposal.menuOutput?.items.orEmpty().mapTo(LinkedHashSet()) {
            UserImagePolicy.canonicalLabel(it.topic)
        }

    /** The proposal's items after removals and category edits. */
    fun reviewedMenu(proposal: CookProposal, review: CookReview): MenuRebuildOutput? {
        val output = proposal.menuOutput ?: return null
        val items = output.items
            .filter { UserImagePolicy.canonicalLabel(it.topic) in review.acceptedTopics }
            .map { item ->
                val overrideCategory = review.categoryOverrides[
                    UserImagePolicy.canonicalLabel(item.topic)
                ]
                if (overrideCategory == null) item else item.copy(category = overrideCategory)
            }
        if (items.isEmpty()) return null
        val categories = items.map { it.category.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .sortedBy { it.lowercase() }
        return output.copy(categories = categories, items = items)
    }

    /** The image to commit, honoring an edited summary. */
    fun reviewedProfile(proposal: CookProposal, review: CookReview): UserImage {
        val summary = review.summaryOverride?.trim()
            ?.take(UserImagePolicy.MAX_SUMMARY_CHARS)
        if (summary.isNullOrEmpty() || summary == proposal.profileAfter.summary) {
            return proposal.profileAfter
        }
        return proposal.profileAfter.copy(
            summary = summary,
            summarySource = UserImage.SUMMARY_MODEL,
        )
    }

    fun profileChanged(proposal: CookProposal): Boolean =
        proposal.profileAfter != proposal.profileBefore

    fun menuChanged(proposal: CookProposal): Boolean = proposal.menuPlan?.changed == true
}
