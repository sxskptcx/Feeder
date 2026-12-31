package com.example.feeder.menu

import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredUserProfile
import kotlinx.serialization.Serializable

/** Structured deterministic operations a [CookProposal] can apply to a menu. */
@Serializable
enum class CookOpType {
    ADD,
    UPDATE,
    REINFORCE_SUPPORT,
    MERGE,
    REMOVE_STALE,
}

/**
 * One deterministic menu edit. Field meanings by [type]:
 *  - ADD: [itemId] is the deterministic new id; [topic]/[category]/[subcategory]/
 *    [aliases]/[weight] describe the new automatic row.
 *  - UPDATE: [itemId] identifies an unlocked row; non-blank fields replace its
 *    metadata and [supportDelta] reinforces support.
 *  - REINFORCE_SUPPORT: [itemId] identifies an unlocked row; increments support
 *    and merges aliases without renaming it.
 *  - MERGE: [itemId] is the surviving unlocked row; [mergeIds] lists every
 *    duplicate unlocked row to fold in with [MenuRebuildPolicy.mergeItems].
 *  - REMOVE_STALE: [itemId] identifies a non-protected stale row to remove.
 *    Protected/user-owned rows are never targets of any mutating op.
 */
@Serializable
data class CookMenuOp(
    val type: CookOpType,
    val itemId: String = "",
    val topic: String = "",
    val category: String = "",
    val subcategory: String = "",
    val aliases: List<String> = emptyList(),
    val weight: Double = 0.0,
    val supportDelta: Int = 0,
    val mergeIds: List<String> = emptyList(),
    val sourceEatIds: List<String> = emptyList(),
    val reason: String = "",
    val protectedRow: Boolean = false,
    /** Why this op is suggested (kept topic) or surfaced for review (held-back reason). */
    val groundingReason: String = "",
) {
    val kind: CookOpType get() = type
    val newTopic: String get() = topic

    /** True when a single distinct video produced this suggestion (not corroborated). */
    val fromSingleEat: Boolean
        get() = sourceEatIds.distinct().size <= 1 &&
            ThemeGroundingPolicy.isHeldReason(groundingReason)
}

/** Diagnostics from deterministic clustering + AutoCook delta/readiness. */
@Serializable
data class AutoCookDiagnostics(
    val elapsedMs: Long = 0,
    val graphAvailable: Boolean = false,
    val deltaEatCount: Int = 0,
    val skippedAlreadyProcessed: Int = 0,
    val filteredBlacklistEats: Int = 0,
    val filteredBlacklistTopics: Int = 0,
    val mergedDuplicates: Int = 0,
    val collapsedAliases: Int = 0,
    val tutorialEatsTagged: Int = 0,
    /** Phase 6.5 corroboration gating counters (per cluster). */
    val keptMultiEat: Int = 0,
    val keptMultiFieldCorroborated: Int = 0,
    val keptSpecificMultiwordTitle: Int = 0,
    val skippedSingleEatResidual: Int = 0,
    val skippedUncorroboratedSingleToken: Int = 0,
    val skippedDescriptionOnly: Int = 0,
    val skippedTagOnly: Int = 0,
    val skippedGenericPhrase: Int = 0,
    /** Held-back single-eat clusters surfaced for manual review (Bug 2). */
    val heldReviewOpCount: Int = 0,
    /** Exact per-cluster grounding reason (topic -> why-kept/why-skipped). */
    val groundingReasons: Map<String, String> = emptyMap(),
) {
    val skippedGroundingTotal: Int
        get() = skippedSingleEatResidual + skippedUncorroboratedSingleToken +
            skippedDescriptionOnly + skippedTagOnly + skippedGenericPhrase
}

/**
 * One finished deterministic cook, held until the user applies or reviews it.
 * Nothing in the menu changes and the committed cursor does not move while it
 * is pending. [baseMenuHash] + [baseMenu] make apply conflict-safe; [ops] are
 * structured typed edits; [proposedCursor] covers every inspected delta eat
 * (including duplicates, tutorials and blacklisted eats) but per-eat pending
 * state ([inspectedEatEvents]/[processedEatKeys]) decides what actually burns.
 */
