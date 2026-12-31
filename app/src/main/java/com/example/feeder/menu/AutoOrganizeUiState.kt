package com.example.feeder.menu

import com.example.feeder.storage.MenuItemKind
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredMenuItem

/**
 * Honest, deterministic copy for the Menu Auto-organize UX. Zero model/AI
 * claims: the only "AI" words allowed are the explicit "No AI" disclaimer and
 * the separate feed filter labels (which do not live here).
 */
object AutoOrganizeLabels {
    const val TITLE = "Auto-organize"
    const val ACTION_ORGANIZE = "Auto-organize"
    const val ACTION_REVIEW = "Review preview"
    const val ACTION_PREVIEW = "Preview"
    const val ACTION_APPLY = "Apply"
    const val ACTION_CANCEL = "Cancel"
    const val ACTION_UNDO = "Undo"
    const val ACTION_DISCARD = "Discard preview"
    const val ACTION_RESCAN = "Re-scan all eats"
    const val ACTION_SELECT_ALL = "Select all"
    const val ACTION_SELECT_NONE = "Select none"
    const val ACTION_MARK_REVIEWED = "Skip selected (mark reviewed)"
    const val GROUP_SUGGESTED = "Suggested topics"
    const val GROUP_FROM_ONE = "From 1 video"
    const val SOURCE_VIDEO_LABEL = "From video:"
    const val FILTERED_LINE = "filtered: blacklist/noise"
    const val RESCAN_NOTE =
        "Resets only organized flags — your menu and eat history are never touched"
    const val MODE_ON_DEVICE = "Deterministic · on-device"
    val AUTO_RUN_HINT =
        "Automatic runs wait for ${CookTriggerPolicy.MIN_NEW_EATS} new eats. " +
            "Manual Preview / Auto-organize shows suggestions immediately, including " +
            "\"From 1 video\" (unchecked by default)."
    const val MODE_NO_AI = "On-device · No AI"
    const val MODE_GRAPH = "Graph + keyword rules"
    const val MODE_FALLBACK = "YAKE! + TF-IDF fallback"
    const val FALLBACK_NOTICE =
        "Knowledge graph not ready — using YAKE! + TF-IDF fallback"
    const val LAST_NEVER = "Never"
    const val NOTHING_NEW = "Nothing new to organize"
    const val NO_CLEAR_THEMES = "No clear recurring themes yet"
    const val EMPTY_EATS = "Eat some videos first — nothing to organize yet"
    const val PENDING_WAITING = "Saved preview waiting for review"
    const val PROTECTED_NOTE =
        "Protected and user-owned rows are never renamed, merged, or removed."
    const val REVIEW_TITLE = "Review auto-organize"
    const val BADGE_USER = "USER"
    const val BADGE_PROTECTED = "PROTECTED"
    const val BADGE_AUTO = "AUTO-ORGANIZED"
    const val PROVENANCE_GRAPH = "Knowledge graph"
    const val PROVENANCE_KEYPHRASE = "Keyphrase"
    const val PROVENANCE_MERGED = "Merged"
    const val PROVENANCE_RULES = "Rules"
    const val PROVENANCE_BLACKLIST = "Blacklist filter"
}

/** Status shown above the Auto-organize actions. */
data class AutoOrganizeStatus(
    val unprocessedEats: Int = 0,
    val totalEats: Int = 0,
    val lastOrganizedAt: Long? = null,
    val graphReady: Boolean = false,
    val pendingProposal: CookProposal? = null,
    val undoableChange: MenuChange? = null,
    val recentChanges: List<MenuChange> = emptyList(),
) {
    val hasPending: Boolean get() = pendingProposal != null
    val canUndo: Boolean get() = undoableChange != null
}

/** Screens the Auto-organize entry point can be in. */
enum class AutoOrganizePhase {
    IDLE,
    LOADING,
    REVIEW,
    EMPTY,
    APPLIED,
}

