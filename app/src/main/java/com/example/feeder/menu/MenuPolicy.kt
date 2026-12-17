package com.example.feeder.menu

import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import java.util.UUID

/**
 * Pure, JVM-testable menu rules shared by the Menu UI and future model-backed
 * implementations. Keeps all edge-case clamping/normalization in one place so
 * the Compose layer only renders already-valid state.
 */
object MenuPolicy {

    const val MAX_TOPIC_LENGTH = 60

    /**
     * Contract for model-assigned categories (Phase 3): the UI ellipsizes
     * anything longer, so this is the length the model should stay within.
     */
    const val MAX_CATEGORY_LENGTH = 40
    const val MIN_PORTION = 1
    const val MAX_PORTION = 5
    const val DEFAULT_PORTION = 3
    const val UNCATEGORIZED_LABEL = "Uncategorized"
    const val GENERAL_SUBCATEGORY = "General"
    const val CATEGORY_SOURCE_AI = "AI"
    const val CATEGORY_SOURCE_USER = "USER"
    const val DEFAULT_COMFORT_MIX = 0.6
    const val DEFAULT_FORMAT_MIX = 0.4
    const val DEFAULT_USER_WEIGHT = 0.5

    private val WHITESPACE = Regex("\\s+")

    /** Portion level → human-readable portion name and target video length. */
    data class PortionInfo(
        val level: Int,
        val label: String,
        val durationLabel: String,
    )

    /** Items inside one category that share a subcategory (theme). */
    data class SubcategoryGroup(
        val name: String,
        val items: List<StoredMenuItem>,
        /** Sum of the items' support; higher = more central. */
        val support: Int,
    )

    /** A group of menu items sharing the same (model-assigned) category. */
    data class CategoryGroup(
        val name: String,
        val items: List<StoredMenuItem>,
        val isUncategorized: Boolean,
        val subcategories: List<SubcategoryGroup> = emptyList(),
        /** Sum of the items' support; higher = more central. */
        val support: Int = 0,
    )

    sealed interface TopicValidation {
        data class Valid(val topic: String) : TopicValidation
        data object Blank : TopicValidation
        data object TooLong : TopicValidation
        data object Duplicate : TopicValidation
    }

    fun normalizeTopic(raw: String): String =
        raw.trim().replace(WHITESPACE, " ")

    fun portionInfo(rawLevel: Int): PortionInfo {
        val level = rawLevel.coerceIn(MIN_PORTION, MAX_PORTION)
        return when (level) {
            1 -> PortionInfo(1, "Bite", "under 1 min")
            2 -> PortionInfo(2, "Small", "1–5 min")
            3 -> PortionInfo(3, "Medium", "5–20 min")
            4 -> PortionInfo(4, "Long", "20–60 min")
            else -> PortionInfo(5, "Feast", "60+ min")
        }
    }

    /** Tap behaviour: increase portion, wrapping back to Bite after Feast. */
    fun nextPortion(rawLevel: Int): Int {
        val level = rawLevel.coerceIn(MIN_PORTION, MAX_PORTION)
        return if (level >= MAX_PORTION) MIN_PORTION else level + 1
    }

    /**
     * Validate a new user-authored topic. Case-insensitive duplicate check
     * against existing items so the menu never gets two identical entries.
     */
    fun validateNewTopic(raw: String, existing: List<StoredMenuItem>): TopicValidation {
        val topic = normalizeTopic(raw)
        if (topic.isEmpty()) return TopicValidation.Blank
        if (topic.length > MAX_TOPIC_LENGTH) return TopicValidation.TooLong
        if (existing.any { normalizeTopic(it.topic).equals(topic, ignoreCase = true) }) {
            return TopicValidation.Duplicate
        }
        return TopicValidation.Valid(topic)
    }

    /**
     * Groups items by model-assigned category. Blank categories fall into
     * "Uncategorized" (always sorted last). Category names are compared
     * case-insensitively so "Gaming" and "gaming" merge, keeping the first
     * display spelling. Totals stay sorted alphabetically, deterministic.
     */
    fun groupByCategory(items: List<StoredMenuItem>): List<CategoryGroup> {
        if (items.isEmpty()) return emptyList()
        val groups = LinkedHashMap<String, GroupBuilder>()
        for (item in items) {
            val raw = item.category.trim()
            val uncategorized = raw.isEmpty()
            val display = if (uncategorized) UNCATEGORIZED_LABEL else raw
            val key = if (uncategorized) "\u0000uncategorized" else display.lowercase()
            val builder = groups.getOrPut(key) { GroupBuilder(display, uncategorized) }
            builder.items += item
        }
        return groups.values
            .map { group ->
                val subs = LinkedHashMap<String, MutableList<StoredMenuItem>>()
                for (item in group.items) {
                    val sub = item.subcategory.trim()
                    subs.getOrPut(sub) { ArrayList() } += item
                }
                CategoryGroup(
                    name = group.name,
                    items = group.items.toList(),
                    isUncategorized = group.uncategorized,
                    subcategories = subs.entries
                        .map { (name, rows) ->
                            SubcategoryGroup(
                                name = name.ifBlank { GENERAL_SUBCATEGORY },
                                items = rows.toList(),
                                support = rows.sumOf { it.support.coerceAtLeast(0) },
                            )
                        }
                        .sortedWith(
                            compareByDescending<SubcategoryGroup> { it.support }
                                .thenBy { it.name.lowercase() },
                        ),
                    support = group.items.sumOf { it.support.coerceAtLeast(0) },
                )
            }
            .sortedWith(
                compareBy<CategoryGroup> { it.isUncategorized }
                    .thenByDescending { it.support }
                    .thenBy { it.name.lowercase() },
            )
    }

