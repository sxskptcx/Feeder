package com.example.feeder.menu

import com.example.feeder.storage.StoredEatEvent

/**
 * Deterministic trigger rules for the AI-free AutoCook pipeline.
 *
 * Automatic cooks run after enough unprocessed eats and respect a cooldown
 * between runs. Manual/explicit runs bypass the delta threshold and cooldown,
 * while running/pending/idempotency guards always stay active.
 */
object CookTriggerPolicy {

    /** New eats needed before an automatic cook runs. */
    const val MIN_NEW_EATS: Int = 10

    /** Wait a little after an eat burst so one cook covers several eats. */
    const val DEBOUNCE_MS: Long = 15_000L

    /** Never cook twice within this window automatically. */
    const val COOLDOWN_MS: Long = 5L * 60L * 1000L

    /** How long an automatic result waits for Review/Cancel before applying. */
    const val AUTO_APPLY_DELAY_MS: Long = 20_000L

    data class Input(
        val newEats: Int = 0,
        val running: Boolean = false,
        val foreground: Boolean = true,
        /** Explicit/manual run: bypasses the new-eat threshold and cooldown. */
        val manual: Boolean = false,
        val lastCookAt: Long = 0,
        val nowMs: Long = 0,
        /** A finished proposal/checkpoint is already waiting for the user. */
        val pendingProposal: Boolean = false,
        /** Id of the proposal this run would produce (safe double-run guard). */
        val proposalId: String = "",
        /** Most recently applied proposal id, if any. */
        val lastAppliedProposalId: String = "",
    )

    sealed interface Decision {
        data object Ready : Decision
        data class Blocked(val reason: String) : Decision
    }

    /** Stable eat identity used by the `timestamp|pageUrl` cursor. */
    fun eventKey(event: StoredEatEvent): String =
        CookCursor(event.timestamp, event.pageUrl).encode()

    fun cursorFor(event: StoredEatEvent): CookCursor =
        CookCursor(event.timestamp, event.pageUrl)

    /**
     * Watermark for a batch: the newest timestamp, its max pageUrl, and the
     * keys of ALL eats at that timestamp so same-second ties are remembered.
     */
    fun latestCursor(events: List<StoredEatEvent>): CookCursor? {
        if (events.isEmpty()) return null
        val maxTimestamp = events.maxOf { it.timestamp }
        val atMax = events.filter { it.timestamp == maxTimestamp }
        val last = atMax.maxByOrNull { it.pageUrl } ?: return null
        val seen = atMax.map { cursorFor(it).encode() }.distinct().sorted()
        return CookCursor(maxTimestamp, last.pageUrl, seen)
    }

    /**
     * Proposed cursor covering ALL inspected delta eats (including collapsed
     * duplicates, tutorials and blacklisted eats). [seenKeys] records every
     * inspected eat key, and when the previous cursor shares the same max
     * timestamp its already-seen keys are preserved so nothing is re-cooked.
     */
    fun proposedCursor(
        inspected: List<StoredEatEvent>,
        previous: CookCursor?,
    ): CookCursor? {
        if (inspected.isEmpty()) return previous
        val maxTimestamp = inspected.maxOf { it.timestamp }
        val maxPageUrl = inspected
            .filter { it.timestamp == maxTimestamp }
            .maxOf { it.pageUrl }
        val seen = LinkedHashSet<String>()
        if (previous != null && previous.timestamp == maxTimestamp) {
            previous.seenKeys.forEach { key -> key.trim().takeIf { it.isNotEmpty() }?.let(seen::add) }
            seen += CookCursor(maxTimestamp, previous.pageUrl).encode()
        }
        for (event in inspected) {
            seen += eventKey(event)
        }
        return CookCursor(
            timestamp = maxTimestamp.coerceAtLeast(0L),
            pageUrl = maxPageUrl,
            seenKeys = seen.sorted(),
        )
    }

    /**
     * Eats strictly newer than the stored cursor. Handles both the legacy
     * `timestamp|pageUrl` cursor and the newer seen-keys cursor so
     * same-timestamp eats are never dropped or repeated. A shrunken log
     * (reset/restore) or a fresh install returns everything.
     */
    fun newEats(events: List<StoredEatEvent>, cursor: CookCursor?): List<StoredEatEvent> {
        if (events.isEmpty() || cursor == null) return events
        val maxTimestamp = events.maxOfOrNull { it.timestamp } ?: return emptyList()
        if (cursor.timestamp > maxTimestamp) return events
        if (cursor.seenKeys.isNotEmpty()) {
            val seen = cursor.seenKeys.mapNotNull { key ->
                val trimmed = key.trim()
                if (trimmed.isEmpty()) null else trimmed
            }.toSet()
            return events.filter { event ->
                when {
                    event.timestamp > cursor.timestamp -> true
                    event.timestamp < cursor.timestamp -> false
                    else -> eventKey(event) !in seen
                }
            }
        }
        val match = events.indexOfFirst {
            it.timestamp == cursor.timestamp && it.pageUrl == cursor.pageUrl
        }
        if (match >= 0) return events.drop(match + 1)
        return events.filter { event ->
            event.timestamp > cursor.timestamp ||
                (event.timestamp == cursor.timestamp && event.pageUrl > cursor.pageUrl)
        }
    }

    fun decide(input: Input): Decision {
        if (input.running) return Decision.Blocked("A cook is already running")
        if (input.pendingProposal) {
            return Decision.Blocked("A cook result is waiting for review")
        }
        if (input.proposalId.isNotBlank() &&
            input.lastAppliedProposalId.isNotBlank() &&
            input.proposalId == input.lastAppliedProposalId
        ) {
            return Decision.Blocked("This proposal was already applied")
        }
        if (!input.foreground) return Decision.Blocked("The app is not open")
        if (input.manual) return Decision.Ready
        if (input.newEats < MIN_NEW_EATS) {
            return Decision.Blocked("${MIN_NEW_EATS - input.newEats} more new eats needed")
        }
        if (input.lastCookAt > 0 && input.nowMs - input.lastCookAt < COOLDOWN_MS) {
            return Decision.Blocked("Cooling down between cooks")
        }
        return Decision.Ready
    }
}