/** Pure, testable UI state for the Auto-organize card + review dialog. */
data class AutoOrganizeUiState(
    val status: AutoOrganizeStatus = AutoOrganizeStatus(),
    val phase: AutoOrganizePhase = AutoOrganizePhase.IDLE,
    val proposal: CookProposal? = null,
    val message: String = "",
    val error: Boolean = false,
    val busy: Boolean = false,
    val lastApply: CookApplyResult? = null,
    val lastUndo: CookUndoResult? = null,
    /** Per-op checkbox selection in the review dialog (canonical topic keys). */
    val selection: Set<String> = emptySet(),
) {
    val showReview: Boolean get() = phase == AutoOrganizePhase.REVIEW && proposal != null
}

/**
 * Pure per-item review-selection rules (Bug 1 + Bug 2): default-checked strong
 * ops, unchecked held-back single-video ops, Select all/none, source video
 * titles under each suggestion, and the compact filtered-count line.
 */
object CookReviewSelectionPolicy {

    /** Stable selection key for one reviewable op row. */
    fun keyOf(op: CookMenuOp): String =
        LabelPolicy.canonicalLabel(op.topic) + "|" + op.itemId

    /** Default selection: strong/recurring ops checked; held-back single-eat ops unchecked. */
    fun initialSelection(proposal: CookProposal): Set<String> =
        proposal.ops
            .filter { it.type != CookOpType.REMOVE_STALE && it.topic.isNotBlank() }
            .filter { !ThemeGroundingPolicy.isHeldReason(it.groundingReason) }
            .map(::keyOf)
            .toSet()

    fun selectAll(proposal: CookProposal): Set<String> =
        proposal.ops
            .filter { it.type != CookOpType.REMOVE_STALE && it.topic.isNotBlank() }
            .map(::keyOf)
            .toSet()

    fun selectNone(): Set<String> = emptySet()

    fun toggle(selection: Set<String>, op: CookMenuOp): Set<String> {
        val key = keyOf(op)
        return if (key in selection) selection - key else selection + key
    }

    /** Ops actually applied by the current selection. */
    fun checkedOps(proposal: CookProposal, selection: Set<String>): List<CookMenuOp> =
        proposal.ops.filter { op ->
            op.type == CookOpType.REMOVE_STALE || keyOf(op) in selection
        }

    /** Strongly corroborated / recurring suggestions (checked by default). */
    fun suggestedOps(proposal: CookProposal): List<CookMenuOp> =
        proposal.ops.filter { op ->
            op.type != CookOpType.REMOVE_STALE &&
                !ThemeGroundingPolicy.isHeldReason(op.groundingReason)
        }

    /** Clean single-video suggestions the user can add with one tap (Bug 2). */
    fun fromOneVideoOps(proposal: CookProposal): List<CookMenuOp> =
        proposal.ops.filter { op ->
            op.type != CookOpType.REMOVE_STALE &&
                ThemeGroundingPolicy.isHeldReason(op.groundingReason)
        }

    /** Titles of the eaten videos that produced a suggestion. */
    fun sourceVideoTitles(op: CookMenuOp, proposal: CookProposal): List<String> =
        op.sourceEatIds.mapNotNull { videoId ->
            proposal.inspectedEatEvents
                .firstOrNull { it.videoId == videoId }
                ?.title
                ?.takeIf { it.isNotBlank() }
        }.distinct().take(3)

    /** Compact honest line for silently filtered junk, e.g. "3 filtered: blacklist/noise". */
    fun filteredLine(proposal: CookProposal): String? {
        val count = proposal.filteredJunkEatCount
        return if (count > 0) "$count ${AutoOrganizeLabels.FILTERED_LINE}" else null
    }

    /** The CookReview passed to applyProposal for the current selection. */
    fun reviewFor(proposal: CookProposal, selection: Set<String>): CookReview =
        CookReview(
            acceptedTopics = checkedOps(proposal, selection)
                .filter { it.type != CookOpType.REMOVE_STALE }
                .map { LabelPolicy.canonicalLabel(it.topic) }
                .toSet(),
        )
}