    /**
     * Repairs profiles loaded from disk. Corrupt JSON, NaN values, out-of-range
     * sliders/portions, blank topics, and duplicate/blank item IDs are made
     * safe before touching Compose state (duplicate LazyColumn keys crash).
     */
    fun sanitizeProfile(profile: StoredUserProfile): StoredUserProfile {
        val seenIds = HashSet<String>()
        val items = ArrayList<StoredMenuItem>(profile.menuItems.size)
        for (raw in profile.menuItems) {
            val topic = normalizeTopic(raw.topic).ifEmpty { "Untitled" }
            var id = raw.id.trim()
            if (id.isEmpty() || !seenIds.add(id)) {
                id = UUID.randomUUID().toString()
                while (!seenIds.add(id)) {
                    id = UUID.randomUUID().toString()
                }
            }
            // Keep intentionally long names; the UI ellipsizes them safely.
            val category = raw.category.trim()
            // A legacy non-blank category has no provenance: treat it as the
            // user's own so no model run silently rewrites it.
            val categorySource = when {
                category.isEmpty() -> ""
                raw.categorySource.equals(CATEGORY_SOURCE_AI, ignoreCase = true) ->
                    CATEGORY_SOURCE_AI
                else -> CATEGORY_SOURCE_USER
            }
            items += raw.copy(
                id = id,
                topic = topic,
                weight = sanitizeUnit(raw.weight, 0.0),
                // 3.1c: the menu is written either by a cook (AI) or by the
                // user. Legacy AUTO rows are AI rows.
                source = if (raw.source.equals("USER", ignoreCase = true)) "USER" else "AI",
                eatCount = raw.eatCount.coerceAtLeast(0),
                lastEaten = raw.lastEaten.coerceAtLeast(0),
                category = category,
                categorySource = categorySource,
                subcategory = raw.subcategory.trim().take(MAX_CATEGORY_LENGTH),
                support = raw.support.coerceAtLeast(0),
                portion = raw.portion.coerceIn(MIN_PORTION, MAX_PORTION),
                locked = raw.locked,
            )
        }
        return profile.copy(
            menuItems = items,
            totalEats = profile.totalEats.coerceAtLeast(0),
            comfortMix = sanitizeUnit(profile.comfortMix, DEFAULT_COMFORT_MIX),
            formatMix = sanitizeUnit(profile.formatMix, DEFAULT_FORMAT_MIX),
        )
    }

    /** Adds a USER topic. Returns null when validation fails. */
    fun addUserMenuItem(profile: StoredUserProfile, rawTopic: String): StoredUserProfile? {
        val topic = when (val result = validateNewTopic(rawTopic, profile.menuItems)) {
            is TopicValidation.Valid -> result.topic
            else -> return null
        }
        val newItem = StoredMenuItem(
            id = UUID.randomUUID().toString(),
            topic = topic,
            weight = DEFAULT_USER_WEIGHT,
            source = "USER",
            eatCount = 0,
            lastEaten = 0,
            category = "",
            portion = DEFAULT_PORTION,
        )
        return profile.copy(
            menuItems = profile.menuItems + newItem,
            lastUpdated = System.currentTimeMillis(),
        )
    }

    fun removeMenuItem(profile: StoredUserProfile, itemId: String): StoredUserProfile {
        if (profile.menuItems.none { it.id == itemId }) return profile
        return profile.copy(
            menuItems = profile.menuItems.filterNot { it.id == itemId },
            lastUpdated = System.currentTimeMillis(),
        )
    }

    /** Restores an item at its previous position (undo). No-op if ID already exists. */
    fun restoreMenuItem(
        profile: StoredUserProfile,
        item: StoredMenuItem,
        index: Int,
    ): StoredUserProfile {
        if (profile.menuItems.any { it.id == item.id }) return profile
        val target = index.coerceIn(0, profile.menuItems.size)
        val updated = profile.menuItems.toMutableList().apply { add(target, item) }
        return profile.copy(
            menuItems = updated,
            lastUpdated = System.currentTimeMillis(),
        )
    }

