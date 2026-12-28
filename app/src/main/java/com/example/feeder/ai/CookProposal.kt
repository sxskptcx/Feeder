package com.example.feeder.ai

import com.example.feeder.menu.LabelPolicy
import com.example.feeder.storage.StoredUserProfile
import kotlinx.serialization.Serializable

/**
 * One finished cook, held in memory until the user applies or reviews it.
 * Nothing in the menu changes while it is pending.
 *
 * 3.1f: the taste profile was removed from the cook. It was meant to be a
 * cosmetic view of the user, but it cost a whole model call and steered
 * nothing the user controls - the menu is the algorithm.
 */
@Serializable
data class CookProposal(
    val id: String,
    val trigger: String,
    val startedAt: Long,
    val finishedAt: Long,
    val eats: Int,
    val batches: Int,
    val modelId: String,
    val promptIds: List<String>,
    val menuBefore: StoredUserProfile,
    val menuOutput: MenuRebuildOutput?,
    val menuPlan: MenuRebuildPolicy.Result?,
    val menuSkipped: List<String>,
    /**
     * Kotlin-matched support deltas applied with the proposal. Empty for
     * manual full rebuilds; automatic cooks fill this without an LLM call.
     */
    val matchedSupport: Map<String, Int> = emptyMap(),
    /**
     * Max eat watermark of the delta batch consumed by this cook. The cursor
     * is advanced only when this proposal is applied/accepted.
     */
    val cursor: CookCursor? = null,
    /** Proportional hard cap on NEW menu additions for this cook. */
    val maxNewAdditions: Int = Int.MAX_VALUE,
) {
    val millis: Long get() = (finishedAt - startedAt).coerceAtLeast(0)
}

/** Result of applying a reviewed cook. */
data class CookApplyResult(
    val menu: MenuRebuildPolicy.Result? = null,
    val message: String = "",
)

/**
 * What the user chose in the review screen. The defaults accept everything,
 * but only explicitly accepted topics are applied.
 */
data class CookReview(
    val acceptedTopics: Set<String> = emptySet(),
    val categoryOverrides: Map<String, String> = emptyMap(),
)

/** Pure rules turning a reviewed proposal into what gets committed. */
object CookReviewPolicy {

    /** All topics of the proposal, e.g. to initialize the checkboxes. */
    fun allTopics(proposal: CookProposal): Set<String> =
        proposal.menuOutput?.items.orEmpty().mapTo(LinkedHashSet()) {
            LabelPolicy.canonicalLabel(it.topic)
        }

    /** The proposal's items after removals and category edits. */
    fun reviewedMenu(proposal: CookProposal, review: CookReview): MenuRebuildOutput? {
        val output = proposal.menuOutput ?: return null
        val items = output.items
            .filter { LabelPolicy.canonicalLabel(it.topic) in review.acceptedTopics }
            .map { item ->
                val overrideCategory = review.categoryOverrides[
                    LabelPolicy.canonicalLabel(item.topic)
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

    /**
     * Items from [proposal] that do not collide with already-protected
     * (USER / locked) menu items, so review UIs only ask about real additions
     * or updates.
     */
    fun applicableItems(proposal: CookProposal): List<MenuRebuildItem> {
        val output = proposal.menuOutput ?: return emptyList()
        val kept = proposal.menuBefore.menuItems.filter {
            com.example.feeder.menu.MenuPolicy.isProtected(it)
        }
        return output.items.filter { item ->
            kept.none { keptItem ->
                MenuRebuildPolicy.matches(keptItem, item.topic, item.subcategory)
            }
        }
    }

    /** Human-readable one-line summary of what a proposal will change. */
    fun summaryText(proposal: CookProposal): String {
        val plan = proposal.menuPlan
        val parts = ArrayList<String>()
        if (plan != null) {
            if (plan.added > 0) parts += "+${plan.added} new"
            if (plan.updated > 0) parts += "${plan.updated} updated"
            if (plan.removed > 0) parts += "${plan.removed} removed"
            if (plan.keptExisting > 0) parts += "${plan.keptExisting} already in menu"
        }
        val support = proposal.matchedSupport.values.sum()
        if (support > 0) parts += "+$support support"
        return if (parts.isEmpty()) "No menu changes" else parts.joinToString(" · ")
    }

    fun menuChanged(proposal: CookProposal): Boolean =
        proposal.menuPlan?.changed == true || proposal.matchedSupport.isNotEmpty()

    /** True when accepting can still apply either a menu or support update. */
    fun hasApplicableChanges(proposal: CookProposal): Boolean =
        proposal.menuPlan?.changed == true ||
            proposal.matchedSupport.isNotEmpty()
}