/** Honest row badge mapping for menu cards (no AI badges on menu rows). */
data class MenuRowBadge(
    val text: String,
    val isProtected: Boolean,
    val isAutoOrganized: Boolean,
)

object AutoOrganizeRowBadges {
    fun badgeFor(item: StoredMenuItem): MenuRowBadge {
        val isCreatorItem = item.kind != MenuItemKind.TOPIC && item.platform != null
        if (isCreatorItem) {
            val platform = item.platform
            val text = if (item.kind == MenuItemKind.SUBREDDIT) {
                "SUBREDDIT · ${platform.displayName}"
            } else {
                "CREATOR · ${platform.displayName}"
            }
            return MenuRowBadge(text, isProtected = true, isAutoOrganized = false)
        }
        val protected = MenuPolicy.isProtected(item)
        if (protected) {
            val text = if (item.locked) {
                AutoOrganizeLabels.BADGE_PROTECTED
            } else {
                AutoOrganizeLabels.BADGE_USER
            }
            return MenuRowBadge(text, isProtected = true, isAutoOrganized = false)
        }
        return MenuRowBadge(
            text = AutoOrganizeLabels.BADGE_AUTO,
            isProtected = false,
            isAutoOrganized = true,
        )
    }
}

object AutoOrganizeFormat {
    fun provenanceLabel(reason: String): String = when (reason.trim().lowercase()) {
        TopicClusterProvenance.GRAPH_ENTITY -> AutoOrganizeLabels.PROVENANCE_GRAPH
        TopicClusterProvenance.YAKE_TFIDF -> AutoOrganizeLabels.PROVENANCE_KEYPHRASE
        TopicClusterProvenance.MERGED -> AutoOrganizeLabels.PROVENANCE_MERGED
        else -> AutoOrganizeLabels.PROVENANCE_RULES
    }

    fun opLabel(type: CookOpType): String = when (type) {
        CookOpType.ADD -> "Add"
        CookOpType.UPDATE -> "Update"
        CookOpType.REINFORCE_SUPPORT -> "Reinforce"
        CookOpType.MERGE -> "Merge"
        CookOpType.REMOVE_STALE -> "Remove stale"
    }

    fun modeLabel(graphReady: Boolean): String = buildString {
        append(if (graphReady) AutoOrganizeLabels.MODE_GRAPH else AutoOrganizeLabels.MODE_FALLBACK)
        append(" · ")
        append(AutoOrganizeLabels.MODE_NO_AI)
    }

    fun fallbackNotice(graphReady: Boolean): String? =
        if (graphReady) null else AutoOrganizeLabels.FALLBACK_NOTICE

    fun opSummary(op: CookMenuOp): String {
        val topic = op.topic.trim()
        return when (op.type) {
            CookOpType.ADD -> "Add \"$topic\"${hierarchySuffix(op.category, op.subcategory)}"
            CookOpType.UPDATE -> "Update \"$topic\"${hierarchySuffix(op.category, op.subcategory)}"
            CookOpType.REINFORCE_SUPPORT ->
                "Reinforce \"$topic\" (+${op.supportDelta.coerceAtLeast(0)})"
            CookOpType.MERGE -> {
                val count = op.mergeIds.distinct().size.coerceAtLeast(1)
                if (topic.isBlank()) "Merge $count rows" else "Merge $count rows into \"$topic\""
            }
            CookOpType.REMOVE_STALE -> "Remove stale row"
        }
    }

    fun opProvenance(op: CookMenuOp): String = when (op.type) {
        CookOpType.REMOVE_STALE -> if (op.reason.isBlank()) {
            AutoOrganizeLabels.PROVENANCE_RULES
        } else {
            provenanceLabel(op.reason)
        }
        else -> provenanceLabel(op.reason)
    }

