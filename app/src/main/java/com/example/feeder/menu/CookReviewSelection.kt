package com.example.feeder.menu

/**
 * Pure per-eat processed-state rules for Auto-organize (Bug 1).
 *
 * The legacy blanket cursor burned EVERY inspected eat on Apply — including
 * eats whose suggested topics were unchecked or never proposed. These rules
 * replace the blanket burn with a persisted per-eat ledger: only eats
 * consumed by applied (checked) ops — plus eats shown as filtered junk —
 * are marked processed; everything else stays pending and reappears on the
 * next Auto-organize run until the user explicitly applies or marks it
 * reviewed.
 */
object CookProcessedEatsPolicy {

    /** Bound for the persisted processed-eat key list. */
    const val MAX_PROCESSED_KEYS: Int = 4_000

    fun sanitize(keys: Iterable<String>): List<String> =
        keys.map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_PROCESSED_KEYS)

    /**
     * Eat keys burned by one Apply: every eat cited by an applied op
     * (checked in review; REMOVE_STALE cites no eats) plus the eats the
     * proposal classified as filtered junk (blacklist/noise) — the user saw
     * the "X filtered" count and confirmed. Unchecked/unproposed eats are
     * never included, so they stay pending.
     */
    fun burnedKeysForApply(
        proposal: CookProposal,
        reviewedOps: List<CookMenuOp>,
    ): Set<String> {
        if (proposal.inspectedEatEvents.isEmpty()) return emptySet()
        val eventsByVideoId = HashMap<String, List<com.example.feeder.storage.StoredEatEvent>>()
        for (event in proposal.inspectedEatEvents) {
            if (event.videoId.isEmpty()) continue
            eventsByVideoId.merge(event.videoId, listOf(event)) { a, b -> a + b }
        }
        val burned = LinkedHashSet<String>()
        for (op in reviewedOps) {
            if (op.type == CookOpType.REMOVE_STALE) continue
            for (videoId in op.sourceEatIds) {
                for (event in eventsByVideoId[videoId].orEmpty()) {
                    burned += CookTriggerPolicy.eventKey(event)
                }
            }
        }
        for (key in proposal.junkEatKeys) {
            burned += key
        }
        return burned
    }

    /** True when every inspected eat is burned by this apply (legacy-safe). */
    fun coversAllInspected(burned: Set<String>, proposal: CookProposal): Boolean {
        if (proposal.inspectedEatEvents.isEmpty()) return true
        val inspected = proposal.inspectedEatEvents
            .map(CookTriggerPolicy::eventKey)
            .toSet()
        return burned.containsAll(inspected)
    }

    /** Keys newly added to the persisted ledger by this apply. */
    fun addedKeys(existing: Set<String>, burned: Collection<String>): List<String> =
        sanitize(existing + burned).filter { it !in existing }

    /** Ledger contents after an undo removes this change's keys. */
    fun keysAfterUndo(existing: Collection<String>, change: MenuChange): List<String> {
        val removed = change.processedEatKeysAdded.toSet()
        return sanitize(existing.filter { it !in removed })
    }
}
