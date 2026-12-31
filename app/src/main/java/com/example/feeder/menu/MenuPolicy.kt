package com.example.feeder.menu

import com.example.feeder.storage.MenuItemKind
import com.example.feeder.storage.ScopedTheme
import com.example.feeder.storage.SourcePlatform
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import com.example.feeder.storage.TimeRange
import java.util.UUID

/**
 * Pure, JVM-testable menu rules shared by the Menu UI and the deterministic
 * auto-organize policies. Keeps all edge-case clamping/normalization in one place so
 * the Compose layer only renders already-valid state.
 */
object MenuPolicy {

    const val MAX_TOPIC_LENGTH = 60
    const val MAX_ALIASES = 8
    const val MAX_SUBREDDIT_QUERIES = 15
    /**
     * Auto-generated items visible before the rest collapse under "More".
     * Name kept for compatibility.
     */
    const val MAX_VISIBLE_AI_ITEMS = 40

    /**
     * Contract for auto-assigned categories: the UI ellipsizes anything longer,
     * so generated categories stay within this length.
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
    const val DEFAULT_NOVELTY_MIX = 0.5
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

    /** A group of menu items sharing the same (assigned) category. */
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

    /** Result of validating a Creator / Subreddit tag. */
    sealed interface CreatorValidation {
        data class Valid(
            val kind: MenuItemKind,
            val platform: SourcePlatform,
            /** Exact normalized tag: "@handle" or "r/subreddit". */
            val handle: String,
        ) : CreatorValidation
        data class Invalid(val message: String) : CreatorValidation
    }

    data class CreatorAddResult(
        val profile: StoredUserProfile? = null,
        val item: StoredMenuItem? = null,
        val error: String? = null,
    )

    private val YT_HANDLE_REGEX = Regex("^[A-Za-z0-9._-]{3,30}$")
    private val YT_CHANNEL_ID_REGEX = Regex("^UC[A-Za-z0-9_-]{22}$")
    private val X_HANDLE_REGEX = Regex("^[A-Za-z0-9_]{1,15}$")
    private val TIKTOK_HANDLE_REGEX = Regex("^[A-Za-z0-9._]{2,24}$")
    private val INSTAGRAM_HANDLE_REGEX = Regex("^[A-Za-z0-9._]{1,30}$")
    private val REDDIT_SUB_REGEX = Regex("^[A-Za-z0-9_]{2,21}$")

    fun creatorCategoryFor(platform: SourcePlatform): String = when (platform) {
        SourcePlatform.YOUTUBE -> "YouTube Creators"
        SourcePlatform.TIKTOK -> "TikTok Creators"
        SourcePlatform.INSTAGRAM -> "Instagram Creators"
        SourcePlatform.X -> "X Creators"
        SourcePlatform.REDDIT -> "Reddit Subreddits"
    }

    /** Sorted platform order for the Creator/Subreddit category groups. */
    fun creatorPlatformOrder(): List<SourcePlatform> = listOf(
        SourcePlatform.YOUTUBE,
        SourcePlatform.TIKTOK,
        SourcePlatform.INSTAGRAM,
        SourcePlatform.X,
        SourcePlatform.REDDIT,
    )

    private fun stripUrlToPath(raw: String): String {
        var s = raw.trim()
        val schemeIdx = s.indexOf("://")
        if (schemeIdx >= 0) {
            s = s.substring(schemeIdx + 3)
            s = s.substringAfter('/', "")
        } else {
            val lower = s.lowercase()
            val hosts = listOf(
                "www.youtube.com/", "m.youtube.com/", "youtube.com/",
                "www.tiktok.com/", "tiktok.com/",
                "www.instagram.com/", "instagram.com/",
                "www.x.com/", "mobile.x.com/", "x.com/",
                "twitter.com/", "www.twitter.com/", "mobile.twitter.com/",
                "www.reddit.com/", "reddit.com/",
            )
            for (host in hosts) {
                if (lower.startsWith(host)) {
                    s = s.substring(host.length)
                    break
                }
            }
        }
        s = s.substringBefore('?').substringBefore('#').trim('/')
        return s
    }

