package com.example.feeder.ai

/**
 * Phase 3.1b - applies a validated model profile update to the user image.
 *
 * The model only proposes; this policy owns every rule:
 *  - stale proposals (the image changed while the model was thinking) are
 *    rejected as a unit;
 *  - user vetoes always win: a hidden/removed topic is never re-added, and a
 *    merge into it is skipped;
 *  - merges fold evidence instead of dropping it, and signatures/children are
 *    re-pointed so the image stays consistent;
 *  - model-created facets carry a bounded [UserFacet.modelWeight] that decays
 *    and can never outrank real eat evidence;
 *  - the result goes through [UserImagePolicy.sanitize], the same caps and
 *    hierarchy rules as every other write.
 *
 * Pure JVM: no Android, no model, no watchtime.
 */
object ProfileUpdatePolicy {

    const val MAX_CHANGE_LINES: Int = 20
    const val MAX_LINE_CHARS: Int = 160

    /** Lowest model confidence worth turning into a facet. */
    const val MIN_FACET_CONFIDENCE: Double = 0.1

    data class ApplyResult(
        val image: UserImage,
        val changes: List<String> = emptyList(),
        val skipped: List<String> = emptyList(),
        val stale: Boolean = false,
    ) {
        val changed: Boolean get() = changes.isNotEmpty()
    }

