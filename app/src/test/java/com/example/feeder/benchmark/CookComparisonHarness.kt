package com.example.feeder.benchmark

import com.example.feeder.discovery.QueryMixPolicy
import com.example.feeder.discovery.TopicSuffixPolicy
import com.example.feeder.graph.EntityDomainPolicy
import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntityLinker
import com.example.feeder.graph.EntityQueryGuards
import com.example.feeder.graph.EntityRecord
import com.example.feeder.graph.EntityTextPolicy
import com.example.feeder.graph.LinkedEntity
import com.example.feeder.menu.AutoCookOutcome
import com.example.feeder.menu.AutoCookService
import com.example.feeder.menu.AutoOrganizeStateReducer
import com.example.feeder.menu.AutoOrganizeStatus
import com.example.feeder.menu.BlacklistPolicy
import com.example.feeder.menu.CookApplyResult
import com.example.feeder.menu.CookApplyStatus
import com.example.feeder.menu.CookCheckpoint
import com.example.feeder.menu.CookCursor
import com.example.feeder.menu.CookOpType
import com.example.feeder.menu.CookProposal
import com.example.feeder.menu.CookStateStore
import com.example.feeder.menu.CookTriggerPolicy
import com.example.feeder.menu.CookUndoResult
import com.example.feeder.menu.ExtractedKeyphrase
import com.example.feeder.menu.LabelPolicy
import com.example.feeder.menu.MemoryCookKeyValueStore
import com.example.feeder.menu.MenuChangeLog
import com.example.feeder.menu.MenuPolicy
import com.example.feeder.menu.MenuRebuildPolicy
import com.example.feeder.menu.MenuTopicPolicy
import com.example.feeder.menu.TopicClusterResult
import com.example.feeder.menu.TopicClusteringEngine
import com.example.feeder.menu.TopicClusteringItem
import com.example.feeder.menu.TopicClusteringResult
import com.example.feeder.menu.YakeKeyphraseConfig
import com.example.feeder.menu.YakeKeyphraseExtractor
import com.example.feeder.preference.MenuMatcher
import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import com.example.feeder.util.StableHash
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Phase 4.7 deterministic Before/After Cook benchmark harness.
 *
 * Runs the full Phase 4 pipeline over the fixed 30-eat fixture in
 * `app/src/test/resources/benchmarks/cook_before.json` (read-only) against the real 402k seed
 * database:
 *  - Graph mode: EntityLinker (4.1) -> YakeKeyphraseExtractor (4.2) ->
 *    TopicClusteringEngine (4.3) -> AutoCookService propose/apply/undo (4.4),
 *    both from the fixture's migrated legacy baseline menu and from a clean
 *    empty menu.
 *  - No-graph fallback mode: AutoCookService with a null graph provider
 *    (YAKE! + TF-IDF only).
 *
 * The harness mechanically audits entity existence + surface-span grounding,
 * label grounding, duplicate folding, hierarchy/tutorial hygiene, blacklist
 * enforcement, protected-row preservation, exact undo restoration, cursor
 * coverage, second-run no-op behavior, and deterministic re-execution.
 */
object CookComparisonHarness {

    const val SCHEMA: String = "feeder-cook-comparison-v1"
    const val FIXTURE_FILE: String = "app/src/test/resources/benchmarks/cook_before.json"
    const val SEED_ASSET_FILE: String = "app/src/main/assets/entities_seed.bin"

    const val FIXED_NOW_MS: Long = 1_760_000_000_000L
    const val APPLY_NOW_MS: Long = FIXED_NOW_MS + 1_000L
    const val SECOND_PROPOSE_NOW_MS: Long = FIXED_NOW_MS + 2_000L
    const val UNDO_NOW_MS: Long = FIXED_NOW_MS + 3_000L

    const val SCENARIO_GRAPH_BASELINE: String = "graph_baseline_menu"
    const val SCENARIO_GRAPH_EMPTY: String = "graph_empty_menu"
    const val SCENARIO_FALLBACK: String = "no_graph_fallback"

    // ---------------------------------------------------------------------
    // Fixture / parsed models
    // ---------------------------------------------------------------------

    data class ExpectedEntity(val entity: String, val category: String)

    data class Fixture(
        val root: JsonObject,
        val events: List<StoredEatEvent>,
        val blacklist: List<String>,
        val expectedEntities: List<ExpectedEntity>,
        val duplicateGroups: List<List<String>>,
        val tutorialTitles: List<String>,
        val blacklistHitTitles: List<String>,
        val legacyMenuRows: List<StoredMenuItem>,
    )

