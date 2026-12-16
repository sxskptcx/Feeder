package com.example.feeder.ai

import com.example.feeder.menu.MenuPolicy
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure apply/review rules for model-proposed menu changes (2.9d).
 *
 * 2.9c validates the untrusted model output; this policy decides what a
 * validated [MenuProposalOutput] actually does to the user's menu. It never
 * touches storage, and every operation is best-effort and reported:
 *
 *  - add: skipped when the topic is blank, too long, already on the menu or
 *    the menu is full;
 *  - merge: when both topics exist the source is folded into the target
 *    (counts summed, strongest fields kept); when only the target name is new
 *    the source is renamed so no evidence is lost;
 *  - recategorize / set_weight: matched by item id, falling back to the topic
 *    text; unknown targets and no-op values are reported as skipped.
 *
 * [plan] returns the complete new profile plus a human-readable change list,
 * so the review UI can show exactly what Apply will do and Undo can restore
 * the previous profile snapshot.
 */
object MenuProposalPolicy {

    const val MAX_ITEMS: Int = 1000
    const val MAX_SUGGESTIONS: Int = 6
    const val MIN_SUGGESTION_WEIGHT: Double = 0.15

    const val KIND_ADD: String = "add"
    const val KIND_MERGE: String = "merge"
    const val KIND_RENAME: String = "rename"
    const val KIND_RECATEGORIZE: String = "recategorize"
    const val KIND_WEIGHT: String = "weight"
    const val KIND_SKIP: String = "skip"

    /** One reviewable line: what changed (or why an operation was skipped). */
    data class MenuChange(
        val kind: String,
        val title: String,
        val detail: String = "",
    )

    /** The planned profile plus the review lists; nothing is persisted here. */
    data class MenuPlan(
        /** Exact menu before the plan, for Undo. */
        val previous: StoredUserProfile = StoredUserProfile(),
        val profile: StoredUserProfile,
        val changes: List<MenuChange> = emptyList(),
        val skipped: List<MenuChange> = emptyList(),
    ) {
        val changed: Boolean get() = changes.isNotEmpty()
    }

