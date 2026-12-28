package com.example.feeder.ai

import com.example.feeder.menu.LabelPolicy
import com.example.feeder.menu.MenuTopicPolicy
import com.example.feeder.util.StableHash
import com.example.feeder.menu.MenuPolicy
import com.example.feeder.storage.EmbeddingTable
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import kotlinx.serialization.Serializable

/**
 * Turns a validated menu model output into the next menu.
 *
 * Rules:
 *  - USER items and locked AI items are sacred: kept exactly as they are;
 *  - full rebuilds replace unlocked AI items with the proposal, while
 *    [planIncremental] merges new clusters into the existing menu and keeps
 *    untouched AI items;
 *  - same-interest items merge by whole-word containment or cosine >= 0.82
 *    when vectors are supplied, keeping the stronger label, preserving the
 *    other names as aliases and summing support;
 *  - topics are canonicalized (the subject, not the video format) and the
 *    category > subcategory > topic hierarchy is normalized;
 *  - generic subcategories (gameplay, compilation, programming, music, ...)
 *    are rejected in both first-pass and polished outputs;
 *  - blacklisted topics are never proposed;
 *  - overflow beyond 40 visible AI items is kept (the UI collapses it under
 *    "More"), never silently deleted;
 *  - nothing usable means the old menu is kept.
 *
 * Pure JVM: no Android, no model, no watchtime.
 */
object MenuRebuildPolicy {

    /** Visible AI items before the Menu collapses the rest under "More". */
    const val MAX_ITEMS: Int = MenuPolicy.MAX_VISIBLE_AI_ITEMS
    const val MAX_CHANGE_LINES: Int = 30
    const val MAX_LINE_CHARS: Int = 160
    /** Cosine threshold for treating two labels as the same interest. */
    const val MERGE_COSINE: Double = 0.82

    /**
     * Generic subcategory labels the model tends to emit instead of a real
     * entity (Minecraft, Kotlin, Big Bang Theory). Enforced in Kotlin, not
     * only in the polish prompt.
     */
    val GENERIC_SUBCATEGORIES: Set<String> = setOf(
        "gameplay",
        "compilation",
        "compilations",
        "programming",
        "music",
        "technology",
        "animal behavior",
        "animal behaviour",
        "clips",
        "clip",
        "highlights",
        "tutorial",
        "tutorials",
        "videos",
        "video",
        "content",
        "gaming",
        "games",
        "entertainment",
        "montage",
        "montages",
        "moments",
        "shorts",
        "reels",
        "stream",
        "streams",
        "live",
        "reaction",
        "reactions",
        "review",
        "reviews",
        "education",
        "science",
        "news",
        "sports",
        "comedy",
        "movies",
        "films",
        "tv",
        "tv shows",
        "series",
        "scenes",
        "scene",
        "bloopers",
        "analysis",
        "explained",
        "deep dive",
        "general",
        "misc",
        "miscellaneous",
        "other",
        "random",
        "trending",
        "viral",
        "fails",
        "funny",
        "funny moments",
        "best of",
        "top 10",
    )

    @Serializable
    data class Result(
        val previous: StoredUserProfile,
        val profile: StoredUserProfile,
        val changes: List<String> = emptyList(),
        val skipped: List<String> = emptyList(),
        val keptUser: Int = 0,
        val keptLocked: Int = 0,
        val added: Int = 0,
        val removed: Int = 0,
        val updated: Int = 0,
        val keptExisting: Int = 0,
    ) {
        val changed: Boolean get() = profile.menuItems != previous.menuItems
    }

    /** Outcome of Kotlin-first matching of new embedding clusters to the menu. */
    data class IncrementalMatchResult(
        val plan: Result,
        /** Existing unlocked AI menu item id -> support/eat delta. */
        val supportDeltas: Map<String, Int>,
        /** Clusters that did not match an existing item and may go to the LLM. */
        val unmatchedClusters: List<CookDigest.Cluster>,
        /** Labels of existing items touched by a matched cluster (including protected). */
        val matchedLabels: List<String>,
    )

