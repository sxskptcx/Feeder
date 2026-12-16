package com.example.feeder.ai

import com.example.feeder.menu.MenuPolicy
import com.example.feeder.storage.StoredUserProfile
import kotlinx.serialization.Serializable

/**
 * Phase 3.1b - recent AI menu changes plus their Undo snapshots.
 *
 * The model now edits the menu automatically, so the Menu needs a visible
 * history and a way back. Each entry keeps the complete previous menu (like
 * the profile revision ring), which makes Undo exact instead of a replay of a
 * diff. Only the newest entry can be undone, so a later manual edit is never
 * silently reverted by undoing an older change.
 */
@Serializable
data class StoredAiMenuChanges(
    val format: String = AiMenuChangesPolicy.FORMAT,
    val version: Int = AiMenuChangesPolicy.VERSION,
    val items: List<AiMenuChange> = emptyList(),
)

@Serializable
data class AiMenuChange(
    val id: String = "",
    val at: Long = 0,
    /** "manual" or "automatic". */
    val trigger: String = "",
    val promptId: String = "",
    /** Human-readable lines describing what changed. */
    val summary: List<String> = emptyList(),
    /** Operations the apply policy refused, with the reason. */
    val skipped: List<String> = emptyList(),
    /** Exact menu before the change, for Undo. */
    val previous: StoredUserProfile = StoredUserProfile(),
)

/** Pure ring-buffer and formatting rules for the AI menu change log. */
object AiMenuChangesPolicy {

    const val FORMAT: String = "feeder-ai-menu-changes"
    const val VERSION: Int = 1
    const val MAX_ENTRIES: Int = 10
    const val MAX_LINES: Int = 20
    const val MAX_LINE_CHARS: Int = 160

    /** Adds [change] newest-first, deduplicated by id and capped. */
    fun append(
        items: List<AiMenuChange>,
        change: AiMenuChange,
        maxEntries: Int = MAX_ENTRIES,
    ): List<AiMenuChange> {
        val clean = sanitize(change) ?: return items.take(maxEntries.coerceAtLeast(0))
        return (listOf(clean) + items.filterNot { it.id == clean.id })
            .sortedWith(
                compareByDescending<AiMenuChange> { it.at }.thenByDescending { it.id },
            )
            .take(maxEntries.coerceAtLeast(0))
    }

    /** The newest entry, or null when the log is empty. */
    fun newest(items: List<AiMenuChange>): AiMenuChange? =
        items.maxWithOrNull(compareBy<AiMenuChange> { it.at }.thenBy { it.id })

    fun remove(items: List<AiMenuChange>, id: String): List<AiMenuChange> =
        items.filterNot { it.id == id }

    /** Review lines for a planned menu change (the same text the dialog shows). */
    fun summarize(plan: MenuProposalPolicy.MenuPlan): List<String> =
        plan.changes
            .map { change ->
                val detail = change.detail.trim()
                bound(
                    change.title + if (detail.isEmpty()) "" else " - $detail",
                )
            }
            .take(MAX_LINES)

    fun summarizeSkipped(plan: MenuProposalPolicy.MenuPlan): List<String> =
        plan.skipped
            .map { skip ->
                bound(skip.title + if (skip.detail.isBlank()) "" else ": ${skip.detail}")
            }
            .take(MAX_LINES)

    fun sanitize(change: AiMenuChange): AiMenuChange? {
        val id = clean(change.id, 80)
        if (id.isEmpty()) return null
        return AiMenuChange(
            id = id,
            at = change.at.coerceAtLeast(0),
            trigger = clean(change.trigger, 20).lowercase(),
            promptId = clean(change.promptId, 80),
            summary = change.summary.map { bound(it) }.filter { it.isNotEmpty() }.take(MAX_LINES),
            skipped = change.skipped.map { bound(it) }.filter { it.isNotEmpty() }.take(MAX_LINES),
            previous = MenuPolicy.sanitizeProfile(change.previous),
        )
    }

    fun sanitizeAll(items: List<AiMenuChange>): List<AiMenuChange> {
        val seen = HashSet<String>()
        return items.mapNotNull { sanitize(it) }
            .sortedWith(compareByDescending<AiMenuChange> { it.at }.thenByDescending { it.id })
            .filter { seen.add(it.id) }
            .take(MAX_ENTRIES)
    }

    private fun clean(raw: String, maxChars: Int): String = raw
        .filter { it.code >= 0x20 && it.code != 0x7F }
        .trim()
        .take(maxChars)

    private fun bound(raw: String): String {
        val text = raw.replace(Regex("\\s+"), " ").trim()
        if (text.length <= MAX_LINE_CHARS) return text
        var end = MAX_LINE_CHARS - 3
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
        return text.substring(0, end).trimEnd() + "..."
    }
}