    fun diagnosticsLines(proposal: CookProposal): List<String> {
        val d = proposal.diagnostics
        return listOf(
            "${d.deltaEatCount} eat(s) inspected" +
                if (d.skippedAlreadyProcessed > 0) " · ${d.skippedAlreadyProcessed} already processed" else "",
            "Duplicates merged: ${d.mergedDuplicates}",
            "Blacklist filtered: ${d.filteredBlacklistEats} eat(s) · ${d.filteredBlacklistTopics} topic(s)",
            if (d.skippedGroundingTotal > 0) {
                "Held until corroborated: ${d.skippedGroundingTotal} " +
                    "(residual ${d.skippedSingleEatResidual} · description-only ${d.skippedDescriptionOnly} · " +
                    "tag-only ${d.skippedTagOnly} · single-token ${d.skippedUncorroboratedSingleToken} · " +
                    "generic ${d.skippedGenericPhrase})"
            } else {
                ""
            },
            "Elapsed: ${d.elapsedMs} ms",
            modeLabel(d.graphAvailable),
        ).filter { it.isNotBlank() }
    }

    fun protectedRowCount(proposal: CookProposal): Int =
        maxOf(
            proposal.protectedItemIds.size,
            proposal.baseMenu.menuItems.count(MenuPolicy::isProtected),
        )

    /** Translates trigger/service messages into honest menu-organization copy. */
    fun honestMessage(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return AutoOrganizeLabels.NOTHING_NEW
        val mapped = when {
            trimmed.startsWith("No new eats", ignoreCase = true) -> AutoOrganizeLabels.NOTHING_NEW
            trimmed.startsWith("Eat some videos first", ignoreCase = true) ->
                AutoOrganizeLabels.EMPTY_EATS
            trimmed.startsWith("No clear recurring themes", ignoreCase = true) ->
                AutoOrganizeLabels.NO_CLEAR_THEMES
            trimmed.startsWith("No menu changes proposed", ignoreCase = true) ->
                AutoOrganizeLabels.NOTHING_NEW
            trimmed.contains("already running", ignoreCase = true) ->
                "Auto-organize is already running"
            trimmed.contains("waiting for review", ignoreCase = true) ->
                "A preview is waiting for review"
            trimmed.contains("already applied", ignoreCase = true) ->
                "This preview was already applied"
            trimmed.contains("not open", ignoreCase = true) ->
                "Open Feeder to run auto-organize"
            trimmed.contains("Cooling down", ignoreCase = true) ->
                "Cooling down between auto-organize runs"
            trimmed.contains("more new eats needed", ignoreCase = true) ->
                trimmed.replace("more new eats needed", "more new eats before auto-organize")
            else -> trimmed
        }
        return if (containsStaleTerm(mapped)) {
            "Auto-organize is unavailable right now"
        } else {
            mapped
        }
    }

    private val STALE_TERMS = Regex(
        "(?i)\\b(cook|cooks|cooking|cooked|llm|model|models|prompt|prompts|embedding|embeddings|smart)\\b|\\bAI\\b",
    )

    fun containsStaleTerm(text: String): Boolean {
        // "No AI" is the single explicit honest disclaimer; ignore it here.
        val scrubbed = text.replace("No AI", "").replace("no AI", "")
        return STALE_TERMS.containsMatchIn(scrubbed)
    }

    private fun hierarchySuffix(category: String, subcategory: String): String = when {
        category.isBlank() && subcategory.isBlank() -> ""
        category.isBlank() -> " ($subcategory)"
        subcategory.isBlank() -> " ($category)"
        else -> " ($category / $subcategory)"
    }
}

/** Pure status + state-transition rules shared by Menu and Settings. */
object AutoOrganizeStateReducer {

