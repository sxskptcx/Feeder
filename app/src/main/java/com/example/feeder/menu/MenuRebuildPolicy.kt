package com.example.feeder.menu

import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile

/**
 * Deterministic menu rules kept from the old menu-rebuild policy after the
 * on-device model pipeline was removed. No Android, no vectors, no model:
 *  - safe duplicate healing for legacy unlocked rows, used by sanitizeProfile;
 *  - topic/subcategory matching and merging by canonical labels/aliases/stems;
 *  - category plausibility/normalization;
 *  - undo of a menu change that restores only the previous menu items.
 */
object MenuRebuildPolicy {

    const val MAX_ITEMS: Int = MenuPolicy.MAX_VISIBLE_AI_ITEMS
    const val MAX_CHANGE_LINES: Int = 30
    const val MAX_LINE_CHARS: Int = 160

    /** Generic labels that are not real entities/subcategories. */
    val GENERIC_SUBCATEGORIES: Set<String> = setOf(
        "gameplay", "compilation", "compilations", "programming", "music",
        "technology", "animal behavior", "animal behaviour", "clips", "clip",
        "highlights", "tutorial", "tutorials", "videos", "video", "content",
        "gaming", "games", "entertainment", "montage", "montages", "moments",
        "shorts", "reels", "stream", "streams", "live", "reaction", "reactions",
        "review", "reviews", "education", "science", "news", "sports", "comedy",
        "movies", "films", "tv", "tv shows", "series", "scenes", "scene",
        "bloopers", "analysis", "explained", "deep dive", "general", "misc",
        "miscellaneous", "other", "random", "trending", "viral", "fails",
        "funny", "funny moments", "best of", "top 10",
    )

    private val PLACEHOLDER_WORDS: Set<String> = setOf(
        "group", "topic", "category", "why", "reason", "label", "id", "query",
        "summary", "alias", "parent", "value", "string", "number", "integer",
        "array", "object", "null", "true", "false", "example", "name", "text",
    )

    /**
     * Undo restores ONLY the menu items from [previous]. Dials, eat totals and
     * anything else the user edited after Apply are kept from [current].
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

    /** True when a proposed subcategory is a generic content-type word. */
    fun isGenericSubcategory(raw: String): Boolean {
        val canonical = LabelPolicy.canonicalLabel(raw)
        return canonical.isNotEmpty() && canonical in GENERIC_SUBCATEGORIES
    }

    /** Identity of an interest: subcategory + leaf, case/punctuation-insensitive. */
    fun interestKey(topic: String, subcategory: String): String {
        val leaf = LabelPolicy.canonicalLabel(topic)
        val theme = LabelPolicy.canonicalLabel(subcategory)
        return if (theme.isEmpty()) leaf else "$theme|$leaf"
    }

    /** True when [item] is the same interest as a proposed topic/subcategory. */
    fun matches(
        item: StoredMenuItem,
        topic: String,
        subcategory: String,
    ): Boolean {
        val topicCanonical = LabelPolicy.canonicalLabel(topic)
        val itemLabels = listOf(item.topic) + item.aliases
        if (topicCanonical.isNotEmpty() &&
            itemLabels.any { LabelPolicy.canonicalLabel(it) == topicCanonical }
        ) {
            return true
        }
        if (!subcategoriesCompatible(item.subcategory, subcategory)) return false
        return itemLabels.any { MenuTopicPolicy.sameInterest(it, topic) }
    }

    /** True when two menu items denote the same interest by text labels/aliases. */
    fun sameInterestItems(
        left: StoredMenuItem,
        right: StoredMenuItem,
    ): Boolean {
        val leftLabels = listOf(left.topic) + left.aliases
        val rightLabels = listOf(right.topic) + right.aliases
        val topicCanonicalLeft = LabelPolicy.canonicalLabel(left.topic)
        val topicCanonicalRight = LabelPolicy.canonicalLabel(right.topic)
        val topicExact = topicCanonicalLeft == topicCanonicalRight ||
            (topicCanonicalLeft.isNotEmpty() &&
                MenuTopicPolicy.stemPhrase(topicCanonicalLeft) ==
                MenuTopicPolicy.stemPhrase(topicCanonicalRight))
        val subcatsRelated = subcategoriesCompatible(left.subcategory, right.subcategory) ||
            shareSubcategoryWord(left.subcategory, right.subcategory)
        if (topicExact && subcatsRelated) return true
        if (subcategoriesCompatible(left.subcategory, right.subcategory)) {
            if (leftLabels.any { a ->
                    rightLabels.any { b -> MenuTopicPolicy.sameInterest(a, b) }
                }
            ) {
                return true
            }
        }
        return false
    }

