package com.example.feeder.ai

import com.example.feeder.menu.MenuPolicy
import com.example.feeder.storage.StoredUserProfile

/**
 * Phase 3.1b - turns validated model category assignments into menu operations.
 *
 * The model assigns categories freely (it is the curator), with one hard
 * boundary: a category the user edited by hand is never overwritten. The
 * resulting operations go through [MenuProposalPolicy] together with the menu
 * proposal, so one review/undo snapshot covers both.
 */
object MenuCategorizationPolicy {

    data class Result(
        val operations: List<MenuOperation.Recategorize> = emptyList(),
        val skipped: List<String> = emptyList(),
    )

    fun toOperations(
        profile: StoredUserProfile,
        output: CategorizationOutput,
        maxOperations: Int = ModelOutputValidator.MAX_ASSIGNMENTS,
    ): Result {
        val safe = MenuPolicy.sanitizeProfile(profile)
        val operations = ArrayList<MenuOperation.Recategorize>()
        val skipped = ArrayList<String>()
        val seen = HashSet<String>()

        for (assignment in output.assignments) {
            if (operations.size >= maxOperations.coerceAtLeast(0)) break
            val id = assignment.id.trim()
            if (id.isEmpty()) continue
            if (!seen.add(id)) continue
            val item = safe.menuItems.firstOrNull { it.id == id }
            if (item == null) {
                skipped += "\"${id.take(40)}\": not on your menu"
                continue
            }
            val category = assignment.category
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(MenuPolicy.MAX_CATEGORY_LENGTH)
            if (category.isEmpty()) {
                skipped += "\"${item.topic.take(40)}\": the model sent a blank category"
                continue
            }
            if (item.categorySource == MenuPolicy.CATEGORY_SOURCE_USER &&
                item.category.isNotBlank()
            ) {
                skipped += "\"${item.topic.take(40)}\": you set that category yourself"
                continue
            }
            if (item.category == category) continue
            operations += MenuOperation.Recategorize(id = item.id, category = category)
        }
        return Result(operations, skipped)
    }
}
