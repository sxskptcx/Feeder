package com.example.feeder.ai

import com.example.feeder.menu.LabelPolicy
import com.example.feeder.util.StableHash
import com.example.feeder.evidence.EatEnrichmentPolicy
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.example.feeder.language.LanguagePolicy
import com.example.feeder.menu.MenuPolicy
import com.example.feeder.repository.FeedRepository
import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.EmbeddingTable
import com.example.feeder.storage.FeedStorage
import com.example.feeder.storage.StoredEatEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The local cook: explicit eats (never watchtime) become a compact embedding
 * digest or a short raw-eat fallback, one menu_rebuild call writes the menu,
 * and an optional polish call runs only for a large or messy menu.
 *
 * Automatic cooks are incremental: Kotlin matches new clusters to the existing
 * menu first and only unmatched clusters reach the LLM. Manual cooks always
 * snapshot ALL eats and do a full rebuild. Nothing changes in storage until the
 * user applies or accepts the pending [CookProposal].
 */
class CookService private constructor(
    context: Context,
    private val storage: FeedStorage,
    private val repository: FeedRepository,
) {

    enum class Trigger { MANUAL, AUTOMATIC }

    data class Status(
        val running: Boolean = false,
        val message: String = "",
        val error: String = "",
        val progress: CookPolicy.Progress? = null,
        val proposal: CookProposal? = null,
        val lastResult: CookApplyResult? = null,
        /** "manual" or "automatic" for the last/current cook. */
        val trigger: String = "",
        /** When an automatic result will apply itself (0 = no pending timer). */
        val autoApplyAt: Long = 0,
        /**
         * Watermark waiting for explicit user acknowledgment after a cook
         * found 0 applicable menu changes (cursor is NOT advanced silently).
         */
        val noOpCursor: CookCursor? = null,
    )

    private val appContext: Context = context.applicationContext
    private val textService = TextGenerationService.getInstance(appContext, storage)
    private val embeddingService = EmbeddingService.getInstance(appContext, storage)
    private val stateStore = CookStateStore(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(Status())
    val state: StateFlow<Status> = _state.asStateFlow()

    private val devPrefs = appContext.getSharedPreferences("ai_dev", Context.MODE_PRIVATE)
    private var job: Job? = null
    private var debounceJob: Job? = null
    private var autoApplyJob: Job? = null
    private var queryJob: Job? = null

    @Volatile
    private var foreground: Boolean = false

    private var startedAt: Long = 0

    /** Cancellation state owned by one task (cook or seed refresh), never shared. */
    private class TaskToken {
        @Volatile
        var cancelled: Boolean = false

        @Volatile
        var preserveCheckpoint: Boolean = false

        @Volatile
        var timedOut: Boolean = false

        fun cancel(preserve: Boolean = false) {
            preserveCheckpoint = preserve
            cancelled = true
        }

        fun timeout() {
            timedOut = true
            preserveCheckpoint = false
            cancelled = true
        }
    }

    /** Serializes model calls so [activeToken] always names the running task. */
    private val generationMutex = Mutex()

    @Volatile
    private var activeToken: TaskToken? = null

    @Volatile
    private var cookToken: TaskToken? = null

    @Volatile
    private var queryToken: TaskToken? = null

    init {
        restorePendingProposal()
    }

    // ------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------

    /** Starts a cook; a second tap while running is ignored. */
    @Synchronized
    fun cook(trigger: Trigger = Trigger.MANUAL) {
        if (job?.isActive == true) return
        val token = TaskToken()
        cookToken = token
        job = scope.launch { runCook(trigger, token, resume = null) }
    }

    /** Called by the feed after an eat: debounce, then maybe cook. */
    fun onEatRecorded() {
        foreground = true
        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(CookTriggerPolicy.DEBOUNCE_MS)
            maybeCookAutomatic()
        }
    }

    /** App-open entry point: restore work, then cook if policy says so. */
    fun onAppOpened() {
        foreground = true
        restorePendingProposal()
        scope.launch {
            migrateLegacyCursorIfNeeded()
            val pending = _state.value.proposal
            if (pending != null) {
                if (pending.trigger.equals(TRIGGER_AUTO, ignoreCase = true)) {
                    scheduleAutoApplyIfNeeded(pending)
                }
                return@launch
            }
            if (resumeCheckpointIfPresent()) return@launch
            maybeCookAutomatic()
        }
        maybeRefreshDiscoveryQueries()
    }

    /**
     * Keeps the AI-invented discovery queries fresh (6 h cooldown). Runs on the
     * same single-flight model, so it never overlaps a cook's generation.
     * Strict 2-4 word keyword validation runs in ModelOutputValidator and again
     * in QueryMixPolicy on read; FallbackQueryPolicy keeps discovery alive if
     * the model returns nothing valid.
     */
    fun maybeRefreshDiscoveryQueries(force: Boolean = false) {
        if (!QUERY_MODEL_SEEDS_ENABLED) return
        if (queryJob?.isActive == true) return
        val now = System.currentTimeMillis()
        val last = stateStore.readLastQueriesAt()
        if (!force && last > 0 && now - last < QUERY_REFRESH_MS) return
        val token = TaskToken()
        queryToken = token
        queryJob = scope.launch {
            try {
                if (token.cancelled) return@launch
                // Existing seed batches from older builds may predate the
                // cooldown timestamp: accept them as the current batch and
                // start the cooldown instead of regenerating on first open.
                if (!force && last == 0L && repository.discoveryQueries().isNotEmpty()) {
                    stateStore.writeLastQueriesAt(now)
                    Log.i(TAG, "Discovery seed refresh skipped: existing seed batch")
                    return@launch
                }
                // Same heat limit as the cook: never spin up the model on a hot phone
                // (the debug bypass lets testing force it while warm).
                if (!ignoreThermal() &&
                    (thermalStatus() >= CookTriggerPolicy.MAX_THERMAL_STATUS ||
                        batteryTempC() >= CookTriggerPolicy.MAX_BATTERY_TEMP_C)
                ) {
                    Log.d(TAG, "Discovery query refresh skipped: the device is warm")
                    return@launch
                }
                val modelStatus = textService.status()
                if (!modelStatus.modelInstalled) return@launch
                val allowedLanguages = repository.languageFilter()
                val enrichment = runCatching { storage.loadEatEnrichment() }
                    .getOrDefault(emptyList())
                    .associateBy { it.key }
                val recentEvidence = repository.getEatEvents()
                    .takeLast(QUERY_PROMPT_EATS)
                    .distinctBy { it.pageUrl }
                    .map { event ->
                        PromptEvidence.from(
                            event,
                            EatEnrichmentPolicy.overlay(event, enrichment),
                        )
                    }
                val view = PromptViewBuilder.build(
                    AiTask.RandomQueries,
                    PromptContext(
                        menu = repository.getUserProfile(),
                        evidence = recentEvidence,
                        blacklist = repository.getBlacklistedTopics(),
                        allowedLanguages = allowedLanguages,
                    ),
                    budgetChars = viewBudget(
                        modelStatus.queryContextTokens.takeIf { it > 0 }
                            ?: modelStatus.contextTokens,
                        AiTask.RandomQueries,
                    ),
                )
                when (val result = runTask(token, view, expectedGeneration = null)) {
                    is TaskResult.Success -> {
                        val output = result.output as? RandomQueriesOutput
                        if (output != null && output.queries.isNotEmpty()) {
                            // Drop confidently off-language seeds before they
                            // persist; proper nouns / unknown text pass.
                            val accepted = LanguagePolicy.filterAllowed(
                                output.queries,
                                allowedLanguages,
                            )
                            if (accepted.isEmpty()) {
                                Log.w(
                                    TAG,
                                    "Discovery query batch rejected: all ${output.queries.size} " +
                                        "queries were off-language for $allowedLanguages",
                                )
                            } else {
                                // Merge: a cancelled later attempt must not lose what
                                // an earlier one produced. The 6 h cooldown starts
                                // after the first accepted non-empty batch.
                                val total = repository.mergeDiscoveryQueries(accepted)
                                if (total > 0) {
                                    stateStore.writeLastQueriesAt(System.currentTimeMillis())
                                }
                                Log.i(
                                    TAG,
                                    "Discovery queries merged: ${accepted.size} " +
                                        "(of ${output.queries.size}, total $total)",
                                )
                            }
                        }
                    }
                    is TaskResult.Failure ->
                        Log.w(TAG, "Discovery query generation failed: ${result.reason}")
                }
            } finally {
                if (queryToken === token) {
                    queryToken = null
                    if (activeToken === token) activeToken = null
                }
            }
        }
    }

    /**
     * Automatic cooking: only new eats, only while the app is open, only when
     * the device is cool and the threshold is reached. No battery-percentage rule.
     */
    fun maybeCookAutomatic() {
        if (job?.isActive == true) return
        scope.launch {
            val events = repository.getEatEvents()
            val cursor = stateStore.readCursor()
            val pendingProposal = _state.value.proposal != null ||
                stateStore.readCheckpoint() != null
            val decision = CookTriggerPolicy.decide(
                CookTriggerPolicy.Input(
                    newEats = CookTriggerPolicy.newEats(events, cursor).size,
                    running = job?.isActive == true,
                    foreground = foreground,
                    modelInstalled = textService.status().modelInstalled,
                    thermalStatus = thermalStatus(),
                    batteryTempC = batteryTempC(),
                    lastCookAt = stateStore.readLastCookAt(),
                    nowMs = System.currentTimeMillis(),
                    ignoreThermal = ignoreThermal(),
                    pendingProposal = pendingProposal,
                ),
            )
            when (decision) {
                is CookTriggerPolicy.Decision.Ready -> cook(Trigger.AUTOMATIC)
                is CookTriggerPolicy.Decision.Blocked ->
                    Log.d(TAG, "Automatic cook skipped: ${decision.reason}")
            }
        }
    }

    /** Keeps the pending automatic result for review instead of applying it. */
    fun reviewPending() {
        autoApplyJob?.cancel()
        autoApplyJob = null
        _state.value = _state.value.copy(autoApplyAt = 0)
    }

    /** Applies the pending proposal (all topics and matched support) right now. */
    fun applyPending() {
        val pending = _state.value.proposal ?: return
        autoApplyJob?.cancel()
        autoApplyJob = null
        scope.launch {
            accept(
                pending,
                CookReview(acceptedTopics = CookReviewPolicy.allTopics(pending)),
            )
        }
    }

    /** User cancel: stop the current task and discard its checkpoint. */
    fun cancel() {
        cookToken?.cancel(preserve = false)
        queryToken?.cancel(preserve = false)
        activeToken?.cancel(preserve = false)
        textService.cancel()
    }

    fun discardProposal() {
        autoApplyJob?.cancel()
        autoApplyJob = null
        stateStore.writePendingProposal(null)
        _state.value = _state.value.copy(proposal = null, autoApplyAt = 0)
    }

    /**
     * Explicit user acknowledgment for a cook that produced 0 applicable
     * changes: only now is the cursor advanced past those eats.
     */
    fun acknowledgeNoOp() {
        val cursor = _state.value.noOpCursor ?: return
        val next = CookCursorPolicy.onAcknowledge(stateStore.readCursor(), cursor) ?: cursor
        stateStore.acknowledgeNoOpCursor(next)
        _state.value = _state.value.copy(
            noOpCursor = null,
            message = "Marked as seen",
            error = "",
        )
        Log.i(TAG, "No-op cook acknowledged; cursor advanced to ${cursor.encode()}")
    }

    /** Restores the previous cursor after an AI menu change is undone. */
    fun restoreCursor(cursor: CookCursor?) {
        val restored = CookCursorPolicy.onUndo(stateStore.readCursor(), cursor)
        stateStore.writeCursor(restored)
        _state.value = _state.value.copy(noOpCursor = null, proposal = null)
        Log.i(TAG, "Cook cursor restored on undo: ${restored?.encode() ?: "none"}")
    }

    /** Real delta count used by the Menu Cook card ("N new eats ready to cook"). */
    fun newEatCount(events: List<StoredEatEvent>): Int =
        CookTriggerPolicy.newEats(events, stateStore.readCursor()).size

    /**
     * Applies the reviewed menu. Called from the UI; the commit is atomic and
     * records one undoable ai_menu_changes entry (including matched support).
     */
    suspend fun accept(proposal: CookProposal, review: CookReview): CookApplyResult {
        val reviewedMenu = CookReviewPolicy.reviewedMenu(proposal, review)
        val supportDeltas = proposal.matchedSupport
        val vectors = buildTopicVectors(reviewedMenu)
        val previousCursor = stateStore.readCursor()
        val menuResult = if (reviewedMenu == null && supportDeltas.isEmpty()) {
            null
        } else {
            repository.applyMenuRebuild(
                reviewedMenu,
                repository.getBlacklistedTopics(),
                proposal.promptIds.lastOrNull() ?: AiTask.MenuRebuild.promptId.toString(),
                incremental = proposal.trigger.equals(TRIGGER_AUTO, ignoreCase = true),
                vectors = vectors,
                supportDeltas = supportDeltas,
                maxNewAdditions = proposal.maxNewAdditions,
                undoCursor = previousCursor,
            )
        }
        val message = when {
            menuResult == null -> "Menu unchanged"
            menuResult.changed -> {
                val parts = buildList {
                    if (menuResult.added > 0) add("${menuResult.added} added")
                    if (menuResult.updated > 0) add("${menuResult.updated} updated")
                    if (menuResult.removed > 0) add("${menuResult.removed} removed")
                    if (menuResult.keptExisting > 0) add("${menuResult.keptExisting} kept")
                }
                if (parts.isEmpty()) "Menu updated" else "Menu updated (${parts.joinToString(", ")})"
            }
            menuResult.keptExisting > 0 ->
                "Kept ${menuResult.keptExisting} item(s) already on your menu — nothing new to add"
            else -> "Menu already up to date"
        }
        val result = CookApplyResult(menuResult, message)
        // Keep semantic scoring in step with the accepted menu.
        runCatching { embeddingService.backfill() }
            .onFailure { Log.w(TAG, "Post-cook embedding backfill failed", it) }
        autoApplyJob?.cancel()
        autoApplyJob = null
        // Apply/Accept advances the cursor only now, atomically with clearing
        // the pending proposal; cancel/dismiss/error never advance it.
        val nextCursor = CookCursorPolicy.onApply(stateStore.readCursor(), proposal.cursor)
        stateStore.applyProposalCursor(nextCursor)
        if (proposal.cursor != null) {
            Log.i(TAG, "Cook cursor advanced on apply: ${proposal.cursor.encode()}")
        }
        _state.value = _state.value.copy(
            proposal = null,
            lastResult = result,
            autoApplyAt = 0,
            noOpCursor = null,
        )
        return result
    }

    /**
     * Embeds existing menu labels and proposed topic/subcategory labels so
     * [MenuRebuildPolicy] can merge reworded sub-hierarchies of the same
     * interest instead of creating duplicate rows. Missing models return an
     * empty map and the policy falls back to text matching.
     */
    private suspend fun buildTopicVectors(reviewedMenu: MenuRebuildOutput?): Map<String, FloatArray> {
        val currentItems = repository.getUserProfile().menuItems
        val labels = LinkedHashSet<String>()
        for (item in currentItems) {
            labels += item.topic
            labels += MenuPolicy.searchTopic(item)
            labels += item.subcategory
            if (item.subcategory.isNotBlank()) {
                labels += "${item.subcategory.trim()} ${item.topic.trim()}".trim()
            }
        }
        if (reviewedMenu != null) {
            for (item in reviewedMenu.items) {
                labels += item.topic
                labels += item.subcategory
                if (item.subcategory.isNotBlank()) {
                    labels += "${item.subcategory.trim()} ${item.topic.trim()}".trim()
                }
            }
        }
        val clean = labels.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) return emptyMap()
        val embedded = try {
            embeddingService.embedTexts(clean)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Topic embedding for menu merge failed; using text matching", error)
            null
        } ?: return emptyMap()
        val vectors = HashMap<String, FloatArray>()
        clean.forEachIndexed { index, label ->
            embedded.getOrNull(index)?.let { vector ->
                vectors[label] = vector
                vectors[LabelPolicy.canonicalLabel(label)] = vector
            }
        }
        return vectors
    }

    // ------------------------------------------------------------------
    // The pipeline
    // ------------------------------------------------------------------

    private suspend fun runCook(
        trigger: Trigger,
        token: TaskToken,
        resume: CookCheckpoint?,
    ) {
        startedAt = resume?.startedAt ?: System.currentTimeMillis()
        publish(
            Status(
                running = true,
                message = if (resume == null) "Preparing…" else "Resuming cook…",
                trigger = trigger.name.lowercase(),
            ),
        )
        val overallWatchdog = scope.launch {
            delay(CookPolicy.OVERALL_TIMEOUT_MS)
            token.timeout()
            textService.cancel()
        }
        try {
            val allEvents = repository.getEatEvents()
            var checkpoint: CookCheckpoint
            val events: List<StoredEatEvent>
            val initialModelStatus: TextGenerationService.Status
            if (resume != null) {
                val eventMap = allEvents.associateBy { CookTriggerPolicy.eventKey(it) }
                events = resume.eventKeys.mapNotNull { eventMap[it] }
                checkpoint = resume
                if (events.isEmpty() && resume.stage == CookCheckpointStage.PREPARED) {
                    finishError("Eat some videos first", clearCheckpoint = true)
                    return
                }
                initialModelStatus = textService.status()
                if (!initialModelStatus.modelInstalled) {
                    finishError("Install a language model first", clearCheckpoint = true)
                    return
                }
            } else {
                // Strict delta-only: BOTH manual and automatic cooks consume
                // only eats strictly newer than the last APPLIED cursor.
                val previousCursor = stateStore.readCursor()
                val deltaEvents = CookTriggerPolicy.newEats(allEvents, previousCursor)
                val skippedAlreadyCooked = (allEvents.size - deltaEvents.size).coerceAtLeast(0)
                events = deltaEvents
                Log.i(
                    TAG,
                    "Cook delta: ${events.size} new eat(s) since " +
                        "cursor=${previousCursor?.encode() ?: "none"} " +
                        "(skipped $skippedAlreadyCooked already-cooked eat(s))",
                )
                if (events.isEmpty()) {
                    // 0 new eats: never load the LLM / run inference.
                    val message = if (allEvents.isEmpty() && trigger == Trigger.MANUAL) {
                        "Eat some videos first"
                    } else {
                        "No new eats since last cook"
                    }
                    finishNotice(message)
                    return
                }
                initialModelStatus = textService.status()
                if (!initialModelStatus.modelInstalled) {
                    finishError("Install a language model first", clearCheckpoint = true)
                    return
                }
                // A new cook replaces any old pending proposal only when it
                // finishes; starting fresh has no stale checkpoint of its own.
                stateStore.writePendingProposal(null)
                val watermark = CookTriggerPolicy.latestCursor(events)
                checkpoint = CookCheckpoint(
                    id = StableHash.short(
                        "cook|${startedAt}|${events.size}|${events.lastOrNull()?.pageUrl.orEmpty()}",
                        12,
                    ),
                    trigger = trigger.name.lowercase(),
                    startedAt = startedAt,
                    eventKeys = events.map(CookTriggerPolicy::eventKey),
                    eats = events.size,
                    stage = CookCheckpointStage.PREPARED,
                    modelId = initialModelStatus.activeModelId,
                    menuBefore = repository.getUserProfile(),
                    cursor = watermark,
                    maxNewAdditions = CookPolicy.maxNewAdditions(events.size),
                    skippedAlreadyCooked = skippedAlreadyCooked,
                )
                stateStore.writeCheckpoint(checkpoint)
            }
            val modelStatus = initialModelStatus

            val enrichment = storage.loadEatEnrichment().associateBy { it.key }
            fun evidenceFor(event: StoredEatEvent): EatEvidence? =
                EatEnrichmentPolicy.overlay(event, enrichment)
            val blacklist = repository.getBlacklistedTopics()

            // Stage 1: digest (or raw-eat fallback).
            if (checkpoint.stage == CookCheckpointStage.PREPARED) {
                publishStage(CookPolicy.Stage.DIGEST)
                val built = buildDigest(events, ::evidenceFor)
                var digestText: String
                var matchedSupport: Map<String, Int>
                var matchedLabels: List<String>
                var maxNew = CookPolicy.maxNewAdditions(events.size, built.clusters.size)
                if (trigger == Trigger.AUTOMATIC && built.clusters.isNotEmpty()) {
                    val vectors = loadMenuVectors(checkpoint.menuBefore)
                    val match = MenuRebuildPolicy.matchClusters(
                        current = checkpoint.menuBefore,
                        clusters = built.clusters,
                        itemVectors = vectors,
                        nowMs = System.currentTimeMillis(),
                        totalEats = allEvents.size,
                    )
                    matchedSupport = match.supportDeltas
                    matchedLabels = match.matchedLabels
                    maxNew = CookPolicy.maxNewAdditions(events.size, match.unmatchedClusters.size)
                    digestText = if (match.unmatchedClusters.isEmpty()) {
                        ""
                    } else {
                        val clusterText = CookDigest.renderClusters(
                            clusters = match.unmatchedClusters,
                            totalEats = match.unmatchedClusters.sumOf { it.size },
                        )
                        "Delta cook: ${events.size} NEW eat(s) only. Propose at most " +
                            "$maxNew new menu item(s) directly supported by these new " +
                            "eats; 0 additions is expected if already covered. Never " +
                            "invent items from old cooks. Keep existing menu items " +
                            "that are still supported and only add or refine what " +
                            "these new eats justify.\n$clusterText"
                    }
                    Log.i(
                        TAG,
                        "Incremental match: ${built.clusters.size - match.unmatchedClusters.size} " +
                            "cluster(s) matched, ${match.unmatchedClusters.size} unmatched, " +
                            "${matchedSupport.values.sum()} support delta, maxNew=$maxNew",
                    )
                } else {
                    matchedSupport = emptyMap()
                    matchedLabels = emptyList()
                    digestText = "Delta cook: ${events.size} NEW eat(s) only. Propose at most " +
                        "$maxNew new menu item(s) directly supported by these new eats; " +
                        "0 additions is expected if already covered. Never invent items " +
                        "from old cooks.\n" + built.text
                    Log.i(TAG, "Digest ready: ${built.summary}")
                }
                checkpoint = checkpoint.copy(
                    stage = CookCheckpointStage.DIGEST_READY,
                    digestText = digestText,
                    matchedSupport = matchedSupport,
                    matchedLabels = matchedLabels,
                    maxNewAdditions = maxNew,
                )
                stateStore.writeCheckpoint(checkpoint)
                if (stopIfRequested(token)) return
            }

            // Stage 2: menu_rebuild (skipped when every auto cluster matched).
            if (checkpoint.stage == CookCheckpointStage.DIGEST_READY) {
                if (trigger == Trigger.AUTOMATIC && checkpoint.digestText.isBlank()) {
                    publishStage(CookPolicy.Stage.REBUILD, "Matched existing menu")
                    checkpoint = checkpoint.copy(stage = CookCheckpointStage.REBUILD_DONE)
                    stateStore.writeCheckpoint(checkpoint)
                    if (stopIfRequested(token)) return
                } else {
                    publishStage(CookPolicy.Stage.REBUILD)
                    val menuView = PromptViewBuilder.build(
                        AiTask.MenuRebuild,
                        PromptContext(
                            menu = checkpoint.menuBefore,
                            digest = checkpoint.digestText,
                            blacklist = blacklist,
                        ),
                        budgetChars = viewBudget(modelStatus.contextTokens, AiTask.MenuRebuild),
                    )
                    val promptIds = checkpoint.promptIds.toMutableList()
                    val skipped = checkpoint.menuSkipped.toMutableList()
                    var output: MenuRebuildOutput? = checkpoint.menuOutput
                    val result = runTask(token, menuView, expectedGeneration = null)
                    if (stopIfRequested(token)) return
                    when (result) {
                        is TaskResult.Success -> {
                            promptIds += menuView.promptId.toString()
                            val parsed = result.output as? MenuRebuildOutput
                            if (parsed == null) skipped += "Unexpected menu output"
                            else output = parsed
                        }
                        is TaskResult.Failure -> {
                            if (result.reason.contains("timed out", ignoreCase = true)) {
                                finishError(
                                    "The menu model call timed out. Try again.",
                                    clearCheckpoint = true,
                                )
                                return
                            }
                            skipped += result.reason
                        }
                    }
                    checkpoint = checkpoint.copy(
                        stage = CookCheckpointStage.REBUILD_DONE,
                        menuOutput = output,
                        promptIds = promptIds.distinct(),
                        menuSkipped = skipped.map { it.take(160) }.distinct().take(30),
                    )
                    stateStore.writeCheckpoint(checkpoint)
                    if (stopIfRequested(token)) return
                }
            }

            // Stage 3: conditional polish (only >3 items or a messy hierarchy).
            if (checkpoint.stage == CookCheckpointStage.REBUILD_DONE) {
                val output = checkpoint.menuOutput
                val promptIds = checkpoint.promptIds.toMutableList()
                val skipped = checkpoint.menuSkipped.toMutableList()
                var finalOutput = output
                if (output != null && MenuRebuildPolicy.needsPolish(output)) {
                    publishStage(CookPolicy.Stage.POLISH)
                    val polishView = PromptViewBuilder.polishMenu(output)
                    val result = runTask(token, polishView, expectedGeneration = null)
                    if (stopIfRequested(token)) return
                    when (result) {
                        is TaskResult.Success -> {
                            val polished = result.output as? MenuRebuildOutput
                            if (polished != null) {
                                finalOutput = polished
                                promptIds += polishView.promptId.toString()
                            } else {
                                skipped += "Polish returned unexpected output"
                            }
                        }
                        is TaskResult.Failure -> {
                            Log.w(TAG, "Menu polish skipped: ${result.reason}")
                            skipped += "Polish skipped: ${result.reason}"
                        }
                    }
                } else {
                    publishStage(
                        CookPolicy.Stage.POLISH,
                        if (output == null) "Polish skipped"
                        else "Menu already clean - polish skipped",
                    )
                }
                checkpoint = checkpoint.copy(
                    stage = CookCheckpointStage.POLISH_DONE,
                    menuOutput = finalOutput,
                    promptIds = promptIds.distinct(),
                    menuSkipped = skipped.map { it.take(160) }.distinct().take(30),
                )
                stateStore.writeCheckpoint(checkpoint)
                if (stopIfRequested(token)) return
            }

            // Stage 4: plan / apply proposal.
            publishStage(CookPolicy.Stage.APPLY)
            if (stopIfRequested(token)) return
            val finishedAt = System.currentTimeMillis()
            val menuOutput = checkpoint.menuOutput
            val computedCap = CookPolicy.maxNewAdditions(events.size)
            val deltaCap = checkpoint.maxNewAdditions
                .takeIf { it in 1..computedCap } ?: computedCap
            val menuPlan = when {
                trigger == Trigger.AUTOMATIC -> {
                    val base = if (menuOutput != null) {
                        MenuRebuildPolicy.planIncremental(
                            current = checkpoint.menuBefore,
                            output = menuOutput,
                            blacklist = blacklist,
                            nowMs = finishedAt,
                            totalEats = allEvents.size,
                            maxNewAdditions = deltaCap,
                        )
                    } else {
                        MenuRebuildPolicy.planSupportUpdates(
                            current = checkpoint.menuBefore,
                            deltas = checkpoint.matchedSupport,
                            nowMs = finishedAt,
                            totalEats = allEvents.size,
                        )
                    }
                    if (menuOutput != null && checkpoint.matchedSupport.isNotEmpty()) {
                        MenuRebuildPolicy.withSupportDeltas(
                            base,
                            checkpoint.matchedSupport,
                            finishedAt,
                            allEvents.size,
                        )
                    } else {
                        base
                    }
                }
                menuOutput != null -> MenuRebuildPolicy.plan(
                    current = checkpoint.menuBefore,
                    output = menuOutput,
                    blacklist = blacklist,
                    nowMs = finishedAt,
                    totalEats = allEvents.size,
                    maxNewAdditions = deltaCap,
                )
                else -> null
            }
            val menuSkipped = (checkpoint.menuSkipped + menuPlan?.skipped.orEmpty())
                .map { it.take(160) }
                .distinct()
                .take(30)
            val watermark = checkpoint.cursor ?: CookTriggerPolicy.latestCursor(events)
            menuPlan?.let { plan ->
                Log.i(
                    TAG,
                    "Menu plan added=${plan.added} updated=${plan.updated} " +
                        "removed=${plan.removed} keptUser=${plan.keptUser} " +
                        "keptLocked=${plan.keptLocked} keptExisting=${plan.keptExisting} " +
                        "changes=${plan.changes} skipped=${plan.skipped} " +
                        "deltaEats=${events.size} maxNewAdditions=$deltaCap",
                )
            }
            val proposal = CookProposal(
                id = checkpoint.id,
                trigger = checkpoint.trigger,
                startedAt = checkpoint.startedAt,
                finishedAt = finishedAt,
                eats = if (events.isNotEmpty()) events.size else checkpoint.eats,
                batches = 0,
                modelId = checkpoint.modelId.ifBlank { modelStatus.activeModelId },
                promptIds = checkpoint.promptIds.distinct(),
                menuBefore = checkpoint.menuBefore,
                menuOutput = menuOutput,
                menuPlan = menuPlan,
                menuSkipped = menuSkipped,
                matchedSupport = checkpoint.matchedSupport,
                cursor = watermark,
                maxNewAdditions = deltaCap,
            )
            // Cursor is NOT advanced here: it advances only on Apply/Accept
            // (or explicit acknowledgment of a no-op).
            stateStore.writeLastCookAt(finishedAt)
            stateStore.writeCheckpoint(null)
            val hasApplicableWork = (menuPlan?.changed == true) ||
                proposal.matchedSupport.isNotEmpty()
            if (hasApplicableWork) {
                stateStore.writePendingProposal(proposal)
                publish(
                    Status(
                        running = false,
                        message = "Cook ready: ${CookReviewPolicy.summaryText(proposal)}",
                        proposal = proposal,
                        trigger = checkpoint.trigger,
                    ),
                )
                if (trigger == Trigger.AUTOMATIC) scheduleAutoApplyIfNeeded(proposal)
            } else {
                stateStore.writePendingProposal(null)
                val reason = when {
                    menuPlan != null && menuPlan.keptExisting > 0 ->
                        "Menu unchanged — your existing protected item(s) already cover these eats"
                    menuSkipped.isNotEmpty() ->
                        "Menu unchanged: ${menuSkipped.first()}"
                    else -> "Menu already up to date"
                }
                Log.i(
                    TAG,
                    "Cook delta produced 0 applicable changes (${events.size} new eats); " +
                        "cursor NOT advanced until acknowledged",
                )
                publish(
                    Status(
                        running = false,
                        message = reason,
                        lastResult = CookApplyResult(menuPlan, reason),
                        trigger = checkpoint.trigger,
                        noOpCursor = watermark,
                    ),
                )
            }
            maybeRefreshDiscoveryQueries()
            Log.i(
                TAG,
                "Cook finished in ${proposal.millis}ms: " +
                    "${menuPlan?.added ?: 0} menu item(s), ${menuPlan?.removed ?: 0} removed, " +
                    "${proposal.matchedSupport.values.sum()} matched support, " +
                    "deltaEats=${events.size} (${checkpoint.skippedAlreadyCooked} skipped), " +
                    "maxNewAdditions=$deltaCap",
            )
        } catch (cancelled: CancellationException) {
            handleStopped(token)
            throw cancelled
        } catch (oom: OutOfMemoryError) {
            Log.e(TAG, "Cook ran out of memory", oom)
            finishError("Not enough memory to run the local model right now", clearCheckpoint = true)
        } catch (error: Throwable) {
            Log.w(TAG, "Cook failed", error)
            finishError(error.message?.take(160) ?: "Cook failed", clearCheckpoint = true)
        } finally {
            overallWatchdog.cancel()
            if (cookToken === token) {
                cookToken = null
                if (activeToken === token) activeToken = null
            }
        }
    }

    // ------------------------------------------------------------------
    // One model call: prompt -> generate -> validate -> (one repair)
    // ------------------------------------------------------------------

    private sealed interface TaskResult {
        data class Success(val output: AiOutput) : TaskResult
        data class Failure(val reason: String) : TaskResult
    }

    private suspend fun runTask(
        token: TaskToken,
        view: PromptView,
        expectedGeneration: Long?,
    ): TaskResult {
        if (token.cancelled || token.timedOut) return TaskResult.Failure("cancelled")
        val request = AiRequest(
            task = view.task,
            promptId = view.promptId,
            system = PromptRegistry.system(view.task),
            user = view.text,
            temperature = 0.0,
        )
        val first = generateBounded(token, request)
        if (token.cancelled || token.timedOut) return TaskResult.Failure("cancelled")
        var lastRaw = first.text
        if (first.text.isBlank()) {
            return TaskResult.Failure(
                first.message.ifBlank { "the model returned nothing" },
            )
        }
        var validation = ModelOutputValidator.validate(
            view.task,
            first.text,
            expectedGeneration,
        )
        if (validation is ValidationResult.Rejected) {
            if (token.cancelled || token.timedOut) return TaskResult.Failure("cancelled")
            Log.d(
                TAG,
                "Repairing ${view.task.id}: ${validation.reason} " +
                    "raw=${first.text.take(240)}",
            )
            val repair = request.copy(
                user = view.text + "\n\nREPAIR: your previous JSON was rejected (" +
                    validation.reason.take(200) +
                    "). Return ONLY corrected JSON for the same schema." +
                    AiUpdatePolicy.repairHint(
                        view.task,
                        validation.reason,
                        expectedGeneration,
                    ),
            )
            val second = generateBounded(token, repair)
            if (token.cancelled || token.timedOut) return TaskResult.Failure("cancelled")
            lastRaw = second.text
            if (second.text.isBlank()) {
                return TaskResult.Failure(
                    second.message.ifBlank { "the model returned nothing" },
                )
            }
            validation = ModelOutputValidator.validate(
                view.task,
                second.text,
                expectedGeneration,
            )
        }
        return when (val result = validation) {
            is ValidationResult.Accepted -> TaskResult.Success(result.output)
            is ValidationResult.Rejected -> {
                Log.d(
                    TAG,
                    "Rejected ${view.task.id} (${result.reason}): " +
                        AiUpdatePolicy.describeShape(lastRaw) +
                        " raw=${lastRaw.take(240)}",
                )
                TaskResult.Failure(result.reason)
            }
        }
    }

    /**
     * One bounded model call. The per-call watchdog only interrupts the native
     * generation; the cook token stays alive so a later repair/polish/finish
     * can still decide what to do. Overall cancellation is handled by [runCook].
     */
    private suspend fun generateBounded(
        token: TaskToken,
        request: AiRequest,
    ): TextGenerationService.Result = generationMutex.withLock {
        if (token.cancelled || token.timedOut) {
            return@withLock TextGenerationService.Result(message = "cancelled")
        }
        activeToken = token
        val timedOut = AtomicBoolean(false)
        val watchdog = scope.launch {
            delay(CookPolicy.CALL_TIMEOUT_MS)
            timedOut.set(true)
            textService.cancel()
        }
        try {
            val result = textService.generate(request)
            if (timedOut.get()) {
                TextGenerationService.Result(
                    message = "the model call timed out after ${CookPolicy.CALL_TIMEOUT_MS / 1000}s",
                    cancelled = true,
                )
            } else {
                result
            }
        } finally {
            watchdog.cancel()
            if (activeToken === token) activeToken = null
        }
    }

    // ------------------------------------------------------------------
    // Digest / menu helpers
    // ------------------------------------------------------------------

    private data class DigestBuild(
        val text: String,
        val clusters: List<CookDigest.Cluster>,
        val summary: String,
    )

    /**
     * Embeds eats with MiniLM and clusters them. For a single eat or whenever
     * embeddings are missing/fail, falls back to bounded raw eat lines built by
     * [CookPolicy.evidenceLine] - never a false "install embeddings" error.
     */
    private suspend fun buildDigest(
        events: List<StoredEatEvent>,
        evidenceFor: (StoredEatEvent) -> EatEvidence?,
    ): DigestBuild {
        if (events.size < 2) {
            return DigestBuild(
                text = CookPolicy.rawEatDigest(events, evidenceFor),
                clusters = emptyList(),
                summary = "raw fallback for ${events.size} eat(s)",
            )
        }
        val selected = events.takeLast(CookDigest.MAX_EATS)
        val texts = selected.map { event ->
            val evidence = evidenceFor(event)
            listOf(
                event.title,
                event.creator,
                evidence?.tags.orEmpty().joinToString(" "),
                evidence?.categories.orEmpty().joinToString(" "),
                evidence?.description.orEmpty(),
            ).joinToString(" ").take(400)
        }
        val vectors = try {
            embeddingService.embedTexts(texts)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Digest embeddings failed; using raw fallback", error)
            null
        }
        if (vectors != null && vectors.size == selected.size) {
            val eats = selected.mapIndexed { index, event ->
                val evidence = evidenceFor(event)
                CookDigest.Eat(
                    vector = vectors[index],
                    title = event.title,
                    creator = event.creator,
                    platform = event.platform,
                    tags = evidence?.tags.orEmpty(),
                    language = evidence?.language.orEmpty(),
                    durationSec = evidence?.durationSec ?: 0,
                )
            }
            val digest = CookDigest.render(eats)
            if (digest.clusters.isNotEmpty()) {
                Log.i(
                    TAG,
                    "Digest: ${digest.clusters.size} interest(s) from ${digest.clustered} eats" +
                        " (${digest.withoutVector} without vector)",
                )
                return DigestBuild(
                    text = digest.text,
                    clusters = digest.clusters,
                    summary = "${digest.clusters.size} cluster(s) from ${digest.clustered} eat(s)",
                )
            }
        }
        Log.i(TAG, "Digest fallback: raw lines for ${events.size} eat(s)")
        return DigestBuild(
            text = CookPolicy.rawEatDigest(events, evidenceFor),
            clusters = emptyList(),
            summary = "raw fallback for ${events.size} eat(s)",
        )
    }

    private suspend fun loadMenuVectors(menu: com.example.feeder.storage.StoredUserProfile): Map<String, FloatArray> {
        val rows = storage.loadEmbeddings()
        if (rows.isEmpty()) return emptyMap()
        val byKey = rows.associateBy { it.key }
        val vectors = HashMap<String, FloatArray>()
        for (item in menu.menuItems) {
            val row = byKey[EmbeddingBackfillPolicy.topicKey(item.id)] ?: continue
            val vector = EmbeddingTable.decodeVector(
                row.vector,
                row.dim.takeIf { it > 0 },
            ) ?: continue
            vectors[item.id] = vector
        }
        return vectors
    }

    // ------------------------------------------------------------------
    // Persistence / lifecycle helpers
    // ------------------------------------------------------------------

    private fun restorePendingProposal() {
        if (_state.value.proposal != null || job?.isActive == true) return
        val pending = stateStore.readPendingProposal() ?: return
        _state.value = _state.value.copy(
            running = false,
            message = "Cook result ready",
            error = "",
            proposal = pending,
            trigger = pending.trigger,
            autoApplyAt = 0,
        )
    }

    private suspend fun migrateLegacyCursorIfNeeded() {
        if (stateStore.readCursor() != null) {
            stateStore.clearLegacyEatCount()
            return
        }
        val legacyCount = stateStore.readLegacyEatCount()
        if (legacyCount <= 0) return
        val events = repository.getEatEvents()
        if (legacyCount <= events.size) {
            stateStore.writeCursor(CookTriggerPolicy.cursorFor(events[legacyCount - 1]))
        }
        stateStore.clearLegacyEatCount()
    }

    private fun resumeCheckpointIfPresent(): Boolean {
        if (job?.isActive == true) return true
        if (!foreground) return false
        val checkpoint = stateStore.readCheckpoint() ?: return false
        val trigger = if (checkpoint.trigger.equals(TRIGGER_AUTO, ignoreCase = true)) {
            Trigger.AUTOMATIC
        } else {
            Trigger.MANUAL
        }
        val token = TaskToken()
        cookToken = token
        job = scope.launch { runCook(trigger, token, checkpoint) }
        return true
    }

    private fun scheduleAutoApplyIfNeeded(proposal: CookProposal) {
        if (!proposal.trigger.equals(TRIGGER_AUTO, ignoreCase = true)) return
        if (!foreground) return
        if (_state.value.autoApplyAt > System.currentTimeMillis()) return
        scheduleAutoApply(proposal)
    }

    private fun scheduleAutoApply(proposal: CookProposal) {
        val at = System.currentTimeMillis() + CookTriggerPolicy.AUTO_APPLY_DELAY_MS
        _state.value = _state.value.copy(autoApplyAt = at)
        autoApplyJob?.cancel()
        autoApplyJob = scope.launch {
            delay(CookTriggerPolicy.AUTO_APPLY_DELAY_MS)
            val pending = _state.value.proposal
            if (foreground && pending?.id == proposal.id && _state.value.autoApplyAt == at) {
                accept(
                    pending,
                    CookReview(acceptedTopics = CookReviewPolicy.allTopics(pending)),
                )
            }
        }
    }

    private fun stopIfRequested(token: TaskToken): Boolean {
        if (!token.cancelled && !token.timedOut) return false
        handleStopped(token)
        return true
    }

    private fun handleStopped(token: TaskToken) {
        when {
            token.timedOut -> finishError("Cook timed out - try again", clearCheckpoint = true)
            token.preserveCheckpoint || !foreground -> finishPaused()
            else -> finishCancelled()
        }
    }

    private fun publishStage(stage: CookPolicy.Stage, message: String = stage.label) {
        _state.value = _state.value.copy(
            running = true,
            message = message,
            error = "",
            progress = CookPolicy.stageProgress(
                stage = stage,
                startedAt = startedAt,
                nowMs = System.currentTimeMillis(),
            ),
        )
    }

    private fun publish(status: Status) {
        _state.value = status
    }

    private fun finishError(message: String, clearCheckpoint: Boolean) {
        if (clearCheckpoint) stateStore.writeCheckpoint(null)
        _state.value = _state.value.copy(
            running = false,
            message = "",
            error = message,
            progress = null,
            noOpCursor = null,
        )
        Log.w(TAG, "Cook stopped: $message")
    }

    /** Non-error informational status (e.g. "No new eats since last cook"). */
    private fun finishNotice(message: String) {
        stateStore.writeCheckpoint(null)
        _state.value = _state.value.copy(
            running = false,
            message = message,
            error = "",
            progress = null,
            noOpCursor = null,
        )
        Log.i(TAG, "Cook skipped: $message")
    }

    private fun finishPaused() {
        _state.value = _state.value.copy(
            running = false,
            message = "Cook paused - reopen to resume",
            error = "",
            progress = null,
            noOpCursor = null,
        )
        Log.i(TAG, "Cook paused for background; checkpoint kept")
    }

    private fun finishCancelled() {
        stateStore.writeCheckpoint(null)
        _state.value = _state.value.copy(
            running = false,
            message = "Cook cancelled",
            error = "",
            progress = null,
            noOpCursor = null,
        )
        Log.i(TAG, "Cook cancelled")
    }

    // ------------------------------------------------------------------
    // Environment helpers
    // ------------------------------------------------------------------

    /** Debug-only testing switch; a release build always returns false. */
    fun ignoreThermal(): Boolean =
        (appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            devPrefs.getBoolean(KEY_IGNORE_THERMAL, false)

    fun setIgnoreThermal(value: Boolean) {
        devPrefs.edit().putBoolean(KEY_IGNORE_THERMAL, value).apply()
    }

    private fun thermalStatus(): Int {
        if (Build.VERSION.SDK_INT < 29) return 0
        val manager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return 0
        return manager.currentThermalStatus
    }

    private fun batteryTempC(): Double {
        val intent = appContext.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
        ) ?: return Double.NaN
        val tenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
        return if (tenths > 0) tenths / 10.0 else Double.NaN
    }

    private fun viewBudget(contextTokens: Int, task: AiTask): Int = CookPolicy.viewCharBudget(
        contextTokens,
        PromptRegistry.system(task).length,
    )

    companion object {
        private const val TAG = "FeederCook"
        private const val TRIGGER_AUTO = "automatic"
        private const val KEY_IGNORE_THERMAL = "ignore_thermal"
        private const val QUERY_REFRESH_MS = 6L * 60L * 60L * 1000L
        /**
         * Disabled: the local 0.6B LLM produced vague/conversational query
         * seeds that hurt search quality across all 5 platforms. Discovery now
         * uses pure bare/short keyword queries from the user's Menu and
         * FallbackQueryPolicy's concrete keyword bank.
         */
        private const val QUERY_MODEL_SEEDS_ENABLED = false
        /** Recent eaten titles/evidence included in the query prompt. */
        private const val QUERY_PROMPT_EATS = 12

        @Volatile
        private var instance: CookService? = null

        /**
         * Pass the feed's repository: its mutexes serialize cook commits with
         * Menu/Settings edits in the same process.
         */
        fun getInstance(
            context: Context,
            storage: FeedStorage,
            repository: FeedRepository,
        ): CookService = instance ?: synchronized(this) {
            instance ?: CookService(context.applicationContext, storage, repository)
                .also { instance = it }
        }

        /**
         * ON_STOP: pause the cook and its timers before the model unloads.
         * The checkpoint and any pending proposal stay persisted for reopen.
         */
        fun cancelIfInitialized() {
            instance?.let {
                it.foreground = false
                it.debounceJob?.cancel()
                it.autoApplyJob?.cancel()
                it.autoApplyJob = null
                it._state.value = it._state.value.copy(autoApplyAt = 0)
                it.cookToken?.cancel(preserve = true)
                it.queryToken?.cancel(preserve = true)
                it.activeToken?.cancel(preserve = true)
                it.textService.cancel()
            }
        }
    }
}