    private fun shareSubcategoryWord(left: String, right: String): Boolean {
        val leftWords = LabelPolicy.canonicalLabel(left)
            .split(' ').filter { it.length >= 3 }.toSet()
        val rightWords = LabelPolicy.canonicalLabel(right)
            .split(' ').filter { it.length >= 3 }.toSet()
        return leftWords.isNotEmpty() && rightWords.any { it in leftWords }
    }

    /**
     * Folds two same-interest items into one: keeps the stronger label (higher
     * support, then longer, then stable order), preserves the weaker label as
     * an alias and sums support. Textual only; never drops data.
     */
    fun mergeItems(left: StoredMenuItem, right: StoredMenuItem): StoredMenuItem {
        val leftStronger = isStronger(left, right)
        val strong = if (leftStronger) left else right
        val weak = if (leftStronger) right else left
        val aliases = MenuPolicy.sanitizeAliases(
            buildList {
                addAll(strong.aliases)
                addAll(weak.aliases)
                add(weak.topic)
            },
            strong.topic,
        )
        val category = strong.category.ifBlank { weak.category }
        val categorySource = when {
            category.isBlank() -> ""
            strong.categorySource.isNotBlank() -> strong.categorySource
            weak.categorySource.isNotBlank() -> weak.categorySource
            else -> MenuPolicy.CATEGORY_SOURCE_USER
        }
        val source = if (left.source.equals("USER", ignoreCase = true) ||
            right.source.equals("USER", ignoreCase = true)
        ) {
            "USER"
        } else {
            "AI"
        }
        return strong.copy(
            source = source,
            aliases = aliases,
            weight = maxOf(strong.weight, weak.weight),
            eatCount = saturatingAdd(strong.eatCount, weak.eatCount),
            lastEaten = maxOf(strong.lastEaten, weak.lastEaten),
            category = category,
            categorySource = categorySource,
            subcategory = strong.subcategory.ifBlank { weak.subcategory },
            support = saturatingAdd(left.support, right.support),
            portion = maxOf(strong.portion, weak.portion),
            locked = strong.locked || weak.locked,
        )
    }

    /** Cleans a category label and rejects placeholder/URL/handle-like values. */
    fun normalizeCategory(raw: String, topic: String): String {
        val category = raw.replace(Regex("\\s+"), " ").trim()
            .take(MenuPolicy.MAX_CATEGORY_LENGTH)
        if (category.isEmpty()) return ""
        if (LabelPolicy.canonicalLabel(category) == LabelPolicy.canonicalLabel(topic)) {
            return ""
        }
        if (!isPlausibleCategory(category)) return ""
        return category
    }

    private fun isPlausibleCategory(raw: String): Boolean {
        val category = raw.replace(Regex("\\s+"), " ").trim()
        if (category.isEmpty()) return false
        if (category.length > MenuPolicy.MAX_CATEGORY_LENGTH) return false
        if (category.none { it.isLetterOrDigit() }) return false
        if (category.any { it == '<' || it == '>' || it == '=' }) return false
        val lower = category.lowercase()
        if (lower.startsWith("u/") || lower.startsWith("r/") || lower.startsWith("@")) return false
        if (lower.startsWith("http") || lower.contains("://")) return false
        if (lower in PLACEHOLDER_WORDS) return false
        return true
    }

    /**
     * Safe load/sanitize helper: collapses duplicate unlocked rows while
     * leaving USER and locked items untouched and in place.
     */
    fun dedupeForSanitize(profile: StoredUserProfile): StoredUserProfile {
        val protectedRows = profile.menuItems.filter { MenuPolicy.isProtected(it) }
        val unlocked = profile.menuItems.filterNot { MenuPolicy.isProtected(it) }
        if (unlocked.size < 2) return profile
        val out = ArrayList<StoredMenuItem>()
        var mergedCount = 0
        for (item in unlocked) {
            val existingIndex = out.indexOfFirst { sameInterestItems(it, item) }
            if (existingIndex >= 0) {
                out[existingIndex] = mergeItems(out[existingIndex], item)
                mergedCount++
            } else {
                out += item
            }
        }
        if (mergedCount <= 0) return profile
        return profile.copy(menuItems = protectedRows + out)
    }

    private fun subcategoriesCompatible(left: String, right: String): Boolean {
        val a = LabelPolicy.canonicalLabel(left)
        val b = LabelPolicy.canonicalLabel(right)
        return a == b || a.isEmpty() || b.isEmpty()
    }

    private fun isStronger(left: StoredMenuItem, right: StoredMenuItem): Boolean {
        if (left.support != right.support) return left.support > right.support
        if (left.topic.length != right.topic.length) {
            return left.topic.length > right.topic.length
        }
        return left.topic.lowercase() <= right.topic.lowercase()
    }

    private fun saturatingAdd(a: Int, b: Int): Int =
        (a.toLong() + b.toLong()).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
}