    fun apply(
        image: UserImage,
        update: ProfileUpdateOutput,
        nowMs: Long = System.currentTimeMillis(),
    ): ApplyResult {
        val now = nowMs.coerceAtLeast(0)
        val base = UserImagePolicy.sanitize(image)
        if (update.baseGeneration != base.generation) {
            return ApplyResult(
                image = base,
                skipped = listOf("The profile changed while the model was thinking"),
                stale = true,
            )
        }

        val changes = ArrayList<String>()
        val skipped = ArrayList<String>()
        var facets = base.facets.toMutableList()
        val remapped = HashMap<String, String>()
        val suppressed = base.suppressed.filter { it.until == 0L || it.until > now }

        fun noteChange(line: String) {
            if (changes.size < MAX_CHANGE_LINES) changes += bound(line)
        }

        fun noteSkip(line: String) {
            if (skipped.size < MAX_CHANGE_LINES) skipped += bound(line)
        }

        // ------------------------------------------------------------------
        // New / refined facets
        // ------------------------------------------------------------------
        for (suggestion in update.facets) {
            val label = cleanLabel(suggestion.label)
            if (label.isEmpty()) {
                noteSkip("Skipped a blank topic")
                continue
            }
            val confidence = if (suggestion.confidence.isFinite()) {
                suggestion.confidence.coerceIn(0.0, 1.0)
            } else {
                0.0
            }
            if (confidence < MIN_FACET_CONFIDENCE) {
                noteSkip("\"$label\": the model was not confident enough")
                continue
            }
            if (isSuppressed(suppressed, facets, label)) {
                noteSkip("\"$label\" is hidden, so it was not re-added")
                continue
            }
            val existing = findFacet(facets, label)
            val kind = suggestion.kind.takeIf { it in FacetKind.all } ?: FacetKind.TOPIC
            if (existing >= 0) {
                val facet = facets[existing]
                val aliases = (facet.aliases + label + suggestion.aliases)
                    .filterNot {
                        UserImagePolicy.canonicalLabel(it) ==
                            UserImagePolicy.canonicalLabel(facet.label)
                    }
                    .distinctBy { UserImagePolicy.canonicalLabel(it) }
                    .take(UserImagePolicy.MAX_ALIASES)
                val parent = resolveParent(suggestion.parentLabel, facets, facet.id)
                    .ifBlank { facet.parent }
                val modelWeight = maxOf(
                    facet.modelWeight,
                    confidence * UserImagePolicy.MAX_MODEL_WEIGHT,
                )
                if (aliases != facet.aliases || parent != facet.parent ||
                    modelWeight > facet.modelWeight
                ) {
                    facets[existing] = facet.copy(
                        aliases = aliases,
                        parent = parent,
                        modelWeight = modelWeight,
                    )
                    noteChange("Refined \"${facet.label}\"")
                }
            } else {
                val id = uniqueId(
                    UserImagePolicy.facetId(kind, label),
                    label,
                    facets,
                )
                facets += UserFacet(
                    id = id,
                    kind = kind,
                    label = label,
                    parent = resolveParent(suggestion.parentLabel, facets, id),
                    modelWeight = confidence * UserImagePolicy.MAX_MODEL_WEIGHT,
                    lastSeen = now,
                    state = FacetState.ACTIVE,
                    exemplars = listOf("model"),
                )
                noteChange("Added \"$label\"")
            }
        }

        // ------------------------------------------------------------------
        // Merges (after additions so a merge can target a just-added facet)
        // ------------------------------------------------------------------
        for (merge in update.merges) {
            val fromLabel = cleanLabel(merge.from)
            val intoLabel = cleanLabel(merge.into)
            if (fromLabel.isEmpty() || intoLabel.isEmpty()) {
                noteSkip("Skipped a merge with a blank name")
                continue
            }
            if (UserImagePolicy.canonicalLabel(fromLabel) ==
                UserImagePolicy.canonicalLabel(intoLabel)
            ) {
                noteSkip("Skipped a merge of \"$fromLabel\" into itself")
                continue
            }
            if (isSuppressed(suppressed, facets, fromLabel) ||
                isSuppressed(suppressed, facets, intoLabel)
            ) {
                noteSkip("Skipped a merge touching a hidden topic")
                continue
            }
            val fromIndex = findFacet(facets, fromLabel)
            if (fromIndex < 0) {
                noteSkip("Merge \"$fromLabel\": not in the profile")
                continue
            }
            val intoIndex = findFacet(facets, intoLabel)
            if (intoIndex == fromIndex) {
                noteSkip("Merge \"$fromLabel\": already that topic")
                continue
            }
            val from = facets[fromIndex]
            if (intoIndex < 0) {
                // Nothing to merge into: rename in place, keep all evidence.
                facets[fromIndex] = from.copy(
                    label = intoLabel,
                    aliases = (from.aliases + from.label)
                        .filterNot {
                            UserImagePolicy.canonicalLabel(it) ==
                                UserImagePolicy.canonicalLabel(intoLabel)
                        }
                        .distinctBy { UserImagePolicy.canonicalLabel(it) }
                        .take(UserImagePolicy.MAX_ALIASES),
                )
                noteChange("Renamed \"${from.label}\" -> \"$intoLabel\"")
            } else {
                val into = facets[intoIndex]
                val merged = into.copy(
                    eats = (into.eats.toLong() + from.eats)
                        .coerceAtMost(UserImagePolicy.MAX_EATS.toLong())
                        .toInt(),
                    lastSeen = maxOf(into.lastSeen, from.lastSeen),
                    modelWeight = maxOf(into.modelWeight, from.modelWeight),
                    aliases = (into.aliases + from.label + from.aliases)
                        .filterNot {
                            UserImagePolicy.canonicalLabel(it) ==
                                UserImagePolicy.canonicalLabel(into.label)
                        }
                        .distinctBy { UserImagePolicy.canonicalLabel(it) }
                        .take(UserImagePolicy.MAX_ALIASES),
                    exemplars = (into.exemplars + from.exemplars)
                        .distinct()
                        .take(UserImagePolicy.MAX_EXEMPLARS),
                    parent = into.parent.ifBlank { from.parent },
                )
                facets = facets
                    .filterNot { it.id == from.id }
                    .map { if (it.id == into.id) merged else it }
                    .toMutableList()
                remapped[from.id] = into.id
                noteChange("Merged \"${from.label}\" into \"${into.label}\"")
            }
        }

        // Re-point signatures and children at the surviving facet so a merge
        // keeps the co-occurrence evidence instead of dropping it.
        fun resolve(id: String): String {
            var cursor = id
            val seen = HashSet<String>()
            while (seen.add(cursor)) {
                cursor = remapped[cursor] ?: return cursor
            }
            return cursor
        }
        if (remapped.isNotEmpty()) {
            facets = facets.map { facet ->
                if (facet.parent.isNotEmpty()) facet.copy(parent = resolve(facet.parent)) else facet
            }.toMutableList()
        }
        val knownIds = facets.mapTo(HashSet()) { it.id }
        val signatures = base.signatures.map { signature ->
            signature.copy(facets = signature.facets.map { resolve(it) }.distinct().sorted())
        }.filter { it.facets.size >= 2 && it.facets.all { id -> id in knownIds } }

        val summary = update.summary.trim().take(UserImagePolicy.MAX_SUMMARY_CHARS)
        val summaryChanged = summary.isNotEmpty() && summary != base.summary

        if (changes.isEmpty() && !summaryChanged) {
            return ApplyResult(base, changes, skipped)
        }
        if (summaryChanged) changes += "Updated the profile summary"

        val updated = base.copy(
            facets = facets,
            signatures = signatures,
            summary = if (summary.isNotEmpty()) summary else base.summary,
            summarySource = if (summary.isNotEmpty()) {
                UserImage.SUMMARY_MODEL
            } else {
                base.summarySource
            },
            generation = base.generation + 1,
            updatedAt = now,
        )
        return ApplyResult(
            image = UserImagePolicy.sanitize(updated),
            changes = changes.take(MAX_CHANGE_LINES),
            skipped = skipped.take(MAX_CHANGE_LINES),
        )
    }