    /**
     * Applies [proposal] to [current] in memory. The returned profile is
     * sanitized by [MenuPolicy.sanitizeProfile] and ready to save as-is.
     */
    fun plan(
        current: StoredUserProfile,
        proposal: MenuProposalOutput,
        nowMs: Long = System.currentTimeMillis(),
        categorySource: String = MenuPolicy.CATEGORY_SOURCE_USER,
        protectUserItems: Boolean = false,
    ): MenuPlan {
        val previous = MenuPolicy.sanitizeProfile(current)
        val items = previous.menuItems.toMutableList()
        val changes = ArrayList<MenuChange>()
        val skipped = ArrayList<MenuChange>()

        fun find(topic: String): Int {
            val canonical = UserImagePolicy.canonicalLabel(topic)
            if (canonical.isEmpty()) return -1
            return items.indexOfFirst {
                UserImagePolicy.canonicalLabel(it.topic) == canonical
            }
        }

        fun findByIdOrTopic(id: String): Int {
            val byId = items.indexOfFirst { it.id == id }
            if (byId >= 0) return byId
            return find(id)
        }

        proposal.operations.forEachIndexed { index, operation ->
            when (operation) {
                is MenuOperation.Add -> {
                    val topic = MenuPolicy.normalizeTopic(operation.topic)
                    when {
                        topic.isEmpty() ->
                            skipped += MenuChange(KIND_SKIP, "Add", "The topic was blank")
                        topic.length > MenuPolicy.MAX_TOPIC_LENGTH ->
                            skipped += MenuChange(
                                KIND_SKIP,
                                topic.take(30),
                                "The topic is too long",
                            )
                        find(topic) >= 0 ->
                            skipped += MenuChange(KIND_SKIP, topic, "Already on your menu")
                        items.size >= MAX_ITEMS ->
                            skipped += MenuChange(KIND_SKIP, topic, "Your menu is full")
                        else -> {
                            val category = operation.category
                                .trim()
                                .take(MenuPolicy.MAX_CATEGORY_LENGTH)
                            val weight = safeUnit(operation.weight, 0.5)
                            val portion = operation.portion
                                .coerceIn(MenuPolicy.MIN_PORTION, MenuPolicy.MAX_PORTION)
                            items += StoredMenuItem(
                                id = "ai_" + StableHash.short(
                                    "menu|${UserImagePolicy.canonicalLabel(topic)}|$index",
                                    12,
                                ),
                                topic = topic,
                                weight = weight,
                                source = "AUTO",
                                eatCount = 0,
                                lastEaten = 0,
                                category = category,
                                categorySource = if (category.isEmpty()) "" else categorySource,
                                portion = portion,
                            )
                            changes += MenuChange(
                                kind = KIND_ADD,
                                title = topic,
                                detail = listOfNotNull(
                                    category.ifBlank { null },
                                    "${(weight * 100).roundToInt()}% frequency",
                                    operation.reason.ifBlank { null },
                                ).joinToString(" · "),
                            )
                        }
                    }
                }

                is MenuOperation.Merge -> {
                    val fromIndex = find(operation.from)
                    if (fromIndex < 0) {
                        skipped += MenuChange(
                            KIND_SKIP,
                            "Merge ${operation.from}",
                            "Not on your menu",
                        )
                    } else if (protectUserItems && items[fromIndex].source == "USER") {
                        // The model contract says it never removes or renames a
                        // user item; enforce it even when the model forgets.
                        skipped += MenuChange(
                            KIND_SKIP,
                            "Merge ${items[fromIndex].topic}",
                            "You added that item",
                        )
                    } else {
                        val from = items[fromIndex]
                        val intoIndex = find(operation.into)
                        when {
                            intoIndex == fromIndex ->
                                skipped += MenuChange(
                                    KIND_SKIP,
                                    "Merge ${from.topic}",
                                    "It is already that topic",
                                )
                            intoIndex >= 0 -> {
                                val into = items[intoIndex]
                                items[intoIndex] = into.copy(
                                    eatCount = (into.eatCount.toLong() + from.eatCount)
                                        .coerceAtMost(Int.MAX_VALUE.toLong())
                                        .toInt(),
                                    lastEaten = maxOf(into.lastEaten, from.lastEaten),
                                    weight = maxOf(into.weight, from.weight),
                                    category = into.category.ifBlank { from.category },
                                    portion = maxOf(into.portion, from.portion),
                                    source = if (into.source == "USER" || from.source == "USER") {
                                        "USER"
                                    } else {
                                        "AUTO"
                                    },
                                )
                                items.removeAt(fromIndex)
                                changes += MenuChange(
                                    KIND_MERGE,
                                    "${from.topic} → ${into.topic}",
                                    "Merged into one item",
                                )
                            }
                            else -> {
                                val renamed = MenuPolicy.normalizeTopic(operation.into)
                                    .take(MenuPolicy.MAX_TOPIC_LENGTH)
                                if (renamed.isEmpty()) {
                                    skipped += MenuChange(
                                        KIND_SKIP,
                                        "Merge ${from.topic}",
                                        "The new name was blank",
                                    )
                                } else {
                                    items[fromIndex] = from.copy(topic = renamed)
                                    changes += MenuChange(
                                        KIND_RENAME,
                                        "${from.topic} → $renamed",
                                        "Renamed, history kept",
                                    )
                                }
                            }
                        }
                    }
                }

                is MenuOperation.Recategorize -> {
                    val index = findByIdOrTopic(operation.id.trim())
                    if (index < 0) {
                        skipped += MenuChange(
                            KIND_SKIP,
                            "Categorize ${operation.id}",
                            "Not on your menu",
                        )
                    } else if (protectUserItems &&
                        items[index].categorySource == MenuPolicy.CATEGORY_SOURCE_USER &&
                        items[index].category.isNotBlank()
                    ) {
                        skipped += MenuChange(
                            KIND_SKIP,
                            items[index].topic,
                            "You set that category yourself",
                        )
                    } else {
                        val item = items[index]
                        val category = operation.category
                            .trim()
                            .take(MenuPolicy.MAX_CATEGORY_LENGTH)
                        if (UserImagePolicy.canonicalLabel(category) ==
                            UserImagePolicy.canonicalLabel(item.topic)
                        ) {
                            skipped += MenuChange(
                                KIND_SKIP,
                                item.topic,
                                "The category repeats the topic",
                            )
                        } else if (item.category == category) {
                            skipped += MenuChange(
                                KIND_SKIP,
                                item.topic,
                                "Already in that category",
                            )
                        } else {
                            items[index] = item.copy(
                                category = category,
                                categorySource = if (category.isEmpty()) "" else categorySource,
                            )
                            changes += MenuChange(
                                KIND_RECATEGORIZE,
                                item.topic,
                                "${item.category.ifBlank {
                                    MenuPolicy.UNCATEGORIZED_LABEL
                                }} → ${category.ifBlank { MenuPolicy.UNCATEGORIZED_LABEL }}",
                            )
                        }
                    }
                }

                is MenuOperation.SetWeight -> {
                    val index = findByIdOrTopic(operation.id.trim())
                    if (index < 0) {
                        skipped += MenuChange(
                            KIND_SKIP,
                            "Weight ${operation.id}",
                            "Not on your menu",
                        )
                    } else {
                        val item = items[index]
                        val weight = safeUnit(operation.weight, item.weight)
                        if (abs(weight - item.weight) < 1e-6) {
                            skipped += MenuChange(KIND_SKIP, item.topic, "Weight unchanged")
                        } else {
                            items[index] = item.copy(weight = weight)
                            changes += MenuChange(
                                KIND_WEIGHT,
                                item.topic,
                                "${(item.weight * 100).roundToInt()}% → " +
                                    "${(weight * 100).roundToInt()}%",
                            )
                        }
                    }
                }
            }
        }

        val deduped = dedupeTopics(items.toList())
        if (deduped.duplicates > 0) {
            changes += MenuChange(
                KIND_MERGE,
                "Duplicate topics",
                "Folded ${deduped.duplicates} repeated topic(s)",
            )
        }

        val profile = MenuPolicy.sanitizeProfile(
            current.copy(
                menuItems = deduped.items,
                lastUpdated = nowMs.coerceAtLeast(0),
            ),
        )
        return MenuPlan(
            previous = previous,
            profile = profile,
            changes = changes,
            skipped = skipped,
        )
    }

    /**
     * Undo restores ONLY the menu items the plan changed. Dials, eat totals and
     * anything else the user edited after Apply are kept from [current] -
     * restoring the whole [MenuPlan.previous] profile would silently revert
     * them (a format-dial move was lost this way).
     */
    fun undo(
        current: StoredUserProfile,
        previous: StoredUserProfile,
        nowMs: Long = System.currentTimeMillis(),
    ): StoredUserProfile = MenuPolicy.sanitizeProfile(
        current.copy(
            menuItems = previous.menuItems,
            lastUpdated = nowMs.coerceAtLeast(0),
        ),
    )

    /**
     * Deterministic local proposal from the taste profile (2.9d).
     *
     * Until the LLM runs on device, this makes the review/undo path real and
     * demoable: the strongest active subject/topic/format facets that are
     * neither on the menu nor hidden become "add" suggestions. The portion
     * follows the user's typical video length.
     */
    fun suggestFromImage(
        image: UserImage,
        profile: StoredUserProfile,
        maxSuggestions: Int = MAX_SUGGESTIONS,
    ): MenuProposalOutput {
        val onMenu = profile.menuItems
            .mapTo(HashSet()) { UserImagePolicy.canonicalLabel(it.topic) }
        val hidden = image.suppressed
            .mapTo(HashSet()) { UserImagePolicy.canonicalLabel(it.label) }
        val seen = HashSet<String>()
        val portion = portionForLength(image.length.averageSec)
        val operations = ArrayList<MenuOperation>()

        val ranked = image.facets
            .filter { it.state == FacetState.ACTIVE }
            .filter { it.kind in SUGGESTION_KINDS }
            .sortedWith(
                compareByDescending<UserFacet> {
                    if (it.weight.isFinite()) it.weight else 0.0
                }.thenBy { it.label.lowercase() }.thenBy { it.id },
            )
        for (facet in ranked) {
            if (operations.size >= maxSuggestions.coerceAtLeast(0)) break
            if (!facet.weight.isFinite() || facet.weight < MIN_SUGGESTION_WEIGHT) continue
            val canonical = UserImagePolicy.canonicalLabel(facet.label)
            if (canonical.isEmpty() || canonical in onMenu || canonical in hidden) continue
            if (!seen.add(canonical)) continue
            operations += MenuOperation.Add(
                topic = facet.label,
                category = ProfileViewerPolicy.kindLabel(facet.kind),
                portion = portion,
                weight = facet.weight.coerceIn(0.0, 1.0),
                reason = "From your taste profile",
            )
        }
        return MenuProposalOutput(baseGeneration = image.generation, operations = operations)
    }

    /** Portion level matching a typical video length (MenuPolicy.portionInfo). */
    fun portionForLength(averageSec: Double): Int {
        val seconds = if (averageSec.isFinite()) {
            averageSec.coerceIn(0.0, UserImagePolicy.MAX_DURATION_SEC.toDouble())
        } else {
            0.0
        }
        return when (UserImagePolicy.lengthBucket(seconds.roundToInt())) {
            LengthBuckets.BITE -> 1
            LengthBuckets.SMALL -> 2
            LengthBuckets.MEDIUM -> 3
            LengthBuckets.LONG -> 4
            LengthBuckets.FEAST -> 5
            else -> MenuPolicy.DEFAULT_PORTION
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private val SUGGESTION_KINDS = setOf(
        FacetKind.SUBJECT,
        FacetKind.TOPIC,
        FacetKind.FORM,
    )

    private data class DedupeResult(val items: List<StoredMenuItem>, val duplicates: Int)

    /**
     * Folds items whose topics only differ by case/spacing into the first one
     * (counts summed, strongest fields kept). Order is preserved.
     */
    private fun dedupeTopics(items: List<StoredMenuItem>): DedupeResult {
        val order = ArrayList<String>()
        val byCanonical = LinkedHashMap<String, StoredMenuItem>()
        var duplicates = 0
        for (item in items) {
            val canonical = UserImagePolicy.canonicalLabel(item.topic)
            val existing = byCanonical[canonical]
            if (existing == null) {
                byCanonical[canonical] = item
                order += canonical
            } else {
                duplicates++
                byCanonical[canonical] = existing.copy(
                    eatCount = (existing.eatCount.toLong() + item.eatCount)
                        .coerceAtMost(Int.MAX_VALUE.toLong())
                        .toInt(),
                    lastEaten = maxOf(existing.lastEaten, item.lastEaten),
                    weight = maxOf(existing.weight, item.weight),
                    category = existing.category.ifBlank { item.category },
                    portion = maxOf(existing.portion, item.portion),
                    source = if (existing.source == "USER" || item.source == "USER") {
                        "USER"
                    } else {
                        "AUTO"
                    },
                )
            }
        }
        return DedupeResult(order.mapNotNull { byCanonical[it] }, duplicates)
    }

    private fun safeUnit(value: Double, fallback: Double): Double =
        if (value.isFinite()) value.coerceIn(0.0, 1.0) else fallback.coerceIn(0.0, 1.0)
}