    fun setWeight(
        profile: StoredUserProfile,
        itemId: String,
        weight: Double,
    ): StoredUserProfile {
        val safeWeight = if (weight.isFinite()) weight.coerceIn(0.0, 1.0) else 0.0
        if (profile.menuItems.none { it.id == itemId }) return profile
        return profile.copy(
            menuItems = profile.menuItems.map {
                if (it.id == itemId) it.copy(weight = safeWeight) else it
            },
            lastUpdated = System.currentTimeMillis(),
        )
    }

    fun incrementPortion(profile: StoredUserProfile, itemId: String): StoredUserProfile {
        if (profile.menuItems.none { it.id == itemId }) return profile
        return profile.copy(
            menuItems = profile.menuItems.map {
                if (it.id == itemId) it.copy(portion = nextPortion(it.portion)) else it
            },
            lastUpdated = System.currentTimeMillis(),
        )
    }

    /**
     * Sets one item's category. [source] is [CATEGORY_SOURCE_USER] for a manual
     * edit or [CATEGORY_SOURCE_AI] for a model run; a blank category clears it.
     */
    fun setCategory(
        profile: StoredUserProfile,
        itemId: String,
        rawCategory: String,
        source: String = CATEGORY_SOURCE_USER,
    ): StoredUserProfile {
        val index = profile.menuItems.indexOfFirst { it.id == itemId }
        if (index < 0) return profile
        val category = rawCategory.trim()
            .replace(WHITESPACE, " ")
            .take(MAX_CATEGORY_LENGTH)
        val item = profile.menuItems[index]
        if (item.category == category && item.categorySource ==
            (if (category.isEmpty()) "" else source)
        ) {
            return profile
        }
        val updated = profile.menuItems.toMutableList()
        updated[index] = item.copy(
            category = category,
            categorySource = if (category.isEmpty()) "" else source,
        )
        return profile.copy(
            menuItems = updated,
            lastUpdated = System.currentTimeMillis(),
        )
    }

    /** Distinct non-blank categories, case-insensitively deduplicated, sorted. */
    fun categoryNames(items: List<StoredMenuItem>): List<String> = items
        .map { it.category.trim() }
        .filter { it.isNotEmpty() }
        .distinctBy { it.lowercase() }
        .sortedBy { it.lowercase() }

    /** Protects/unprotects one item from AI rebuilds. */
    fun setLocked(profile: StoredUserProfile, itemId: String, locked: Boolean): StoredUserProfile {
        if (profile.menuItems.none { it.id == itemId }) return profile
        return profile.copy(
            menuItems = profile.menuItems.map {
                if (it.id == itemId) it.copy(locked = locked) else it
            },
            lastUpdated = System.currentTimeMillis(),
        )
    }

    fun setComfortMix(profile: StoredUserProfile, value: Double): StoredUserProfile =
        profile.copy(
            comfortMix = sanitizeUnit(value, DEFAULT_COMFORT_MIX),
            lastUpdated = System.currentTimeMillis(),
        )

    fun setFormatMix(profile: StoredUserProfile, value: Double): StoredUserProfile =
        profile.copy(
            formatMix = sanitizeUnit(value, DEFAULT_FORMAT_MIX),
            lastUpdated = System.currentTimeMillis(),
        )

    /** Human-readable description of the comfort ↔ chef's speciality dial. */
    fun comfortMixLabel(value: Double): String {
        val v = sanitizeUnit(value, DEFAULT_COMFORT_MIX)
        return when {
            v >= 0.85 -> "Comfort food: mostly your favourites"
            v >= 0.6 -> "Leaning toward your favourites, with some surprises"
            v >= 0.4 -> "Balanced mix of favourites and new finds"
            v >= 0.15 -> "Leaning toward new and random picks"
            else -> "Chef's speciality: mostly new and random"
        }
    }

    /** Human-readable description of the short reels ↔ long documentaries dial. */
    fun formatMixLabel(value: Double): String {
        val v = sanitizeUnit(value, DEFAULT_FORMAT_MIX)
        return when {
            v >= 0.85 -> "Mostly long documentaries"
            v >= 0.6 -> "Leaning toward long-form"
            v >= 0.4 -> "A mix of short and long videos"
            v >= 0.15 -> "Leaning toward short reels"
            else -> "Mostly short reels"
        }
    }

    private fun sanitizeUnit(value: Double, fallback: Double): Double =
        if (value.isFinite()) value.coerceIn(0.0, 1.0) else fallback

    private class GroupBuilder(
        val name: String,
        val uncategorized: Boolean,
    ) {
        val items = ArrayList<StoredMenuItem>()
    }
}
