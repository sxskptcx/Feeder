package com.example.feeder.ai

/**
 * Pure rules behind the 2.9d taste-profile viewer (Settings -> Taste profile).
 *
 * The viewer is a transparent window into user_image.json: the user can read
 * every facet, rename it, hide it ("not interested") or delete it.
 *
 *  - hiding is a VETO the learner respects: [UserImagePolicy.applyEat] never
 *    re-adds a suppressed topic while the suppression lasts;
 *  - deleting only removes the current evidence, so a future matching eat can
 *    bring the topic back (use Hide to keep it away);
 *  - every applied edit records one bounded undo revision
 *    (ai_revisions.json), so nothing the user does here is irreversible.
 *
 * No Android, no model, no network, no watchtime.
 */
object ProfileViewerPolicy {

    const val REASON_HIDDEN: String = "user_hidden"
    const val REASON_NOT_INTERESTED: String = "not_interested"
    const val REASON_RENAMED: String = "user_renamed"
    const val REASON_DELETED: String = "user_deleted"
    const val REASON_RESTORED: String = "user_restored"

    const val MAX_QUERY_CHARS: Int = 60
    private const val MAX_REASON_CHARS: Int = 120
    private const val MAX_SHOWN_SIGNATURES: Int = 8
    private const val WHITESPACE = "\\s+"

    /** Outcome of one viewer edit: the new image, or why nothing changed. */
    sealed interface EditResult {
        data class Applied(val image: UserImage) : EditResult
        data class Rejected(val reason: String) : EditResult
    }

    // ------------------------------------------------------------------
    // Reading
    // ------------------------------------------------------------------

    /**
     * Facets prepared for display: active before dormant before merged,
     * strongest first inside each state, filtered by an optional free-text
     * [query] (label or alias, case-insensitive) and an optional [kind].
     */
    fun sortedFacets(
        image: UserImage,
        query: String = "",
        kind: String = "",
    ): List<UserFacet> {
        val needle = query.trim().lowercase().take(MAX_QUERY_CHARS)
        val kindFilter = kind.trim()
        return image.facets
            .asSequence()
            .filter { kindFilter.isEmpty() || it.kind == kindFilter }
            .filter { facet ->
                needle.isEmpty() ||
                    facet.label.lowercase().contains(needle) ||
                    facet.aliases.any { it.lowercase().contains(needle) }
            }
            .sortedWith(
                compareBy<UserFacet> { stateRank(it.state) }
                    .thenByDescending { if (it.weight.isFinite()) it.weight else 0.0 }
                    .thenBy { it.label.lowercase() }
                    .thenBy { it.id },
            )
            .toList()
    }

