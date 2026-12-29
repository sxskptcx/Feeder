package com.example.feeder.menu

import androidx.sqlite.SQLiteException
import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntityLinker
import com.example.feeder.preference.MenuMatcher
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import com.example.feeder.util.StableHash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale

/** Outcome of one trigger/proposal pass with a stable reason. */
data class AutoCookOutcome(
    val proposal: CookProposal? = null,
    val decision: CookTriggerPolicy.Decision = CookTriggerPolicy.Decision.Ready,
    val message: String = "",
    val persisted: Boolean = false,
)

/**
 * Deterministic, AI-free AutoCook pipeline:
 *  1. [CookTriggerPolicy] checks unprocessed delta eats, cooldown, manual
 *     bypass and idempotency guards.
 *  2. Reads only the delta since the committed cursor (or full history on
 *     first run / explicit rebuild) plus current menu + normalized blacklist.
 *  3. Runs 4.1+4.2+4.3 via [TopicClusteringEngine] when the graph DB is ready;
 *     otherwise falls back to 4.2 YAKE! + pure in-memory clustering with zero
 *     links. Cancellation always propagates; SQLite/DB errors degrade cleanly.
 *  4. Builds a structured [CookProposal] diff with typed ops, summary,
 *     diagnostics, base menu hash/snapshot and a proposed cursor covering ALL
 *     inspected delta eats (duplicates, tutorials and blacklisted included).
 *  5. Preview/propose never mutates the menu or advances the committed cursor.
 *     Apply validates base hash + protected invariants, reuses
 *     [MenuRebuildPolicy] (`matches`, `mergeItems`, `normalizeCategory`,
 *     `dedupeForSanitize`), persists menu + cursor + undo snapshot/change log
 *     together, and rejects double-apply/stale proposals. Undo restores the
 *     exact pre-apply menu (preserving protected rows), rolls the cursor back
 *     and marks the change-log entry cleanly/idempotently.
 *
 * Pure JVM (no model/LLM/embedding/prompt/network/Room dependencies).
 */
