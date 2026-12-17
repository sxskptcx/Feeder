package com.example.feeder.ai

import com.example.feeder.menu.MenuPolicy
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile

/**
 * Phase 3.1g - turns a validated menu rebuild into the next menu.
 *
 * Rules:
 *  - USER items and locked items are kept exactly as they are;
 *  - all unlocked AI items are replaced by the proposal;
 *  - an item that already existed keeps its support and gains one, so themes
 *    seen repeatedly rise above one-off ones;
 *  - topics are canonicalized (the subject, not the video format) and a topic
 *    that repeats its subcategory is shortened to the leaf;
 *  - blacklisted topics are never proposed;
 *  - nothing usable means the old menu is kept.
 *
 * Pure JVM: no Android, no model, no watchtime.
 */
object MenuRebuildPolicy {

    const val MAX_ITEMS: Int = 40
    const val MAX_CHANGE_LINES: Int = 30
    const val MAX_LINE_CHARS: Int = 160

    data class Result(
        val previous: StoredUserProfile,
        val profile: StoredUserProfile,
        val changes: List<String> = emptyList(),
        val skipped: List<String> = emptyList(),
        val keptUser: Int = 0,
        val keptLocked: Int = 0,
        val added: Int = 0,
        val removed: Int = 0,
    ) {
        val changed: Boolean get() = profile.menuItems != previous.menuItems
    }

    fun plan(
        current: StoredUserProfile,
        output: MenuRebuildOutput,
        blacklist: Collection<String>,
        nowMs: Long = System.currentTimeMillis(),
        totalEats: Int = -1,
    ): Result {
        val previous = MenuPolicy.sanitizeProfile(current)
        val kept = previous.menuItems.filter { it.source == "USER" || it.locked }
        val oldAi = previous.menuItems.filter { it.source != "USER" && !it.locked }
        val oldSupport = HashMap<String, Int>()
        for (item in oldAi) {
            val key = interestKey(item.topic, item.subcategory)
            oldSupport[key] = maxOf(oldSupport[key] ?: 0, item.support)
        }
        val suppressed = blacklist.mapTo(HashSet()) {
            UserImagePolicy.canonicalLabel(it)
        }

        val changes = ArrayList<String>()
        val skipped = ArrayList<String>()
        val proposed = ArrayList<StoredMenuItem>()

        fun noteChange(line: String) {
            if (changes.size < MAX_CHANGE_LINES) changes += bound(line)
        }

        fun noteSkip(line: String) {
            if (skipped.size < MAX_CHANGE_LINES) skipped += bound(line)
        }

        for (item in output.items) {
            if (proposed.size >= MAX_ITEMS) break
            val subcategory = item.subcategory
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(MenuPolicy.MAX_CATEGORY_LENGTH)
            var topic = MenuTopicPolicy.canonicalize(item.topic)
            if (subcategory.isNotEmpty() &&
                topic.startsWith(subcategory, ignoreCase = true)
            ) {
                val leaf = topic.drop(subcategory.length).trim().trimStart('-', ':', '>')
                if (leaf.isNotEmpty()) topic = leaf
            }
            val key = interestKey(topic, subcategory)
            when {
                topic.isEmpty() -> noteSkip("A blank topic")
                !AiUpdatePolicy.isPlausibleTopic(topic) ->
                    noteSkip("\"${topic.take(40)}\": not a usable topic")
                UserImagePolicy.canonicalLabel(topic) in suppressed ||
                    UserImagePolicy.canonicalLabel(subcategory) in suppressed ->
                    noteSkip("\"${topic.take(40)}\": blacklisted")
                kept.any { matches(it, topic, subcategory) } ->
                    noteSkip("\"${topic.take(40)}\": you already have it")
                proposed.any { matches(it, topic, subcategory) } -> Unit
                else -> {
                    val category = normalizeCategory(item.category, topic)
                    val portion = item.portion.coerceIn(
                        MenuPolicy.MIN_PORTION,
                        MenuPolicy.MAX_PORTION,
                    )
                    val weight = if (item.weight.isFinite()) {
                        item.weight.coerceIn(0.0, 1.0)
                    } else {
                        0.5
                    }
                    val support = (oldSupport[key] ?: 0) + 1
                    proposed += StoredMenuItem(
                        id = "ai_" + StableHash.short("menu|$key", 12),
                        topic = topic,
                        weight = weight,
                        source = "AI",
                        eatCount = support,
                        lastEaten = 0,
                        category = category,
                        categorySource = if (category.isEmpty()) "" else MenuPolicy.CATEGORY_SOURCE_AI,
                        subcategory = subcategory,
                        support = support,
                        portion = portion,
                        locked = false,
                    )
                    noteChange(
                        "Added \"$topic\"" + when {
                            category.isEmpty() && subcategory.isEmpty() -> ""
                            category.isEmpty() -> " ($subcategory)"
                            subcategory.isEmpty() -> " ($category)"
                            else -> " ($category / $subcategory)"
                        },
                    )
                }
            }
        }

        if (proposed.isEmpty()) {
            return Result(
                previous = previous,
                profile = previous,
                changes = emptyList(),
                skipped = skipped.ifEmpty { listOf("The model proposed no usable topics") },
                keptUser = kept.count { it.source == "USER" },
                keptLocked = kept.count { it.locked },
            )
        }

        val capped = proposed.sortedByDescending { it.support }.take(MAX_ITEMS)
        val cappedKeys = capped.mapTo(HashSet()) { interestKey(it.topic, it.subcategory) }
        val removed = oldAi.filter {
            interestKey(it.topic, it.subcategory) !in cappedKeys
        }
        removed.take(MAX_CHANGE_LINES).forEach { noteChange("Removed \"${it.topic}\"") }

        val profile = MenuPolicy.sanitizeProfile(
            previous.copy(
                menuItems = kept + capped,
                totalEats = if (totalEats >= 0) totalEats else previous.totalEats,
                lastUpdated = nowMs.coerceAtLeast(0),
            ),
        )
        return Result(
            previous = previous,
            profile = profile,
            changes = changes,
            skipped = skipped,
            keptUser = kept.count { it.source == "USER" },
            keptLocked = kept.count { it.locked },
            added = capped.size,
            removed = removed.size,
        )
    }

