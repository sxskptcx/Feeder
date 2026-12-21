package com.example.feeder.menu

import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import java.util.UUID

/**
 * Pure, JVM-testable menu rules shared by the Menu UI and the model-backed
 * menu policies. Keeps all edge-case clamping/normalization in one place so
 * the Compose layer only renders already-valid state.
 */
object MenuPolicy {

    const val MAX_TOPIC_LENGTH = 60
    const val MAX_ALIASES = 8
    /** AI items visible before the rest collapse under "More". */
    const val MAX_VISIBLE_AI_ITEMS = 40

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
    const val DEFAULT_POPULARITY_MIX = 0.5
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

    /** Support tiers shown in the Menu: repeated evidence ranks higher. */
    enum class MenuTier(val label: String, val minSupport: Int) {
        CORE("Core", 3),
        REGULAR("Regular", 2),
        OCCASIONAL("Occasional", 1),
    }

    data class TierGroup(
        val tier: MenuTier,
        val items: List<StoredMenuItem>,
    )

    /** Split of a menu into always-visible items and collapsed overflow. */
    data class OverflowSplit(
        val visible: List<StoredMenuItem>,
        val overflow: List<StoredMenuItem>,
    )

    sealed interface TopicValidation {
        data class Valid(val topic: String) : TopicValidation
        data object Blank : TopicValidation
        data object TooShort : TopicValidation
        data object TooLong : TopicValidation
        data object Duplicate : TopicValidation
    }

    fun tierForSupport(support: Int): MenuTier = when {
        support >= MenuTier.CORE.minSupport -> MenuTier.CORE
        support >= MenuTier.REGULAR.minSupport -> MenuTier.REGULAR
        else -> MenuTier.OCCASIONAL
    }

    /** Groups items by support tier, preserving tier order and ranking by support. */
    fun groupByTier(items: List<StoredMenuItem>): List<TierGroup> =
        MenuTier.entries.mapNotNull { tier ->
            val rows = items
                .filter { tierForSupport(it.support) == tier }
                .sortedWith(
                    compareByDescending<StoredMenuItem> { it.support }
                        .thenBy { it.topic.lowercase() },
                )
            if (rows.isEmpty()) null else TierGroup(tier, rows)
        }

    /**
     * USER and locked AI items are always visible. Unlocked AI items are sorted
     * by support and only the first [limit] are shown; the rest collapse under
     * "More" instead of being deleted.
     */
    fun splitOverflow(
        items: List<StoredMenuItem>,
        limit: Int = MAX_VISIBLE_AI_ITEMS,
    ): OverflowSplit {
        val safeLimit = limit.coerceAtLeast(0)
        val alwaysVisible = items.filter { isProtected(it) }
        val unlockedAi = items
            .filterNot { isProtected(it) }
            .sortedWith(
                compareByDescending<StoredMenuItem> { it.support }
                    .thenBy { it.topic.lowercase() },
            )
        val visibleIds = unlockedAi.take(safeLimit).mapTo(HashSet()) { it.id }
        val visible = items.filter { isProtected(it) || it.id in visibleIds }
        return OverflowSplit(visible = visible, overflow = unlockedAi.drop(safeLimit))
    }

    fun isProtected(item: StoredMenuItem): Boolean =
        item.source.equals("USER", ignoreCase = true) || item.locked