class AutoCookService(
    private val menuReader: suspend () -> StoredUserProfile,
    private val menuWriter: suspend (StoredUserProfile) -> Unit,
    private val eatReader: suspend () -> List<StoredEatEvent>,
    private val blacklistReader: suspend () -> List<String> = { emptyList() },
    private val graphProvider: suspend () -> EntityGraphCore? = { null },
    private val stateStore: CookStateStore = CookStateStore(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val engine: TopicClusteringEngine = TopicClusteringEngine(),
    private val extractor: YakeKeyphraseExtractor = YakeKeyphraseExtractor(
        YakeKeyphraseConfig(topN = 10),
    ),
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Pure read preview: does not persist pending state, menu or cursor. */
    suspend fun preview(
        manual: Boolean = false,
        rebuildFromFullHistory: Boolean = false,
        nowMs: Long = clock(),
    ): CookProposal? = planInternal(
        manual = manual,
        rebuildFromFullHistory = rebuildFromFullHistory,
        nowMs = nowMs,
        persist = false,
    ).proposal

    /** Runs trigger policy and, when ready, returns a persisted pending proposal. */
    suspend fun propose(
        manual: Boolean = false,
        rebuildFromFullHistory: Boolean = false,
        nowMs: Long = clock(),
    ): CookProposal? = proposeDetailed(
        manual = manual,
        rebuildFromFullHistory = rebuildFromFullHistory,
        nowMs = nowMs,
    ).proposal

    /** Trigger/proposal outcome including the exact block reason. */
    suspend fun proposeDetailed(
        manual: Boolean = false,
        rebuildFromFullHistory: Boolean = false,
        nowMs: Long = clock(),
    ): AutoCookOutcome = planInternal(
        manual = manual,
        rebuildFromFullHistory = rebuildFromFullHistory,
        nowMs = nowMs,
        persist = true,
    )

    suspend fun maybeCookAutomatic(nowMs: Long = clock()): AutoCookOutcome =
        proposeDetailed(
            manual = false,
            rebuildFromFullHistory = false,
            nowMs = nowMs,
        )

    suspend fun pendingProposal(): CookProposal? =
        withContext(dispatcher) { stateStore.readPendingProposal() }

    suspend fun readCheckpoint(): CookCheckpoint? =
        withContext(dispatcher) { stateStore.readCheckpoint() }

    suspend fun committedCursor(): CookCursor? =
        withContext(dispatcher) { stateStore.readCursor() }

    suspend fun menuChangeLog(): MenuChangeLog =
        withContext(dispatcher) { stateStore.readMenuChangeLog() }

    suspend fun discardPendingProposal() {
        withContext(dispatcher) { stateStore.clearPending() }
    }

    // ------------------------------------------------------------------
    // Proposal pipeline
    // ------------------------------------------------------------------

    private suspend fun planInternal(
        manual: Boolean,
        rebuildFromFullHistory: Boolean,
        nowMs: Long,
        persist: Boolean,
    ): AutoCookOutcome = withContext(dispatcher) {
        val startedNanos = System.nanoTime()
        val currentMenu = menuReader()
        val allEvents = eatReader()
        val blacklist = BlacklistPolicy.sanitize(blacklistReader())
        val storedCursor = stateStore.readCursor()
        val fullHistory = rebuildFromFullHistory || storedCursor == null
        val deltaEvents = if (fullHistory) {
            allEvents
        } else {
            CookTriggerPolicy.newEats(allEvents, storedCursor)
        }
        val skippedAlreadyProcessed = if (fullHistory) {
            0
        } else {
            (allEvents.size - deltaEvents.size).coerceAtLeast(0)
        }
        val baseMenuHash = menuHash(currentMenu)
        val trigger = when {
            rebuildFromFullHistory -> "rebuild"
            manual -> "manual"
            else -> "automatic"
        }
        val candidateId = proposalId(
            baseMenuHash = baseMenuHash,
            deltaEvents = deltaEvents,
            trigger = trigger,
            rebuildFromFullHistory = rebuildFromFullHistory,
        )
        val pending = stateStore.readPendingProposal() != null ||
            stateStore.readCheckpoint() != null
        val activelyApplied = isProposalActivelyApplied(candidateId)
        val decision = CookTriggerPolicy.decide(
            CookTriggerPolicy.Input(
                newEats = deltaEvents.size,
                running = false,
                foreground = true,
                manual = manual || rebuildFromFullHistory,
                lastCookAt = stateStore.readLastCookAt(),
                nowMs = nowMs,
                pendingProposal = pending,
                proposalId = candidateId,
                lastAppliedProposalId = if (activelyApplied) candidateId else "",
            ),
        )
        if (decision is CookTriggerPolicy.Decision.Blocked) {
            return@withContext AutoCookOutcome(
                proposal = null,
                decision = decision,
                message = decision.reason,
                persisted = false,
            )
        }
        if (deltaEvents.isEmpty()) {
            val reason = if (allEvents.isEmpty()) {
                "Eat some videos first"
            } else {
                "No new eats since last cook"
            }
            return@withContext AutoCookOutcome(
                proposal = null,
                decision = CookTriggerPolicy.Decision.Blocked(reason),
                message = reason,
                persisted = false,
            )
        }

        var graphAvailable = false
        val clusterResult = try {
            val core = graphProvider()
            if (core != null && core.hasEntities()) {
                val linker = EntityLinker(core)
                val result = engine.cluster(
                    events = deltaEvents,
                    linker = linker,
                    menuItems = currentMenu.menuItems,
                    blacklist = blacklist,
                )
                graphAvailable = true
                result
            } else {
                fallbackCluster(deltaEvents, currentMenu.menuItems, blacklist)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SQLiteException) {
            fallbackCluster(deltaEvents, currentMenu.menuItems, blacklist)
        } catch (_: Exception) {
            fallbackCluster(deltaEvents, currentMenu.menuItems, blacklist)
        }

        val built = buildOps(clusterResult, currentMenu, blacklist)
        val elapsedMs = ((System.nanoTime() - startedNanos).coerceAtLeast(0L) / 1_000_000L)
        val diagnostics = AutoCookDiagnostics(
            elapsedMs = elapsedMs,
            graphAvailable = graphAvailable,
            deltaEatCount = deltaEvents.size,
            skippedAlreadyProcessed = skippedAlreadyProcessed,
            filteredBlacklistEats = clusterResult.diagnostics.filteredBlacklistEats,
            filteredBlacklistTopics = clusterResult.diagnostics.filteredBlacklistTopics,
            mergedDuplicates = clusterResult.diagnostics.mergedDuplicates,
            collapsedAliases = clusterResult.diagnostics.collapsedAliases,
            tutorialEatsTagged = clusterResult.diagnostics.tutorialEatsTagged,
            keptMultiEat = built.keptMultiEat,
            keptMultiFieldCorroborated = built.keptMultiFieldCorroborated,
            keptSpecificMultiwordTitle = built.keptSpecificMultiwordTitle,
            skippedSingleEatResidual = built.skippedSingleEatResidual,
            skippedUncorroboratedSingleToken = built.skippedUncorroboratedSingleToken,
            skippedDescriptionOnly = built.skippedDescriptionOnly,
            skippedTagOnly = built.skippedTagOnly,
            skippedGenericPhrase = built.skippedGenericPhrase,
            groundingReasons = built.groundingReasons,
        )
        val proposedCursor = CookTriggerPolicy.proposedCursor(deltaEvents, storedCursor)
        val proposal = CookProposal(
            id = candidateId,
            trigger = trigger,
            createdAtMs = nowMs.coerceAtLeast(0L),
            ops = built.ops,
            summary = boundLines(built.summary),
            skipped = boundLines(built.skipped),
            diagnostics = diagnostics,
            baseMenuHash = baseMenuHash,
            baseMenu = currentMenu,
            proposedCursor = proposedCursor,
            protectedItemIds = currentMenu.menuItems
                .filter(MenuPolicy::isProtected)
                .map { it.id }
                .sorted(),
        )
        if (persist) {
            val checkpoint = CookCheckpoint(
                id = proposal.id,
                trigger = trigger,
                startedAt = nowMs.coerceAtLeast(0L),
                eventKeys = deltaEvents.map(CookTriggerPolicy::eventKey),
                eats = deltaEvents.size,
                stage = CookCheckpointStage.PROPOSAL_READY,
                menuBefore = currentMenu,
                baseMenuHash = baseMenuHash,
                baseCursor = storedCursor,
                cursor = proposedCursor,
                skippedAlreadyProcessed = skippedAlreadyProcessed,
                summary = proposal.summary,
            )
            stateStore.recordProposal(
                proposal = proposal,
                checkpoint = checkpoint,
                lastCookAt = nowMs,
            )
        }
        val message = if (proposal.ops.isEmpty()) {
            "No clear recurring themes yet (${deltaEvents.size} eat(s) inspected)"
        } else {
            "Proposal ready: ${CookReviewPolicy.summaryText(proposal)}"
        }
        AutoCookOutcome(
            proposal = proposal,
            decision = CookTriggerPolicy.Decision.Ready,
            message = message,
            persisted = persist,
        )
    }

    private fun fallbackCluster(
        events: List<StoredEatEvent>,
        menuItems: List<StoredMenuItem>,
        blacklist: List<String>,
    ): TopicClusteringResult {
        if (events.isEmpty()) return TopicClusteringResult(emptyList(), TopicClusteringDiagnostics())
        val phrases = extractor.extractFromEatBatch(events)
        val items = events.mapIndexed { index, event ->
            TopicClusteringItem(
                event = event,
                linkedEntities = emptyList(),
                keyphrases = phrases.getOrElse(index) { emptyList() },
            )
        }
        return engine.clusterItems(items, menuItems, blacklist)
    }

    // ------------------------------------------------------------------
    // Proposal op generation
    // ------------------------------------------------------------------

    private data class BuiltOps(
        val ops: List<CookMenuOp>,
        val summary: List<String>,
        val skipped: List<String>,
        val groundingReasons: Map<String, String> = emptyMap(),
        val keptMultiEat: Int = 0,
        val keptMultiFieldCorroborated: Int = 0,
        val keptSpecificMultiwordTitle: Int = 0,
        val skippedSingleEatResidual: Int = 0,
        val skippedUncorroboratedSingleToken: Int = 0,
        val skippedDescriptionOnly: Int = 0,
        val skippedTagOnly: Int = 0,
        val skippedGenericPhrase: Int = 0,
    )

    private fun buildOps(
        result: TopicClusteringResult,
        menu: StoredUserProfile,
        blacklistRaw: Collection<String>,
    ): BuiltOps {
        val blacklist = blacklistTerms(blacklistRaw)
        fun blacklisted(text: String): Boolean = matchesBlacklist(text, blacklist)
        fun cleanAliases(raw: Collection<String>, topic: String): List<String> =
            MenuPolicy.sanitizeAliases(raw.filterNot(::blacklisted), topic)
                .filterNot(::blacklisted)

        val allItems = menu.menuItems
        val protectedItems = allItems.filter(MenuPolicy::isProtected)
        val unlockedItems = allItems.filterNot(MenuPolicy::isProtected)
        val allIds = allItems.mapTo(HashSet()) { it.id }
        val ops = ArrayList<CookMenuOp>()
        val summary = ArrayList<String>()
        val skipped = ArrayList<String>()
        val groundingReasons = LinkedHashMap<String, String>()
        var keptMultiEat = 0
        var keptMultiFieldCorroborated = 0
        var keptSpecificMultiwordTitle = 0
        var skippedSingleEatResidual = 0
        var skippedUncorroboratedSingleToken = 0
        var skippedDescriptionOnly = 0
        var skippedTagOnly = 0
        var skippedGenericPhrase = 0

        // Strictly non-protected stale rows: blacklisted automatic leftovers
        // and unlocked duplicates of a protected/user row.
        val staleIds = LinkedHashSet<String>()
        for (item in unlockedItems) {
            val itemTexts = listOf(item.topic, item.category, item.subcategory) + item.aliases
            val isBlacklisted = itemTexts.any(::blacklisted)
            val duplicatesProtected = protectedItems.any { protected ->
                protected.id != item.id && (
                    MenuRebuildPolicy.sameInterestItems(protected, item) ||
                        MenuRebuildPolicy.matches(protected, item.topic, item.subcategory)
                    )
            }
            if (!isBlacklisted && !duplicatesProtected) continue
            staleIds += item.id
            ops += CookMenuOp(
                type = CookOpType.REMOVE_STALE,
                itemId = item.id,
                reason = if (isBlacklisted) "Blacklisted stale row" else "Duplicate of protected row",
            )
            summary += if (isBlacklisted) {
                "Removed stale blacklisted row"
            } else {
                "Removed stale duplicate row"
            }
        }
        val activeUnlocked = unlockedItems.filterNot { it.id in staleIds }

        for (cluster in result.clusters) {
            val topic = MenuPolicy.normalizeTopic(cluster.topic).trim()
            val category = MenuRebuildPolicy.normalizeCategory(cluster.category, topic)
                .let { normalized -> normalized.ifBlank { cluster.category.trim() } }
            val subRaw = cluster.subcategory.orEmpty().trim()
            val subcategory = sanitizeSubcategory(subRaw, topic, category)
            val aliases = cleanAliases(cluster.aliases, topic)
            if (topic.isEmpty() ||
                blacklisted(topic) ||
                category.isNotBlank() && blacklisted(category) ||
                subcategory.isNotBlank() && blacklisted(subcategory) ||
                aliases.any(::blacklisted)
            ) {
                skipped += "Filtered blacklisted/invalid cluster"
                continue
            }
            val protectedMatch = protectedItems.firstOrNull { protected ->
                MenuRebuildPolicy.matches(protected, topic, subcategory) ||
                    (cluster.protectedMatch &&
                        LabelPolicy.canonicalLabel(protected.topic) == LabelPolicy.canonicalLabel(topic))
            }
            if (protectedMatch != null) {
                skipped += "Kept protected \"${protectedMatch.topic}\""
                continue
            }
            val grounding = ThemeGroundingPolicy.evaluate(cluster)
            groundingReasons.putIfAbsent(topic, grounding.reason)
            when (grounding.reason) {
                ThemeGroundingPolicy.MULTI_EAT -> keptMultiEat++
                ThemeGroundingPolicy.MULTI_FIELD_CORROBORATED -> keptMultiFieldCorroborated++
                ThemeGroundingPolicy.SPECIFIC_MULTIWORD_TITLE -> keptSpecificMultiwordTitle++
                ThemeGroundingPolicy.SKIPPED_SINGLE_EAT_RESIDUAL -> skippedSingleEatResidual++
                ThemeGroundingPolicy.SKIPPED_UNCORROBORATED_SINGLE_TOKEN -> skippedUncorroboratedSingleToken++
                ThemeGroundingPolicy.SKIPPED_DESCRIPTION_ONLY -> skippedDescriptionOnly++
                ThemeGroundingPolicy.SKIPPED_TAG_ONLY -> skippedTagOnly++
                ThemeGroundingPolicy.SKIPPED_GENERIC_PHRASE -> skippedGenericPhrase++
            }
            if (!grounding.keep) {
                skipped += "Held \"$topic\" (${grounding.reason})"
                continue
            }
            val matches = activeUnlocked.filter { item ->
                MenuRebuildPolicy.matches(item, topic, subcategory)
            }
            val support = cluster.support.coerceAtLeast(1)
            val weight = if (cluster.weight.isFinite()) {
                cluster.weight.coerceIn(0.0, 1.0)
            } else {
                0.5
            }
            when {
                matches.isEmpty() -> {
                    var id = "auto_" + StableHash.short(
                        "autocook|${MenuRebuildPolicy.interestKey(topic, subcategory)}",
                        12,
                    )
                    if (id in allIds) {
                        id = "auto_" + StableHash.short(
                            "autocook|$id|${LabelPolicy.canonicalLabel(topic)}",
                            12,
                        )
                    }
                    if (id in allIds) {
                        skipped += "Kept existing id collision for \"$topic\""
                        continue
                    }
                    ops += CookMenuOp(
                        type = CookOpType.ADD,
                        itemId = id,
                        topic = topic,
                        category = category,
                        subcategory = subcategory,
                        aliases = aliases,
                        weight = weight,
                        supportDelta = support,
                        sourceEatIds = cluster.sourceEatIds,
                        reason = cluster.provenance,
                    )
                    summary += "Added \"$topic\"${hierarchySuffix(category, subcategory)}"
                }
                matches.size > 1 -> {
                    val target = matches.sortedWith(
                        compareByDescending<StoredMenuItem> { it.support }
                            .thenByDescending { it.topic.length }
                            .thenBy { it.topic.lowercase(Locale.ROOT) }
                            .thenBy { it.id },
                    ).first()
                    ops += CookMenuOp(
                        type = CookOpType.MERGE,
                        itemId = target.id,
                        topic = topic,
                        category = category,
                        subcategory = subcategory,
                        aliases = aliases,
                        weight = weight,
                        supportDelta = support,
                        mergeIds = matches.map { it.id },
                        sourceEatIds = cluster.sourceEatIds,
                        reason = cluster.provenance,
                    )
                    summary += "Merged ${matches.size} items into \"${target.topic}\""
                }
                else -> {
                    val existing = matches.single()
                    val sameTopic = LabelPolicy.canonicalLabel(existing.topic) ==
                        LabelPolicy.canonicalLabel(topic)
                    val categoryChanged = category.isNotBlank() && category != existing.category
                    val subcategoryChanged = subcategory.isNotBlank() &&
                        subcategory != existing.subcategory
                    val missingMetadata =
                        (existing.category.isBlank() && category.isNotBlank()) ||
                            (existing.subcategory.isBlank() && subcategory.isNotBlank())
                    val needsUpdate = !sameTopic || categoryChanged ||
                        subcategoryChanged || missingMetadata
                    val mergedAliases = cleanAliases(
                        existing.aliases + aliases,
                        if (needsUpdate) topic else existing.topic,
                    )
                    val safeWeight = maxOf(existing.weight, weight)
                    if (needsUpdate) {
                        val finalCategory = if (category.isBlank()) existing.category else category
                        val finalSub = if (subcategory.isBlank()) existing.subcategory else subcategory
                        ops += CookMenuOp(
                            type = CookOpType.UPDATE,
                            itemId = existing.id,
                            topic = topic,
                            category = finalCategory,
                            subcategory = finalSub,
                            aliases = mergedAliases,
                            weight = safeWeight,
                            supportDelta = support,
                            sourceEatIds = cluster.sourceEatIds,
                            reason = cluster.provenance,
                        )
                        summary += "Updated \"$topic\"${hierarchySuffix(finalCategory, finalSub)}"
                    } else {
                        ops += CookMenuOp(
                            type = CookOpType.REINFORCE_SUPPORT,
                            itemId = existing.id,
                            topic = existing.topic,
                            category = existing.category,
                            subcategory = existing.subcategory,
                            aliases = mergedAliases,
                            weight = safeWeight,
                            supportDelta = support,
                            sourceEatIds = cluster.sourceEatIds,
                            reason = cluster.provenance,
                        )
                        summary += "Reinforced \"${existing.topic}\" (+$support)"
                    }
                }
            }
        }
        val safeOps = ops.filter { op ->
            if (op.type == CookOpType.REMOVE_STALE) return@filter true
            !blacklisted(op.topic) &&
                !blacklisted(op.category) &&
                !blacklisted(op.subcategory) &&
                op.aliases.none(::blacklisted)
        }
        return BuiltOps(
            ops = safeOps,
            summary = summary,
            skipped = skipped.distinct(),
            groundingReasons = groundingReasons.entries.take(64).associate { it.key to it.value },
            keptMultiEat = keptMultiEat,
            keptMultiFieldCorroborated = keptMultiFieldCorroborated,
            keptSpecificMultiwordTitle = keptSpecificMultiwordTitle,
            skippedSingleEatResidual = skippedSingleEatResidual,
            skippedUncorroboratedSingleToken = skippedUncorroboratedSingleToken,
            skippedDescriptionOnly = skippedDescriptionOnly,
            skippedTagOnly = skippedTagOnly,
            skippedGenericPhrase = skippedGenericPhrase,
        )
    }

    private fun sanitizeSubcategory(
        raw: String,
        topic: String,
        category: String,
    ): String {
        val cleaned = raw.replace(Regex("\\s+"), " ").trim()
            .take(MenuPolicy.MAX_CATEGORY_LENGTH)
        if (cleaned.isEmpty()) return ""
        if (MenuRebuildPolicy.isGenericSubcategory(cleaned)) return ""
        val normalized = MenuRebuildPolicy.normalizeCategory(cleaned, topic)
        if (normalized.isEmpty()) return ""
        val key = LabelPolicy.canonicalLabel(normalized)
        if (key == LabelPolicy.canonicalLabel(topic) ||
            key == LabelPolicy.canonicalLabel(category)
        ) {
            return ""
        }
        return normalized
    }

    private fun hierarchySuffix(category: String, subcategory: String): String = when {
        category.isBlank() && subcategory.isBlank() -> ""
        category.isBlank() -> " ($subcategory)"
        subcategory.isBlank() -> " ($category)"
        else -> " ($category / $subcategory)"
    }

    private fun boundLines(lines: Collection<String>): List<String> =
        lines.mapNotNull { raw ->
            val text = raw.replace(Regex("\\s+"), " ").trim()
            if (text.isEmpty()) return@mapNotNull null
            if (text.length <= MenuRebuildPolicy.MAX_LINE_CHARS) text
            else text.take(MenuRebuildPolicy.MAX_LINE_CHARS - 3).trimEnd() + "..."
        }.distinct().take(MenuRebuildPolicy.MAX_CHANGE_LINES)

    // ------------------------------------------------------------------
    // Review / apply / undo
    // ------------------------------------------------------------------

    suspend fun applyProposal(
        proposal: CookProposal,
        review: CookReview = CookReview(),
        nowMs: Long = clock(),
    ): CookApplyResult = withContext(dispatcher) {
        if (isProposalActivelyApplied(proposal.id)) {
            return@withContext CookApplyResult(
                status = CookApplyStatus.ALREADY_APPLIED,
                applied = false,
                menu = null,
                message = "This proposal was already applied",
            )
        }
        val current = menuReader()
        val currentHash = menuHash(current)
        if (proposal.baseMenuHash.isBlank() || currentHash != proposal.baseMenuHash) {
            return@withContext CookApplyResult(
                status = CookApplyStatus.STALE,
                applied = false,
                menu = current,
                message = "Menu changed since this proposal was prepared",
            )
        }
        val blacklist = blacklistTerms(blacklistReader())
        validateProposalOps(proposal, current, blacklist)?.let { reason ->
            return@withContext CookApplyResult(
                status = CookApplyStatus.INVALID,
                applied = false,
                menu = current,
                message = reason,
            )
        }
        val reviewedOps = CookReviewPolicy.reviewedOps(proposal, review)
        val beforeProtected = current.menuItems
            .filter(MenuPolicy::isProtected)
            .associateBy { it.id }
        val updated = applyOps(current, proposal, reviewedOps, nowMs)
        val afterProtected = updated.menuItems
            .filter(MenuPolicy::isProtected)
            .associateBy { it.id }
        if (beforeProtected != afterProtected) {
            return@withContext CookApplyResult(
                status = CookApplyStatus.INVALID,
                applied = false,
                menu = current,
                message = "Protected rows cannot be changed by an auto proposal",
            )
        }
        val previousCursor = stateStore.readCursor()
        val nextCursor = CookCursorPolicy.onApply(previousCursor, proposal.proposedCursor)
        if (reviewedOps.isEmpty() && nextCursor == previousCursor && updated.menuItems == current.menuItems) {
            return@withContext CookApplyResult(
                status = CookApplyStatus.NO_OP,
                applied = false,
                menu = current,
                message = "No menu changes to apply",
            )
        }
        val appliedSummary = buildSummary(proposal, reviewedOps)
        val counts = countOps(reviewedOps)
        val change = MenuChange(
            id = "chg_" + StableHash.short(
                "menu-change|${proposal.id}|$nowMs|${updated.menuItems.hashCode()}",
                12,
            ),
            at = nowMs.coerceAtLeast(0L),
            trigger = proposal.trigger,
            summary = appliedSummary,
            skipped = proposal.skipped,
            previous = current,
            previousCursor = previousCursor,
            appliedCursor = nextCursor,
            proposalId = proposal.id,
            resultingMenuHash = menuHash(updated),
        )
        menuWriter(updated)
        stateStore.recordApplied(
            cursor = nextCursor,
            change = change,
            proposalId = proposal.id,
        )
        CookApplyResult(
            status = CookApplyStatus.APPLIED,
            applied = true,
            menu = updated,
            change = change,
            message = if (counts.first == 0) {
                "Marked ${proposal.diagnostics.deltaEatCount} eat(s) as processed"
            } else {
                "Applied ${counts.first} menu change(s)"
            },
            opsApplied = counts.first,
            added = counts.second,
            updated = counts.third,
            merged = counts.fourth,
            removed = counts.fifth,
            skipped = proposal.skipped,
        )
    }

    suspend fun undoLastApply(nowMs: Long = clock()): CookUndoResult =
        withContext(dispatcher) {
            val log = stateStore.readMenuChangeLog()
            val change = MenuChangeLogPolicy.newestUndoable(log)
                ?: return@withContext CookUndoResult(
                    undone = false,
                    menu = null,
                    cursor = stateStore.readCursor(),
                    message = "Nothing to undo",
                )
            val current = menuReader()
            val restored = restoreMenu(current, change.previous, nowMs)
            val restoredCursor = CookCursorPolicy.onUndo(
                stateStore.readCursor(),
                change.previousCursor,
            )
            menuWriter(restored)
            val updatedLog = MenuChangeLogPolicy.markUndone(log, change.id, nowMs)
            stateStore.recordUndo(restoredCursor, updatedLog)
            CookUndoResult(
                undone = true,
                menu = restored,
                cursor = restoredCursor,
                changeId = change.id,
                message = "Undid menu change",
            )
        }

    /** Alias kept for callers that name the action `undo`. */
    suspend fun undo(nowMs: Long = clock()): CookUndoResult = undoLastApply(nowMs)

    private fun validateProposalOps(
        proposal: CookProposal,
        current: StoredUserProfile,
        blacklist: Collection<String>,
    ): String? {
        val currentById = current.menuItems.associateBy { it.id }
        val protectedIds = current.menuItems
            .filter(MenuPolicy::isProtected)
            .mapTo(HashSet()) { it.id }
        val protectedItems = current.menuItems.filter(MenuPolicy::isProtected)
        fun blacklisted(text: String): Boolean = matchesBlacklist(text, blacklist)
        for (op in proposal.ops) {
            if (op.protectedRow) return "Operation targets a protected row"
            if (op.itemId.isBlank()) return "Operation is missing its item id"
            if (op.itemId in protectedIds) return "Operation targets a protected row"
            when (op.type) {
                CookOpType.ADD -> {
                    if (op.topic.isBlank()) return "ADD is missing a topic"
                    if (blacklisted(op.topic) ||
                        blacklisted(op.category) ||
                        blacklisted(op.subcategory) ||
                        op.aliases.any(::blacklisted)
                    ) {
                        return "ADD contains a blacklisted term"
                    }
                    if (protectedItems.any { protected ->
                            MenuRebuildPolicy.matches(protected, op.topic, op.subcategory)
                        }
                    ) {
                        return "ADD collides with a protected row"
                    }
                }
                CookOpType.UPDATE,
                CookOpType.REINFORCE_SUPPORT,
                -> {
                    val target = currentById[op.itemId]
                        ?: return "Operation targets a missing item"
                    if (MenuPolicy.isProtected(target)) {
                        return "Operation targets a protected row"
                    }
                    if (blacklisted(op.topic) ||
                        blacklisted(op.category) ||
                        blacklisted(op.subcategory) ||
                        op.aliases.any(::blacklisted)
                    ) {
                        return "Operation contains a blacklisted term"
                    }
                }
                CookOpType.MERGE -> {
                    if (op.mergeIds.isEmpty()) return "MERGE is missing merge ids"
                    val target = currentById[op.itemId]
                        ?: return "MERGE targets a missing item"
                    if (MenuPolicy.isProtected(target)) {
                        return "MERGE targets a protected row"
                    }
                    for (id in op.mergeIds) {
                        if (id in protectedIds) return "MERGE includes a protected row"
                        val item = currentById[id] ?: return "MERGE references a missing item"
                        if (MenuPolicy.isProtected(item)) return "MERGE includes a protected row"
                    }
                    if (blacklisted(op.topic) ||
                        blacklisted(op.category) ||
                        blacklisted(op.subcategory) ||
                        op.aliases.any(::blacklisted)
                    ) {
                        return "MERGE contains a blacklisted term"
                    }
                }
                CookOpType.REMOVE_STALE -> {
                    val target = currentById[op.itemId]
                        ?: return "REMOVE_STALE targets a missing item"
                    if (MenuPolicy.isProtected(target)) {
                        return "REMOVE_STALE targets a protected row"
                    }
                    if (blacklisted(op.topic) ||
                        blacklisted(op.category) ||
                        blacklisted(op.subcategory) ||
                        op.aliases.any(::blacklisted)
                    ) {
                        return "REMOVE_STALE contains a blacklisted term"
                    }
                }
            }
        }
        return null
    }

    private fun applyOps(
        current: StoredUserProfile,
        proposal: CookProposal,
        ops: List<CookMenuOp>,
        nowMs: Long,
    ): StoredUserProfile {
        val items = current.menuItems.toMutableList()
        val stamp = proposal.createdAtMs.coerceAtLeast(0L)
        for (op in ops) {
            when (op.type) {
                CookOpType.ADD -> {
                    val topic = MenuPolicy.normalizeTopic(op.topic)
                    if (topic.isEmpty()) continue
                    if (items.any { it.id == op.itemId }) continue
                    if (items.any { MenuPolicy.isProtected(it) &&
                            MenuRebuildPolicy.matches(it, topic, op.subcategory)
                        }
                    ) {
                        continue
                    }
                    val category = MenuRebuildPolicy.normalizeCategory(op.category, topic)
                    val subcategory = sanitizeSubcategory(op.subcategory, topic, category)
                    val support = op.supportDelta.coerceAtLeast(1)
                    val weight = normalizedWeight(op.weight, MenuPolicy.DEFAULT_USER_WEIGHT)
                    items += StoredMenuItem(
                        id = op.itemId,
                        topic = topic,
                        weight = weight,
                        source = "AI",
                        aliases = MenuPolicy.sanitizeAliases(op.aliases, topic),
                        eatCount = support,
                        lastEaten = stamp,
                        category = category,
                        categorySource = if (category.isBlank()) {
                            ""
                        } else {
                            MenuPolicy.CATEGORY_SOURCE_AI
                        },
                        subcategory = subcategory,
                        support = support,
                        portion = MenuPolicy.DEFAULT_PORTION,
                        locked = false,
                    )
                }
                CookOpType.UPDATE -> {
                    val index = items.indexOfFirst { it.id == op.itemId }
                    if (index < 0) continue
                    val existing = items[index]
                    if (MenuPolicy.isProtected(existing)) continue
                    val topic = if (op.topic.isBlank()) {
                        existing.topic
                    } else {
                        MenuPolicy.normalizeTopic(op.topic)
                    }
                    val categoryRaw = if (op.category.isBlank()) existing.category else op.category
                    val category = MenuRebuildPolicy.normalizeCategory(categoryRaw, topic)
                        .ifBlank { if (categoryRaw.isBlank()) "" else existing.category }
                    val subRaw = if (op.subcategory.isBlank()) {
                        existing.subcategory
                    } else {
                        op.subcategory
                    }
                    val subcategory = sanitizeSubcategory(subRaw, topic, category)
                    val weight = maxOf(
                        existing.weight,
                        normalizedWeight(op.weight, existing.weight),
                    )
                    val supportDelta = op.supportDelta.coerceAtLeast(0)
                    items[index] = existing.copy(
                        topic = topic,
                        category = category,
                        categorySource = when {
                            category.isBlank() -> ""
                            category != existing.category || existing.categorySource.isBlank() ->
                                MenuPolicy.CATEGORY_SOURCE_AI
                            else -> existing.categorySource
                        },
                        subcategory = subcategory,
                        aliases = MenuPolicy.sanitizeAliases(
                            existing.aliases + op.aliases,
                            topic,
                        ),
                        weight = weight,
                        support = saturatingAdd(existing.support, supportDelta),
                        eatCount = saturatingAdd(existing.eatCount, supportDelta),
                        lastEaten = maxOf(existing.lastEaten, stamp),
                    )
                }
                CookOpType.REINFORCE_SUPPORT -> {
                    val index = items.indexOfFirst { it.id == op.itemId }
                    if (index < 0) continue
                    val existing = items[index]
                    if (MenuPolicy.isProtected(existing)) continue
                    val supportDelta = op.supportDelta.coerceAtLeast(0)
                    items[index] = existing.copy(
                        aliases = MenuPolicy.sanitizeAliases(
                            existing.aliases + op.aliases,
                            existing.topic,
                        ),
                        weight = maxOf(
                            existing.weight,
                            normalizedWeight(op.weight, existing.weight),
                        ),
                        support = saturatingAdd(existing.support, supportDelta),
                        eatCount = saturatingAdd(existing.eatCount, supportDelta),
                        lastEaten = maxOf(existing.lastEaten, stamp),
                    )
                }
                CookOpType.MERGE -> {
                    val ids = (listOf(op.itemId) + op.mergeIds)
                        .filter { it.isNotBlank() }
                        .distinct()
                    val present = ids.filter { id -> items.any { it.id == id } }
                    if (present.isEmpty()) continue
                    val protectedPresent = present.any { id ->
                        items.firstOrNull { it.id == id }?.let(MenuPolicy::isProtected) == true
                    }
                    if (protectedPresent) continue
                    val targetId = if (op.itemId in present) op.itemId else present.first()
                    val targetIndex = items.indexOfFirst { it.id == targetId }
                    val targetItem = items[targetIndex]
                    var merged = targetItem
                    for (id in present) {
                        if (id == targetId) continue
                        val other = items.firstOrNull { it.id == id } ?: continue
                        merged = MenuRebuildPolicy.mergeItems(merged, other)
                    }
                    val topic = if (op.topic.isBlank()) {
                        merged.topic
                    } else {
                        MenuPolicy.normalizeTopic(op.topic)
                    }
                    val categoryRaw = if (op.category.isBlank()) merged.category else op.category
                    val category = MenuRebuildPolicy.normalizeCategory(categoryRaw, topic)
                        .ifBlank { if (categoryRaw.isBlank()) "" else merged.category }
                    val subRaw = if (op.subcategory.isBlank()) {
                        merged.subcategory
                    } else {
                        op.subcategory
                    }
                    val subcategory = sanitizeSubcategory(subRaw, topic, category)
                    val weight = maxOf(
                        merged.weight,
                        normalizedWeight(op.weight, merged.weight),
                    )
                    val supportDelta = op.supportDelta.coerceAtLeast(0)
                    val finalItem = merged.copy(
                        id = targetId,
                        topic = topic,
                        aliases = MenuPolicy.sanitizeAliases(merged.aliases + op.aliases, topic),
                        category = category,
                        categorySource = when {
                            category.isBlank() -> ""
                            merged.categorySource.isNotBlank() -> merged.categorySource
                            else -> MenuPolicy.CATEGORY_SOURCE_AI
                        },
                        subcategory = subcategory,
                        weight = weight,
                        support = saturatingAdd(merged.support, supportDelta),
                        eatCount = saturatingAdd(merged.eatCount, supportDelta),
                        lastEaten = maxOf(merged.lastEaten, stamp),
                    )
                    val removing = present.toSet()
                    val insertPosition = items.take(targetIndex).count { it.id !in removing }
                    items.removeAll { it.id in removing }
                    items.add(insertPosition.coerceIn(0, items.size), finalItem)
                }
                CookOpType.REMOVE_STALE -> {
                    val index = items.indexOfFirst { it.id == op.itemId }
                    if (index < 0) continue
                    if (MenuPolicy.isProtected(items[index])) continue
                    items.removeAt(index)
                }
            }
        }
        val profile = current.copy(
            menuItems = items,
            lastUpdated = nowMs.coerceAtLeast(0L),
        )
        val deduped = MenuRebuildPolicy.dedupeForSanitize(profile)
        return MenuPolicy.sanitizeProfile(deduped)
    }

    private fun buildSummary(
        proposal: CookProposal,
        ops: List<CookMenuOp>,
    ): List<String> {
        if (ops.size == proposal.ops.size) return proposal.summary
        val lines = ArrayList<String>()
        for (op in ops) {
            lines += when (op.type) {
                CookOpType.ADD ->
                    "Added \"${op.topic}\"${hierarchySuffix(op.category, op.subcategory)}"
                CookOpType.UPDATE ->
                    "Updated \"${op.topic}\"${hierarchySuffix(op.category, op.subcategory)}"
                CookOpType.REINFORCE_SUPPORT ->
                    "Reinforced \"${op.topic}\" (+${op.supportDelta.coerceAtLeast(0)})"
                CookOpType.MERGE ->
                    "Merged ${op.mergeIds.distinct().size.coerceAtLeast(1)} items into \"${op.topic}\""
                CookOpType.REMOVE_STALE -> "Removed stale row"
            }
        }
        return boundLines(lines)
    }

    private fun countOps(ops: List<CookMenuOp>): FiveCounts {
        var total = 0
        var added = 0
        var updated = 0
        var merged = 0
        var removed = 0
        for (op in ops) {
            total++
            when (op.type) {
                CookOpType.ADD -> added++
                CookOpType.UPDATE, CookOpType.REINFORCE_SUPPORT -> updated++
                CookOpType.MERGE -> merged++
                CookOpType.REMOVE_STALE -> removed++
            }
        }
        return FiveCounts(total, added, updated, merged, removed)
    }

    private data class FiveCounts(
        val first: Int,
        val second: Int,
        val third: Int,
        val fourth: Int,
        val fifth: Int,
    )

    private fun restoreMenu(
        current: StoredUserProfile,
        previous: StoredUserProfile,
        nowMs: Long,
    ): StoredUserProfile {
        // Reuse MenuRebuildPolicy.undo for dial-preserving semantics, then
        // restore the exact pre-apply snapshot items (including legacy
        // categorySource values) while keeping any protected rows the user
        // added or edited after Apply.
        val restored = MenuRebuildPolicy.undo(current, previous, nowMs)
        val currentProtected = current.menuItems.filter(MenuPolicy::isProtected)
        val currentProtectedById = currentProtected.associateBy { it.id }
        val previousIds = previous.menuItems.mapTo(HashSet()) { it.id }
        val items = previous.menuItems.map { item ->
            if (MenuPolicy.isProtected(item)) {
                currentProtectedById[item.id] ?: item
            } else {
                item
            }
        }.toMutableList()
        for (protected in currentProtected) {
            if (protected.id !in previousIds) items += protected
        }
        return restored.copy(menuItems = items)
    }

    // ------------------------------------------------------------------
    // Shared helpers
    // ------------------------------------------------------------------

    private fun menuHash(profile: StoredUserProfile): String = StableHash.sha256(
        hashJson.encodeToString(
            ListSerializer(StoredMenuItem.serializer()),
            profile.menuItems,
        ),
    )

    private fun proposalId(
        baseMenuHash: String,
        deltaEvents: List<StoredEatEvent>,
        trigger: String,
        rebuildFromFullHistory: Boolean,
    ): String {
        val keys = deltaEvents.map(CookTriggerPolicy::eventKey).sorted().joinToString(",")
        return StableHash.short(
            "autocook|$baseMenuHash|$keys|$trigger|$rebuildFromFullHistory",
            16,
        )
    }

    /**
     * True while the proposal id is recorded as applied and not undone. An
     * undo marks its change-log entry undone so a fresh proposal after rollback
     * remains deterministic, while double-apply of an active proposal (or of a
     * legacy applied id whose log entry aged out) is rejected.
     */
    private fun isProposalActivelyApplied(proposalId: String): Boolean {
        if (proposalId.isBlank()) return false
        val appliedIds = stateStore.readAppliedProposalIds()
        if (proposalId !in appliedIds) return false
        val entries = stateStore.readMenuChangeLog().items.filter { it.proposalId == proposalId }
        return if (entries.isEmpty()) true else entries.any { !it.undone }
    }

    private fun normalizedWeight(raw: Double, fallback: Double): Double {
        if (!raw.isFinite() || raw <= 0.0) return fallback.coerceIn(0.0, 1.0)
        return raw.coerceIn(0.0, 1.0)
    }

    private fun saturatingAdd(a: Int, b: Int): Int =
        (a.toLong() + b.toLong()).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    private fun blacklistTerms(raw: Collection<String>): List<String> =
        BlacklistPolicy.sanitize(raw).map(::normalizeLabel).filter { it.isNotEmpty() }.distinct()

    private fun normalizeLabel(raw: String): String =
        LabelPolicy.canonicalLabel(raw)
            .replace(NON_ALNUM, " ")
            .replace(WHITESPACE, " ")
            .trim()

    private fun matchesBlacklist(raw: String, terms: Collection<String>): Boolean {
        if (terms.isEmpty()) return false
        val text = normalizeLabel(raw)
        if (text.isEmpty()) return false
        return terms.any { term -> MenuMatcher.containsWord(text, term) }
    }

    companion object {
        private val WHITESPACE = Regex("\\s+")
        private val NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")
        private val hashJson = Json {
            encodeDefaults = true
            explicitNulls = true
        }
    }
}