    fun buildStatus(
        events: List<StoredEatEvent>,
        cursor: CookCursor?,
        log: MenuChangeLog,
        pendingProposal: CookProposal?,
        graphReady: Boolean,
    ): AutoOrganizeStatus {
        val delta = if (cursor == null) {
            events.size
        } else {
            CookTriggerPolicy.newEats(events, cursor).size
        }
        val newest = MenuChangeLogPolicy.newest(log)
        return AutoOrganizeStatus(
            unprocessedEats = delta.coerceAtLeast(0),
            totalEats = events.size,
            lastOrganizedAt = newest?.at?.takeIf { it > 0L },
            graphReady = graphReady,
            pendingProposal = pendingProposal,
            undoableChange = MenuChangeLogPolicy.newestUndoable(log),
            recentChanges = log.items
                .sortedWith(compareByDescending<MenuChange> { it.at }.thenByDescending { it.id })
                .take(3),
        )
    }

    fun withStatus(state: AutoOrganizeUiState, status: AutoOrganizeStatus): AutoOrganizeUiState =
        state.copy(status = status)

    fun onPendingLoaded(
        state: AutoOrganizeUiState,
        proposal: CookProposal?,
        graphReady: Boolean,
    ): AutoOrganizeUiState {
        val base = withStatus(
            state,
            state.status.copy(pendingProposal = proposal, graphReady = graphReady),
        )
        if (proposal == null) return base
        return base.copy(
            phase = AutoOrganizePhase.REVIEW,
            proposal = proposal,
            selection = CookReviewSelectionPolicy.initialSelection(proposal),
            message = if (proposal.ops.isEmpty()) {
                AutoOrganizeLabels.NO_CLEAR_THEMES
            } else {
                AutoOrganizeLabels.PENDING_WAITING
            },
            error = false,
        )
    }

    fun previewStarted(state: AutoOrganizeUiState): AutoOrganizeUiState = state.copy(
        phase = AutoOrganizePhase.LOADING,
        busy = true,
        proposal = null,
        message = "",
        error = false,
    )

    fun onPreviewOutcome(
        state: AutoOrganizeUiState,
        outcome: AutoCookOutcome,
    ): AutoOrganizeUiState {
        val proposal = outcome.proposal
        if (proposal != null) {
            val emptyOps = proposal.ops.isEmpty()
            val suggested = CookReviewSelectionPolicy.suggestedOps(proposal).size
            val fromOne = CookReviewSelectionPolicy.fromOneVideoOps(proposal).size
            return state.copy(
                phase = AutoOrganizePhase.REVIEW,
                busy = false,
                proposal = proposal,
                selection = CookReviewSelectionPolicy.initialSelection(proposal),
                message = when {
                    emptyOps -> AutoOrganizeLabels.NO_CLEAR_THEMES
                    fromOne > 0 && suggested == 0 ->
                        "Review $fromOne topic${if (fromOne == 1) "" else "s"} from 1 video"
                    else -> {
                        val n = proposal.ops.size
                        "Review $n proposed change${if (n == 1) "" else "s"}" +
                            if (fromOne > 0) " ($fromOne from 1 video)" else ""
                    }
                },
                error = false,
            )
        }
        val message = AutoOrganizeFormat.honestMessage(outcome.message)
        return state.copy(
            phase = AutoOrganizePhase.EMPTY,
            busy = false,
            proposal = null,
            message = message,
            error = false,
        )
    }

    fun onPreviewError(state: AutoOrganizeUiState, detail: String = ""): AutoOrganizeUiState =
        state.copy(
            phase = AutoOrganizePhase.EMPTY,
            busy = false,
            proposal = null,
            message = if (detail.isBlank()) {
                "Auto-organize could not finish — try again"
            } else {
                AutoOrganizeFormat.honestMessage(detail)
            },
            error = true,
        )

    fun onCancelReview(state: AutoOrganizeUiState): AutoOrganizeUiState = state.copy(
        phase = AutoOrganizePhase.IDLE,
        busy = false,
        proposal = null,
        selection = emptySet(),
        message = "",
        error = false,
    )