    /** Facet counts per kind, most frequent first (for the filter chips). */
    fun kindCounts(image: UserImage): List<Pair<String, Int>> =
        image.facets
            .groupingBy { it.kind }
            .eachCount()
            .toList()
            .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })

    /** Human-readable name of a facet kind. */
    fun kindLabel(kind: String): String = when (kind) {
        FacetKind.SUBJECT -> "Subject"
        FacetKind.FORM -> "Format"
        FacetKind.MODIFIER -> "Modifier"
        FacetKind.CREATOR -> "Creator"
        FacetKind.LANGUAGE -> "Language"
        FacetKind.LENGTH -> "Length"
        FacetKind.PLATFORM -> "Platform"
        FacetKind.DOMAIN -> "Domain"
        else -> "Topic"
    }

    /** "Rain World + speedrun" for a signature; unknown ids are dropped. */
    fun signatureLabel(image: UserImage, signature: InterestSignature): String {
        val byId = image.facets.associateBy { it.id }
        return signature.facets.mapNotNull { byId[it]?.label }.joinToString(" + ")
    }

    /** Strongest signatures that still have at least two visible facets. */
    fun topSignatures(
        image: UserImage,
        max: Int = MAX_SHOWN_SIGNATURES,
    ): List<Pair<String, InterestSignature>> {
        val byId = image.facets.associateBy { it.id }
        return image.signatures
            .sortedWith(
                compareByDescending<InterestSignature> {
                    if (it.weight.isFinite()) it.weight else 0.0
                }.thenBy { it.facets.joinToString("|") },
            )
            .mapNotNull { signature ->
                val labels = signature.facets.mapNotNull { byId[it]?.label }
                if (labels.size < 2) null else labels.joinToString(" + ") to signature
            }
            .take(max.coerceAtLeast(0))
    }

    // ------------------------------------------------------------------
    // Editing
    // ------------------------------------------------------------------

    /** Why [newLabel] cannot rename [facetId], or null when it can. */
    fun validateRename(image: UserImage, facetId: String, newLabel: String): String? {
        val id = facetId.trim()
        if (id.isEmpty()) return "Pick a topic first"
        if (image.facets.none { it.id == id }) return "That topic no longer exists"
        val label = normalizeLabel(newLabel)
        if (label.isEmpty()) return "Enter a name"
        if (label.length > UserImagePolicy.MAX_LABEL_CHARS) {
            return "Keep it under ${UserImagePolicy.MAX_LABEL_CHARS} characters"
        }
        val canonical = UserImagePolicy.canonicalLabel(label)
        val clash = image.facets.any { other ->
            other.id != id &&
                (
                    UserImagePolicy.canonicalLabel(other.label) == canonical ||
                        other.aliases.any { UserImagePolicy.canonicalLabel(it) == canonical }
                    )
        }
        if (clash) return "That name is already used"
        return null
    }

    /** Renames a facet; the old spelling becomes an alias for future matches. */
    fun renameFacet(
        image: UserImage,
        facetId: String,
        newLabel: String,
        nowMs: Long = 0,
    ): EditResult {
        val id = facetId.trim()
        validateRename(image, id, newLabel)?.let { return EditResult.Rejected(it) }
        val label = normalizeLabel(newLabel)
        val canonical = UserImagePolicy.canonicalLabel(label)
        val updated = image.copy(
            facets = image.facets.map { facet ->
                if (facet.id != id) {
                    facet
                } else {
                    facet.copy(
                        label = label,
                        aliases = (facet.aliases + facet.label)
                            .filterNot { UserImagePolicy.canonicalLabel(it) == canonical }
                            .distinctBy { UserImagePolicy.canonicalLabel(it) }
                            .take(UserImagePolicy.MAX_ALIASES),
                        userEdited = true,
                    )
                }
            },
        )
        return EditResult.Applied(finish(updated, nowMs))
    }

    /**
     * Removes a facet (and every signature that referenced it). Not a veto:
     * a future eat with the same evidence can learn it again. Use [hideFacet]
     * to keep it away.
     */
    fun deleteFacet(image: UserImage, facetId: String, nowMs: Long = 0): EditResult {
        val id = facetId.trim()
        if (id.isEmpty()) return EditResult.Rejected("Pick a topic first")
        if (image.facets.none { it.id == id }) {
            return EditResult.Rejected("That topic no longer exists")
        }
        val updated = image.copy(
            facets = image.facets.filterNot { it.id == id },
            signatures = image.signatures.filterNot { id in it.facets },
        )
        return EditResult.Applied(finish(updated, nowMs))
    }

    /**
     * Hides a facet: removes it now and vetoes it for [until] (0 = until the
     * user restores it). The veto survives incremental rebuilds.
     */
    fun hideFacet(
        image: UserImage,
        facetId: String,
        reason: String = REASON_HIDDEN,
        until: Long = 0,
        nowMs: Long = 0,
    ): EditResult {
        val id = facetId.trim()
        val target = image.facets.firstOrNull { it.id == id }
            ?: return EditResult.Rejected("That topic no longer exists")
        val alreadyHidden = image.suppressed.any {
            it.facetId == target.id ||
                UserImagePolicy.canonicalLabel(it.label) ==
                UserImagePolicy.canonicalLabel(target.label)
        }
        if (alreadyHidden) return EditResult.Rejected("Already hidden")
        return EditResult.Applied(
            finish(UserImagePolicy.suppress(image, target.label, reason, until), nowMs),
        )
    }

    /** Removes a veto so the topic can be learned again. */
    fun restoreSuppressed(
        image: UserImage,
        facetIdOrLabel: String,
        nowMs: Long = 0,
    ): EditResult {
        val target = facetIdOrLabel.trim()
        if (target.isEmpty()) return EditResult.Rejected("Pick a hidden topic first")
        val canonical = UserImagePolicy.canonicalLabel(target)
        val exists = image.suppressed.any {
            it.facetId == target || UserImagePolicy.canonicalLabel(it.label) == canonical
        }
        if (!exists) return EditResult.Rejected("That topic is not hidden")
        return EditResult.Applied(
            finish(UserImagePolicy.unsuppress(image, target), nowMs),
        )
    }

    /**
     * One undo snapshot for an edit. The id depends on the previous content,
     * so two edits in the same millisecond never collapse into one entry.
     */
    fun revision(previous: UserImage, reason: String, nowMs: Long): ProfileRevision {
        val at = nowMs.coerceAtLeast(0)
        val safeReason = reason
            .replace(Regex(WHITESPACE), " ")
            .trim()
            .take(MAX_REASON_CHARS)
        return ProfileRevision(
            id = "img_" + StableHash.short(
                "${previous.generation}|$at|$safeReason|${previous.hashCode()}",
                12,
            ),
            at = at,
            reason = safeReason,
            facetCount = previous.facets.size,
            previous = previous,
        )
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /**
     * Common tail of every applied edit: repairs the image, keeps the summary
     * consistent (a hidden topic must not linger in the prose) unless a model
     * wrote it, and advances the generation so stale model proposals are
     * rejected later.
     */
    private fun finish(image: UserImage, nowMs: Long): UserImage {
        val sanitized = UserImagePolicy.sanitize(image)
        val summary = if (sanitized.summarySource == UserImage.SUMMARY_MODEL) {
            sanitized.summary
        } else {
            UserImagePolicy.summarize(sanitized)
        }
        return sanitized.copy(
            summary = summary,
            summarySource = if (sanitized.summarySource == UserImage.SUMMARY_MODEL) {
                UserImage.SUMMARY_MODEL
            } else {
                UserImage.SUMMARY_HEURISTIC
            },
            generation = (sanitized.generation + 1).coerceAtLeast(0),
            updatedAt = maxOf(nowMs.coerceAtLeast(0), sanitized.updatedAt),
        )
    }

    private fun normalizeLabel(raw: String): String =
        raw.trim()
            .replace(Regex(WHITESPACE), " ")
            .removePrefix("#")
            .trim()

    private fun stateRank(state: String): Int = when (state) {
        FacetState.ACTIVE -> 0
        FacetState.DORMANT -> 1
        FacetState.MERGED -> 2
        else -> 3
    }
}