    /** Identity of an interest: subcategory + leaf, case/punctuation-insensitive. */
    fun interestKey(topic: String, subcategory: String): String {
        val leaf = UserImagePolicy.canonicalLabel(topic)
        val theme = UserImagePolicy.canonicalLabel(subcategory)
        return if (theme.isEmpty()) leaf else "$theme|$leaf"
    }

    fun matches(item: StoredMenuItem, topic: String, subcategory: String): Boolean {
        if (!MenuTopicPolicy.sameInterest(item.topic, topic)) return false
        val left = UserImagePolicy.canonicalLabel(item.subcategory)
        val right = UserImagePolicy.canonicalLabel(subcategory)
        return left == right || left.isEmpty() || right.isEmpty()
    }

    fun normalizeCategory(raw: String, topic: String): String {
        val category = raw.replace(Regex("\\s+"), " ").trim()
            .take(MenuPolicy.MAX_CATEGORY_LENGTH)
        if (category.isEmpty()) return ""
        if (UserImagePolicy.canonicalLabel(category) ==
            UserImagePolicy.canonicalLabel(topic)
        ) {
            return ""
        }
        if (!AiUpdatePolicy.isPlausibleCategory(category)) return ""
        return category
    }

    private fun bound(raw: String): String {
        val text = raw.replace(Regex("\\s+"), " ").trim()
        if (text.length <= MAX_LINE_CHARS) return text
        var end = MAX_LINE_CHARS - 3
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
        return text.substring(0, end).trimEnd() + "..."
    }
}