    /**
     * Full rebuild: unlocked AI items are replaced by the proposal. Used for
     * manual cooks and reviewed full rebuilds.
     *
     * [vectors] maps canonical labels (or raw labels) to embedding vectors.
     * When both sides have a vector and cosine >= [MERGE_COSINE], rewording
     * without whole-word overlap still merges and carries support/aliases.
     */
    fun plan(
        current: StoredUserProfile,
        output: MenuRebuildOutput,
        blacklist: Collection<String>,
        nowMs: Long = System.currentTimeMillis(),
        totalEats: Int = -1,
        vectors: Map<String, FloatArray> = emptyMap(),
        maxNewAdditions: Int = Int.MAX_VALUE,
    ): Result {
        val previous = MenuPolicy.sanitizeProfile(current)
        val kept = previous.menuItems.filter { MenuPolicy.isProtected(it) }
        val oldAi = previous.menuItems.filterNot { MenuPolicy.isProtected(it) }
        val suppressed = suppressedSet(blacklist)

        val changes = ArrayList<String>()
        val skipped = ArrayList<String>()
        val proposed = ArrayList<StoredMenuItem>()
        val matchedOldIds = HashSet<String>()
        val notes = Notes(changes, skipped)
        var keptExistingCount = 0
        var updatedCount = 0
        var addedCount = 0

        for (item in output.items) {
            when (val prepared = prepare(item, kept, suppressed, vectors)) {
                is Prepared.Skip -> {
                    if (prepared.protectedCollision) keptExistingCount++
                    notes.skip(prepared.reason)
                }
                is Prepared.Ok -> {
                    val candidate = prepared.item
                    var merged = candidate
                    val carried = oldAi.filter {
                        it.id !in matchedOldIds && sameInterestItems(it, merged, vectors)
                    }
                    for (old in carried) {
                        if (matchedOldIds.add(old.id)) {
                            merged = mergeItems(merged, old)
                        }
                    }
                    val existingIndex = proposed.indexOfFirst {
                        sameInterestItems(it, merged, vectors)
                    }
                    if (existingIndex >= 0) {
                        proposed[existingIndex] = mergeItems(proposed[existingIndex], merged)
                    } else if (carried.isEmpty() && addedCount >= maxNewAdditions.coerceAtLeast(0)) {
                        notes.skip(
                            "\"${merged.topic.take(40)}\": not enough new eats for more " +
                                "additions (max $maxNewAdditions new per cook)",
                        )
                    } else {
                        proposed += merged
                        if (carried.isNotEmpty()) {
                            updatedCount++
                        } else {
                            addedCount++
                        }
                        notes.change(
                            (if (carried.isNotEmpty()) "Updated" else "Added") +
                                " \"${merged.topic}\"" + suffix(merged),
                        )
                    }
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
                keptExisting = keptExistingCount,
            )
        }

        // Non-destructive (manual) apply: untouched unlocked AI items are kept
        // rather than wiped when the model's new proposal varies in wording.
        // Never cap/delete overflow: keep every item, ranked by support.
        val untouchedOldAi = oldAi.filter { it.id !in matchedOldIds }
        val (dedupedAi, dedupeCount) = dedupeUnlockedAi(
            proposed + untouchedOldAi,
            vectors,
            notes,
        )
        val ordered = dedupedAi
            .map { it.copy(eatCount = maxOf(it.eatCount, it.support)) }
            .sortedWith(
                compareByDescending<StoredMenuItem> { it.support }
                    .thenBy { it.topic.lowercase() }
                    .thenBy { it.subcategory.lowercase() },
            )
        val removedOld = emptyList<StoredMenuItem>()

        val profile = MenuPolicy.sanitizeProfile(
            previous.copy(
                menuItems = kept + ordered,
                totalEats = if (totalEats >= 0) totalEats else previous.totalEats,
                lastUpdated = nowMs.coerceAtLeast(0),
            ),
        )
        return Result(
            previous = previous,
            profile = profile,
            changes = changes,
            skipped = skipped,
            keptUser = kept.count { it.source == "USER" },
            keptLocked = kept.count { it.locked },
            added = addedCount,
            removed = removedOld.size,
            updated = updatedCount + dedupeCount,
            keptExisting = keptExistingCount,
        )
    }

    /**
     * Incremental merge: new clusters are matched against the existing
     * unlocked AI menu first. Matching items grow support and aliases without
     * being replaced; unmatched clusters are added; untouched AI items remain.
     * USER and locked items are never touched. Manual cooks do not use this.
     */
    fun planIncremental(
        current: StoredUserProfile,
        output: MenuRebuildOutput,
        blacklist: Collection<String>,
        nowMs: Long = System.currentTimeMillis(),
        totalEats: Int = -1,
        vectors: Map<String, FloatArray> = emptyMap(),
        maxNewAdditions: Int = Int.MAX_VALUE,
    ): Result {
        val previous = MenuPolicy.sanitizeProfile(current)
        val kept = previous.menuItems.filter { MenuPolicy.isProtected(it) }
        val oldAi = previous.menuItems.filterNot { MenuPolicy.isProtected(it) }
        val suppressed = suppressedSet(blacklist)

        val changes = ArrayList<String>()
        val skipped = ArrayList<String>()
        val mergedAi = oldAi.toMutableList()
        val notes = Notes(changes, skipped)
        var addedCount = 0
        var updatedCount = 0
        var keptExistingCount = 0

        for (item in output.items) {
            when (val prepared = prepare(item, kept, suppressed, vectors)) {
                is Prepared.Skip -> {
                    if (prepared.protectedCollision) keptExistingCount++
                    notes.skip(prepared.reason)
                }
                is Prepared.Ok -> {
                    val candidate = prepared.item
                    val matches = mergedAi.indices.filter {
                        sameInterestItems(mergedAi[it], candidate, vectors)
                    }
                    if (matches.isEmpty()) {
                        if (addedCount >= maxNewAdditions.coerceAtLeast(0)) {
                            notes.skip(
                                "\"${candidate.topic.take(40)}\": not enough new eats for more " +
                                    "additions (max $maxNewAdditions new per cook)",
                            )
                            continue
                        }
                        mergedAi += candidate
                        addedCount++
                        notes.change("Added \"${candidate.topic}\"${suffix(candidate)}")
                    } else {
                        var merged = candidate
                        for (index in matches) {
                            merged = mergeItems(merged, mergedAi[index])
                        }
                        for (index in matches.sortedDescending()) {
                            mergedAi.removeAt(index)
                        }
                        mergedAi.add(matches.first(), merged)
                        updatedCount++
                        notes.change("Updated \"${merged.topic}\"")
                    }
                }
            }
        }

        if (addedCount == 0 && changes.isEmpty() && skipped.isEmpty()) {
            return Result(
                previous = previous,
                profile = previous,
                skipped = listOf("The model proposed no usable topics"),
                keptUser = kept.count { it.source == "USER" },
                keptLocked = kept.count { it.locked },
                keptExisting = keptExistingCount,
            )
        }

        val ordered = dedupeUnlockedAi(mergedAi, vectors, notes).let { (deduped, dedupeCount) ->
            val sorted = deduped
                .map { it.copy(eatCount = maxOf(it.eatCount, it.support)) }
                .sortedWith(
                    compareByDescending<StoredMenuItem> { it.support }
                        .thenBy { it.topic.lowercase() }
                        .thenBy { it.subcategory.lowercase() },
                )
            sorted to dedupeCount
        }
        val profile = MenuPolicy.sanitizeProfile(
            previous.copy(
                menuItems = kept + ordered.first,
                totalEats = if (totalEats >= 0) totalEats else previous.totalEats,
                lastUpdated = nowMs.coerceAtLeast(0),
            ),
        )
        return Result(
            previous = previous,
            profile = profile,
            changes = changes,
            skipped = skipped,
            keptUser = kept.count { it.source == "USER" },
            keptLocked = kept.count { it.locked },
            added = addedCount,
            removed = 0,
            updated = updatedCount + ordered.second,
            keptExisting = keptExistingCount,
        )
    }

    /**
     * Kotlin-first incremental routing: match each new eat cluster to an
     * existing menu item by whole-word containment or topic cosine first.
     *
     * Unlocked AI matches get a support/eat delta without any LLM call and are
     * removed from the list sent to the model. Protected USER/locked matches
     * are retained untouched (so they are never duplicated) and also removed
     * from the model call. Only unmatched clusters remain for menu_rebuild.
     */
    fun matchClusters(
        current: StoredUserProfile,
        clusters: List<CookDigest.Cluster>,
        itemVectors: Map<String, FloatArray> = emptyMap(),
        nowMs: Long = System.currentTimeMillis(),
        totalEats: Int = -1,
    ): IncrementalMatchResult {
        val previous = MenuPolicy.sanitizeProfile(current)
        val deltas = LinkedHashMap<String, Int>()
        val unmatched = ArrayList<CookDigest.Cluster>()
        val matchedLabels = ArrayList<String>()
        for (cluster in clusters) {
            val item = bestClusterMatch(previous.menuItems, cluster, itemVectors)
            if (item == null) {
                unmatched += cluster
            } else {
                matchedLabels += item.topic
                if (!MenuPolicy.isProtected(item) && cluster.size > 0) {
                    deltas[item.id] = saturatingAdd(deltas[item.id] ?: 0, cluster.size)
                }
            }
        }
        val plan = planSupportUpdates(previous, deltas, nowMs, totalEats)
        return IncrementalMatchResult(
            plan = plan,
            supportDeltas = deltas,
            unmatchedClusters = unmatched,
            matchedLabels = matchedLabels,
        )
    }

    /** Increments support on existing unlocked AI items without an LLM call. */
    fun planSupportUpdates(
        current: StoredUserProfile,
        deltas: Map<String, Int>,
        nowMs: Long = System.currentTimeMillis(),
        totalEats: Int = -1,
    ): Result {
        val previous = MenuPolicy.sanitizeProfile(current)
        val changes = ArrayList<String>()
        val notes = Notes(changes, ArrayList())
        val updatedItems = previous.menuItems.map { item ->
            val delta = deltas[item.id] ?: 0
            if (delta <= 0 || MenuPolicy.isProtected(item)) {
                item
            } else {
                notes.change("Updated \"${item.topic}\" (+$delta support)")
                item.copy(
                    support = saturatingAdd(item.support, delta),
                    eatCount = saturatingAdd(item.eatCount, delta),
                    lastEaten = maxOf(item.lastEaten, nowMs.coerceAtLeast(0)),
                )
            }
        }
        if (updatedItems == previous.menuItems) {
            return Result(
                previous = previous,
                profile = previous,
                keptUser = previous.menuItems.count { it.source == "USER" },
                keptLocked = previous.menuItems.count { it.locked },
            )
        }
        val profile = MenuPolicy.sanitizeProfile(
            previous.copy(
                menuItems = updatedItems,
                totalEats = if (totalEats >= 0) totalEats else previous.totalEats,
                lastUpdated = nowMs.coerceAtLeast(0),
            ),
        )
        return Result(
            previous = previous,
            profile = profile,
            changes = changes,
            keptUser = previous.menuItems.count { it.source == "USER" },
            keptLocked = previous.menuItems.count { it.locked },
        )
    }

    /**
     * Undo restores ONLY the menu items from [previous]. Dials, eat totals and
     * anything else the user edited after Apply are kept from [current] -
     * restoring the whole snapshot would silently revert them.
     */
    fun undo(
        current: StoredUserProfile,
        previous: StoredUserProfile,
        nowMs: Long = System.currentTimeMillis(),
    ): StoredUserProfile = MenuPolicy.sanitizeProfile(
        current.copy(
            menuItems = previous.menuItems,
            lastUpdated = nowMs.coerceAtLeast(0),
        ),
    )

    /** Adds Kotlin-matched support deltas to an existing rebuild result. */
    fun withSupportDeltas(
        base: Result,
        deltas: Map<String, Int>,
        nowMs: Long = System.currentTimeMillis(),
        totalEats: Int = -1,
    ): Result {
        if (deltas.isEmpty()) return base
        val updated = planSupportUpdates(base.profile, deltas, nowMs, totalEats)
        if (!updated.changed) return base
        return base.copy(
            profile = updated.profile,
            changes = (base.changes + updated.changes).take(MAX_CHANGE_LINES),
        )
    }

    /**
     * Conditional polish: a small, already-clean menu (<=3 items, valid
     * category + entity subcategory + leaf topic) skips the second LLM call.
     */
    fun needsPolish(output: MenuRebuildOutput): Boolean {
        if (output.items.size > 3) return true
        return output.items.any { item ->
            val topic = item.topic.trim()
            val subcategory = item.subcategory.trim()
            val category = item.category.trim()
            if (topic.isEmpty() || subcategory.isEmpty() || category.isEmpty()) {
                true
            } else if (isGenericSubcategory(subcategory)) {
                true
            } else if (!AiUpdatePolicy.isPlausibleTopic(topic)) {
                true
            } else {
                val normalized = normalizeHierarchy(category, subcategory, topic)
                normalized.topic != topic ||
                    normalized.category != category ||
                    normalized.subcategory != subcategory
            }
        }
    }

    /** True when a proposed subcategory is a generic content-type word. */
    fun isGenericSubcategory(raw: String): Boolean {
        val canonical = LabelPolicy.canonicalLabel(raw)
        return canonical.isNotEmpty() && canonical in GENERIC_SUBCATEGORIES
    }

    /** Identity of an interest: subcategory + leaf, case/punctuation-insensitive. */
    fun interestKey(topic: String, subcategory: String): String {
        val leaf = LabelPolicy.canonicalLabel(topic)
        val theme = LabelPolicy.canonicalLabel(subcategory)
        return if (theme.isEmpty()) leaf else "$theme|$leaf"
    }

    /** True when [item] is the same interest as a proposed topic/subcategory. */
    fun matches(
        item: StoredMenuItem,
        topic: String,
        subcategory: String,
        vectors: Map<String, FloatArray> = emptyMap(),
    ): Boolean {
        val topicCanonical = LabelPolicy.canonicalLabel(topic)
        val itemLabels = listOf(item.topic) + item.aliases
        if (topicCanonical.isNotEmpty() &&
            itemLabels.any { LabelPolicy.canonicalLabel(it) == topicCanonical }
        ) {
            return true
        }
        if (!subcategoriesCompatible(item.subcategory, subcategory)) return false
        if (itemLabels.any { MenuTopicPolicy.sameInterest(it, topic) }) return true
        val left = vectorFor(combinedLabels(item), vectors) ?: return false
        val right = vectorFor(listOf(topic) + subcategoryLabel(topic, subcategory), vectors)
            ?: return false
        return EmbeddingTable.cosine(left, right) >= MERGE_COSINE
    }

    /** True when two menu items denote the same interest (text or vector). */
    fun sameInterestItems(
        left: StoredMenuItem,
        right: StoredMenuItem,
        vectors: Map<String, FloatArray> = emptyMap(),
    ): Boolean {
        val leftLabels = listOf(left.topic) + left.aliases
        val rightLabels = listOf(right.topic) + right.aliases
        val topicCanonicalLeft = LabelPolicy.canonicalLabel(left.topic)
        val topicCanonicalRight = LabelPolicy.canonicalLabel(right.topic)
        val topicExact = topicCanonicalLeft == topicCanonicalRight ||
            (topicCanonicalLeft.isNotEmpty() &&
                MenuTopicPolicy.stemPhrase(topicCanonicalLeft) ==
                MenuTopicPolicy.stemPhrase(topicCanonicalRight))
        val subcatsRelated = subcategoriesCompatible(left.subcategory, right.subcategory) ||
            shareSubcategoryWord(left.subcategory, right.subcategory)
        if (topicExact && subcatsRelated) return true
        // Alias matching only needs compatible subcategories so unrelated
        // entities sharing a generic leaf keep their hierarchy.
        if (subcategoriesCompatible(left.subcategory, right.subcategory)) {
            if (leftLabels.any { a ->
                    rightLabels.any { b -> MenuTopicPolicy.sameInterest(a, b) }
                }
            ) {
                return true
            }
        }
        // Semantic vectors can merge reworded sub-hierarchies of the same
        // interest (e.g. "Forza Horizon pc portability" ~ "racing game
        // portability pc portability") when embeddings are supplied.
        val leftVector = vectorFor(combinedLabels(left), vectors) ?: return false
        val rightVector = vectorFor(combinedLabels(right), vectors) ?: return false
        return EmbeddingTable.cosine(leftVector, rightVector) >= MERGE_COSINE
    }

    private fun combinedLabels(item: StoredMenuItem): List<String> = buildList {
        add(item.topic)
        addAll(item.aliases)
        addAll(subcategoryLabel(item.topic, item.subcategory))
    }

    private fun subcategoryLabel(topic: String, subcategory: String): List<String> {
        val sub = subcategory.trim()
        if (sub.isEmpty()) return emptyList()
        return listOf("$sub ${topic.trim()}".trim(), sub)
    }

    private fun shareSubcategoryWord(left: String, right: String): Boolean {
        val leftWords = LabelPolicy.canonicalLabel(left)
            .split(' ').filter { it.length >= 3 }.toSet()
        val rightWords = LabelPolicy.canonicalLabel(right)
            .split(' ').filter { it.length >= 3 }.toSet()
        return leftWords.isNotEmpty() && rightWords.any { it in leftWords }
    }

    /**
     * Folds two same-interest items into one: keeps the stronger label (higher
     * support, then more specific/longer, then stable order), preserves the
     * weaker label and both alias lists, and sums support.
     */
    fun mergeItems(left: StoredMenuItem, right: StoredMenuItem): StoredMenuItem {
        val leftStronger = isStronger(left, right)
        val strong = if (leftStronger) left else right
        val weak = if (leftStronger) right else left
        val aliases = MenuPolicy.sanitizeAliases(
            buildList {
                addAll(strong.aliases)
                addAll(weak.aliases)
                add(weak.topic)
            },
            strong.topic,
        )
        val category = strong.category.ifBlank { weak.category }
        val categorySource = when {
            category.isBlank() -> ""
            strong.categorySource.isNotBlank() -> strong.categorySource
            weak.categorySource.isNotBlank() -> weak.categorySource
            else -> MenuPolicy.CATEGORY_SOURCE_AI
        }
        val source = if (left.source.equals("USER", ignoreCase = true) ||
            right.source.equals("USER", ignoreCase = true)
        ) {
            "USER"
        } else {
            "AI"
        }
        return strong.copy(
            source = source,
            aliases = aliases,
            weight = maxOf(strong.weight, weak.weight),
            eatCount = saturatingAdd(strong.eatCount, weak.eatCount),
            lastEaten = maxOf(strong.lastEaten, weak.lastEaten),
            category = category,
            categorySource = categorySource,
            subcategory = strong.subcategory.ifBlank { weak.subcategory },
            support = saturatingAdd(left.support, right.support),
            portion = maxOf(strong.portion, weak.portion),
            locked = strong.locked || weak.locked,
        )
    }

    fun normalizeCategory(raw: String, topic: String): String {
        val category = raw.replace(Regex("\\s+"), " ").trim()
            .take(MenuPolicy.MAX_CATEGORY_LENGTH)
        if (category.isEmpty()) return ""
        if (LabelPolicy.canonicalLabel(category) ==
            LabelPolicy.canonicalLabel(topic)
        ) {
            return ""
        }
        if (!AiUpdatePolicy.isPlausibleCategory(category)) return ""
        return category
    }

    // ------------------------------------------------------------------
    // Internal normalization / validation
    // ------------------------------------------------------------------

    private fun bestClusterMatch(
        items: List<StoredMenuItem>,
        cluster: CookDigest.Cluster,
        itemVectors: Map<String, FloatArray>,
    ): StoredMenuItem? {
        val clusterLabels = (cluster.titles + cluster.tags)
            .map { it.replace(Regex("\\s+"), " ").trim() }
            .filter { it.isNotEmpty() }
        if (clusterLabels.isEmpty()) return null
        val centroid = CookDigest.normalize(cluster.centroid)
        var best: StoredMenuItem? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for (item in items) {
            val itemLabels = listOf(item.topic) + item.aliases
            val textMatch = itemLabels.any { label ->
                clusterLabels.any { candidate -> MenuTopicPolicy.sameInterest(label, candidate) }
            }
            val cosine = itemVectors[item.id]?.let { vector ->
                if (centroid == null || vector.size != centroid.size) 0.0
                else EmbeddingTable.cosine(vector, centroid)
            } ?: 0.0
            if (!textMatch && cosine < MERGE_COSINE) continue
            val score = if (textMatch) maxOf(1.0, cosine) else cosine
            if (score > bestScore) {
                bestScore = score
                best = item
            }
        }
        return best
    }

    private sealed interface Prepared {
        data class Ok(val item: StoredMenuItem) : Prepared
        data class Skip(
            val reason: String,
            val protectedCollision: Boolean = false,
        ) : Prepared
    }

    private fun prepare(
        input: MenuRebuildItem,
        kept: List<StoredMenuItem>,
        suppressed: Set<String>,
        vectors: Map<String, FloatArray>,
    ): Prepared {
        val hierarchy = normalizeHierarchy(
            rawCategory = input.category,
            rawSubcategory = input.subcategory,
            rawTopic = input.topic,
        )
        val topic = hierarchy.topic
        val category = hierarchy.category
        val subcategory = hierarchy.subcategory
        val protectedMatch = kept.firstOrNull { keptItem ->
            matches(keptItem, topic, subcategory, vectors) ||
                matches(keptItem, input.topic, input.subcategory, vectors)
        }
        return when {
            topic.isEmpty() -> Prepared.Skip("A blank topic")
            !AiUpdatePolicy.isPlausibleTopic(topic) ->
                Prepared.Skip("\"${topic.take(40)}\": not a usable topic")
            isGenericSubcategory(subcategory) ->
                Prepared.Skip(
                    "\"${topic.take(40)}\": generic subcategory \"${subcategory.take(40)}\"",
                )
            LabelPolicy.canonicalLabel(topic) in suppressed ||
                LabelPolicy.canonicalLabel(subcategory) in suppressed ||
                (category.isNotEmpty() &&
                    LabelPolicy.canonicalLabel(category) in suppressed) ->
                Prepared.Skip("\"${topic.take(40)}\": blacklisted")
            protectedMatch != null ->
                Prepared.Skip(
                    "\"${topic.take(40)}\": you already have \"${protectedMatch.topic.take(40)}\" (kept)",
                    protectedCollision = true,
                )
            else -> {
                val portion = input.portion.coerceIn(
                    MenuPolicy.MIN_PORTION,
                    MenuPolicy.MAX_PORTION,
                )
                val weight = if (input.weight.isFinite()) {
                    input.weight.coerceIn(0.0, 1.0)
                } else {
                    0.5
                }
                Prepared.Ok(
                    StoredMenuItem(
                        id = "ai_" + StableHash.short(
                            "menu|${interestKey(topic, subcategory)}",
                            12,
                        ),
                        topic = topic,
                        weight = weight,
                        source = "AI",
                        eatCount = 1,
                        lastEaten = 0,
                        category = category,
                        categorySource = if (category.isEmpty()) {
                            ""
                        } else {
                            MenuPolicy.CATEGORY_SOURCE_AI
                        },
                        subcategory = subcategory,
                        support = 1,
                        portion = portion,
                        locked = false,
                    ),
                )
            }
        }
    }

    private data class Hierarchy(
        val topic: String,
        val category: String,
        val subcategory: String,
    )

    private fun normalizeHierarchy(
        rawCategory: String,
        rawSubcategory: String,
        rawTopic: String,
    ): Hierarchy {
        var topic = MenuTopicPolicy.canonicalize(rawTopic)
        val categoryRaw = rawCategory.replace(Regex("\\s+"), " ").trim()
            .take(MenuPolicy.MAX_CATEGORY_LENGTH)
        var subcategory = rawSubcategory.replace(Regex("\\s+"), " ").trim()
            .take(MenuPolicy.MAX_CATEGORY_LENGTH)

        // A topic that repeats its subcategory becomes the leaf: "Minecraft
        // parkour" under "Minecraft" -> topic "parkour".
        if (subcategory.isNotEmpty() &&
            topic.startsWith(subcategory, ignoreCase = true)
        ) {
            val leaf = topic.drop(subcategory.length).trim()
                .trimStart('-', ':', '>', '/')
            if (leaf.isNotEmpty()) topic = leaf
        }
        // Drop redundant hierarchy layers instead of repeating the same label.
        if (subcategory.isNotEmpty() &&
            LabelPolicy.canonicalLabel(topic) ==
            LabelPolicy.canonicalLabel(subcategory)
        ) {
            subcategory = ""
        }
        if (subcategory.isNotEmpty() && categoryRaw.isNotEmpty() &&
            LabelPolicy.canonicalLabel(subcategory) ==
            LabelPolicy.canonicalLabel(categoryRaw)
        ) {
            subcategory = ""
        }
        val category = normalizeCategory(categoryRaw, topic)
        return Hierarchy(topic = topic, category = category, subcategory = subcategory)
    }

    private fun suppressedSet(blacklist: Collection<String>): Set<String> =
        blacklist.mapTo(HashSet()) { LabelPolicy.canonicalLabel(it) }

    /**
     * Merges duplicate unlocked AI rows (same interest by text/aliases/vector)
     * into one row, summing support and preserving aliases. Excludes USER and
     * locked items so sacred items are never merged or modified.
     */
    /**
     * Safe load/sanitize helper: collapses duplicate unlocked AI rows while
     * leaving USER and locked items untouched and in place.
     */
    fun dedupeForSanitize(profile: StoredUserProfile): StoredUserProfile {
        val protectedRows = profile.menuItems.filter { MenuPolicy.isProtected(it) }
        val unlockedAi = profile.menuItems.filterNot { MenuPolicy.isProtected(it) }
        if (unlockedAi.size < 2) return profile
        val (deduped, merged) = dedupeUnlockedAi(
            unlockedAi,
            emptyMap(),
            Notes(ArrayList(), ArrayList()),
        )
        if (merged <= 0) return profile
        return profile.copy(menuItems = protectedRows + deduped)
    }

    private fun dedupeUnlockedAi(
        items: List<StoredMenuItem>,
        vectors: Map<String, FloatArray>,
        notes: Notes,
    ): Pair<List<StoredMenuItem>, Int> {
        val out = ArrayList<StoredMenuItem>()
        var mergedCount = 0
        for (item in items) {
            val existingIndex = out.indexOfFirst { sameInterestItems(it, item, vectors) }
            if (existingIndex >= 0) {
                val merged = mergeItems(out[existingIndex], item).copy(
                    source = "AI",
                    locked = false,
                )
                out[existingIndex] = merged
                mergedCount++
                notes.change("Merged duplicate \"${merged.topic}\"")
            } else {
                out += item
            }
        }
        return out to mergedCount
    }

    private fun subcategoriesCompatible(left: String, right: String): Boolean {
        val a = LabelPolicy.canonicalLabel(left)
        val b = LabelPolicy.canonicalLabel(right)
        return a == b || a.isEmpty() || b.isEmpty()
    }

    private fun vectorFor(
        labels: List<String>,
        vectors: Map<String, FloatArray>,
    ): FloatArray? {
        if (vectors.isEmpty()) return null
        for (label in labels) {
            vectors[LabelPolicy.canonicalLabel(label)]?.let { return it }
            vectors[label]?.let { return it }
        }
        return null
    }

    private fun isStronger(left: StoredMenuItem, right: StoredMenuItem): Boolean {
        if (left.support != right.support) return left.support > right.support
        if (left.topic.length != right.topic.length) {
            return left.topic.length > right.topic.length
        }
        return left.topic.lowercase() <= right.topic.lowercase()
    }

    private fun saturatingAdd(a: Int, b: Int): Int =
        (a.toLong() + b.toLong()).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    private fun suffix(item: StoredMenuItem): String = when {
        item.category.isEmpty() && item.subcategory.isEmpty() -> ""
        item.category.isEmpty() -> " (${item.subcategory})"
        item.subcategory.isEmpty() -> " (${item.category})"
        else -> " (${item.category} / ${item.subcategory})"
    }

    private class Notes(
        private val changes: MutableList<String>,
        private val skipped: MutableList<String>,
    ) {
        fun change(line: String) {
            if (changes.size < MAX_CHANGE_LINES) changes += bound(line)
        }

        fun skip(line: String) {
            if (skipped.size < MAX_CHANGE_LINES) skipped += bound(line)
        }
    }

    private fun bound(raw: String): String {
        val text = raw.replace(Regex("\\s+"), " ").trim()
        if (text.length <= MAX_LINE_CHARS) return text
        var end = MAX_LINE_CHARS - 3
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
        return text.substring(0, end).trimEnd() + "..."
    }
}