    // ------------------------------------------------------------------
    // Helpers (also used by the tests)
    // ------------------------------------------------------------------

    fun findFacet(facets: List<UserFacet>, raw: String): Int {
        val canonical = UserImagePolicy.canonicalLabel(raw)
        if (canonical.isEmpty()) return -1
        return facets.indexOfFirst { facet ->
            UserImagePolicy.canonicalLabel(facet.label) == canonical ||
                facet.aliases.any { UserImagePolicy.canonicalLabel(it) == canonical }
        }
    }

    fun isSuppressed(
        suppressed: List<SuppressedFacet>,
        facets: List<UserFacet>,
        raw: String,
    ): Boolean {
        val canonical = UserImagePolicy.canonicalLabel(raw)
        if (canonical.isEmpty()) return false
        val index = findFacet(facets, raw)
        val facetId = if (index >= 0) facets[index].id else ""
        return suppressed.any {
            (it.facetId.isNotEmpty() && it.facetId == facetId) ||
                UserImagePolicy.canonicalLabel(it.label) == canonical
        }
    }

    private fun resolveParent(
        rawParent: String,
        facets: List<UserFacet>,
        selfId: String,
    ): String {
        val parent = cleanLabel(rawParent)
        if (parent.isEmpty()) return ""
        val index = findFacet(facets, parent)
        if (index < 0) return ""
        val id = facets[index].id
        return if (id == selfId) "" else id
    }

    private fun uniqueId(proposed: String, label: String, facets: List<UserFacet>): String {
        var id = proposed
        var suffix = 2
        while (facets.any {
                it.id == id &&
                    UserImagePolicy.canonicalLabel(it.label) !=
                    UserImagePolicy.canonicalLabel(label)
            }
        ) {
            id = "$proposed-$suffix"
            suffix++
            if (suffix > 100) break
        }
        return id
    }

    fun cleanLabel(raw: String): String = raw
        .filter { it.code >= 0x20 && it.code != 0x7F }
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(UserImagePolicy.MAX_LABEL_CHARS)

    private fun bound(raw: String): String {
        val text = raw.replace(Regex("\\s+"), " ").trim()
        if (text.length <= MAX_LINE_CHARS) return text
        var end = MAX_LINE_CHARS - 3
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
        return text.substring(0, end).trimEnd() + "..."
    }
}
