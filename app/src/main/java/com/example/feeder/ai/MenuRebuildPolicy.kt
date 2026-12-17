package com.example.feeder.ai

import com.example.feeder.menu.MenuPolicy
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile

/**
 * Phase 3.1c - turns a validated menu rebuild into the next menu.
 *
 * The model owns the AI menu; the user owns USER items and can lock any item.
 * A rebuild therefore:
 *  - keeps every USER item and every locked item exactly as it is;
 *  - replaces all unlocked AI items with the model's proposal;
 *  - never proposes a blacklisted (suppressed) topic;
 *  - refuses placeholder/duplicate topics and keeps the old menu when the
 *    proposal contains nothing usable (a bad answer can never empty the menu).
 *
 * Pure JVM: no Android, no model, no watchtime.
 */
object MenuRebuildPolicy {

    const val MAX_ITEMS: Int = 200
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
        /** True when the menu items (topic, category, weight...) actually differ. */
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
        val keptCanonical = kept.mapTo(HashSet()) {
            UserImagePolicy.canonicalLabel(it.topic)
        }
        val suppressed = blacklist.mapTo(HashSet()) {
            UserImagePolicy.canonicalLabel(it)
        }
        val oldAi = previous.menuItems.filter { it.source != "USER" && !it.locked }

        val changes = ArrayList<String>()
        val skipped = ArrayList<String>()
        val proposed = ArrayList<StoredMenuItem>()
        val seen = HashSet<String>()

        fun noteChange(line: String) {
            if (changes.size < MAX_CHANGE_LINES) changes += bound(line)
        }

        fun noteSkip(line: String) {
            if (skipped.size < MAX_CHANGE_LINES) skipped += bound(line)
        }

        for (item in output.items) {
            if (proposed.size >= MAX_ITEMS) break
            // 3.1g: the subject, not the video format.
            val topic = MenuTopicPolicy.canonicalize(item.topic)
            val canonical = UserImagePolicy.canonicalLabel(topic)
            when {
                topic.isEmpty() -> noteSkip("A blank topic")
                !AiUpdatePolicy.isPlausibleTopic(topic) ->
                    noteSkip("\"${topic.take(40)}\": not a usable topic")
                canonical in suppressed ||
                    suppressed.any { UserImagePolicy.canonicalLabel(it) == canonical } ->
                    noteSkip("\"${topic.take(40)}\": blacklisted")
                kept.any { MenuTopicPolicy.sameInterest(it.topic, topic) } ->
                    noteSkip("\"${topic.take(40)}\": you already have it")
                proposed.any { MenuTopicPolicy.sameInterest(it.topic, topic) } -> Unit
                !seen.add(canonical) -> Unit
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
                    proposed += StoredMenuItem(
                        id = "ai_" + StableHash.short("menu|$canonical", 12),
                        topic = topic,
                        weight = weight,
                        source = "AI",
                        eatCount = 0,
                        lastEaten = 0,
                        category = category,
                        categorySource = if (category.isEmpty()) "" else MenuPolicy.CATEGORY_SOURCE_AI,
                        portion = portion,
                        locked = false,
                    )
                    noteChange(
                        "Added \"$topic\"" +
                            if (category.isEmpty()) "" else " ($category)",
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

        val proposedCanonical = proposed.mapTo(HashSet()) {
            UserImagePolicy.canonicalLabel(it.topic)
        }
        val removed = oldAi.filter {
            UserImagePolicy.canonicalLabel(it.topic) !in proposedCanonical
        }
        removed.take(MAX_CHANGE_LINES).forEach { noteChange("Removed \"${it.topic}\"") }

        val profile = MenuPolicy.sanitizeProfile(
            previous.copy(
                menuItems = kept + proposed,
                totalEats = if (totalEats >= 0) totalEats else previous.totalEats,
                lastUpdated = nowMs.coerceAtLeast(0),
            ),
        )
        // Sanitize can fold duplicates; report what actually survived.
        val survived = profile.menuItems.count { it.source != "USER" && !it.locked }
        return Result(
            previous = previous,
            profile = profile,
            changes = changes,
            skipped = skipped,
            keptUser = kept.count { it.source == "USER" },
            keptLocked = kept.count { it.locked },
            added = survived,
            removed = removed.size,
        )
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