    /** Trims, dedupes and bounds alternate names, never repeating the topic itself. */
    fun sanitizeAliases(raw: List<String>, topic: String): List<String> {
        val own = normalizeTopic(topic).lowercase()
        val out = LinkedHashMap<String, String>()
        for (alias in raw) {
            val label = normalizeTopic(alias).take(MAX_TOPIC_LENGTH).trim()
            if (label.isEmpty() || label.lowercase() == own) continue
            out.putIfAbsent(label.lowercase(), label)
            if (out.size >= MAX_ALIASES) break
        }
        return out.values.toList()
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
     * Validate a user-authored topic (new or edited). Rejects blank, overly
     * long, or case/whitespace/plural duplicates against [existing] (excluding
     * [excludeId] when editing an existing item).
     */
    fun validateNewTopic(
        raw: String,
        existing: List<StoredMenuItem>,
        excludeId: String? = null,
    ): TopicValidation {
        val topic = normalizeTopic(raw)
        if (topic.isEmpty()) return TopicValidation.Blank
        // Emoji/punctuation-only or single-letter topics never produce real
        // discovery queries; require at least two letters.
        if (topic.count { it.isLetter() } < 2) return TopicValidation.TooShort
        if (topic.length > MAX_TOPIC_LENGTH) return TopicValidation.TooLong
        val targetCanonical = com.example.feeder.ai.LabelPolicy.canonicalLabel(topic)
        val targetStem = com.example.feeder.ai.MenuTopicPolicy.stemPhrase(targetCanonical)
        val isDup = existing.any { item ->
            if (excludeId != null && item.id == excludeId) return@any false
            val itemTopic = normalizeTopic(item.topic)
            if (itemTopic.equals(topic, ignoreCase = true)) return@any true
            val itemCanonical = com.example.feeder.ai.LabelPolicy.canonicalLabel(itemTopic)
            if (itemCanonical.isNotEmpty() && itemCanonical == targetCanonical) return@any true
            val itemStem = com.example.feeder.ai.MenuTopicPolicy.stemPhrase(itemCanonical)
            targetStem.isNotEmpty() && itemStem == targetStem
        }
        if (isDup) return TopicValidation.Duplicate
        return TopicValidation.Valid(topic)
    }

    /**
     * Effective search keyword for one menu item: preserves subcategory entity
     * context when [StoredMenuItem.topic] was shortened to a leaf (e.g.
     * subcategory "Minecraft" + topic "parkour" -> "Minecraft parkour").
     */
    fun searchTopic(item: StoredMenuItem): String {
        val topic = normalizeTopic(item.topic)
        val sub = normalizeTopic(item.subcategory)
        if (sub.isEmpty() || sub.equals(GENERAL_SUBCATEGORY, ignoreCase = true)) return topic
        if (topic.isEmpty()) return sub
        if (topic.contains(sub, ignoreCase = true)) return topic
        if (sub.contains(topic, ignoreCase = true)) return sub
        return normalizeTopic("$sub $topic").take(MAX_TOPIC_LENGTH)
    }

    /**
     * Normalized relative share (0.0..1.0, summing to 1.0) for each item id so
     * multi-item menus show exact proportional frequency shares.
     */
    fun normalizedShares(items: List<StoredMenuItem>): Map<String, Double> {
        if (items.isEmpty()) return emptyMap()
        val weights = items.associate { item ->
            val w = if (item.weight.isFinite()) item.weight.coerceIn(0.0, 1.0) else 0.0
            item.id to w
        }
        val total = weights.values.sum()
        if (total <= 0.0) {
            val equal = 1.0 / items.size
            return items.associate { it.id to equal }
        }
        return weights.mapValues { (_, w) -> w / total }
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
                // USER groups first, then locked-AI/protected groups, then
                // categorized AI groups by support, then Uncategorized last.
                compareBy<CategoryGroup> { group ->
                    when {
                        group.items.any { it.source.equals("USER", ignoreCase = true) } -> 0
                        group.items.any { isProtected(it) } -> 1
                        !group.isUncategorized -> 2
                        else -> 3
                    }
                }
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
                aliases = sanitizeAliases(raw.aliases, topic),
                weight = sanitizeUnit(raw.weight, 0.0),
                // The menu is written either by a cook (AI) or by the user.
                // Legacy AUTO rows are AI rows.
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
        val sanitized = profile.copy(
            menuItems = items,
            totalEats = profile.totalEats.coerceAtLeast(0),
            comfortMix = sanitizeUnit(profile.comfortMix, DEFAULT_COMFORT_MIX),
            formatMix = sanitizeUnit(profile.formatMix, DEFAULT_FORMAT_MIX),
            popularityMix = sanitizeUnit(profile.popularityMix, DEFAULT_POPULARITY_MIX),
        )
        // Heal legacy duplicate unlocked AI rows on load; USER/locked rows are kept.
        return com.example.feeder.ai.MenuRebuildPolicy.dedupeForSanitize(sanitized)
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

    /**
     * Edits an existing menu item's topic, category, portion, and lock state.
     * Returns null if [rawTopic] fails validation (blank/too long/duplicate).
     */
    fun editMenuItem(
        profile: StoredUserProfile,
        itemId: String,
        rawTopic: String,
        rawCategory: String,
        portion: Int,
        locked: Boolean,
    ): StoredUserProfile? {
        val index = profile.menuItems.indexOfFirst { it.id == itemId }
        if (index < 0) return null
        val validTopic = when (val v = validateNewTopic(rawTopic, profile.menuItems, excludeId = itemId)) {
            is TopicValidation.Valid -> v.topic
            else -> return null
        }
        val existing = profile.menuItems[index]
        val category = rawCategory.trim().replace(WHITESPACE, " ").take(MAX_CATEGORY_LENGTH)
        val categorySource = when {
            category.isEmpty() -> ""
            category == existing.category && existing.categorySource.isNotBlank() -> existing.categorySource
            else -> CATEGORY_SOURCE_USER
        }
        val updatedItem = existing.copy(
            topic = validTopic,
            category = category,
            categorySource = categorySource,
            portion = portion.coerceIn(MIN_PORTION, MAX_PORTION),
            locked = if (existing.source.equals("USER", ignoreCase = true)) existing.locked else locked,
        )
        val updatedList = profile.menuItems.toMutableList()
        updatedList[index] = updatedItem
        return profile.copy(
            menuItems = updatedList,
            lastUpdated = System.currentTimeMillis(),
        )
    }

    /** Sets one item's portion directly (1..5). */
    fun setPortion(profile: StoredUserProfile, itemId: String, portion: Int): StoredUserProfile {
        if (profile.menuItems.none { it.id == itemId }) return profile
        val clamped = portion.coerceIn(MIN_PORTION, MAX_PORTION)
        return profile.copy(
            menuItems = profile.menuItems.map {
                if (it.id == itemId) it.copy(portion = clamped) else it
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

    fun setPopularityMix(profile: StoredUserProfile, value: Double): StoredUserProfile =
        profile.copy(
            popularityMix = sanitizeUnit(value, DEFAULT_POPULARITY_MIX),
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

    /** Human-readable description of the niche ↔ popular dial. */
    fun popularityMixLabel(value: Double): String {
        val v = sanitizeUnit(value, DEFAULT_POPULARITY_MIX)
        return when {
            v >= 0.85 -> "Mostly very popular videos (millions of views)"
            v >= 0.6 -> "Leaning toward popular videos"
            v >= 0.4 -> "Balanced mix of popular and niche videos"
            v >= 0.15 -> "Leaning toward niche, low-view videos"
            else -> "Mostly niche, unknown videos with few views"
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