    /** Select-all / select-none / single toggle in the review dialog. */
    fun onSelectionChange(
        state: AutoOrganizeUiState,
        selection: Set<String>,
    ): AutoOrganizeUiState = state.copy(selection = selection)

    /** Re-scan finished: flags-only reset, eats are reviewable again. */
    fun onRescanDone(state: AutoOrganizeUiState, pendingEats: Int): AutoOrganizeUiState =
        state.copy(
            busy = false,
            message = if (pendingEats > 0) {
                "Re-scan ready · ${pendingEats} eat(s) to review"
            } else {
                "Re-scan ready · nothing new to review"
            },
            error = false,
        )

    fun applyStarted(state: AutoOrganizeUiState): AutoOrganizeUiState =
        state.copy(busy = true, error = false)

    fun onApplyResult(
        state: AutoOrganizeUiState,
        result: CookApplyResult,
    ): AutoOrganizeUiState = when (result.status) {
        CookApplyStatus.APPLIED -> state.copy(
            phase = AutoOrganizePhase.APPLIED,
            busy = false,
            proposal = null,
            message = AutoOrganizeFormat.honestMessage(
                result.message.ifBlank { "Menu organized" },
            ),
            error = false,
            lastApply = result,
        )
        CookApplyStatus.STALE -> state.copy(
            phase = AutoOrganizePhase.REVIEW,
            busy = false,
            message = "Menu changed since this preview — cancel and preview again",
            error = true,
            lastApply = result,
        )
        CookApplyStatus.INVALID -> state.copy(
            phase = AutoOrganizePhase.REVIEW,
            busy = false,
            message = AutoOrganizeFormat.honestMessage(
                result.message.ifBlank { "Preview could not be applied" },
            ),
            error = true,
            lastApply = result,
        )
        CookApplyStatus.ALREADY_APPLIED -> state.copy(
            phase = AutoOrganizePhase.EMPTY,
            busy = false,
            proposal = null,
            message = "This preview was already applied",
            error = false,
            lastApply = result,
        )
        CookApplyStatus.NO_OP -> state.copy(
            phase = AutoOrganizePhase.EMPTY,
            busy = false,
            proposal = null,
            message = AutoOrganizeLabels.NOTHING_NEW,
            error = false,
            lastApply = result,
        )
    }

    fun onApplyError(state: AutoOrganizeUiState): AutoOrganizeUiState =
        state.copy(
            phase = AutoOrganizePhase.REVIEW,
            busy = false,
            message = "Apply failed — try again or cancel",
            error = true,
        )

    fun undoStarted(state: AutoOrganizeUiState): AutoOrganizeUiState =
        state.copy(busy = true, error = false)

    fun onUndoResult(
        state: AutoOrganizeUiState,
        result: CookUndoResult,
        updatedLog: MenuChangeLog,
    ): AutoOrganizeUiState {
        val newest = MenuChangeLogPolicy.newest(updatedLog)
        val nextStatus = state.status.copy(
            undoableChange = MenuChangeLogPolicy.newestUndoable(updatedLog),
            recentChanges = updatedLog.items
                .sortedWith(compareByDescending<MenuChange> { it.at }.thenByDescending { it.id })
                .take(3),
            lastOrganizedAt = newest?.at?.takeIf { it > 0L } ?: state.status.lastOrganizedAt,
        )
        return if (result.undone) {
            state.copy(
                status = nextStatus,
                phase = AutoOrganizePhase.IDLE,
                busy = false,
                proposal = null,
                message = "Undid the last auto-organize change",
                error = false,
                lastUndo = result,
            )
        } else {
            state.copy(
                status = nextStatus,
                busy = false,
                message = "Nothing to undo",
                error = false,
                lastUndo = result,
            )
        }
    }

    fun onUndoError(state: AutoOrganizeUiState): AutoOrganizeUiState = state.copy(
        busy = false,
        message = "Undo failed — menu was left unchanged",
        error = true,
    )
}