    fun loadFixture(file: File): Fixture {
        val root = Json.parseToJsonElement(file.readText()).jsonObject
        val fixture = root.getValue("fixture").jsonObject
        val events = fixture.getValue("eats").jsonArray.map { element ->
            val obj = element.jsonObject
            val evidence = obj["evidence"]?.jsonObject?.let { ev ->
                EatEvidence(
                    description = ev.optString("description").orEmpty(),
                    tags = ev["tags"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
                    categories = ev["categories"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
                    durationSec = ev["durationSec"]?.jsonPrimitive?.intOrNull ?: 0,
                    language = ev.optString("language").orEmpty(),
                    enrichmentSource = ev.optString("enrichmentSource").orEmpty(),
                )
            }
            StoredEatEvent(
                videoId = obj.getValue("videoId").jsonPrimitive.content,
                platform = obj.getValue("platform").jsonPrimitive.content,
                pageUrl = obj.getValue("pageUrl").jsonPrimitive.content,
                title = obj.getValue("title").jsonPrimitive.content,
                creator = obj.getValue("creator").jsonPrimitive.content,
                timestamp = obj.getValue("timestamp").jsonPrimitive.content.toLong(),
                foodEmoji = obj.optString("foodEmoji").orEmpty(),
                evidence = evidence,
            )
        }
        val blacklist = fixture.getValue("blacklist").jsonArray.map { it.jsonPrimitive.content }
        val expectedEntities = fixture.getValue("expected_entities").jsonArray.map { element ->
            val obj = element.jsonObject
            ExpectedEntity(
                entity = obj.getValue("entity").jsonPrimitive.content,
                category = obj.getValue("category").jsonPrimitive.content,
            )
        }
        val duplicateGroups = fixture.getValue("duplicate_groups").jsonArray.map { group ->
            group.jsonArray.map { it.jsonPrimitive.content }
        }
        val tutorialTitles = fixture["tutorial_titles"]?.jsonArray
            ?.map { it.jsonPrimitive.content }.orEmpty()
        val blacklistHitTitles = fixture["blacklist_hit_titles"]?.jsonArray
            ?.map { it.jsonPrimitive.content }.orEmpty()
        val legacyMenuRows = root["baseline_pre_llm_deterministic"]?.jsonObject
            ?.get("menu_before_device")?.jsonArray
            ?.map { parseMenuItem(it.jsonObject) }.orEmpty()
        return Fixture(
            root = root,
            events = events,
            blacklist = blacklist,
            expectedEntities = expectedEntities,
            duplicateGroups = duplicateGroups,
            tutorialTitles = tutorialTitles,
            blacklistHitTitles = blacklistHitTitles,
            legacyMenuRows = legacyMenuRows,
        )
    }

    private fun parseMenuItem(obj: JsonObject): StoredMenuItem {
        val portionRaw = obj.optInt("portion")
        val support = obj.optInt("support") ?: 0
        val weight = obj.optDouble("weight") ?: 1.0
        return StoredMenuItem(
            id = obj.optString("id").orEmpty(),
            topic = obj.optString("topic").orEmpty(),
            weight = weight,
            source = obj.optString("source") ?: "USER",
            aliases = obj["aliases"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
            eatCount = obj.optInt("eatCount") ?: 0,
            lastEaten = obj["lastEaten"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
            category = obj.optString("category").orEmpty(),
            categorySource = obj.optString("categorySource").orEmpty(),
            subcategory = obj.optString("subcategory").orEmpty(),
            support = support,
            portion = portionRaw ?: MenuPolicy.DEFAULT_PORTION,
            locked = obj["locked"]?.jsonPrimitive?.booleanOrNull ?: false,
        )
    }

    /** Baseline menu as production load would see it: sanitize -> migrate legacy AI rows. */
    fun baselineMenu(fixture: Fixture): StoredUserProfile =
        MenuPolicy.migrateLegacyMenu(
            MenuPolicy.sanitizeProfile(StoredUserProfile(menuItems = fixture.legacyMenuRows)),
        )

    // ---------------------------------------------------------------------
    // Audit / result models
    // ---------------------------------------------------------------------

    data class Timings(
        val entityLinkMs: Long,
        val yakeMs: Long,
        val clusterMs: Long,
        val proposeMs: Long,
        val applyMs: Long,
        val undoMs: Long,
    ) {
        val totalPipelineMs: Long get() = proposeMs + applyMs + undoMs
    }

    data class HallucinationAudit(
        val matchedEntityIdReferences: Int,
        val uniqueMatchedEntityIds: Int,
        val missingEntityIds: List<Long>,
        val unalignedEntitySpans: List<String>,
        val clusterLabelsChecked: Int,
        val ungroundedClusterLabels: List<String>,
        val opLabelsChecked: Int,
        val ungroundedOpLabels: List<String>,
    ) {
        val passed: Boolean
            get() = missingEntityIds.isEmpty() && unalignedEntitySpans.isEmpty() &&
                ungroundedClusterLabels.isEmpty() && ungroundedOpLabels.isEmpty()
    }

    data class BlacklistAudit(
        val terms: List<String>,
        val clusterHits: List<String>,
        val opHits: List<String>,
        val preApplyMenuHits: List<String>,
        val postApplyMenuHits: List<String>,
        val postApplyProtectedHits: List<String>,
        val postApplyUnprotectedHits: List<String>,
        val rawLegacyMenuHits: List<String>,
    ) {
        val cleanGenerated: Boolean get() = clusterHits.isEmpty() && opHits.isEmpty()
        val cleanPostApplyUnprotected: Boolean get() = postApplyUnprotectedHits.isEmpty()
    }

    data class HierarchyAudit(
        val totalClusters: Int,
        val categories: Map<String, Int>,
        val invalidTopicLabels: List<String>,
        val invalidCategoryLabels: List<String>,
        val invalidSubcategoryLabels: List<String>,
        val redundantTopicCategorySubcategory: List<String>,
        val urlDomainLabels: List<String>,
        val stopwordOrEditionLabels: List<String>,
        val tutorialEatsTagged: Int,
        val tutorialEatIds: List<String>,
        val tutorialCategories: Map<String, String>,
        val tutorialJunkLabels: List<String>,
    ) {
        val passed: Boolean
            get() = invalidTopicLabels.isEmpty() && invalidCategoryLabels.isEmpty() &&
                invalidSubcategoryLabels.isEmpty() && redundantTopicCategorySubcategory.isEmpty() &&
                urlDomainLabels.isEmpty() && stopwordOrEditionLabels.isEmpty() &&
                tutorialJunkLabels.isEmpty() && tutorialEatsTagged >= tutorialEatIds.size &&
                tutorialCategories.values.all { it == "Gaming" }
    }

    data class ProtectedUndoAudit(
        val rawLegacyRowCount: Int,
        val migratedLegacyProtectedCount: Int,
        val migratedLegacyAllProtected: Boolean,
        val preApplyProtectedCount: Int,
        val opsTargetingProtected: Int,
        val protectedPreservedAfterApply: Boolean,
        val protectedItemsChanged: List<String>,
        val undoApplied: Boolean,
        val undoRestoredExactMenuItems: Boolean,
        val undoRestoredProfileIgnoringLastUpdated: Boolean,
        val secondUndoWasNoOp: Boolean,
        val pendingClearedAfterApply: Boolean,
        val checkpointClearedAfterApply: Boolean,
    ) {
        val passed: Boolean
            get() = migratedLegacyAllProtected && opsTargetingProtected == 0 &&
                protectedPreservedAfterApply && undoApplied &&
                undoRestoredExactMenuItems && undoRestoredProfileIgnoringLastUpdated &&
                secondUndoWasNoOp && pendingClearedAfterApply && checkpointClearedAfterApply
    }

    data class CursorAudit(
        val cursorAfterPropose: CookCursor?,
        val cursorAfterApply: CookCursor?,
        val cursorAfterUndo: CookCursor?,
        val proposedCursorMatchesCommitted: Boolean,
        val seenKeysCount: Int,
        val expectedDeltaEatKeysCount: Int,
        val coversAllDeltaEats: Boolean,
        val missingEatIds: List<String>,
        val coversBlacklistedRows: Boolean,
        val coversDuplicateRows: Boolean,
        val coversTutorialRows: Boolean,
        val cursorUnchangedDuringPropose: Boolean,
        val secondProposeProposalProduced: Boolean,
        val secondProposeMessage: String,
        val secondProposeUnprocessedDelta: Int,
        val afterUndoCursorRestored: Boolean,
    ) {
        val passed: Boolean
            get() = proposedCursorMatchesCommitted && coversAllDeltaEats &&
                coversBlacklistedRows && coversDuplicateRows && coversTutorialRows &&
                cursorUnchangedDuringPropose && !secondProposeProposalProduced &&
                secondProposeUnprocessedDelta == 0 && afterUndoCursorRestored
    }

    data class PassAudits(
        val hallucination: HallucinationAudit,
        val blacklist: BlacklistAudit,
        val hierarchy: HierarchyAudit,
        val protectedUndo: ProtectedUndoAudit,
        val cursor: CursorAudit,
    )

    data class PassOutcome(
        val scenario: String,
        val useGraph: Boolean,
        val initialMenu: StoredUserProfile,
        val rawLegacyMenuRows: List<StoredMenuItem>,
        val migratedLegacyMenu: List<StoredMenuItem>,
        val links: List<List<LinkedEntity>>,
        val keyphrases: List<List<ExtractedKeyphrase>>,
        val clusters: TopicClusteringResult,
        val proposal: CookProposal,
        val applyResult: CookApplyResult,
        val menuAfterApply: StoredUserProfile,
        val cursorAfterPropose: CookCursor?,
        val pendingAfterPropose: CookProposal?,
        val checkpointAfterPropose: CookCheckpoint?,
        val cursorAfterApply: CookCursor?,
        val pendingAfterApply: CookProposal?,
        val checkpointAfterApply: CookCheckpoint?,
        val secondOutcome: AutoCookOutcome,
        val secondStatus: AutoOrganizeStatus,
        val undoResult: CookUndoResult,
        val secondUndoResult: CookUndoResult,
        val menuAfterUndo: StoredUserProfile,
        val cursorAfterUndo: CookCursor?,
        val logAfterUndo: MenuChangeLog,
        val timings: Timings,
        val audits: PassAudits,
    )

    data class DeterminismAudit(
        val scenario: String,
        val clustersEqual: Boolean,
        val proposalOpsEqual: Boolean,
        val proposalOpsOrderEqual: Boolean,
        val weightsEqual: Boolean,
        val cursorEqual: Boolean,
        val appliedMenuEqual: Boolean,
        val undoMenuEqual: Boolean,
        val proposalEqualIgnoringElapsed: Boolean,
        val digestRun1: String,
        val digestRun2: String,
    ) {
        val digestsEqual: Boolean get() = digestRun1 == digestRun2
        val passed: Boolean
            get() = clustersEqual && proposalOpsEqual && proposalOpsOrderEqual &&
                weightsEqual && cursorEqual && appliedMenuEqual && undoMenuEqual &&
                proposalEqualIgnoringElapsed && digestsEqual
    }

    data class ExpectedEntityReport(
        val entity: String,
        val expectedCategory: String,
        val normalizedName: String,
        val exactNormalizedNamePresent: Boolean,
        val exactRowCount: Int,
        val seedEntityPresent: Boolean,
        val seedMatchIds: List<Long>,
        val seedMatchNames: List<String>,
        val linked: Boolean,
        val linkedEntityIds: List<Long>,
        val linkedNames: List<String>,
        val linkedKinds: List<String>,
        val clusterTopics: List<String>,
        val categoriesFound: List<String>,
        val categoryMatched: Boolean,
        val recoveredWithoutGraphLink: Boolean,
        val recoveryLocations: List<String>,
        val recoveredInNoGraphFallback: Boolean,
        val fallbackRecoveryLocations: List<String>,
    ) {
        val seedAbsent: Boolean get() = !seedEntityPresent
    }

    data class DuplicateGroupReport(
        val titles: List<String>,
        val eatIds: List<String>,
        val clusterCount: Int,
        val foldedIntoOneCluster: Boolean,
        val clusterTopic: String?,
        val clusterSupport: Int?,
        val clusterProvenance: String?,
        val clusterSourceEatIds: List<String>,
        val groupMergedEatIds: List<String>,
        val fallbackClusterCount: Int,
        val fallbackFoldedIntoOneCluster: Boolean,
        val fallbackClusterTopic: String?,
        val fallbackClusterSupport: Int?,
        val fallbackClusterSourceEatIds: List<String>,
    )

    data class ComparisonReport(
        val fixture: Fixture,
        val seedAssetSha256: String,
        val seedEntities: Long,
        val seedRelations: Long,
        val seedImportMs: Long,
        val graphBaseline: PassOutcome,
        val graphEmpty: PassOutcome,
        val fallback: PassOutcome,
        val graphBaselineDeterminism: DeterminismAudit,
        val graphEmptyDeterminism: DeterminismAudit,
        val fallbackDeterminism: DeterminismAudit,
        val expectedEntities: List<ExpectedEntityReport>,
        val duplicateGroups: List<DuplicateGroupReport>,
        val rawLegacyMenuBlacklistHits: List<String>,
    )

    // ---------------------------------------------------------------------
    // Execution
    // ---------------------------------------------------------------------

    fun runComparison(
        fixture: Fixture,
        core: EntityGraphCore,
        seedAssetSha256: String,
        seedEntities: Long,
        seedRelations: Long,
        seedImportMs: Long,
    ): ComparisonReport {
        runBlocking { warmup(fixture, core) }
        val baselineMenu = baselineMenu(fixture)
        val emptyMenu = StoredUserProfile()

        val baseline1 = runBlocking {
            runPass(
                fixture = fixture,
                core = core,
                scenario = SCENARIO_GRAPH_BASELINE,
                initialMenu = baselineMenu,
                useGraph = true,
                rawLegacyMenuRows = fixture.legacyMenuRows,
            )
        }
        val baseline2 = runBlocking {
            runPass(
                fixture = fixture,
                core = core,
                scenario = SCENARIO_GRAPH_BASELINE,
                initialMenu = baselineMenu,
                useGraph = true,
                rawLegacyMenuRows = fixture.legacyMenuRows,
            )
        }
        val empty1 = runBlocking {
            runPass(
                fixture = fixture,
                core = core,
                scenario = SCENARIO_GRAPH_EMPTY,
                initialMenu = emptyMenu,
                useGraph = true,
                rawLegacyMenuRows = emptyList(),
            )
        }
        val empty2 = runBlocking {
            runPass(
                fixture = fixture,
                core = core,
                scenario = SCENARIO_GRAPH_EMPTY,
                initialMenu = emptyMenu,
                useGraph = true,
                rawLegacyMenuRows = emptyList(),
            )
        }
        val fallback1 = runBlocking {
            runPass(
                fixture = fixture,
                core = core,
                scenario = SCENARIO_FALLBACK,
                initialMenu = baselineMenu,
                useGraph = false,
                rawLegacyMenuRows = fixture.legacyMenuRows,
            )
        }
        val fallback2 = runBlocking {
            runPass(
                fixture = fixture,
                core = core,
                scenario = SCENARIO_FALLBACK,
                initialMenu = baselineMenu,
                useGraph = false,
                rawLegacyMenuRows = fixture.legacyMenuRows,
            )
        }

        val expected = analyzeExpectedEntities(
            fixture = fixture,
            core = core,
            graph = baseline1,
            fallback = fallback1,
        )
        val duplicateReports = analyzeDuplicateGroups(
            fixture = fixture,
            graphClusters = baseline1.clusters.clusters,
            fallbackClusters = fallback1.clusters.clusters,
        )
        val rawLegacyHits = blacklistHitsInMenu(
            items = fixture.legacyMenuRows,
            terms = normalizeBlacklistTerms(fixture.blacklist),
            prefix = "legacy_raw",
        )
        return ComparisonReport(
            fixture = fixture,
            seedAssetSha256 = seedAssetSha256,
            seedEntities = seedEntities,
            seedRelations = seedRelations,
            seedImportMs = seedImportMs,
            graphBaseline = baseline1,
            graphEmpty = empty1,
            fallback = fallback1,
            graphBaselineDeterminism = determinismAudit(SCENARIO_GRAPH_BASELINE, baseline1, baseline2),
            graphEmptyDeterminism = determinismAudit(SCENARIO_GRAPH_EMPTY, empty1, empty2),
            fallbackDeterminism = determinismAudit(SCENARIO_FALLBACK, fallback1, fallback2),
            expectedEntities = expected,
            duplicateGroups = duplicateReports,
            rawLegacyMenuBlacklistHits = rawLegacyHits,
        )
    }

    private suspend fun warmup(fixture: Fixture, core: EntityGraphCore) {
        val events = fixture.events.take(2)
        val extractor = YakeKeyphraseExtractor(YakeKeyphraseConfig(topN = 10))
        val linker = EntityLinker(core)
        val engine = TopicClusteringEngine()
        val links = linker.linkEatBatch(events)
        val phrases = extractor.extractFromEatBatch(events)
        val items = events.mapIndexed { index, event ->
            TopicClusteringItem(event, links[index], phrases[index])
        }
        engine.clusterItems(items, fixture.legacyMenuRows, fixture.blacklist)
        val menu = StoredUserProfile()
        val graphService = AutoCookService(
            menuReader = { menu },
            menuWriter = {},
            eatReader = { events },
            blacklistReader = { fixture.blacklist },
            graphProvider = { core },
            stateStore = CookStateStore(MemoryCookKeyValueStore()),
            clock = { FIXED_NOW_MS },
        )
        graphService.preview(manual = true, nowMs = FIXED_NOW_MS)
        val fallbackService = AutoCookService(
            menuReader = { menu },
            menuWriter = {},
            eatReader = { events },
            blacklistReader = { fixture.blacklist },
            graphProvider = { null },
            stateStore = CookStateStore(MemoryCookKeyValueStore()),
            clock = { FIXED_NOW_MS },
        )
        fallbackService.preview(manual = true, nowMs = FIXED_NOW_MS)
    }

    private class MutableMenu(var profile: StoredUserProfile)

    private suspend fun runPass(
        fixture: Fixture,
        core: EntityGraphCore,
        scenario: String,
        initialMenu: StoredUserProfile,
        useGraph: Boolean,
        rawLegacyMenuRows: List<StoredMenuItem>,
    ): PassOutcome {
        val events = fixture.events
        val blacklist = fixture.blacklist
        val extractor = YakeKeyphraseExtractor(YakeKeyphraseConfig(topN = 10))
        val engine = TopicClusteringEngine()

        val linkStart = System.nanoTime()
        val links = if (useGraph) {
            EntityLinker(core).linkEatBatch(events)
        } else {
            List(events.size) { emptyList<LinkedEntity>() }
        }
        val entityLinkMs = elapsedMs(linkStart)

        val yakeStart = System.nanoTime()
        val phrases = extractor.extractFromEatBatch(events)
        val yakeMs = elapsedMs(yakeStart)

        val items = events.mapIndexed { index, event ->
            TopicClusteringItem(event, links[index], phrases[index])
        }
        val clusterStart = System.nanoTime()
        val clusters = engine.clusterItems(items, initialMenu.menuItems, blacklist)
        val clusterMs = elapsedMs(clusterStart)

        val holder = MutableMenu(initialMenu)
        val store = CookStateStore(MemoryCookKeyValueStore())
        val service = AutoCookService(
            menuReader = { holder.profile },
            menuWriter = { holder.profile = it },
            eatReader = { events },
            blacklistReader = { blacklist },
            graphProvider = { if (useGraph) core else null },
            stateStore = store,
            clock = { FIXED_NOW_MS },
            engine = engine,
            extractor = extractor,
        )

        val proposeStart = System.nanoTime()
        val proposal = service.propose(manual = true, nowMs = FIXED_NOW_MS)
            ?: error("$scenario: expected a proposal for 30 delta eats")
        val proposeMs = elapsedMs(proposeStart)
        val cursorAfterPropose = store.readCursor()
        val pendingAfterPropose = store.readPendingProposal()
        val checkpointAfterPropose = store.readCheckpoint()

        val applyStart = System.nanoTime()
        val applyResult = service.applyProposal(proposal, nowMs = APPLY_NOW_MS)
        val applyMs = elapsedMs(applyStart)
        val menuAfterApply = holder.profile
        val cursorAfterApply = store.readCursor()
        val pendingAfterApply = store.readPendingProposal()
        val checkpointAfterApply = store.readCheckpoint()

        val secondOutcome = service.proposeDetailed(manual = true, nowMs = SECOND_PROPOSE_NOW_MS)
        val secondStatus = AutoOrganizeStateReducer.buildStatus(
            events = events,
            cursor = store.readCursor(),
            log = store.readMenuChangeLog(),
            pendingProposal = store.readPendingProposal(),
            graphReady = useGraph,
        )

        val undoStart = System.nanoTime()
        val undoResult = service.undoLastApply(nowMs = UNDO_NOW_MS)
        val undoMs = elapsedMs(undoStart)
        val menuAfterUndo = holder.profile
        val cursorAfterUndo = store.readCursor()
        val logAfterUndo = store.readMenuChangeLog()
        val secondUndoResult = service.undoLastApply(nowMs = UNDO_NOW_MS + 1_000L)

        val migratedLegacy = if (rawLegacyMenuRows.isNotEmpty()) {
            initialMenu.menuItems.filter { item -> rawLegacyMenuRows.any { it.id == item.id } }
        } else {
            emptyList()
        }

        val timings = Timings(
            entityLinkMs = entityLinkMs,
            yakeMs = yakeMs,
            clusterMs = clusterMs,
            proposeMs = proposeMs,
            applyMs = applyMs,
            undoMs = undoMs,
        )

        val audits = buildAudits(
            fixture = fixture,
            core = core,
            scenario = scenario,
            useGraph = useGraph,
            initialMenu = initialMenu,
            rawLegacyMenuRows = rawLegacyMenuRows,
            migratedLegacyMenu = migratedLegacy,
            links = links,
            keyphrases = phrases,
            clusters = clusters.clusters,
            proposal = proposal,
            applyResult = applyResult,
            menuAfterApply = menuAfterApply,
            menuAfterUndo = menuAfterUndo,
            cursorAfterPropose = cursorAfterPropose,
            cursorAfterApply = cursorAfterApply,
            cursorAfterUndo = cursorAfterUndo,
            pendingAfterApply = pendingAfterApply,
            checkpointAfterApply = checkpointAfterApply,
            secondOutcome = secondOutcome,
            secondStatus = secondStatus,
            undoResult = undoResult,
            secondUndoResult = secondUndoResult,
        )

        return PassOutcome(
            scenario = scenario,
            useGraph = useGraph,
            initialMenu = initialMenu,
            rawLegacyMenuRows = rawLegacyMenuRows,
            migratedLegacyMenu = migratedLegacy,
            links = links,
            keyphrases = phrases,
            clusters = clusters,
            proposal = proposal,
            applyResult = applyResult,
            menuAfterApply = menuAfterApply,
            cursorAfterPropose = cursorAfterPropose,
            pendingAfterPropose = pendingAfterPropose,
            checkpointAfterPropose = checkpointAfterPropose,
            cursorAfterApply = cursorAfterApply,
            pendingAfterApply = pendingAfterApply,
            checkpointAfterApply = checkpointAfterApply,
            secondOutcome = secondOutcome,
            secondStatus = secondStatus,
            undoResult = undoResult,
            secondUndoResult = secondUndoResult,
            menuAfterUndo = menuAfterUndo,
            cursorAfterUndo = cursorAfterUndo,
            logAfterUndo = logAfterUndo,
            timings = timings,
            audits = audits,
        )
    }

    private fun elapsedMs(startNanos: Long): Long =
        ((System.nanoTime() - startNanos).coerceAtLeast(0L) / 1_000_000L)

    // ---------------------------------------------------------------------
    // Audits
    // ---------------------------------------------------------------------

    private fun buildAudits(
        fixture: Fixture,
        core: EntityGraphCore,
        scenario: String,
        useGraph: Boolean,
        initialMenu: StoredUserProfile,
        rawLegacyMenuRows: List<StoredMenuItem>,
        migratedLegacyMenu: List<StoredMenuItem>,
        links: List<List<LinkedEntity>>,
        keyphrases: List<List<ExtractedKeyphrase>>,
        clusters: List<TopicClusterResult>,
        proposal: CookProposal,
        applyResult: CookApplyResult,
        menuAfterApply: StoredUserProfile,
        menuAfterUndo: StoredUserProfile,
        cursorAfterPropose: CookCursor?,
        cursorAfterApply: CookCursor?,
        cursorAfterUndo: CookCursor?,
        pendingAfterApply: CookProposal?,
        checkpointAfterApply: CookCheckpoint?,
        secondOutcome: AutoCookOutcome,
        secondStatus: AutoOrganizeStatus,
        undoResult: CookUndoResult,
        secondUndoResult: CookUndoResult,
    ): PassAudits {
        val terms = normalizeBlacklistTerms(fixture.blacklist)
        val eventsById = fixture.events.associateBy { it.videoId }
        val eventIndexById = fixture.events.withIndex().associate { it.value.videoId to it.index }
        val linksByEatId = eventsById.keys.associateWith { id ->
            links[eventIndexById.getValue(id)]
        }
        val phrasesByEatId = eventsById.keys.associateWith { id ->
            keyphrases[eventIndexById.getValue(id)]
        }
        val protectedRows = initialMenu.menuItems.filter(MenuPolicy::isProtected)
        val protectedIds = protectedRows.mapTo(HashSet()) { it.id }

        val hallucination = auditHallucination(
            fixture = fixture,
            core = core,
            initialMenu = initialMenu,
            linksByEatId = linksByEatId,
            phrasesByEatId = phrasesByEatId,
            clusters = clusters,
            proposal = proposal,
        )
        val blacklist = auditBlacklist(
            terms = terms,
            clusters = clusters,
            proposal = proposal,
            initialMenu = initialMenu,
            menuAfterApply = menuAfterApply,
            rawLegacyMenuRows = rawLegacyMenuRows,
        )
        val hierarchy = auditHierarchy(
            fixture = fixture,
            clusters = clusters,
            proposal = proposal,
            clustersDiagnostics = TopicClusteringResult(emptyList(), proposalDiagnosticsAsClustering(proposal)),
        )
        val protectedUndo = auditProtectedUndo(
            fixture = fixture,
            initialMenu = initialMenu,
            rawLegacyMenuRows = rawLegacyMenuRows,
            migratedLegacyMenu = migratedLegacyMenu,
            protectedRows = protectedRows,
            protectedIds = protectedIds,
            proposal = proposal,
            applyResult = applyResult,
            menuAfterApply = menuAfterApply,
            menuAfterUndo = menuAfterUndo,
            undoResult = undoResult,
            secondUndoResult = secondUndoResult,
            pendingAfterApply = pendingAfterApply,
            checkpointAfterApply = checkpointAfterApply,
        )
        val cursor = auditCursor(
            fixture = fixture,
            proposal = proposal,
            cursorAfterPropose = cursorAfterPropose,
            cursorAfterApply = cursorAfterApply,
            cursorAfterUndo = cursorAfterUndo,
            secondOutcome = secondOutcome,
            secondStatus = secondStatus,
            initialMenu = initialMenu,
        )
        return PassAudits(
            hallucination = hallucination,
            blacklist = blacklist,
            hierarchy = hierarchy,
            protectedUndo = protectedUndo,
            cursor = cursor,
        )
    }

    private fun proposalDiagnosticsAsClustering(proposal: CookProposal) =
        com.example.feeder.menu.TopicClusteringDiagnostics(
            filteredBlacklistEats = proposal.diagnostics.filteredBlacklistEats,
            filteredBlacklistTopics = proposal.diagnostics.filteredBlacklistTopics,
            mergedDuplicates = proposal.diagnostics.mergedDuplicates,
            collapsedAliases = proposal.diagnostics.collapsedAliases,
            tutorialEatsTagged = proposal.diagnostics.tutorialEatsTagged,
        )

    private fun auditHallucination(
        fixture: Fixture,
        core: EntityGraphCore,
        initialMenu: StoredUserProfile,
        linksByEatId: Map<String, List<LinkedEntity>>,
        phrasesByEatId: Map<String, List<ExtractedKeyphrase>>,
        clusters: List<TopicClusterResult>,
        proposal: CookProposal,
    ): HallucinationAudit {
        val eventsById = fixture.events.associateBy { it.videoId }
        val normalizedEatText = fixture.events.associate { event ->
            val evidence = event.evidence
            val raw = buildString {
                append(event.title).append(' ')
                append(event.creator).append(' ')
                evidence?.description?.let { append(it).append(' ') }
                evidence?.tags.orEmpty().forEach { append(it).append(' ') }
                evidence?.categories.orEmpty().forEach { append(it).append(' ') }
                evidence?.platformContext?.let { append(it).append(' ') }
            }
            event.videoId to EntityTextPolicy.normalizeName(raw)
        }

        var references = 0
        val uniqueIds = LinkedHashSet<Long>()
        val missingIds = LinkedHashSet<Long>()
        val unaligned = ArrayList<String>()
        val rowCache = HashMap<Long, EntityRecord?>()
        fun row(id: Long): EntityRecord? = rowCache.getOrPut(id) { core.entityById(id) }

        for (cluster in clusters) {
            val sourceIds = cluster.sourceEatIds.filter { it in eventsById }
            for (id in cluster.matchedEntityIds) {
                references++
                uniqueIds += id
                val entity = row(id)
                if (entity == null) {
                    missingIds += id
                    continue
                }
                val namePhrases = listOf(entity.normalizedName) +
                    entity.aliases.map { EntityTextPolicy.normalizeName(it) }
                val aligned = sourceIds.any { eatId ->
                    val eatNorm = normalizedEatText[eatId].orEmpty()
                    linksByEatId[eatId].orEmpty().any { link ->
                        if (link.entityId != id) return@any false
                        val spanNorm = EntityTextPolicy.normalizeName(link.matchedSpan)
                        if (spanNorm.isEmpty() || !tokenBoundedContains(eatNorm, spanNorm)) {
                            return@any false
                        }
                        val spanTokens = spanNorm.split(' ').filter { it.isNotEmpty() }
                        namePhrases.any { phrase ->
                            if (phrase.isEmpty()) return@any false
                            tokenBoundedContains(phrase, spanNorm) ||
                                tokenBoundedContains(spanNorm, phrase) ||
                                spanTokens.all { token -> token in phrase.split(' ') }
                        }
                    }
                }
                if (!aligned) {
                    unaligned += "cluster='${cluster.topic}' entityId=$id name='${entity.name}'"
                }
            }
        }

        var clusterLabelChecks = 0
        val ungroundedClusterLabels = ArrayList<String>()
        for (cluster in clusters) {
            val grounding = groundingPhrases(
                fixture = fixture,
                core = core,
                sourceEatIds = cluster.sourceEatIds,
                matchedEntityIds = cluster.matchedEntityIds,
                linksByEatId = linksByEatId,
                phrasesByEatId = phrasesByEatId,
                protectedRows = initialMenu.menuItems.filter(MenuPolicy::isProtected),
            )
            val labels = buildList {
                add("topic" to cluster.topic)
                add("normalizedTopic" to cluster.normalizedTopic)
                cluster.subcategory?.takeIf { it.isNotBlank() }?.let { add("subcategory" to it) }
                if (cluster.category.isNotBlank()) add("category" to cluster.category)
                cluster.aliases.forEach { add("alias" to it) }
            }
            for ((field, label) in labels) {
                clusterLabelChecks++
                if (!isGrounded(label, grounding)) {
                    ungroundedClusterLabels += "cluster='${cluster.topic}' $field='$label'"
                }
            }
        }

        var opLabelChecks = 0
        val ungroundedOpLabels = ArrayList<String>()
        for (op in proposal.ops) {
            if (op.type == CookOpType.REMOVE_STALE) continue
            val sourceIds = op.sourceEatIds.ifEmpty { fixture.events.map { it.videoId } }
            val grounding = groundingPhrases(
                fixture = fixture,
                core = core,
                sourceEatIds = sourceIds,
                matchedEntityIds = emptyList(),
                linksByEatId = linksByEatId,
                phrasesByEatId = phrasesByEatId,
                protectedRows = initialMenu.menuItems.filter(MenuPolicy::isProtected),
            )
            val labels = buildList {
                add("topic" to op.topic)
                if (op.category.isNotBlank()) add("category" to op.category)
                if (op.subcategory.isNotBlank()) add("subcategory" to op.subcategory)
                op.aliases.forEach { add("alias" to it) }
            }
            for ((field, label) in labels) {
                opLabelChecks++
                if (!isGrounded(label, grounding)) {
                    ungroundedOpLabels += "op=${op.type} topic='${op.topic}' $field='$label'"
                }
            }
        }

        return HallucinationAudit(
            matchedEntityIdReferences = references,
            uniqueMatchedEntityIds = uniqueIds.size,
            missingEntityIds = missingIds.sorted(),
            unalignedEntitySpans = unaligned.distinct(),
            clusterLabelsChecked = clusterLabelChecks,
            ungroundedClusterLabels = ungroundedClusterLabels.distinct(),
            opLabelsChecked = opLabelChecks,
            ungroundedOpLabels = ungroundedOpLabels.distinct(),
        )
    }

    private class Grounding(val phrases: Set<String>, val tokens: Set<String>)

    private fun groundingPhrases(
        fixture: Fixture,
        core: EntityGraphCore,
        sourceEatIds: List<String>,
        matchedEntityIds: List<Long>,
        linksByEatId: Map<String, List<LinkedEntity>>,
        phrasesByEatId: Map<String, List<ExtractedKeyphrase>>,
        protectedRows: List<StoredMenuItem>,
    ): Grounding {
        val eventsById = fixture.events.associateBy { it.videoId }
        val phrases = LinkedHashSet<String>()
        val tokens = LinkedHashSet<String>()
        fun add(raw: String) {
            val norm = EntityTextPolicy.normalizeName(raw)
            if (norm.isEmpty()) return
            phrases += norm
            tokens += norm.split(' ').filter { it.isNotEmpty() }
        }

        for (eatId in sourceEatIds) {
            val event = eventsById[eatId] ?: continue
            add(event.title)
            add(event.creator)
            event.evidence?.let { evidence ->
                add(evidence.description)
                evidence.tags.forEach(::add)
                evidence.categories.forEach(::add)
                add(evidence.platformContext)
            }
            phrasesByEatId[eatId].orEmpty().forEach { kp ->
                add(kp.phrase)
                add(kp.normalizedPhrase)
            }
            linksByEatId[eatId].orEmpty().forEach { link ->
                add(link.name)
                add(link.normalizedName)
                add(link.matchedSpan)
                link.categories.forEach(::add)
                add(link.kind.replace('_', ' '))
                add(link.domain)
                add(canonicalCategoryForKind(link.kind, link.domain))
            }
        }
        for (id in matchedEntityIds) {
            val entity = core.entityById(id) ?: continue
            add(entity.name)
            add(entity.normalizedName)
            entity.aliases.forEach(::add)
            entity.categories.forEach(::add)
            entity.tags.forEach(::add)
            add(entity.kind.replace('_', ' '))
            val domain = EntityDomainPolicy.domainFor(entity)
            add(domain)
            add(canonicalCategoryForKind(entity.kind, domain))
        }
        for (item in protectedRows) {
            add(item.topic)
            add(item.category)
            add(item.subcategory)
            item.aliases.forEach(::add)
        }
        return Grounding(phrases, tokens)
    }

    private fun canonicalCategoryForKind(kind: String, domain: String): String = when (kind) {
        "game" -> "Gaming"
        "music_artist", "album" -> "Music"
        "tv_show", "film" -> "Film & TV"
        "anime" -> "Anime"
        "book" -> "Books & Words"
        "athlete", "team" -> "Sports & Movement"
        "science" -> "Science"
        "tech" -> "Tech"
        "history" -> "History"
        "place" -> "Travel & Places"
        "creator" -> domain
        else -> domain
    }

    private fun isGrounded(raw: String, grounding: Grounding): Boolean {
        val norm = EntityTextPolicy.normalizeName(raw)
        if (norm.isEmpty()) return raw.isBlank()
        if (grounding.phrases.any { phrase -> tokenBoundedContains(phrase, norm) }) return true
        val parts = norm.split(' ').filter { it.isNotEmpty() }
        return parts.isNotEmpty() && parts.all { it in grounding.tokens }
    }

    private fun tokenBoundedContains(haystack: String, needle: String): Boolean {
        if (haystack.isEmpty() || needle.isEmpty()) return false
        return (" $haystack ").contains(" $needle ")
    }

    private fun normalizeBlacklistTerms(blacklist: Collection<String>): List<String> =
        BlacklistPolicy.sanitize(blacklist).map { raw ->
            LabelPolicy.canonicalLabel(raw)
                .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }.filter { it.isNotEmpty() }.distinct()

    private fun matchesBlacklist(raw: String, terms: List<String>): Boolean {
        if (raw.isBlank() || terms.isEmpty()) return false
        val text = LabelPolicy.canonicalLabel(raw)
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (text.isEmpty()) return false
        return terms.any { term -> MenuMatcher.containsWord(text, term) }
    }

    private fun blacklistHitsInMenu(
        items: List<StoredMenuItem>,
        terms: List<String>,
        prefix: String,
    ): List<String> {
        val hits = ArrayList<String>()
        for (item in items) {
            for ((field, value) in listOf(
                "topic" to item.topic,
                "category" to item.category,
                "subcategory" to item.subcategory,
            ) + item.aliases.map { "alias" to it }) {
                for (term in terms) {
                    if (matchesBlacklist(value, listOf(term))) {
                        hits += "$prefix item=${item.id} $field='$value' term='$term'"
                    }
                }
            }
        }
        return hits
    }

    private fun auditBlacklist(
        terms: List<String>,
        clusters: List<TopicClusterResult>,
        proposal: CookProposal,
        initialMenu: StoredUserProfile,
        menuAfterApply: StoredUserProfile,
        rawLegacyMenuRows: List<StoredMenuItem>,
    ): BlacklistAudit {
        val clusterHits = ArrayList<String>()
        for (cluster in clusters) {
            val fields = buildList {
                add("topic" to cluster.topic)
                add("normalizedTopic" to cluster.normalizedTopic)
                add("category" to cluster.category)
                cluster.subcategory?.takeIf { it.isNotBlank() }?.let { add("subcategory" to it) }
                cluster.aliases.forEach { add("alias" to it) }
            }
            for ((field, value) in fields) {
                for (term in terms) {
                    if (matchesBlacklist(value, listOf(term))) {
                        clusterHits += "cluster='${cluster.topic}' $field='$value' term='$term'"
                    }
                }
            }
        }
        val opHits = ArrayList<String>()
        for (op in proposal.ops) {
            if (op.type == CookOpType.REMOVE_STALE) continue
            val fields = buildList {
                add("topic" to op.topic)
                add("category" to op.category)
                add("subcategory" to op.subcategory)
                op.aliases.forEach { add("alias" to it) }
            }
            for ((field, value) in fields) {
                for (term in terms) {
                    if (matchesBlacklist(value, listOf(term))) {
                        opHits += "op=${op.type}/${op.itemId} $field='$value' term='$term'"
                    }
                }
            }
        }
        val preApplyHits = blacklistHitsInMenu(initialMenu.menuItems, terms, "pre_apply")
        val postApplyHits = blacklistHitsInMenu(menuAfterApply.menuItems, terms, "post_apply")
        val protectedPost = blacklistHitsInMenu(
            menuAfterApply.menuItems.filter(MenuPolicy::isProtected),
            terms,
            "post_apply_protected",
        )
        val unprotectedPost = blacklistHitsInMenu(
            menuAfterApply.menuItems.filterNot(MenuPolicy::isProtected),
            terms,
            "post_apply_unprotected",
        )
        val rawLegacyHits = blacklistHitsInMenu(rawLegacyMenuRows, terms, "legacy_raw")
        return BlacklistAudit(
            terms = terms,
            clusterHits = clusterHits.distinct(),
            opHits = opHits.distinct(),
            preApplyMenuHits = preApplyHits,
            postApplyMenuHits = postApplyHits,
            postApplyProtectedHits = protectedPost,
            postApplyUnprotectedHits = unprotectedPost,
            rawLegacyMenuHits = rawLegacyHits,
        )
    }

    private fun auditHierarchy(
        fixture: Fixture,
        clusters: List<TopicClusterResult>,
        proposal: CookProposal,
        clustersDiagnostics: TopicClusteringResult,
    ): HierarchyAudit {
        val invalidTopics = ArrayList<String>()
        val invalidCategories = ArrayList<String>()
        val invalidSubcategories = ArrayList<String>()
        val redundant = ArrayList<String>()
        val urlDomain = ArrayList<String>()
        val stopwordEdition = ArrayList<String>()
        val categories = LinkedHashMap<String, Int>()
        val allowedNonSuffixCategories = setOf(
            "Anime", "Creators", "Topics", "General", "Uncategorized",
        )

        fun checkCommonLabel(context: String, raw: String) {
            if (raw.isBlank()) return
            if (EntityQueryGuards.isUrlOrDomain(raw)) {
                urlDomain += "$context='$raw'"
            }
            if (EntityQueryGuards.looksLikeBareYearOrCode(raw)) {
                stopwordEdition += "$context='$raw' (bare-year/code)"
            }
            if (EntityQueryGuards.hasPunctuationSpam(raw)) {
                stopwordEdition += "$context='$raw' (punctuation-spam)"
            }
            val tokens = LabelPolicy.canonicalLabel(raw)
                .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
                .split(' ')
                .filter { it.isNotEmpty() }
            if (tokens.isNotEmpty() && tokens.all { it in HIERARCHY_REJECT_TOKENS }) {
                stopwordEdition += "$context='$raw' (stopword/format-noise only)"
            }
            if (LabelPolicy.canonicalLabel(raw) in EDITION_JUNK_LABELS) {
                stopwordEdition += "$context='$raw' (edition/boilerplate)"
            }
            val lower = raw.lowercase()
            if (lower.contains("how to") || lower.startsWith("howto") || "howto" in tokens) {
                stopwordEdition += "$context='$raw' (how-to)"
            }
        }

        for (cluster in clusters) {
            categories[cluster.category] = (categories[cluster.category] ?: 0) + 1
            val topic = cluster.topic
            val category = cluster.category
            val subcategory = cluster.subcategory.orEmpty()
            if (topic.isBlank() || topic.length > MenuPolicy.MAX_TOPIC_LENGTH ||
                topic.count { it.isLetter() } < 2 ||
                !QueryMixPolicy.isPlausibleQuery(topic) ||
                cluster.normalizedTopic != LabelPolicy.canonicalLabel(topic)
            ) {
                invalidTopics += "cluster='$topic' normalized='${cluster.normalizedTopic}'"
            }
            val categoryCanonical = if (category.isBlank()) {
                null
            } else {
                TopicSuffixPolicy.normalizeCategory(category)
                    ?: category.takeIf { it in allowedNonSuffixCategories }
            }
            if (category.isBlank() || categoryCanonical != category ||
                MenuRebuildPolicy.normalizeCategory(category, topic).isBlank()
            ) {
                invalidCategories += "cluster='$topic' category='$category' canonical='$categoryCanonical'"
            }
            if (subcategory.isNotBlank()) {
                val subKey = LabelPolicy.canonicalLabel(subcategory)
                val topicKey = LabelPolicy.canonicalLabel(topic)
                val categoryKey = LabelPolicy.canonicalLabel(category)
                val normalizedSub = MenuRebuildPolicy.normalizeCategory(subcategory, topic)
                if (normalizedSub.isBlank() || normalizedSub != subcategory ||
                    MenuRebuildPolicy.isGenericSubcategory(subcategory) ||
                    !QueryMixPolicy.isPlausibleQuery(subcategory) ||
                    subKey == topicKey || subKey == categoryKey
                ) {
                    invalidSubcategories +=
                        "cluster='$topic' subcategory='$subcategory' category='$category'"
                }
            }
            val keys = listOf(topic, category, subcategory)
                .filter { it.isNotBlank() }
                .map { LabelPolicy.canonicalLabel(it) }
            if (keys.distinct().size != keys.size ||
                (category.isNotBlank() && LabelPolicy.canonicalLabel(topic) ==
                    LabelPolicy.canonicalLabel(category)) ||
                (subcategory.isNotBlank() &&
                    (LabelPolicy.canonicalLabel(subcategory) == LabelPolicy.canonicalLabel(topic) ||
                        LabelPolicy.canonicalLabel(subcategory) == LabelPolicy.canonicalLabel(category)))
            ) {
                redundant += "cluster='$topic' category='$category' subcategory='$subcategory'"
            }
            for ((field, value) in buildList {
                add("topic" to topic)
                add("normalizedTopic" to cluster.normalizedTopic)
                add("category" to category)
                subcategory.takeIf { it.isNotBlank() }?.let { add("subcategory" to it) }
                cluster.aliases.forEach { add("alias" to it) }
            }) {
                checkCommonLabel("${cluster.topic}.$field", value)
            }
        }
        for (op in proposal.ops) {
            if (op.type == CookOpType.REMOVE_STALE) continue
            val fields = buildList {
                add("topic" to op.topic)
                add("category" to op.category)
                add("subcategory" to op.subcategory)
                op.aliases.forEach { add("alias" to it) }
            }
            for ((field, value) in fields) checkCommonLabel("op.${op.type}/$field", value)
        }

        val tutorialTitles = fixture.tutorialTitles.toSet()
        val tutorialEats = fixture.events.filter { it.title in tutorialTitles || isTutorialEvent(it) }
        val tutorialEatIds = tutorialEats.map { it.videoId }.distinct().sorted()
        val tutorialCategories = LinkedHashMap<String, String>()
        for (eatId in tutorialEatIds) {
            val owners = clusters.filter { eatId in it.sourceEatIds }
            val primary = owners.firstOrNull()
            tutorialCategories[eatId] = primary?.category.orEmpty()
        }
        val tutorialJunk = ArrayList<String>()
        for (cluster in clusters) {
            for ((field, value) in buildList {
                add("topic" to cluster.topic)
                add("normalizedTopic" to cluster.normalizedTopic)
                add("category" to cluster.category)
                cluster.subcategory?.takeIf { it.isNotBlank() }?.let { add("subcategory" to it) }
                cluster.aliases.forEach { add("alias" to it) }
            }) {
                val lower = value.lowercase()
                val tokens = lower.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
                if ("tutorial" in tokens || "tutorials" in tokens ||
                    "guide" in tokens || "guides" in tokens ||
                    "howto" in tokens || lower.contains("how to") ||
                    lower.contains("howto") || lower == "howto & style" ||
                    lower == "how to & style"
                ) {
                    tutorialJunk += "cluster='${cluster.topic}' $field='$value'"
                }
            }
        }
        return HierarchyAudit(
            totalClusters = clusters.size,
            categories = categories,
            invalidTopicLabels = invalidTopics,
            invalidCategoryLabels = invalidCategories,
            invalidSubcategoryLabels = invalidSubcategories,
            redundantTopicCategorySubcategory = redundant,
            urlDomainLabels = urlDomain,
            stopwordOrEditionLabels = stopwordEdition,
            tutorialEatsTagged = clustersDiagnostics.diagnostics.tutorialEatsTagged,
            tutorialEatIds = tutorialEatIds,
            tutorialCategories = tutorialCategories,
            tutorialJunkLabels = tutorialJunk.distinct(),
        )
    }

    private fun isTutorialEvent(event: StoredEatEvent): Boolean {
        val values = ArrayList<String>()
        values += event.title
        event.evidence?.tags.orEmpty().let { values += it }
        event.evidence?.categories.orEmpty().let { values += it }
        for (raw in values) {
            val key = LabelPolicy.canonicalLabel(raw)
                .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
                .trim()
            if (key.isEmpty()) continue
            if (key.contains("howto") || key.contains("how to")) return true
            if (MenuMatcher.containsWord(key, "tutorial") ||
                MenuMatcher.containsWord(key, "tutorials") ||
                MenuMatcher.containsWord(key, "guide") ||
                MenuMatcher.containsWord(key, "guides")
            ) {
                return true
            }
        }
        return false
    }

    private fun auditProtectedUndo(
        fixture: Fixture,
        initialMenu: StoredUserProfile,
        rawLegacyMenuRows: List<StoredMenuItem>,
        migratedLegacyMenu: List<StoredMenuItem>,
        protectedRows: List<StoredMenuItem>,
        protectedIds: Set<String>,
        proposal: CookProposal,
        applyResult: CookApplyResult,
        menuAfterApply: StoredUserProfile,
        menuAfterUndo: StoredUserProfile,
        undoResult: CookUndoResult,
        secondUndoResult: CookUndoResult,
        pendingAfterApply: CookProposal?,
        checkpointAfterApply: CookCheckpoint?,
    ): ProtectedUndoAudit {
        val opsTargetingProtected = proposal.ops.count { op ->
            op.protectedRow || op.itemId in protectedIds ||
                op.mergeIds.any { it in protectedIds }
        }
        val changedProtected = ArrayList<String>()
        for (item in protectedRows) {
            val after = menuAfterApply.menuItems.firstOrNull { it.id == item.id }
            if (after != item) changedProtected += item.id
        }
        val preItems = initialMenu.menuItems
        val postUndoItems = menuAfterUndo.menuItems
        val exactMenuItems = preItems == postUndoItems
        val exactProfileIgnoringLastUpdated =
            menuAfterUndo.copy(lastUpdated = initialMenu.lastUpdated) == initialMenu
        val legacyAllProtected = migratedLegacyMenu.isNotEmpty() &&
            migratedLegacyMenu.all { MenuPolicy.isProtected(it) && it.source == "USER" && it.locked }
        return ProtectedUndoAudit(
            rawLegacyRowCount = rawLegacyMenuRows.size,
            migratedLegacyProtectedCount = migratedLegacyMenu.count(MenuPolicy::isProtected),
            migratedLegacyAllProtected = rawLegacyMenuRows.isEmpty() || legacyAllProtected,
            preApplyProtectedCount = protectedRows.size,
            opsTargetingProtected = opsTargetingProtected,
            protectedPreservedAfterApply = changedProtected.isEmpty(),
            protectedItemsChanged = changedProtected,
            undoApplied = undoResult.undone && applyResult.status == CookApplyStatus.APPLIED,
            undoRestoredExactMenuItems = exactMenuItems,
            undoRestoredProfileIgnoringLastUpdated = exactProfileIgnoringLastUpdated,
            secondUndoWasNoOp = !secondUndoResult.undone,
            pendingClearedAfterApply = pendingAfterApply == null,
            checkpointClearedAfterApply = checkpointAfterApply == null,
        )
    }

    private fun auditCursor(
        fixture: Fixture,
        proposal: CookProposal,
        cursorAfterPropose: CookCursor?,
        cursorAfterApply: CookCursor?,
        cursorAfterUndo: CookCursor?,
        secondOutcome: AutoCookOutcome,
        secondStatus: AutoOrganizeStatus,
        initialMenu: StoredUserProfile,
    ): CursorAudit {
        val expectedKeys = fixture.events.map { CookTriggerPolicy.eventKey(it) }.sorted()
        val expectedKeySet = expectedKeys.toSet()
        val appliedKeys = cursorAfterApply?.seenKeys.orEmpty().toSet()
        val missingEatIds = fixture.events.filter { event ->
            CookTriggerPolicy.eventKey(event) !in appliedKeys
        }.map { it.videoId }
        val maxTimestamp = fixture.events.maxOf { it.timestamp }
        val maxPageUrl = fixture.events.filter { it.timestamp == maxTimestamp }
            .maxOf { it.pageUrl }
        val coversAll = cursorAfterApply != null &&
            cursorAfterApply.timestamp == maxTimestamp &&
            cursorAfterApply.pageUrl == maxPageUrl &&
            appliedKeys == expectedKeySet
        val expectedTimestampTieKeys = expectedKeySet
        fun keysForEatIds(ids: List<String>): Set<String> = fixture.events
            .filter { it.videoId in ids }
            .map(CookTriggerPolicy::eventKey)
            .toSet()
        val blacklistedTitles = fixture.blacklistHitTitles.toSet()
        val blacklistedIds = fixture.events
            .filter { it.title in blacklistedTitles || isBlacklistedEvent(it, fixture.blacklist) }
            .map { it.videoId }
        val tutorialTitles = fixture.tutorialTitles.toSet()
        val tutorialIds = fixture.events
            .filter { it.title in tutorialTitles || isTutorialEvent(it) }
            .map { it.videoId }
        val duplicateIds = fixture.duplicateGroups.flatten().mapNotNull { title ->
            fixture.events.firstOrNull { it.title == title }?.videoId
        }
        return CursorAudit(
            cursorAfterPropose = cursorAfterPropose,
            cursorAfterApply = cursorAfterApply,
            cursorAfterUndo = cursorAfterUndo,
            proposedCursorMatchesCommitted = proposal.proposedCursor == cursorAfterApply &&
                cursorAfterApply?.seenKeys?.sorted() == expectedKeys,
            seenKeysCount = cursorAfterApply?.seenKeys?.size ?: 0,
            expectedDeltaEatKeysCount = expectedTimestampTieKeys.size,
            coversAllDeltaEats = coversAll,
            missingEatIds = missingEatIds,
            coversBlacklistedRows = keysForEatIds(blacklistedIds).all { it in appliedKeys },
            coversDuplicateRows = keysForEatIds(duplicateIds).all { it in appliedKeys },
            coversTutorialRows = keysForEatIds(tutorialIds).all { it in appliedKeys },
            cursorUnchangedDuringPropose = cursorAfterPropose == null,
            secondProposeProposalProduced = secondOutcome.proposal != null,
            secondProposeMessage = secondOutcome.message,
            secondProposeUnprocessedDelta = secondStatus.unprocessedEats,
            afterUndoCursorRestored = cursorAfterUndo == null,
        )
    }

    private fun isBlacklistedEvent(event: StoredEatEvent, blacklist: Collection<String>): Boolean {
        val terms = normalizeBlacklistTerms(blacklist)
        val values = ArrayList<String>()
        values += event.title
        event.evidence?.let { evidence ->
            values += evidence.description
            values += evidence.tags
            values += evidence.categories
            values += evidence.platformContext
        }
        return values.any { matchesBlacklist(it, terms) }
    }

    // ---------------------------------------------------------------------
    // Expected entities / duplicate groups
    // ---------------------------------------------------------------------

    private fun analyzeExpectedEntities(
        fixture: Fixture,
        core: EntityGraphCore,
        graph: PassOutcome,
        fallback: PassOutcome,
    ): List<ExpectedEntityReport> {
        val fallbackClusters = fallback.clusters.clusters
        return fixture.expectedEntities.map { expected ->
            val normalized = EntityTextPolicy.normalizeName(expected.entity)
            val exactRows = core.entitiesByNormalizedName(expected.entity, limit = 32)
            val linkedEntities = graph.links.flatten().filter { link ->
                linkMatchesExpected(core, link, normalized)
            }.distinctBy { it.entityId }
            val linkedIds = linkedEntities.map { it.entityId }.distinct().sorted()
            val linkedIdSet = linkedIds.toSet()
            val linkedNames = linkedEntities.map { it.name }.distinct()
            val linkedKinds = linkedEntities.map { it.kind }.distinct()
            val seedPresent = exactRows.isNotEmpty() || linkedIds.isNotEmpty()
            val seedMatchIds = (exactRows.map { it.id } + linkedIds).distinct().sorted()
            val seedMatchNames = (exactRows.map { it.name } + linkedNames).distinct()
            val recoveryLocations = LinkedHashSet<String>()
            val matchingClusters = LinkedHashMap<String, TopicClusterResult>()
            for (cluster in graph.clusters.clusters) {
                var matched = cluster.matchedEntityIds.any { it in linkedIdSet }
                if (labelMatchesExpected(cluster.topic, expected.entity)) {
                    recoveryLocations += "topic:${cluster.topic} (${cluster.provenance})"
                    matched = true
                }
                if (labelMatchesExpected(cluster.normalizedTopic, expected.entity)) {
                    recoveryLocations += "normalizedTopic:${cluster.normalizedTopic} (${cluster.provenance})"
                    matched = true
                }
                for (alias in cluster.aliases) {
                    if (labelMatchesExpected(alias, expected.entity)) {
                        recoveryLocations += "alias:$alias (${cluster.provenance})"
                        matched = true
                    }
                }
                cluster.subcategory?.takeIf { labelMatchesExpected(it, expected.entity) }?.let {
                    recoveryLocations += "subcategory:$it (${cluster.provenance})"
                    matched = true
                }
                if (matched) matchingClusters[cluster.topic] = cluster
            }
            val categoriesFound = matchingClusters.values.map { it.category }.distinct().sorted()
            val categoryMatched = matchingClusters.values.any { it.category == expected.category }
            val fallbackLocations = LinkedHashSet<String>()
            for (cluster in fallbackClusters) {
                if (labelMatchesExpected(cluster.topic, expected.entity) ||
                    labelMatchesExpected(cluster.normalizedTopic, expected.entity)
                ) {
                    fallbackLocations += "topic:${cluster.topic} (${cluster.provenance})"
                }
                for (alias in cluster.aliases) {
                    if (labelMatchesExpected(alias, expected.entity)) {
                        fallbackLocations += "alias:$alias (${cluster.provenance})"
                    }
                }
                cluster.subcategory?.takeIf { labelMatchesExpected(it, expected.entity) }?.let {
                    fallbackLocations += "subcategory:$it (${cluster.provenance})"
                }
            }
            ExpectedEntityReport(
                entity = expected.entity,
                expectedCategory = expected.category,
                normalizedName = normalized,
                exactNormalizedNamePresent = exactRows.isNotEmpty(),
                exactRowCount = exactRows.size,
                seedEntityPresent = seedPresent,
                seedMatchIds = seedMatchIds,
                seedMatchNames = seedMatchNames,
                linked = linkedIds.isNotEmpty(),
                linkedEntityIds = linkedIds,
                linkedNames = linkedNames,
                linkedKinds = linkedKinds,
                clusterTopics = matchingClusters.keys.toList(),
                categoriesFound = categoriesFound,
                categoryMatched = categoryMatched,
                recoveredWithoutGraphLink = linkedIds.isEmpty() && recoveryLocations.isNotEmpty(),
                recoveryLocations = recoveryLocations.toList(),
                recoveredInNoGraphFallback = fallbackLocations.isNotEmpty(),
                fallbackRecoveryLocations = fallbackLocations.toList(),
            )
        }
    }

    private fun seedEntityMatches(
        core: EntityGraphCore,
        expectedName: String,
        normalized: String,
    ): List<EntityRecord> {
        val exact = core.entitiesByNormalizedName(expectedName, limit = 32)
        val ftsMatches = core.searchEntities(expectedName, limit = 64)
            .map { it.entity }
            .filter { entity ->
                val name = entity.normalizedName
                name == normalized || name.startsWith("$normalized ") ||
                    entity.aliases.any { alias ->
                        val a = EntityTextPolicy.normalizeName(alias)
                        a == normalized || a.startsWith("$normalized ")
                    }
            }
        return (exact + ftsMatches).distinctBy { it.id }
    }

    private fun linkMatchesExpected(
        core: EntityGraphCore,
        link: LinkedEntity,
        expectedNormalized: String,
    ): Boolean {
        if (normalizedNameMatches(link.normalizedName, expectedNormalized)) return true
        val row = core.entityById(link.entityId) ?: return false
        if (normalizedNameMatches(row.normalizedName, expectedNormalized)) return true
        return row.aliases.any { alias ->
            normalizedNameMatches(EntityTextPolicy.normalizeName(alias), expectedNormalized)
        }
    }

    private fun normalizedNameMatches(actual: String, expectedNormalized: String): Boolean =
        actual == expectedNormalized || actual.startsWith("$expectedNormalized ")

    private fun labelMatchesExpected(label: String, expectedName: String): Boolean {
        if (label.isBlank()) return false
        val expectedNormalized = EntityTextPolicy.normalizeName(expectedName)
        if (expectedNormalized.isEmpty()) return false
        val normalized = EntityTextPolicy.normalizeName(label)
        if (normalizedNameMatches(normalized, expectedNormalized)) return true
        if (normalizedNameMatches(expectedNormalized, normalized) && normalized.length >= 3) return true
        return MenuTopicPolicy.sameInterest(label, expectedName)
    }

    private fun analyzeDuplicateGroups(
        fixture: Fixture,
        graphClusters: List<TopicClusterResult>,
        fallbackClusters: List<TopicClusterResult>,
    ): List<DuplicateGroupReport> {
        val eventsByTitle = fixture.events.associateBy { it.title }
        return fixture.duplicateGroups.map { titles ->
            val eatIds = titles.mapNotNull { title -> eventsByTitle[title]?.videoId }
            fun owners(clusters: List<TopicClusterResult>): List<TopicClusterResult> =
                if (eatIds.isEmpty()) {
                    emptyList()
                } else {
                    clusters.filter { cluster -> eatIds.all { it in cluster.sourceEatIds } }
                }
            val graphOwners = owners(graphClusters)
            val primary = graphOwners.singleOrNull()
            val fallbackOwners = owners(fallbackClusters)
            val fallbackPrimary = fallbackOwners.singleOrNull()
            DuplicateGroupReport(
                titles = titles,
                eatIds = eatIds,
                clusterCount = graphOwners.size,
                foldedIntoOneCluster = graphOwners.size == 1,
                clusterTopic = primary?.topic,
                clusterSupport = primary?.support,
                clusterProvenance = primary?.provenance,
                clusterSourceEatIds = primary?.sourceEatIds.orEmpty(),
                groupMergedEatIds = if (graphOwners.size == 1) eatIds else emptyList(),
                fallbackClusterCount = fallbackOwners.size,
                fallbackFoldedIntoOneCluster = fallbackOwners.size == 1,
                fallbackClusterTopic = fallbackPrimary?.topic,
                fallbackClusterSupport = fallbackPrimary?.support,
                fallbackClusterSourceEatIds = fallbackPrimary?.sourceEatIds.orEmpty(),
            )
        }
    }

    // ---------------------------------------------------------------------
    // Determinism
    // ---------------------------------------------------------------------

    private fun determinismAudit(
        scenario: String,
        run1: PassOutcome,
        run2: PassOutcome,
    ): DeterminismAudit {
        val p1ops = run1.proposal.ops
        val p2ops = run2.proposal.ops
        val digest1 = deterministicDigest(run1)
        val digest2 = deterministicDigest(run2)
        return DeterminismAudit(
            scenario = scenario,
            clustersEqual = run1.clusters == run2.clusters,
            proposalOpsEqual = p1ops == p2ops,
            proposalOpsOrderEqual = p1ops.map { it.type to it.itemId } ==
                p2ops.map { it.type to it.itemId },
            weightsEqual = p1ops.map { it.weight } == p2ops.map { it.weight } &&
                run1.clusters.clusters.map { it.weight } == run2.clusters.clusters.map { it.weight },
            cursorEqual = run1.cursorAfterApply == run2.cursorAfterApply &&
                run1.proposal.proposedCursor == run2.proposal.proposedCursor,
            appliedMenuEqual = run1.menuAfterApply.menuItems == run2.menuAfterApply.menuItems,
            undoMenuEqual = run1.menuAfterUndo.menuItems == run2.menuAfterUndo.menuItems,
            proposalEqualIgnoringElapsed = run1.proposal.copy(
                diagnostics = run1.proposal.diagnostics.copy(elapsedMs = 0),
            ) == run2.proposal.copy(
                diagnostics = run2.proposal.diagnostics.copy(elapsedMs = 0),
            ),
            digestRun1 = digest1,
            digestRun2 = digest2,
        )
    }

    private fun deterministicDigest(run: PassOutcome): String {
        val canonical = buildJsonObject {
            putJsonArray("clusters") {
                for (cluster in run.clusters.clusters) add(clusterJson(cluster))
            }
            putJsonObject("proposal") {
                put("id", run.proposal.id)
                put("trigger", run.proposal.trigger)
                put("createdAtMs", run.proposal.createdAtMs)
                put("baseMenuHash", run.proposal.baseMenuHash)
                put("proposedCursor", cursorJson(run.proposal.proposedCursor))
                putJsonArray("ops") {
                    for (op in run.proposal.ops) add(opJson(op))
                }
            }
            putJsonArray("appliedMenuItems") {
                for (item in run.menuAfterApply.menuItems) add(menuItemJson(item))
            }
            putJsonArray("undoMenuItems") {
                for (item in run.menuAfterUndo.menuItems) add(menuItemJson(item))
            }
        }.toString()
        return StableHash.sha256(canonical)
    }

    // ---------------------------------------------------------------------
    // JSON serialization
    // ---------------------------------------------------------------------

    fun toJson(
        report: ComparisonReport,
        generatedAtUtc: String,
        sourceCommit: String,
    ): String {
        val graph = report.graphBaseline
        val fixtureRoot = report.fixture.root
        val beforeMetrics = fixtureRoot["baseline_metrics"]?.jsonObject
        val deviceSnapshot = fixtureRoot["device_cook_snapshot"]?.jsonObject
        val legacyRawMenu = fixtureRoot["baseline_pre_llm_deterministic"]?.jsonObject
            ?.get("menu_before_device")?.jsonArray
        val expectedPresent = report.expectedEntities.count { it.seedEntityPresent }
        val expectedAbsent = report.expectedEntities.count { it.seedAbsent }
        val seedPresentLinked = report.expectedEntities.count { it.seedEntityPresent && it.linked }
        val seedAbsentRecovered = report.expectedEntities.count {
            it.seedAbsent && (it.recoveredWithoutGraphLink || it.recoveredInNoGraphFallback)
        }
        val duplicatedFolded = report.duplicateGroups.count { it.foldedIntoOneCluster }
        val allDeterministic = report.graphBaselineDeterminism.passed &&
            report.graphEmptyDeterminism.passed && report.fallbackDeterminism.passed
        val graphAuditPass = graph.audits.hallucination.passed &&
            graph.audits.blacklist.cleanGenerated &&
            graph.audits.blacklist.cleanPostApplyUnprotected &&
            graph.audits.hierarchy.passed &&
            graph.audits.protectedUndo.passed &&
            graph.audits.cursor.passed
        val emptyAuditPass = report.graphEmpty.audits.hallucination.passed &&
            report.graphEmpty.audits.blacklist.cleanGenerated &&
            report.graphEmpty.audits.blacklist.cleanPostApplyUnprotected &&
            report.graphEmpty.audits.hierarchy.passed &&
            report.graphEmpty.audits.protectedUndo.passed &&
            report.graphEmpty.audits.cursor.passed
        val fallbackAuditPass = report.fallback.audits.hallucination.passed &&
            report.fallback.audits.blacklist.cleanGenerated &&
            report.fallback.audits.blacklist.cleanPostApplyUnprotected &&
            report.fallback.audits.hierarchy.passed &&
            report.fallback.audits.protectedUndo.passed &&
            report.fallback.audits.cursor.passed

        val root = buildJsonObject {
            put("schema", SCHEMA)
            put("generator", "com.example.feeder.benchmark.CookComparisonHarness")
            put("generated_at_utc", generatedAtUtc)
            put("source_commit", sourceCommit)
            putJsonObject("fixture") {
                put("file", FIXTURE_FILE)
                put("eats", report.fixture.events.size)
                put("blacklist", jsonMapList(report.fixture.blacklist))
                put("expected_entities", report.fixture.expectedEntities.size)
                put("duplicate_groups", report.fixture.duplicateGroups.size)
                put("tutorial_titles", report.fixture.tutorialTitles.size)
                put("blacklist_hit_titles", report.fixture.blacklistHitTitles.size)
            }
            putJsonObject("seed") {
                put("asset", SEED_ASSET_FILE)
                put("file_sha256", report.seedAssetSha256)
                put("entities", report.seedEntities)
                put("relations", report.seedRelations)
                put("seed_import_ms", report.seedImportMs)
            }
            putJsonObject("config") {
                put("fixed_now_ms", FIXED_NOW_MS)
                put("apply_now_ms", APPLY_NOW_MS)
                put("second_propose_now_ms", SECOND_PROPOSE_NOW_MS)
                put("undo_now_ms", UNDO_NOW_MS)
                put("graph_linker", "EntityLinker(core) defaults (maxResultsPerInput=8)")
                put("yake_config", "YakeKeyphraseConfig(topN=10) defaults")
                put("clustering", "TopicClusteringEngine defaults")
                put("baseline_menu", "MenuPolicy.sanitizeProfile -> MenuPolicy.migrateLegacyMenu on baseline_pre_llm_deterministic.menu_before_device")
                put("empty_menu_pass", true)
                put("warmed_up_host_jvm", true)
            }
            putJsonObject("before") {
                put("source", FIXTURE_FILE)
                put("phase_zero_runtime_models_present", true)
                put("phase_zero_device_snapshot_installed", true)
                put("fixture_level_llm_execution_captured", false)
                put("note", "Phase 0 captured the prior on-device Cook menu snapshot (with Qwen/ONNX model files installed on the device) but did not run the fixture through the LLM. Phase 4 AutoCook is scored on the same fixture/labels; Phase 4 runs with zero model files/runtime.")
                putJsonObject("baseline_metrics") {
                    beforeMetrics?.forEach { (key, value) -> putJsonValue(key, jsonPrimitiveValue(value)) }
                }
                putJsonObject("device_cook_snapshot") {
                    putJsonValue("device_total_eats_before", deviceSnapshot?.optInt("device_total_eats_before"))
                    putJsonValue(
                        "last_cook_at",
                        deviceSnapshot?.get("last_cook_at")?.jsonPrimitive?.content?.toLongOrNull(),
                    )
                    putJsonValue("last_cook_change", deviceSnapshot?.get("last_cook_change"))
                    putJsonValue("menu_after_cook", deviceSnapshot?.get("menu_after_cook"))
                }
                putJsonArray("legacy_menu_before_device") {
                    for (item in legacyRawMenu.orEmpty()) add(item)
                }
                putJsonArray("legacy_snapshot_blacklist_leakage") {
                    for (hit in report.rawLegacyMenuBlacklistHits) add(JsonPrimitive(hit))
                }
                put("legacy_snapshot_blacklist_leakage_count", report.rawLegacyMenuBlacklistHits.size)
            }
            val duplicateTotal = report.duplicateGroups.size
            val graphDuplicateFolded = report.duplicateGroups.count { it.foldedIntoOneCluster }
            val fallbackDuplicateFolded = report.duplicateGroups.count { it.fallbackFoldedIntoOneCluster }
            putJsonObject("after") {
                putJsonObject("graph_baseline_menu") {
                    putPassOutcome(graph, graphDuplicateFolded, duplicateTotal)
                }
                putJsonObject("graph_empty_menu") {
                    putPassOutcome(report.graphEmpty, graphDuplicateFolded, duplicateTotal)
                }
                putJsonObject("no_graph_fallback") {
                    putPassOutcome(report.fallback, fallbackDuplicateFolded, duplicateTotal)
                }
            }
            putJsonObject("stage_latencies_ms") {
                put("seedImportMs", report.seedImportMs)
                put("entityLinkMs", graph.timings.entityLinkMs)
                put("yakeMs", graph.timings.yakeMs)
                put("clusterMs", graph.timings.clusterMs)
                put("proposeMs", graph.timings.proposeMs)
                put("applyMs", graph.timings.applyMs)
                put("undoMs", graph.timings.undoMs)
                put("totalPipelineMs", graph.timings.totalPipelineMs)
                put("fallbackTotalMs", report.fallback.timings.totalPipelineMs)
                putJsonObject("empty_menu_pass") {
                    put("entityLinkMs", report.graphEmpty.timings.entityLinkMs)
                    put("yakeMs", report.graphEmpty.timings.yakeMs)
                    put("clusterMs", report.graphEmpty.timings.clusterMs)
                    put("proposeMs", report.graphEmpty.timings.proposeMs)
                    put("applyMs", report.graphEmpty.timings.applyMs)
                    put("undoMs", report.graphEmpty.timings.undoMs)
                    put("totalPipelineMs", report.graphEmpty.timings.totalPipelineMs)
                }
                putJsonObject("fallback_pass") {
                    put("yakeMs", report.fallback.timings.yakeMs)
                    put("clusterMs", report.fallback.timings.clusterMs)
                    put("proposeMs", report.fallback.timings.proposeMs)
                    put("applyMs", report.fallback.timings.applyMs)
                    put("undoMs", report.fallback.timings.undoMs)
                    put("totalPipelineMs", report.fallback.timings.totalPipelineMs)
                }
                put("targetMs", 2_000)
                put("withinBudget", graph.timings.totalPipelineMs < 2_000 &&
                    report.fallback.timings.totalPipelineMs < 2_000 &&
                    report.graphEmpty.timings.totalPipelineMs < 2_000)
            }
            putJsonArray("expected_entities") {
                for (entry in report.expectedEntities) add(expectedEntityJson(entry))
            }
            putJsonObject("expected_entity_summary") {
                put("total", report.expectedEntities.size)
                put("seed_present", expectedPresent)
                put("seed_absent", expectedAbsent)
                put("seed_present_linked", seedPresentLinked)
                put("seed_absent_recovered_via_residual_topics_or_subcategories", seedAbsentRecovered)
                put("seed_absent_recovered_locations", jsonMapList(
                    report.expectedEntities
                        .filter { it.seedAbsent }
                        .map { entry ->
                            "${entry.entity}: " +
                                (entry.recoveryLocations + entry.fallbackRecoveryLocations)
                                    .distinct().joinToString(", ").ifEmpty { "not recovered" }
                        },
                ))
            }
            putJsonArray("duplicate_groups") {
                for (group in report.duplicateGroups) add(duplicateGroupJson(group))
            }
            putJsonObject("duplicate_group_summary") {
                put("total", report.duplicateGroups.size)
                put("folded_into_one_cluster", duplicatedFolded)
                put("all_clean", duplicatedFolded == report.duplicateGroups.size)
                put(
                    "fallback_folded_into_one_cluster",
                    report.duplicateGroups.count { it.fallbackFoldedIntoOneCluster },
                )
                put(
                    "fallback_groups_with_single_residual_unit",
                    report.duplicateGroups.count {
                        it.fallbackFoldedIntoOneCluster && (it.fallbackClusterSupport ?: 0) == 1
                    },
                )
                put(
                    "note",
                    "Graph mode folds all 5 groups into one evidence unit (support 1 for each " +
                        "duplicate pair; Minecraft cluster support 3 including the non-duplicate " +
                        "castle/tutorial eats). Fallback mode (no graph entity hints) still places " +
                        "all 5 pairs in one cluster, but the Signalis pair stays 2 residual units " +
                        "(mergedDuplicates=4) because duplicate hints rely on entity/title overlap.",
                )
            }
            putJsonObject("determinism") {
                put("graph_baseline_menu", determinismJson(report.graphBaselineDeterminism))
                put("graph_empty_menu", determinismJson(report.graphEmptyDeterminism))
                put("no_graph_fallback", determinismJson(report.fallbackDeterminism))
                put("all_passes_deterministic", allDeterministic)
            }
            putJsonObject("audit_summary") {
                put("graph_baseline_menu", passAuditJson(graph.audits))
                put("graph_empty_menu", passAuditJson(report.graphEmpty.audits))
                put("no_graph_fallback", passAuditJson(report.fallback.audits))
                put("graph_baseline_menu_all_passed", graphAuditPass)
                put("graph_empty_menu_all_passed", emptyAuditPass)
                put("no_graph_fallback_all_passed", fallbackAuditPass)
                put("legacy_snapshot_blacklist_leakage_count", report.rawLegacyMenuBlacklistHits.size)
                put(
                    "legacy_snapshot_note",
                    if (report.rawLegacyMenuBlacklistHits.isNotEmpty()) {
                        "Legacy cook_before.json snapshot rows contain a blacklisted subcategory " +
                            "(Fortnite). Migration promotes those rows to protected USER rows; " +
                            "AutoCook preserves protected user data and emits zero blacklisted " +
                            "terms in generated clusters/ops. The clean empty-menu pass has zero " +
                            "blacklist hits before/after apply."
                    } else {
                        "No legacy snapshot blacklist leakage present."
                    },
                )
            }
            putJsonObject("verdict") {
                put("zero_hallucinations", graph.audits.hallucination.passed)
                put("duplicate_groups_folded", duplicatedFolded == report.duplicateGroups.size)
                put("hierarchy_tutorial_clean", graph.audits.hierarchy.passed)
                put("blacklist_generated_clean", graph.audits.blacklist.cleanGenerated)
                put("blacklist_post_apply_unprotected_clean", graph.audits.blacklist.cleanPostApplyUnprotected)
                put("protected_rows_preserved", graph.audits.protectedUndo.passed)
                put("undo_restores_exact_menu", graph.audits.protectedUndo.undoRestoredExactMenuItems)
                put("cursor_covers_all_30_delta_eats", graph.audits.cursor.coversAllDeltaEats)
                put("second_propose_no_op", !graph.audits.cursor.secondProposeProposalProduced &&
                    graph.audits.cursor.secondProposeUnprocessedDelta == 0)
                put("deterministic", allDeterministic)
                put("latency_under_2000ms", graph.timings.totalPipelineMs < 2_000)
                put("fallback_latency_under_2000ms", report.fallback.timings.totalPipelineMs < 2_000)
                put("all_graph_baseline_audits_passed", graphAuditPass)
                put("all_graph_empty_audits_passed", emptyAuditPass)
                put("all_fallback_audits_passed", fallbackAuditPass)
            }
        }
        return Json { prettyPrint = true }.encodeToString(JsonElement.serializer(), root)
    }

    private fun JsonObjectBuilder.putPassOutcome(
        pass: PassOutcome,
        duplicateFoldedCount: Int,
        duplicateTotal: Int,
    ) {
        put("scenario", pass.scenario)
        put("graph_available", pass.useGraph)
        put("initial_menu_item_count", pass.initialMenu.menuItems.size)
        put("initial_menu_items", jsonArrayOfMenuItems(pass.initialMenu.menuItems))
        put("cluster_count", pass.clusters.clusters.size)
        put("clusters", jsonArrayOfClusters(pass.clusters.clusters))
        putJsonObject("diagnostics") {
            put("graphAvailable", pass.proposal.diagnostics.graphAvailable)
            put("deltaEatCount", pass.proposal.diagnostics.deltaEatCount)
            put("skippedAlreadyProcessed", pass.proposal.diagnostics.skippedAlreadyProcessed)
            put("filteredBlacklistEats", pass.clusters.diagnostics.filteredBlacklistEats)
            put("filteredBlacklistTopics", pass.clusters.diagnostics.filteredBlacklistTopics)
            put("mergedDuplicates", pass.clusters.diagnostics.mergedDuplicates)
            put("collapsedAliases", pass.clusters.diagnostics.collapsedAliases)
            put("tutorialEatsTagged", pass.clusters.diagnostics.tutorialEatsTagged)
            put("proposeElapsedMs", pass.proposal.diagnostics.elapsedMs)
        }
        putJsonObject("proposal") {
            put("id", pass.proposal.id)
            put("trigger", pass.proposal.trigger)
            put("createdAtMs", pass.proposal.createdAtMs)
            put("baseMenuHash", pass.proposal.baseMenuHash)
            put("opCount", pass.proposal.ops.size)
            put("ops", jsonArrayOfOps(pass.proposal.ops))
            put("summary", jsonMapList(pass.proposal.summary))
            put("skipped", jsonMapList(pass.proposal.skipped))
            put("proposedCursor", cursorJson(pass.proposal.proposedCursor))
            put("protectedItemIds", jsonMapList(pass.proposal.protectedItemIds))
            put("diagnostics", jsonMap(pass.proposal.diagnosticsAsMap()))
        }
        putJsonObject("apply") {
            put("status", pass.applyResult.status.name)
            put("applied", pass.applyResult.applied)
            put("opsApplied", pass.applyResult.opsApplied)
            put("added", pass.applyResult.added)
            put("updated", pass.applyResult.updated)
            put("merged", pass.applyResult.merged)
            put("removed", pass.applyResult.removed)
            put("message", pass.applyResult.message)
            put("appliedMenuItemCount", pass.menuAfterApply.menuItems.size)
            put("appliedMenuItems", jsonArrayOfMenuItems(pass.menuAfterApply.menuItems))
            put("committedCursor", cursorJson(pass.cursorAfterApply))
        }
        putJsonObject("second_propose_after_apply") {
            put("proposal_produced", pass.secondOutcome.proposal != null)
            put("decision", pass.secondOutcome.decision.toString())
            put("message", pass.secondOutcome.message)
            put("unprocessed_delta", pass.secondStatus.unprocessedEats)
            put("total_eats", pass.secondStatus.totalEats)
        }
        putJsonObject("undo") {
            put("undone", pass.undoResult.undone)
            put("message", pass.undoResult.message)
            put("second_undo_noop", !pass.secondUndoResult.undone)
            put("menu_item_count_after_undo", pass.menuAfterUndo.menuItems.size)
            put("restored_cursor", cursorJson(pass.cursorAfterUndo))
            put("menu_items_after_undo", jsonArrayOfMenuItems(pass.menuAfterUndo.menuItems))
        }
        putJsonObject("timings_ms") {
            put("entityLinkMs", pass.timings.entityLinkMs)
            put("yakeMs", pass.timings.yakeMs)
            put("clusterMs", pass.timings.clusterMs)
            put("proposeMs", pass.timings.proposeMs)
            put("applyMs", pass.timings.applyMs)
            put("undoMs", pass.timings.undoMs)
            put("totalPipelineMs", pass.timings.totalPipelineMs)
        }
        putJsonObject("audits") {
            put("hallucination", hallucinationJson(pass.audits.hallucination))
            put("blacklist", blacklistJson(pass.audits.blacklist))
            put("hierarchy", hierarchyJson(pass.audits.hierarchy))
            put("protected_undo", protectedUndoJson(pass.audits.protectedUndo))
            put("cursor", cursorAuditJson(pass.audits.cursor))
        }
        putJsonObject("metrics") {
            put("menu_item_count_after_apply", pass.menuAfterApply.menuItems.size)
            put("cluster_count", pass.clusters.clusters.size)
            put("proposal_op_count", pass.proposal.ops.size)
            put(
                "duplicate_merge_accuracy",
                if (duplicateTotal > 0) duplicateFoldedCount.toDouble() / duplicateTotal.toDouble() else 0.0,
            )
            put("duplicate_folded_groups", duplicateFoldedCount)
            put("duplicate_total_groups", duplicateTotal)
            put("duplicate_unit_merges", pass.clusters.diagnostics.mergedDuplicates)
            put("real_entity_precision", if (pass.audits.hallucination.missingEntityIds.isEmpty() &&
                pass.audits.hallucination.unalignedEntitySpans.isEmpty()
            ) 1.0 else 0.0)
            put("hallucinations", pass.audits.hallucination.missingEntityIds.size +
                pass.audits.hallucination.unalignedEntitySpans.size +
                pass.audits.hallucination.ungroundedClusterLabels.size +
                pass.audits.hallucination.ungroundedOpLabels.size)
            put("blacklist_generated_hits", pass.audits.blacklist.clusterHits.size +
                pass.audits.blacklist.opHits.size)
            put("blacklist_post_apply_unprotected_hits", pass.audits.blacklist.postApplyUnprotectedHits.size)
            put("blacklist_post_apply_menu_hits_total", pass.audits.blacklist.postApplyMenuHits.size)
            put("blacklist_post_apply_protected_hits", pass.audits.blacklist.postApplyProtectedHits.size)
            put("protected_rows_preserved", pass.audits.protectedUndo.protectedPreservedAfterApply)
            put("undo_restored_exact_menu", pass.audits.protectedUndo.undoRestoredExactMenuItems)
            put("cursor_seen_keys", pass.audits.cursor.seenKeysCount)
            put("total_pipeline_ms", pass.timings.totalPipelineMs)
        }
    }

    private fun com.example.feeder.menu.CookProposal.diagnosticsAsMap(): Map<String, Any?> = linkedMapOf(
        "elapsedMs" to diagnostics.elapsedMs,
        "graphAvailable" to diagnostics.graphAvailable,
        "deltaEatCount" to diagnostics.deltaEatCount,
        "skippedAlreadyProcessed" to diagnostics.skippedAlreadyProcessed,
        "filteredBlacklistEats" to diagnostics.filteredBlacklistEats,
        "filteredBlacklistTopics" to diagnostics.filteredBlacklistTopics,
        "mergedDuplicates" to diagnostics.mergedDuplicates,
        "collapsedAliases" to diagnostics.collapsedAliases,
        "tutorialEatsTagged" to diagnostics.tutorialEatsTagged,
    )

    private fun jsonArrayOfClusters(clusters: List<TopicClusterResult>): JsonArray =
        buildJsonArray { for (cluster in clusters) add(clusterJson(cluster)) }

    private fun clusterJson(cluster: TopicClusterResult): JsonObject = buildJsonObject {
        put("topic", cluster.topic)
        put("normalizedTopic", cluster.normalizedTopic)
        put("category", cluster.category)
        putJsonValue("subcategory", cluster.subcategory)
        put("support", cluster.support)
        put("weight", cluster.weight)
        put("matchedEntityIds", jsonMapList(cluster.matchedEntityIds))
        put("aliases", jsonMapList(cluster.aliases))
        put("sourceEatIds", jsonMapList(cluster.sourceEatIds))
        put("provenance", cluster.provenance)
        put("protectedMatch", cluster.protectedMatch)
    }

    private fun jsonArrayOfOps(ops: List<com.example.feeder.menu.CookMenuOp>): JsonArray =
        buildJsonArray { for (op in ops) add(opJson(op)) }

    private fun opJson(op: com.example.feeder.menu.CookMenuOp): JsonObject = buildJsonObject {
        put("type", op.type.name)
        put("itemId", op.itemId)
        put("topic", op.topic)
        put("category", op.category)
        put("subcategory", op.subcategory)
        put("aliases", jsonMapList(op.aliases))
        put("weight", op.weight)
        put("supportDelta", op.supportDelta)
        put("mergeIds", jsonMapList(op.mergeIds))
        put("sourceEatIds", jsonMapList(op.sourceEatIds))
        put("reason", op.reason)
        put("protectedRow", op.protectedRow)
    }

    private fun jsonArrayOfMenuItems(items: List<StoredMenuItem>): JsonArray =
        buildJsonArray { for (item in items) add(menuItemJson(item)) }

    private fun menuItemJson(item: StoredMenuItem): JsonObject = buildJsonObject {
        put("id", item.id)
        put("topic", item.topic)
        put("weight", item.weight)
        put("source", item.source)
        put("aliases", jsonMapList(item.aliases))
        put("eatCount", item.eatCount)
        put("lastEaten", item.lastEaten)
        put("category", item.category)
        put("categorySource", item.categorySource)
        put("subcategory", item.subcategory)
        put("support", item.support)
        put("portion", item.portion)
        put("locked", item.locked)
        put("protected", MenuPolicy.isProtected(item))
    }

    private fun cursorJson(cursor: CookCursor?): JsonElement {
        if (cursor == null) return JsonNull
        return buildJsonObject {
            put("timestamp", cursor.timestamp)
            put("pageUrl", cursor.pageUrl)
            put("seenKeys", jsonMapList(cursor.seenKeys))
            put("seenKeysCount", cursor.seenKeys.size)
        }
    }

    private fun expectedEntityJson(entry: ExpectedEntityReport): JsonObject = buildJsonObject {
        put("entity", entry.entity)
        put("expected_category", entry.expectedCategory)
        put("normalized_name", entry.normalizedName)
        put("exact_normalized_name_in_seed", entry.exactNormalizedNamePresent)
        put("exact_row_count", entry.exactRowCount)
        put("seed_present", entry.seedEntityPresent)
        put("seed_absent", entry.seedAbsent)
        put("seed_match_ids", jsonMapList(entry.seedMatchIds))
        put("seed_match_names", jsonMapList(entry.seedMatchNames))
        put("linked", entry.linked)
        put("linked_entity_ids", jsonMapList(entry.linkedEntityIds))
        put("linked_names", jsonMapList(entry.linkedNames))
        put("linked_kinds", jsonMapList(entry.linkedKinds))
        put("cluster_topics", jsonMapList(entry.clusterTopics))
        put("categories_found", jsonMapList(entry.categoriesFound))
        put("category_matched", entry.categoryMatched)
        put("recovered_without_graph_link", entry.recoveredWithoutGraphLink)
        put("recovery_locations", jsonMapList(entry.recoveryLocations))
        put("recovered_in_no_graph_fallback", entry.recoveredInNoGraphFallback)
        put("fallback_recovery_locations", jsonMapList(entry.fallbackRecoveryLocations))
    }

    private fun duplicateGroupJson(group: DuplicateGroupReport): JsonObject = buildJsonObject {
        put("titles", jsonMapList(group.titles))
        put("eat_ids", jsonMapList(group.eatIds))
        put("cluster_count", group.clusterCount)
        put("folded_into_one_cluster", group.foldedIntoOneCluster)
        putJsonValue("cluster_topic", group.clusterTopic)
        putJsonValue("cluster_support", group.clusterSupport)
        putJsonValue("cluster_provenance", group.clusterProvenance)
        put("cluster_source_eat_ids", jsonMapList(group.clusterSourceEatIds))
        put("group_merged_eat_ids", jsonMapList(group.groupMergedEatIds))
        put("fallback_cluster_count", group.fallbackClusterCount)
        put("fallback_folded_into_one_cluster", group.fallbackFoldedIntoOneCluster)
        putJsonValue("fallback_cluster_topic", group.fallbackClusterTopic)
        putJsonValue("fallback_cluster_support", group.fallbackClusterSupport)
        put("fallback_cluster_source_eat_ids", jsonMapList(group.fallbackClusterSourceEatIds))
    }

    private fun determinismJson(audit: DeterminismAudit): JsonObject = buildJsonObject {
        put("scenario", audit.scenario)
        put("clusters_equal", audit.clustersEqual)
        put("proposal_ops_equal", audit.proposalOpsEqual)
        put("proposal_ops_order_equal", audit.proposalOpsOrderEqual)
        put("weights_equal", audit.weightsEqual)
        put("cursor_equal", audit.cursorEqual)
        put("applied_menu_equal", audit.appliedMenuEqual)
        put("undo_menu_equal", audit.undoMenuEqual)
        put("proposal_equal_ignoring_elapsed", audit.proposalEqualIgnoringElapsed)
        put("digest_run_1", audit.digestRun1)
        put("digest_run_2", audit.digestRun2)
        put("digests_equal", audit.digestsEqual)
        put("passed", audit.passed)
    }

    private fun passAuditJson(audits: PassAudits): JsonObject = buildJsonObject {
        put("hallucination", hallucinationJson(audits.hallucination))
        put("blacklist", blacklistJson(audits.blacklist))
        put("hierarchy", hierarchyJson(audits.hierarchy))
        put("protected_undo", protectedUndoJson(audits.protectedUndo))
        put("cursor", cursorAuditJson(audits.cursor))
        put("all_passed", audits.hallucination.passed &&
            audits.blacklist.cleanGenerated && audits.blacklist.cleanPostApplyUnprotected &&
            audits.hierarchy.passed && audits.protectedUndo.passed && audits.cursor.passed)
    }

    private fun hallucinationJson(audit: HallucinationAudit): JsonObject = buildJsonObject {
        put("matched_entity_id_references", audit.matchedEntityIdReferences)
        put("unique_matched_entity_ids", audit.uniqueMatchedEntityIds)
        put("missing_entity_ids_in_seed", jsonMapList(audit.missingEntityIds))
        put("unaligned_entity_spans", jsonMapList(audit.unalignedEntitySpans))
        put("cluster_labels_checked", audit.clusterLabelsChecked)
        put("ungrounded_cluster_labels", jsonMapList(audit.ungroundedClusterLabels))
        put("op_labels_checked", audit.opLabelsChecked)
        put("ungrounded_op_labels", jsonMapList(audit.ungroundedOpLabels))
        put("passed", audit.passed)
    }

    private fun blacklistJson(audit: BlacklistAudit): JsonObject = buildJsonObject {
        put("terms", jsonMapList(audit.terms))
        put("cluster_hits", jsonMapList(audit.clusterHits))
        put("alias_hits_in_clusters", jsonMapList(audit.clusterHits.filter { "alias=" in it }))
        put("subcategory_hits_in_clusters", jsonMapList(audit.clusterHits.filter { "subcategory=" in it }))
        put("op_hits", jsonMapList(audit.opHits))
        put("pre_apply_menu_hits", jsonMapList(audit.preApplyMenuHits))
        put("post_apply_menu_hits", jsonMapList(audit.postApplyMenuHits))
        put("post_apply_protected_hits", jsonMapList(audit.postApplyProtectedHits))
        put("post_apply_unprotected_hits", jsonMapList(audit.postApplyUnprotectedHits))
        put("raw_legacy_menu_hits", jsonMapList(audit.rawLegacyMenuHits))
        put("cluster_hits_count", audit.clusterHits.size)
        put("op_hits_count", audit.opHits.size)
        put("post_apply_menu_hits_count", audit.postApplyMenuHits.size)
        put("clean_generated_outputs", audit.cleanGenerated)
        put("clean_post_apply_unprotected", audit.cleanPostApplyUnprotected)
    }

    private fun hierarchyJson(audit: HierarchyAudit): JsonObject = buildJsonObject {
        put("total_clusters", audit.totalClusters)
        put("categories", JsonObject(audit.categories.mapValues { JsonPrimitive(it.value) }))
        put("invalid_topic_labels", jsonMapList(audit.invalidTopicLabels))
        put("invalid_category_labels", jsonMapList(audit.invalidCategoryLabels))
        put("invalid_subcategory_labels", jsonMapList(audit.invalidSubcategoryLabels))
        put("redundant_topic_category_subcategory", jsonMapList(audit.redundantTopicCategorySubcategory))
        put("url_domain_labels", jsonMapList(audit.urlDomainLabels))
        put("stopword_or_edition_labels", jsonMapList(audit.stopwordOrEditionLabels))
        put("tutorial_eats_tagged", audit.tutorialEatsTagged)
        put("tutorial_eat_ids", jsonMapList(audit.tutorialEatIds))
        put("tutorial_categories", JsonObject(
            audit.tutorialCategories.mapValues { JsonPrimitive(it.value) },
        ))
        put("tutorial_junk_labels", jsonMapList(audit.tutorialJunkLabels))
        put("passed", audit.passed)
    }

    private fun protectedUndoJson(audit: ProtectedUndoAudit): JsonObject = buildJsonObject {
        put("raw_legacy_row_count", audit.rawLegacyRowCount)
        put("migrated_legacy_protected_count", audit.migratedLegacyProtectedCount)
        put("migrated_legacy_all_protected", audit.migratedLegacyAllProtected)
        put("pre_apply_protected_count", audit.preApplyProtectedCount)
        put("ops_targeting_protected", audit.opsTargetingProtected)
        put("protected_preserved_after_apply", audit.protectedPreservedAfterApply)
        put("protected_items_changed", jsonMapList(audit.protectedItemsChanged))
        put("undo_applied", audit.undoApplied)
        put("undo_restored_exact_menu_items", audit.undoRestoredExactMenuItems)
        put("undo_restored_profile_ignoring_last_updated", audit.undoRestoredProfileIgnoringLastUpdated)
        put("second_undo_was_noop", audit.secondUndoWasNoOp)
        put("pending_cleared_after_apply", audit.pendingClearedAfterApply)
        put("checkpoint_cleared_after_apply", audit.checkpointClearedAfterApply)
        put("passed", audit.passed)
    }

    private fun cursorAuditJson(audit: CursorAudit): JsonObject = buildJsonObject {
        put("cursor_after_propose", cursorJson(audit.cursorAfterPropose))
        put("cursor_after_apply", cursorJson(audit.cursorAfterApply))
        put("cursor_after_undo", cursorJson(audit.cursorAfterUndo))
        put("proposed_cursor_matches_committed", audit.proposedCursorMatchesCommitted)
        put("seen_keys_count", audit.seenKeysCount)
        put("expected_delta_eat_keys_count", audit.expectedDeltaEatKeysCount)
        put("covers_all_delta_eats", audit.coversAllDeltaEats)
        put("missing_eat_ids", jsonMapList(audit.missingEatIds))
        put("covers_blacklisted_rows", audit.coversBlacklistedRows)
        put("covers_duplicate_rows", audit.coversDuplicateRows)
        put("covers_tutorial_rows", audit.coversTutorialRows)
        put("cursor_unchanged_during_propose", audit.cursorUnchangedDuringPropose)
        put("second_propose_proposal_produced", audit.secondProposeProposalProduced)
        put("second_propose_message", audit.secondProposeMessage)
        put("second_propose_unprocessed_delta", audit.secondProposeUnprocessedDelta)
        put("after_undo_cursor_restored", audit.afterUndoCursorRestored)
        put("passed", audit.passed)
    }

    private fun jsonMapList(values: Collection<*>): JsonArray = buildJsonArray {
        for (value in values) add(jsonValue(value))
    }

    private fun jsonValue(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is JsonElement -> value
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        else -> JsonPrimitive(value.toString())
    }

    private fun jsonPrimitiveValue(value: JsonElement): Any? = when (value) {
        is JsonNull -> null
        is JsonPrimitive -> when {
            value.isString -> value.content
            value.booleanOrNull != null -> value.booleanOrNull
            value.content.toLongOrNull() != null -> value.content.toLongOrNull()
            else -> value.content.toDoubleOrNull() ?: value.content
        }
        is JsonArray -> value.map { jsonValue(jsonPrimitiveValue(it)) }
        is JsonObject -> value.mapValues { jsonPrimitiveValue(it.value) }
    }

    private fun jsonMap(map: Map<String, Any?>): JsonObject = buildJsonObject {
        for ((key, value) in map) putJsonValue(key, value)
    }

    private fun JsonObjectBuilder.putJsonValue(key: String, value: Any?) {
        when (value) {
            null -> put(key, JsonNull)
            is JsonElement -> put(key, value)
            is Int -> put(key, value)
            is Long -> put(key, value)
            is Double -> put(key, value)
            is Boolean -> put(key, value)
            is String -> put(key, value)
            is Map<*, *> -> putJsonObject(key) {
                for ((k, v) in value) putJsonValue(k.toString(), v)
            }
            is List<*> -> putJsonArray(key) {
                for (item in value) add(jsonValue(item))
            }
            else -> put(key, value.toString())
        }
    }

    private fun JsonObject.optString(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.optInt(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.optDouble(key: String): Double? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()

    private val HIERARCHY_REJECT_TOKENS: Set<String> = setOf(
        "a", "an", "the", "and", "or", "but", "of", "to", "in", "on", "at", "by", "for",
        "with", "from", "as", "is", "are", "was", "were", "be", "it", "its", "this", "that",
        "tutorial", "tutorials", "guide", "guides", "how", "howto", "full", "album", "albums",
        "explained", "review", "reviews", "live", "gameplay", "walkthrough", "playthrough",
        "highlights", "reaction", "reactions", "trailer", "teaser", "official", "video",
        "videos", "audio", "episode", "episodes", "part", "parts", "story", "stories",
        "missed", "update", "updates", "news", "speculation", "release", "date", "dates",
        "edition", "deluxe", "remaster", "remastered", "version", "original", "classic",
        "classics", "complete", "special", "expanded", "soundtrack", "ost", "single", "ep",
        "lp", "instrumental", "karaoke", "cover", "remix", "mashup", "extended", "edit",
        "short", "shorts", "clip", "clips", "compilation", "speedrun", "stream", "streams",
    )

    private val EDITION_JUNK_LABELS: Set<String> = setOf(
        "tutorial", "tutorials", "guide", "guides", "how to", "howto", "full album",
        "album", "explained", "story missed", "the story you missed", "story", "review",
        "reviews", "live", "gameplay", "walkthrough", "playthrough", "highlights",
        "reaction", "update", "news", "trailer", "teaser", "official video",
        "official audio", "music video", "full story", "full episode", "full gameplay",
        "full movie", "episode", "part", "clip", "clips", "compilation", "boss fight",
        "no hit", "world record", "speedrun", "deep dive", "analysis", "essay",
        "secrets", "hidden secrets", "release date", "release date speculation",
        "date speculation", "endless synergy", "synergy build", "mode balatro",
        "endless mode balatro", "remastered", "deluxe edition", "special edition",
        "expanded edition", "anniversary edition", "explicit", "clean version",
    )
}
