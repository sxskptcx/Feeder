package com.example.feeder.ai

import kotlinx.serialization.Serializable

/**
 * Bounded undo log for AI-made image/menu changes (2.9b).
 *
 * Each entry keeps the COMPLETE previous image, so undo is exact and does not
 * depend on replaying a diff. The ring is capped by [RevisionLogPolicy] and
 * lives in its own document (ai_revisions.json).
 */
@Serializable
data class StoredProfileRevisions(
    val format: String = RevisionLogPolicy.FORMAT,
    val version: Int = RevisionLogPolicy.VERSION,
    val items: List<ProfileRevision> = emptyList(),
)

@Serializable
data class ProfileRevision(
    val id: String = "",
    val at: Long = 0,
    val reason: String = "",
    val facetCount: Int = 0,
    val previous: UserImage = UserImage(),
)

/** Pure ring-buffer rules for the revision log. */
object RevisionLogPolicy {

    const val FORMAT: String = "feeder-ai-revisions"
    const val VERSION: Int = 1
    const val MAX_ENTRIES: Int = 10

    private const val MAX_ID_CHARS = 80
    private const val MAX_REASON_CHARS = 120

    /** Adds [revision], newest first, deduplicated by id and capped. */
    fun append(
        items: List<ProfileRevision>,
        revision: ProfileRevision,
        maxEntries: Int = MAX_ENTRIES,
    ): List<ProfileRevision> {
        val clean = sanitize(revision) ?: return items.take(maxEntries.coerceAtLeast(0))
        return (listOf(clean) + items.filterNot { it.id == clean.id })
            .sortedWith(
                compareByDescending<ProfileRevision> { it.at }.thenByDescending { it.id },
            )
            .take(maxEntries.coerceAtLeast(0))
    }

    /** The newest entry and the remaining log, or null when empty. */
    fun undo(items: List<ProfileRevision>): Pair<ProfileRevision, List<ProfileRevision>>? {
        val newest = items.maxWithOrNull(
            compareBy<ProfileRevision> { it.at }.thenBy { it.id },
        ) ?: return null
        return newest to items.filterNot { it.id == newest.id }
    }

    fun sanitize(revision: ProfileRevision): ProfileRevision? {
        val id = revision.id
            .filter { it.code >= 0x20 && it.code != 0x7F }
            .trim()
            .take(MAX_ID_CHARS)
        if (id.isEmpty()) return null
        return ProfileRevision(
            id = id,
            at = revision.at.coerceAtLeast(0),
            reason = revision.reason
                .filter { it.code >= 0x20 && it.code != 0x7F }
                .trim()
                .take(MAX_REASON_CHARS),
            facetCount = revision.facetCount.coerceAtLeast(0),
            previous = UserImagePolicy.sanitize(revision.previous),
        )
    }
}