@Serializable
data class CookProposal(
    val id: String,
    val trigger: String = "manual",
    val createdAtMs: Long = 0,
    val ops: List<CookMenuOp> = emptyList(),
    val summary: List<String> = emptyList(),
    val skipped: List<String> = emptyList(),
    val diagnostics: AutoCookDiagnostics = AutoCookDiagnostics(),
    val baseMenuHash: String = "",
    val baseMenu: StoredUserProfile = StoredUserProfile(),
    val proposedCursor: CookCursor? = null,
    val protectedItemIds: List<String> = emptyList(),
    /** The exact delta eats this proposal inspected (per-eat pending state, Bug 1). */
    val inspectedEatEvents: List<StoredEatEvent> = emptyList(),
    /** Eat keys already processed by earlier applies/acknowledgements. */
    val processedEatKeys: List<String> = emptyList(),
    /** Eat keys filtered as genuine junk (blacklist noise) — burned on Apply. */
    val junkEatKeys: List<String> = emptyList(),
) {
    val menuBefore: StoredUserProfile get() = baseMenu
    val cursor: CookCursor? get() = proposedCursor
    val finishedAt: Long get() = createdAtMs
    val startedAt: Long get() = createdAtMs
    val eats: Int get() = diagnostics.deltaEatCount
    val hasChanges: Boolean get() = ops.isNotEmpty()
    val millis: Long get() = diagnostics.elapsedMs

    /** Eats this proposal still leaves pending (unchecked/unproposed, never burned). */
    val pendingEatCount: Int
        get() {
            val processed = processedEatKeys.toSet()
            return inspectedEatEvents.count { event ->
                CookTriggerPolicy.eventKey(event) !in processed
            }
        }

    /** How many eats the dialog should surface as silently filtered junk. */
    val filteredJunkEatCount: Int
        get() = (diagnostics.filteredBlacklistEats + junkEatKeys.size).coerceAtLeast(0)
}

/**
 * What the user chose in review. Null acceptedTopics accepts every op except
 * REMOVE_STALE, which is always applied (stale rows are pure leftovers).
 */
data class CookReview(
    val acceptedTopics: Set<String>? = null,
    val categoryOverrides: Map<String, String> = emptyMap(),
)

/** Pure review/formatting rules for deterministic proposals. */
object CookReviewPolicy {

    /** All topics of the proposal, e.g. to initialize review checkboxes. */
    fun allTopics(proposal: CookProposal): Set<String> =
        proposal.ops
            .filter { it.type != CookOpType.REMOVE_STALE && it.topic.isNotBlank() }
            .mapTo(LinkedHashSet()) { LabelPolicy.canonicalLabel(it.topic) }

    /** Ops surviving review filtering and category overrides. */
    fun reviewedOps(
        proposal: CookProposal,
        review: CookReview = CookReview(),
    ): List<CookMenuOp> {
        val accepted = review.acceptedTopics
        return proposal.ops.mapNotNull { op ->
            if (accepted != null) {
                if (op.type == CookOpType.REMOVE_STALE || op.topic.isBlank()) {
                    return@mapNotNull null
                }
                val key = LabelPolicy.canonicalLabel(op.topic)
                if (key !in accepted) return@mapNotNull null
            }
            if (op.type == CookOpType.REMOVE_STALE) return@mapNotNull op
            val override = review.categoryOverrides[LabelPolicy.canonicalLabel(op.topic)]
            if (override == null) op else op.copy(category = override)
        }
    }

    /** Human-readable one-line summary of what a proposal will change. */
    fun summaryText(proposal: CookProposal): String =
        if (proposal.summary.isEmpty()) "No menu changes" else proposal.summary.joinToString(" · ")

    fun menuChanged(proposal: CookProposal): Boolean = proposal.ops.any {
        it.type != CookOpType.REMOVE_STALE || it.itemId.isNotBlank()
    }

    fun hasApplicableChanges(proposal: CookProposal): Boolean =
        proposal.ops.isNotEmpty() || proposal.proposedCursor != null
}

/** Typed apply outcome status. */
enum class CookApplyStatus {
    APPLIED,
    NO_OP,
    ALREADY_APPLIED,
    STALE,
    INVALID,
}

/** Typed result of applying a reviewed proposal. */
data class CookApplyResult(
    val status: CookApplyStatus = CookApplyStatus.NO_OP,
    val applied: Boolean = false,
    val menu: StoredUserProfile? = null,
    val change: MenuChange? = null,
    val message: String = "",
    val opsApplied: Int = 0,
    val added: Int = 0,
    val updated: Int = 0,
    val merged: Int = 0,
    val removed: Int = 0,
    val skipped: List<String> = emptyList(),
    /** Eats intentionally left pending by this apply (unchecked/unproposed). */
    val pendingEats: Int = 0,
)

/** Typed result of undoing the newest applied menu change. */
data class CookUndoResult(
    val undone: Boolean = false,
    val menu: StoredUserProfile? = null,
    val cursor: CookCursor? = null,
    val changeId: String = "",
    val message: String = "",
)

/**
 * One undoable menu change entry. [previous] is the exact pre-apply menu for
 * [MenuRebuildPolicy.undo]; [previousCursor] rolls the committed cursor back.
 */