    private fun normalizeCreatorHandle(
        platform: SourcePlatform,
        raw: String,
    ): Pair<String?, String?> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null to "Enter a tag"
        if (trimmed.any { it.isWhitespace() }) {
            return null to "Tags cannot contain spaces — use the exact handle, not a nickname"
        }
        when (platform) {
            SourcePlatform.YOUTUBE -> {
                if (YT_CHANNEL_ID_REGEX.matches(trimmed)) return trimmed to null
                val path = stripUrlToPath(trimmed)
                val channelId = Regex("""(?:channel/|/channel/)(UC[A-Za-z0-9_-]{22})""").find(trimmed)
                    ?.groupValues?.get(1)
                if (channelId != null) return channelId to null
                var handle = path.substringBefore('/').ifBlank { path }
                if (handle.startsWith("channel/")) {
                    val id = handle.removePrefix("channel/")
                    if (YT_CHANNEL_ID_REGEX.matches(id)) return id to null
                }
                if (handle.startsWith("@")) handle = handle.drop(1)
                if (handle.startsWith("c/")) handle = handle.drop(2)
                if (handle.startsWith("user/")) handle = handle.drop(5)
                if (!YT_HANDLE_REGEX.matches(handle)) {
                    return null to "Invalid YouTube tag: use @handle (letters, numbers, . _ -) or a 24-character UC… channel ID"
                }
                return "@$handle" to null
            }
            SourcePlatform.X -> {
                val path = stripUrlToPath(trimmed)
                val handle = path.substringBefore('/').removePrefix("@")
                if (!X_HANDLE_REGEX.matches(handle)) {
                    return null to "Invalid X tag: use @handle (letters, numbers, underscore; max 15)"
                }
                return "@$handle" to null
            }
            SourcePlatform.TIKTOK -> {
                val path = stripUrlToPath(trimmed)
                val handle = path.substringBefore('/').removePrefix("@")
                if (!TIKTOK_HANDLE_REGEX.matches(handle) || handle.all { it == '.' }) {
                    return null to "Invalid TikTok tag: use @username (letters, numbers, . or _; no spaces)"
                }
                return "@$handle" to null
            }
            SourcePlatform.INSTAGRAM -> {
                val path = stripUrlToPath(trimmed)
                val handle = path.substringBefore('/').removePrefix("@")
                if (!INSTAGRAM_HANDLE_REGEX.matches(handle) || handle.all { it == '.' }) {
                    return null to "Invalid Instagram tag: use @username (letters, numbers, . or _; no spaces)"
                }
                return "@$handle" to null
            }
            SourcePlatform.REDDIT -> {
                val lowerRaw = trimmed.lowercase()
                val path = stripUrlToPath(trimmed)
                val first = path.substringBefore('/')
                val isRedditUser = lowerRaw.startsWith("u/") || lowerRaw.startsWith("/u/") ||
                    lowerRaw.contains("/user/") || lowerRaw.startsWith("user/") ||
                    first.equals("u", ignoreCase = true) || first.equals("user", ignoreCase = true)
                if (isRedditUser) {
                    val name = when {
                        lowerRaw.contains("/user/") -> lowerRaw.substringAfter("/user/").substringBefore('/')
                        lowerRaw.startsWith("user/") -> lowerRaw.removePrefix("user/").substringBefore('/')
                        lowerRaw.startsWith("/u/") -> lowerRaw.removePrefix("/u/").substringBefore('/')
                        lowerRaw.startsWith("u/") -> lowerRaw.removePrefix("u/").substringBefore('/')
                        first.equals("u", ignoreCase = true) || first.equals("user", ignoreCase = true) ->
                            path.substringAfter('/').substringBefore('/')
                        else -> path.removePrefix("@").substringBefore('/')
                    }
                    if (!REDDIT_SUB_REGEX.matches(name)) {
                        return null to "Invalid Reddit user: use u/name (letters, numbers, underscore; 2–21 chars)"
                    }
                    return "u/$name" to null
                }
                val name = when {
                    path.startsWith("r/", ignoreCase = true) -> path.substring(2).substringBefore('/')
                    path.startsWith("/r/", ignoreCase = true) -> path.substring(3).substringBefore('/')
                    else -> path.substringBefore('/')
                }
                if (!REDDIT_SUB_REGEX.matches(name)) {
                    return null to "Invalid subreddit: use r/name (letters, numbers, underscore; 2–21 chars)"
                }
                return "r/$name" to null
            }
        }
    }

    fun validateCreator(
        platform: SourcePlatform,
        raw: String,
        existing: List<StoredMenuItem>,
        excludeId: String? = null,
    ): CreatorValidation {
        if (raw.trim().isEmpty()) {
            return CreatorValidation.Invalid(
                if (platform == SourcePlatform.REDDIT) "Enter a subreddit (r/name)" else "Enter a creator tag (@handle)",
            )
        }
        val (handle, error) = normalizeCreatorHandle(platform, raw)
        if (handle == null) return CreatorValidation.Invalid(error ?: "Invalid tag")
        val normalizedKey = handle.lowercase().removePrefix("@").removePrefix("r/")
        val duplicate = existing.any { item ->
            if (excludeId != null && item.id == excludeId) return@any false
            if (item.kind == MenuItemKind.TOPIC || item.platform != platform) return@any false
            val other = item.targetHandle.ifBlank { item.topic }
                .lowercase().removePrefix("@").removePrefix("r/")
            other == normalizedKey
        }
        if (duplicate) return CreatorValidation.Invalid("That creator/subreddit is already on your menu")
        val kind = when {
            platform != SourcePlatform.REDDIT -> MenuItemKind.CREATOR
            handle.startsWith("u/", ignoreCase = true) -> MenuItemKind.CREATOR
            else -> MenuItemKind.SUBREDDIT
        }
        return CreatorValidation.Valid(kind, platform, handle)
    }

    fun sanitizeScopedThemes(raw: List<ScopedTheme>): List<ScopedTheme> {
        val out = LinkedHashMap<String, ScopedTheme>()
        for (theme in raw) {
            val query = normalizeTopic(theme.query).take(MAX_TOPIC_LENGTH)
            if (query.isEmpty()) continue
            out.putIfAbsent(query.lowercase(), ScopedTheme(query, theme.onlyThisTheme))
        }
        return out.values.toList()
    }

    /** Trims, dedupes (case-insensitive) and bounds subreddit-scoped queries. */
    fun sanitizeSubredditQueries(raw: List<String>): List<String> {
        val out = LinkedHashMap<String, String>()
        for (value in raw) {
            val query = normalizeTopic(value).take(MAX_TOPIC_LENGTH)
            if (query.isEmpty()) continue
            out.putIfAbsent(query.lowercase(), query)
            if (out.size >= MAX_SUBREDDIT_QUERIES) break
        }
        return out.values.toList()
    }

    fun addSubredditQuery(
        profile: StoredUserProfile,
        itemId: String,
        rawQuery: String,
    ): StoredUserProfile {
        val query = normalizeTopic(rawQuery).take(MAX_TOPIC_LENGTH)
        if (query.isEmpty()) return profile
        val index = profile.menuItems.indexOfFirst { it.id == itemId }
        if (index < 0) return profile
        val item = profile.menuItems[index]
        if (item.subredditQueries.any { it.equals(query, ignoreCase = true) }) return profile
        if (item.subredditQueries.size >= MAX_SUBREDDIT_QUERIES) return profile
        val updated = item.copy(
            subredditQueries = sanitizeSubredditQueries(item.subredditQueries + query),
        )
        val list = profile.menuItems.toMutableList().also { it[index] = updated }
        return profile.copy(menuItems = list, lastUpdated = System.currentTimeMillis())
    }

    fun removeSubredditQuery(
        profile: StoredUserProfile,
        itemId: String,
        rawQuery: String,
    ): StoredUserProfile {
        val index = profile.menuItems.indexOfFirst { it.id == itemId }
        if (index < 0) return profile
        val item = profile.menuItems[index]
        val filtered = item.subredditQueries.filterNot { it.equals(rawQuery.trim(), ignoreCase = true) }
        if (filtered.size == item.subredditQueries.size) return profile
        val list = profile.menuItems.toMutableList().also {
            it[index] = item.copy(subredditQueries = filtered)
        }
        return profile.copy(menuItems = list, lastUpdated = System.currentTimeMillis())
    }

    fun setSearchInSubreddits(
        profile: StoredUserProfile,
        itemId: String,
        enabled: Boolean,
    ): StoredUserProfile {
        val index = profile.menuItems.indexOfFirst { it.id == itemId }
        if (index < 0) return profile
        val item = profile.menuItems[index]
        if (item.searchInSubreddits == enabled) return profile
        val list = profile.menuItems.toMutableList().also {
            it[index] = item.copy(searchInSubreddits = enabled)
        }
        return profile.copy(menuItems = list, lastUpdated = System.currentTimeMillis())
    }

    /** Adds a USER Creator/Subreddit menu item with clear validation errors. */
    fun addCreatorMenuItem(
        profile: StoredUserProfile,
        platform: SourcePlatform,
        rawTag: String,
    ): CreatorAddResult {
        val validation = validateCreator(platform, rawTag, profile.menuItems)
        if (validation is CreatorValidation.Invalid) {
            return CreatorAddResult(error = validation.message)
        }
        val valid = validation as CreatorValidation.Valid
        val item = StoredMenuItem(
            id = UUID.randomUUID().toString(),
            topic = valid.handle,
            weight = DEFAULT_USER_WEIGHT,
            source = "USER",
            eatCount = 0,
            lastEaten = 0,
            category = creatorCategoryFor(valid.platform),
            categorySource = CATEGORY_SOURCE_USER,
            portion = DEFAULT_PORTION,
            kind = valid.kind,
            platform = valid.platform,
            targetHandle = valid.handle,
        )
        return CreatorAddResult(
            profile = profile.copy(
                menuItems = profile.menuItems + item,
                lastUpdated = System.currentTimeMillis(),
            ),
            item = item,
        )
    }

    fun addScopedTheme(
        profile: StoredUserProfile,
        itemId: String,
        rawQuery: String,
        onlyThisTheme: Boolean = false,
    ): StoredUserProfile {
        val query = normalizeTopic(rawQuery).take(MAX_TOPIC_LENGTH)
        if (query.isEmpty()) return profile
        val index = profile.menuItems.indexOfFirst { it.id == itemId }
        if (index < 0) return profile
        val item = profile.menuItems[index]
        if (item.scopedThemes.any { it.query.equals(query, ignoreCase = true) }) return profile
        val updated = item.copy(scopedThemes = sanitizeScopedThemes(item.scopedThemes + ScopedTheme(query, onlyThisTheme)))
        val list = profile.menuItems.toMutableList().also { it[index] = updated }
        return profile.copy(menuItems = list, lastUpdated = System.currentTimeMillis())
    }

    fun removeScopedTheme(
        profile: StoredUserProfile,
        itemId: String,
        rawQuery: String,
    ): StoredUserProfile {
        val index = profile.menuItems.indexOfFirst { it.id == itemId }
        if (index < 0) return profile
        val item = profile.menuItems[index]
        val filtered = item.scopedThemes.filterNot { it.query.equals(rawQuery.trim(), ignoreCase = true) }
        if (filtered.size == item.scopedThemes.size) return profile
        val list = profile.menuItems.toMutableList().also {
            it[index] = item.copy(scopedThemes = filtered)
        }
        return profile.copy(menuItems = list, lastUpdated = System.currentTimeMillis())
    }

    fun setScopedThemeOnly(
        profile: StoredUserProfile,
        itemId: String,
        rawQuery: String,
        onlyThisTheme: Boolean,
    ): StoredUserProfile {
        val index = profile.menuItems.indexOfFirst { it.id == itemId }
        if (index < 0) return profile
        val item = profile.menuItems[index]
        if (item.scopedThemes.none { it.query.equals(rawQuery.trim(), ignoreCase = true) }) return profile
        val updated = item.scopedThemes.map {
            if (it.query.equals(rawQuery.trim(), ignoreCase = true)) it.copy(onlyThisTheme = onlyThisTheme) else it
        }
        val list = profile.menuItems.toMutableList().also { it[index] = item.copy(scopedThemes = updated) }
        return profile.copy(menuItems = list, lastUpdated = System.currentTimeMillis())
    }

    fun setTimeRange(profile: StoredUserProfile, range: TimeRange): StoredUserProfile =
        if (profile.timeRange == range) profile
        else profile.copy(timeRange = range, lastUpdated = System.currentTimeMillis())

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
     * USER and locked legacy items are always visible. Unlocked auto-generated
     * items are sorted by support and only the first [limit] are shown; the rest
     * collapse under "More" instead of being deleted.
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
        item.source.equals("USER", ignoreCase = true) ||
            item.locked ||
            item.kind != MenuItemKind.TOPIC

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
        val targetCanonical = LabelPolicy.canonicalLabel(topic)
        val targetStem = MenuTopicPolicy.stemPhrase(targetCanonical)
        val isDup = existing.any { item ->
            if (excludeId != null && item.id == excludeId) return@any false
            val itemTopic = normalizeTopic(item.topic)
            if (itemTopic.equals(topic, ignoreCase = true)) return@any true
            val itemCanonical = LabelPolicy.canonicalLabel(itemTopic)
            if (itemCanonical.isNotEmpty() && itemCanonical == targetCanonical) return@any true
            val itemStem = MenuTopicPolicy.stemPhrase(itemCanonical)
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
     * Groups items by assigned category. Blank categories fall into
     * "Uncategorized" (always sorted last). Category names are compared
     * case-insensitively so "Gaming" and "gaming" merge, keeping the first
     * display spelling. Totals stay sorted alphabetically, deterministic.
     */
    fun groupByCategory(items: List<StoredMenuItem>): List<CategoryGroup> {
        if (items.isEmpty()) return emptyList()
        val groups = LinkedHashMap<String, GroupBuilder>()
        for (item in items) {
            val creator = item.kind != MenuItemKind.TOPIC
            val raw = if (creator) {
                creatorCategoryFor(item.platform ?: SourcePlatform.REDDIT)
            } else {
                item.category.trim()
            }
            val uncategorized = !creator && raw.isEmpty()
            val display = if (uncategorized) UNCATEGORIZED_LABEL else raw
            val key = when {
                creator -> "\u0000creator:${(item.platform ?: SourcePlatform.REDDIT).name}"
                uncategorized -> "\u0000uncategorized"
                else -> display.lowercase()
            }
            val builder = groups.getOrPut(key) {
                GroupBuilder(display, uncategorized, creator)
            }
            builder.items += item
        }
        val platformOrder = creatorPlatformOrder()
        return groups.values
            .map { group ->
                val subs = LinkedHashMap<String, MutableList<StoredMenuItem>>()
                for (item in group.items) {
                    val sub = if (group.creator) "" else item.subcategory.trim()
                    if (group.creator) continue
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
                ) to group.creator
            }
            .sortedWith(
                // Creator/Subreddit categories first (platform order), then
                // USER topic groups, locked/protected groups, categorized
                // auto-generated items, and Uncategorized last.
                compareBy<Pair<CategoryGroup, Boolean>> { (group, creator) ->
                    when {
                        creator -> 0
                        group.items.any { it.source.equals("USER", ignoreCase = true) } -> 1
                        group.items.any { isProtected(it) } -> 2
                        !group.isUncategorized -> 3
                        else -> 4
                    }
                }
                    .thenBy { (group, creator) ->
                        if (!creator) 0 else {
                            val platform = group.items.firstOrNull()?.platform ?: SourcePlatform.REDDIT
                            platformOrder.indexOf(platform).coerceAtLeast(0)
                        }
                    }
                    .thenByDescending { (group, _) -> group.support }
                    .thenBy { (group, _) -> group.name.lowercase() },
            )
            .map { it.first }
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
            val rawTopicNormalized = normalizeTopic(raw.topic)
            val topic = rawTopicNormalized.ifEmpty { "Untitled" }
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
            // user's own so no auto-organize run silently rewrites it.
            val categorySource = when {
                category.isEmpty() -> ""
                raw.categorySource.equals(CATEGORY_SOURCE_AI, ignoreCase = true) ->
                    CATEGORY_SOURCE_AI
                else -> CATEGORY_SOURCE_USER
            }
            val source = if (raw.source.equals("USER", ignoreCase = true)) "USER" else "AI"
            var kind = raw.kind
            var platform = raw.platform
            var targetHandle = raw.targetHandle.trim()
            var finalTopic = rawTopicNormalized.ifEmpty { "Untitled" }
            var finalCategory = category
            var finalCategorySource = categorySource
            var themes = sanitizeScopedThemes(raw.scopedThemes)
            if (kind != MenuItemKind.TOPIC) {
                val effectivePlatform = platform
                val rawHandle = targetHandle.ifBlank { finalTopic }
                val (normalized, _) = if (effectivePlatform != null) {
                    normalizeCreatorHandle(effectivePlatform, rawHandle)
                } else {
                    null to "missing platform"
                }
                if (effectivePlatform == null) {
                    // Corrupt scope without a platform: never become a generic
                    // all-platform topic. Keep the row visible but platformless
                    // (discovery ignores it until edited).
                    targetHandle = rawHandle
                    themes = sanitizeScopedThemes(raw.scopedThemes)
                } else if (normalized == null) {
                    // Keep the explicit platform binding; preserve user data.
                    targetHandle = rawHandle.trim()
                } else {
                    targetHandle = normalized
                    if (finalTopic.isBlank() || finalTopic == "Untitled") finalTopic = normalized
                    if (finalCategory.isBlank()) {
                        finalCategory = creatorCategoryFor(effectivePlatform)
                        finalCategorySource = CATEGORY_SOURCE_USER
                    }
                    themes = sanitizeScopedThemes(raw.scopedThemes)
                }
            } else {
                // TOPIC rows may be generic (platform == null) or explicitly
                // scoped to one platform (platform != null). Both are valid.
                targetHandle = ""
            }
            items += raw.copy(
                id = id,
                topic = finalTopic,
                aliases = sanitizeAliases(raw.aliases, finalTopic),
                weight = sanitizeUnit(raw.weight, 0.0),
                // The menu is written either by auto-organize (legacy "AI"
                // marker) or by the user. Legacy AUTO rows map to "AI".
                source = source,
                eatCount = raw.eatCount.coerceAtLeast(0),
                lastEaten = raw.lastEaten.coerceAtLeast(0),
                category = finalCategory,
                categorySource = finalCategorySource,
                subcategory = raw.subcategory.trim().take(MAX_CATEGORY_LENGTH),
                support = raw.support.coerceAtLeast(0),
                portion = raw.portion.coerceIn(MIN_PORTION, MAX_PORTION),
                locked = raw.locked,
                kind = kind,
                platform = platform,
                targetHandle = targetHandle.takeIf { kind != MenuItemKind.TOPIC }.orEmpty(),
                scopedThemes = themes,
                subredditQueries = sanitizeSubredditQueries(raw.subredditQueries),
                searchInSubreddits = raw.searchInSubreddits &&
                    kind == MenuItemKind.TOPIC,
            )
        }
        val withoutCategories = profile.copy(
            menuItems = items,
            totalEats = profile.totalEats.coerceAtLeast(0),
            comfortMix = sanitizeUnit(profile.comfortMix, DEFAULT_COMFORT_MIX),
            formatMix = sanitizeUnit(profile.formatMix, DEFAULT_FORMAT_MIX),
            popularityMix = sanitizeUnit(profile.popularityMix, DEFAULT_POPULARITY_MIX),
            noveltyMix = sanitizeNoveltyMix(profile.noveltyMix),
        )
        // Heal legacy duplicate unlocked auto-generated rows on load; USER/locked
        // rows are kept. Then sync persisted UI category metadata.
        val sanitized = MenuRebuildPolicy.dedupeForSanitize(withoutCategories)
        return MenuCategoryPolicy.sanitize(sanitized)
    }

    /**
     * One-way migration for menus saved by the retired on-device model
     * pipeline: legacy AI-authored rows (and locked rows) become ordinary
     * protected USER rows instead of being dropped or left writable. The
     * deterministic legacy dedupe runs first so duplicate rows merge once.
     */
    fun migrateLegacyMenu(profile: StoredUserProfile): StoredUserProfile {
        val deduped = MenuRebuildPolicy.dedupeForSanitize(profile)
        val migrated = deduped.menuItems.map { item ->
            val legacyAi = !item.source.equals("USER", ignoreCase = true) ||
                item.id.startsWith("ai_") ||
                item.categorySource.equals(CATEGORY_SOURCE_AI, ignoreCase = true)
            item.copy(
                source = "USER",
                locked = item.locked || legacyAi,
                categorySource = if (item.categorySource.equals(CATEGORY_SOURCE_AI, ignoreCase = true)) {
                    CATEGORY_SOURCE_USER
                } else {
                    item.categorySource
                },
            )
        }
        return deduped.copy(menuItems = migrated)
    }

    /** Adds a USER topic. Returns null when validation fails. */
    fun addUserMenuItem(
        profile: StoredUserProfile,
        rawTopic: String,
        rawCategory: String = "",
    ): StoredUserProfile? {
        val topic = when (val result = validateNewTopic(rawTopic, profile.menuItems)) {
            is TopicValidation.Valid -> result.topic
            else -> return null
        }
        val category = MenuRebuildPolicy.normalizeCategory(rawCategory, topic)
        val newItem = StoredMenuItem(
            id = UUID.randomUUID().toString(),
            topic = topic,
            weight = DEFAULT_USER_WEIGHT,
            source = "USER",
            eatCount = 0,
            lastEaten = 0,
            category = category,
            categorySource = if (category.isBlank()) "" else CATEGORY_SOURCE_USER,
            portion = DEFAULT_PORTION,
        )
        return profile.copy(
            menuItems = profile.menuItems + newItem,
            lastUpdated = System.currentTimeMillis(),
        )
    }

    /**
     * Adds a first-class scoped or generic menu item from validated parser
     * output. Generic topic: platform == null. Platform-scoped creator /
     * subreddit / topic: platform != null and strictly routed to it.
     */
    fun addScopedItem(
        profile: StoredUserProfile,
        kind: MenuItemKind,
        platform: SourcePlatform?,
        topic: String,
        targetHandle: String,
        rawCategory: String = "",
        scopedThemes: List<ScopedTheme> = emptyList(),
        searchInSubreddits: Boolean = false,
    ): StoredUserProfile? {
        val cleanTopic = normalizeTopic(topic)
        if (cleanTopic.length < 2 || cleanTopic.length > MAX_TOPIC_LENGTH) return null
        if (kind != MenuItemKind.TOPIC && platform == null) return null
        val duplicate = profile.menuItems.any { item ->
            item.kind == kind && item.platform == platform &&
                item.topic.equals(cleanTopic, ignoreCase = true) &&
                item.targetHandle.equals(targetHandle, ignoreCase = true)
        }
        if (duplicate) return null
        val category = MenuCategoryPolicy.canonicalCategory(profile, rawCategory)
        val defaultCategory = when {
            category.isNotBlank() -> category
            kind != MenuItemKind.TOPIC && platform != null -> creatorCategoryFor(platform)
            else -> ""
        }
        val item = StoredMenuItem(
            id = UUID.randomUUID().toString(),
            topic = cleanTopic,
            weight = DEFAULT_USER_WEIGHT,
            source = "USER",
            category = defaultCategory,
            categorySource = if (defaultCategory.isBlank()) "" else CATEGORY_SOURCE_USER,
            portion = DEFAULT_PORTION,
            kind = kind,
            platform = platform,
            targetHandle = if (kind == MenuItemKind.TOPIC) "" else targetHandle.trim(),
            scopedThemes = sanitizeScopedThemes(scopedThemes),
            searchInSubreddits = searchInSubreddits && kind == MenuItemKind.TOPIC,
        )
        return MenuCategoryPolicy.sanitize(
            profile.copy(
                menuItems = profile.menuItems + item,
                lastUpdated = System.currentTimeMillis(),
            ),
        )
    }

    /**
     * Applies an edited value + scope binding to an existing item (accordion
     * editor). Preserves weight/portion/position/aliases and returns null on
     * invalid/duplicate input.
     */
    fun editScopedItem(
        profile: StoredUserProfile,
        itemId: String,
        kind: MenuItemKind,
        platform: SourcePlatform?,
        topic: String,
        targetHandle: String,
        rawCategory: String,
    ): StoredUserProfile? {
        val index = profile.menuItems.indexOfFirst { it.id == itemId }
        if (index < 0) return null
        val cleanTopic = normalizeTopic(topic)
        if (cleanTopic.length !in 2..MAX_TOPIC_LENGTH) return null
        if (kind != MenuItemKind.TOPIC && platform == null) return null
        val cleanHandle = if (kind == MenuItemKind.TOPIC) "" else targetHandle.trim().ifBlank { cleanTopic }
        val duplicate = profile.menuItems.withIndex().any { (i, other) ->
            i != index && other.kind == kind && other.platform == platform &&
                other.topic.equals(cleanTopic, ignoreCase = true) &&
                other.targetHandle.equals(cleanHandle, ignoreCase = true)
        }
        if (duplicate) return null
        val category = rawCategory.trim().replace(WHITESPACE, " ").take(MAX_CATEGORY_LENGTH)
        val old = profile.menuItems[index]
        val updated = old.copy(
            topic = cleanTopic,
            kind = kind,
            platform = platform,
            targetHandle = cleanHandle,
            category = category,
            categorySource = if (category.isEmpty()) "" else CATEGORY_SOURCE_USER,
            searchInSubreddits = old.searchInSubreddits && kind == MenuItemKind.TOPIC,
        )
        val list = profile.menuItems.toMutableList()
        list[index] = updated
        return profile.copy(menuItems = list, lastUpdated = System.currentTimeMillis())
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
        scopedThemes: List<ScopedTheme>? = null,
        searchInSubreddits: Boolean? = null,
    ): StoredUserProfile? {
        val index = profile.menuItems.indexOfFirst { it.id == itemId }
        if (index < 0) return null
        val existing = profile.menuItems[index]
        if (existing.kind != MenuItemKind.TOPIC && existing.platform != null) {
            val validation = validateCreator(
                existing.platform,
                rawTopic,
                profile.menuItems,
                excludeId = itemId,
            )
            val valid = validation as? CreatorValidation.Valid ?: return null
            val updatedItem = existing.copy(
                topic = valid.handle,
                targetHandle = valid.handle,
                kind = valid.kind,
                platform = valid.platform,
                category = creatorCategoryFor(valid.platform),
                categorySource = CATEGORY_SOURCE_USER,
                portion = portion.coerceIn(MIN_PORTION, MAX_PORTION),
                scopedThemes = sanitizeScopedThemes(scopedThemes ?: existing.scopedThemes),
            )
            val updatedList = profile.menuItems.toMutableList()
            updatedList[index] = updatedItem
            return profile.copy(
                menuItems = updatedList,
                lastUpdated = System.currentTimeMillis(),
            )
        }
        val validTopic = when (val v = validateNewTopic(rawTopic, profile.menuItems, excludeId = itemId)) {
            is TopicValidation.Valid -> v.topic
            else -> return null
        }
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
            scopedThemes = if (scopedThemes != null) sanitizeScopedThemes(scopedThemes) else existing.scopedThemes,
            searchInSubreddits = searchInSubreddits ?: existing.searchInSubreddits,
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
     * edit or [CATEGORY_SOURCE_AI] for an auto-organize run; a blank category
     * clears it.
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

    /** Protects/unprotects one item from auto-organize rebuilds. */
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

    /** Clamps the novelty dial safely to 0..1; NaN/infinite falls back to balanced 0.5. */
    fun sanitizeNoveltyMix(value: Double): Double =
        sanitizeUnit(value, DEFAULT_NOVELTY_MIX)

    fun setNoveltyMix(profile: StoredUserProfile, value: Double): StoredUserProfile =
        profile.copy(
            noveltyMix = sanitizeNoveltyMix(value),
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

    /** Crisp mode caption for the retro ↔ balanced ↔ new/upcoming novelty slider. */
    fun noveltyMixModeLabel(value: Double): String {
        val v = sanitizeNoveltyMix(value)
        return when {
            v <= 0.25 -> "Retro / archive"
            v >= 0.75 -> "Fresh & upcoming"
            else -> "Balanced"
        }
    }

    /** Human-readable description of the retro/archive ↔ fresh/upcoming dial. */
    fun noveltyMixLabel(value: Double): String {
        val v = sanitizeNoveltyMix(value)
        return when {
            v >= 0.875 -> "Mostly brand-new and upcoming releases"
            v >= 0.75 -> "Leaning toward new and upcoming releases"
            v > 0.25 && v < 0.75 -> "Balanced mix of archive classics, modern picks, and new releases"
            v > 0.125 -> "Leaning toward retro and archive-era classics"
            else -> "Mostly retro and archive-era classics"
        }
    }

    private fun sanitizeUnit(value: Double, fallback: Double): Double =
        if (value.isFinite()) value.coerceIn(0.0, 1.0) else fallback

    private class GroupBuilder(
        val name: String,
        val uncategorized: Boolean,
        val creator: Boolean = false,
    ) {
        val items = ArrayList<StoredMenuItem>()
    }
}
