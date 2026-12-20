package com.example.feeder.discovery

/**
 * Pure decision for when a discovery fill may commit its staged candidates.
 *
 * Normal fills commit complete or balanced-partial sets. A Refeed with an
 * existing usable pool waits for a complete generation so a partial refill can
 * never replace what the user is watching; when the pool is empty (e.g. right
 * after Reset data), a balanced partial is committed so the feed becomes usable
 * while background retries top up the remaining deficits.
 */
object RefeedCommitPolicy {

    fun shouldCommit(
        refeed: Boolean,
        oldUnplayed: Int,
        fillComplete: Boolean,
        balancedPartial: Boolean,
    ): Boolean = if (refeed) {
        fillComplete || (oldUnplayed <= 0 && balancedPartial)
    } else {
        fillComplete || balancedPartial
    }
}