@Serializable
data class MenuChange(
    val id: String = "",
    val at: Long = 0,
    val trigger: String = "",
    val summary: List<String> = emptyList(),
    val skipped: List<String> = emptyList(),
    val previous: StoredUserProfile = StoredUserProfile(),
    val previousCursor: CookCursor? = null,
    val appliedCursor: CookCursor? = null,
    val proposalId: String = "",
    val resultingMenuHash: String = "",
    /** Item ids whose presence/content changed in this apply token. */
    val mutatedItemIds: List<String> = emptyList(),
    /** Item ids present immediately after apply (for detecting later deletions). */
    val appliedItemIds: List<String> = emptyList(),
    /** Eat keys marked processed by this apply (undo removes them again, Bug 1). */
    val processedEatKeysAdded: List<String> = emptyList(),
    val undone: Boolean = false,
    val undoneAt: Long = 0,
)

/** Persisted undo/change log (newest-first, bounded ring buffer). */
@Serializable
data class MenuChangeLog(
    val format: String = MenuChangeLogPolicy.FORMAT,
    val version: Int = MenuChangeLogPolicy.VERSION,
    val items: List<MenuChange> = emptyList(),
)

/** Pure ring-buffer, sanitize and undo-marking rules for [MenuChangeLog]. */
object MenuChangeLogPolicy {
    const val FORMAT: String = "feeder-menu-change-log"
    const val VERSION: Int = 1
    const val MAX_ENTRIES: Int = 10
    const val MAX_LINES: Int = 30
    const val MAX_LINE_CHARS: Int = 160

    /** Adds [change] newest-first, deduplicated by id and capped. */
    fun append(
        log: MenuChangeLog,
        change: MenuChange,
        maxEntries: Int = MAX_ENTRIES,
    ): MenuChangeLog {
        val clean = sanitize(change)
            ?: return log.copy(items = log.items.take(maxEntries.coerceAtLeast(0)))
        val items = (listOf(clean) + log.items.filterNot { it.id == clean.id })
            .sortedWith(compareByDescending<MenuChange> { it.at }.thenByDescending { it.id })
            .take(maxEntries.coerceAtLeast(0))
        return log.copy(format = FORMAT, version = VERSION, items = items)
    }

    /** The newest entry overall, or null when the log is empty. */
    fun newest(log: MenuChangeLog): MenuChange? =
        log.items.maxWithOrNull(compareBy<MenuChange> { it.at }.thenBy { it.id })

    /** Only the newest entry can be undone, and only once. */
    fun newestUndoable(log: MenuChangeLog): MenuChange? =
        newest(log)?.takeIf { !it.undone }

    fun remove(log: MenuChangeLog, id: String): MenuChangeLog =
        log.copy(items = log.items.filterNot { it.id == id })

    fun markUndone(
        log: MenuChangeLog,
        id: String,
        atMs: Long,
    ): MenuChangeLog = log.copy(
        items = log.items.map { item ->
            if (item.id == id) item.copy(undone = true, undoneAt = atMs.coerceAtLeast(0L)) else item
        },
    )

    fun sanitize(change: MenuChange): MenuChange? {
        val id = clean(change.id, 80)
        if (id.isEmpty()) return null
        return change.copy(
            id = id,
            at = change.at.coerceAtLeast(0),
            trigger = clean(change.trigger, 20).lowercase(),
            summary = change.summary.map(::bound).filter { it.isNotEmpty() }.take(MAX_LINES),
            skipped = change.skipped.map(::bound).filter { it.isNotEmpty() }.take(MAX_LINES),
            proposalId = clean(change.proposalId, 80),
            resultingMenuHash = clean(change.resultingMenuHash, 128),
            previousCursor = normalizeCursor(change.previousCursor),
            appliedCursor = normalizeCursor(change.appliedCursor),
            undoneAt = change.undoneAt.coerceAtLeast(0),
        )
    }

    fun sanitizeAll(log: MenuChangeLog): MenuChangeLog {
        val seen = HashSet<String>()
        val items = log.items.mapNotNull(::sanitize)
            .sortedWith(compareByDescending<MenuChange> { it.at }.thenByDescending { it.id })
            .filter { seen.add(it.id) }
            .take(MAX_ENTRIES)
        return log.copy(format = FORMAT, version = VERSION, items = items)
    }

    private fun normalizeCursor(cursor: CookCursor?): CookCursor? =
        cursor?.let {
            CookCursor(
                timestamp = it.timestamp.coerceAtLeast(0),
                pageUrl = clean(it.pageUrl, 512),
                seenKeys = it.seenKeys.map { key -> key.trim() }.filter { it.isNotEmpty() },
            )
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
