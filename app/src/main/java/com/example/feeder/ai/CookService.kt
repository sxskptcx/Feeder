package com.example.feeder.ai

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.example.feeder.repository.FeedRepository
import com.example.feeder.storage.EatEvidence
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

/**
 * Phase 3.1c - the cook: one manual, reviewed AI pass over ALL eaten videos.
 *
 * Pipeline (3.1f):
 *   1. every eat is turned into an embedding-cluster digest;
 *   2. ONE menu_rebuild call turns the digest into a complete AI menu;
 *   3. the result is a [CookProposal] the user applies or reviews.
 *
 * Nothing touches storage until the user accepts, so a rejected cook leaves
 * the app exactly as it was. There is no automatic run and no watchtime input.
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
    )

    private val appContext: Context = context.applicationContext
    private val textService = TextGenerationService.getInstance(appContext, storage)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(Status())
    val state: StateFlow<Status> = _state.asStateFlow()

    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val devPrefs = appContext.getSharedPreferences("ai_dev", Context.MODE_PRIVATE)
    private var job: Job? = null
    private var debounceJob: Job? = null
    private var autoApplyJob: Job? = null
    private var queryJob: Job? = null

    @Volatile
    private var foreground: Boolean = true

    @Volatile
    private var abortRequested: Boolean = false

    private var startedAt: Long = 0
    private var totalSteps: Int = 0
    private var doneSteps: Int = 0

    // ------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------

    /** Starts a cook; a second tap while running is ignored. */
    @Synchronized
    fun cook(trigger: Trigger = Trigger.MANUAL) {
        if (job?.isActive == true) return
        job = scope.launch { runCook(trigger) }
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

    /** App-open entry point: cook now if the automatic policy says so. */
    fun onAppOpened() {
        foreground = true
        scope.launch { maybeCookAutomatic() }
        maybeRefreshDiscoveryQueries()
    }

    /**
     * Keeps the AI-invented discovery queries fresh (6 h cooldown). Runs on the
     * same single-flight model, so it never overlaps a cook's generation.
     */
    fun maybeRefreshDiscoveryQueries(force: Boolean = false) {
        if (queryJob?.isActive == true) return
        val last = prefs.getLong(KEY_QUERIES_AT, 0)
        if (!force && last > 0 && System.currentTimeMillis() - last < QUERY_REFRESH_MS) return
        queryJob = scope.launch {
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
            val view = PromptViewBuilder.build(
                AiTask.RandomQueries,
                PromptContext(
                    menu = repository.getUserProfile(),
                    blacklist = repository.getBlacklistedTopics(),
                    allowedLanguages = repository.languageFilter(),
                ),
                budgetChars = viewBudget(modelStatus.contextTokens, AiTask.RandomQueries),
            )
            when (val result = runTask(view, expectedGeneration = null)) {
                is TaskResult.Success -> {
                    val output = result.output as? RandomQueriesOutput
                    if (output != null) {
                        // Merge: a cancelled later attempt must not lose what
                        // an earlier one produced. The 6 h cooldown only
                        // starts once enough seeds exist to route a full mix.
                        val total = repository.mergeDiscoveryQueries(output.queries)
                        if (total >= MIN_SEED_QUERIES) {
                            prefs.edit()
                                .putLong(KEY_QUERIES_AT, System.currentTimeMillis())
                                .apply()
                        }
                        Log.i(TAG, "Discovery queries merged: ${output.queries.size} (total $total)")
                    }
                }
                is TaskResult.Failure ->
                    Log.w(TAG, "Discovery query generation failed: ${result.reason}")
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
            val decision = CookTriggerPolicy.decide(
                CookTriggerPolicy.Input(
                    newEats = newEatList(events).size,
                    running = job?.isActive == true,
                    foreground = foreground,
                    modelInstalled = textService.status().modelInstalled,
                    embeddingInstalled =
                        EmbeddingService.getInstance(appContext, storage).status().modelInstalled,
                    thermalStatus = thermalStatus(),
                    batteryTempC = batteryTempC(),
                    lastCookAt = prefs.getLong(KEY_LAST_COOK_AT, 0),
                    nowMs = System.currentTimeMillis(),
                    ignoreThermal = ignoreThermal(),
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

    /** Applies the pending proposal (all topics) right now. */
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

    /** Stops the native call and prevents any retry/apply. */
    fun cancel() {
        abortRequested = true
        textService.cancel()
    }

    fun discardProposal() {
        autoApplyJob?.cancel()
        autoApplyJob = null
        _state.value = _state.value.copy(proposal = null, autoApplyAt = 0)
    }

    /**
     * Applies the reviewed menu. Called from the UI; the commit is atomic and
     * records one undoable ai_menu_changes entry.
     */
    suspend fun accept(proposal: CookProposal, review: CookReview): CookApplyResult {
        val reviewedMenu = CookReviewPolicy.reviewedMenu(proposal, review)
        val menuResult = if (reviewedMenu == null) {
            null
        } else {
            repository.applyMenuRebuild(
                reviewedMenu,
                repository.getBlacklistedTopics(),
                proposal.promptIds.lastOrNull() ?: AiTask.MenuRebuild.promptId.toString(),
            )
        }
        val message = when {
            menuResult == null -> "Menu unchanged"
            menuResult.changed ->
                "Menu updated (${menuResult.added} added, ${menuResult.removed} removed)"
            else -> "Menu proposal had nothing applicable"
        }
        val result = CookApplyResult(menuResult, message)
        // Keep semantic scoring in step with the accepted profile/menu.
        runCatching { EmbeddingService.getInstance(appContext, storage).backfill() }
            .onFailure { Log.w(TAG, "Post-cook embedding backfill failed", it) }
        autoApplyJob?.cancel()
        autoApplyJob = null
        _state.value = _state.value.copy(
            proposal = null,
            lastResult = result,
            autoApplyAt = 0,
        )
        return result
    }

    // ------------------------------------------------------------------
    // The pipeline
    // ------------------------------------------------------------------

    private suspend fun runCook(trigger: Trigger) {
        abortRequested = false
        startedAt = System.currentTimeMillis()
        totalSteps = 0
        doneSteps = 0
        publish(Status(running = true, message = "Preparing…"))
        try {
            val modelStatus = textService.status()
            if (!modelStatus.modelInstalled) {
                finishError("Install a language model first")
                return
            }
            val allEvents = repository.getEatEvents()
            // Automatic cooks are incremental: only eats since the cursor.
            // A manual cook is always a full rebuild the user can force.
            val events = if (trigger == Trigger.AUTOMATIC) {
                newEatList(allEvents)
            } else {
                allEvents
            }
            val enrichment = storage.loadEatEnrichment().associateBy { it.key }
            fun evidenceFor(event: StoredEatEvent) =
                EatEnrichmentPolicy.overlay(event, enrichment)

            if (events.isEmpty()) {
                finishError("Eat some videos first")
                return
            }
            // 3.1f: the taste profile is gone from the cook. All eats are
            // compressed into the embedding digest and ONE model call writes
            // the menu - the document the user actually controls.
            val digest = buildDigest(events, ::evidenceFor)?.let { text ->
                if (trigger == Trigger.AUTOMATIC) {
                    "Incremental update from ${events.size} new eats. Keep the " +
                        "current menu items that are still supported and only add " +
                        "or refine what these new eats justify.\n$text"
                } else {
                    text
                }
            }
            if (digest == null) {
                finishError("Install the embedding model first (AI models)")
                return
            }
            val blacklist = repository.getBlacklistedTopics()
            totalSteps = 1
            val promptIds = ArrayList<String>()

            publishProgress("Building your menu")
            val menuBefore = repository.getUserProfile()
            val menuView = PromptViewBuilder.build(
                AiTask.MenuRebuild,
                PromptContext(menu = menuBefore, digest = digest, blacklist = blacklist),
                budgetChars = viewBudget(modelStatus.contextTokens, AiTask.MenuRebuild),
            )
            val menuSkipped = ArrayList<String>()
            var menuOutput: MenuRebuildOutput? = null
            var menuPlan: MenuRebuildPolicy.Result? = null
            when (val result = runTask(menuView, expectedGeneration = null)) {
                is TaskResult.Success -> {
                    promptIds += menuView.promptId.toString()
                    val output = result.output as? MenuRebuildOutput
                    if (output == null) {
                        menuSkipped += "Unexpected menu output"
                    } else {
                        // Second naming pass: rewrite the names into the
                        // entity/leaf hierarchy. Naming is the whole point of
                        // the menu, so it is worth one extra short call.
                        val polished = polishMenu(output)
                        if (polished != null) menuOutput = polished else menuOutput = output
                        menuPlan = MenuRebuildPolicy.plan(
                            menuBefore,
                            menuOutput!!,
                            blacklist,
                            System.currentTimeMillis(),
                        )
                        menuSkipped += menuPlan.skipped
                    }
                }
                is TaskResult.Failure -> menuSkipped += result.reason
            }
            doneSteps++
            publishProgress("Done")

            if (abortRequested) {
                finishCancelled()
                return
            }

            val proposal = CookProposal(
                id = StableHash.short("cook|${System.currentTimeMillis()}|${events.size}", 12),
                trigger = trigger.name.lowercase(),
                startedAt = startedAt,
                finishedAt = System.currentTimeMillis(),
                eats = events.size,
                batches = 0,
                modelId = modelStatus.activeModelId,
                promptIds = promptIds.distinct(),
                menuBefore = menuBefore,
                menuOutput = menuOutput,
                menuPlan = menuPlan,
                menuSkipped = menuSkipped
                    .map { it.take(160) }
                    .distinct()
                    .take(30),
            )
            prefs.edit()
                .putInt(KEY_EAT_COUNT, allEvents.size)
                .putLong(KEY_LAST_COOK_AT, System.currentTimeMillis())
                .apply()
            publish(
                Status(
                    running = false,
                    message = "Cook finished",
                    proposal = proposal,
                    trigger = trigger.name.lowercase(),
                ),
            )
            if (trigger == Trigger.AUTOMATIC && menuOutput != null) {
                // Apply automatically unless the user reviews or cancels.
                val at = System.currentTimeMillis() + CookTriggerPolicy.AUTO_APPLY_DELAY_MS
                _state.value = _state.value.copy(autoApplyAt = at)
                autoApplyJob?.cancel()
                autoApplyJob = scope.launch {
                    delay(CookTriggerPolicy.AUTO_APPLY_DELAY_MS)
                    val pending = _state.value.proposal
                    if (pending != null && _state.value.autoApplyAt == at) {
                        accept(
                            pending,
                            CookReview(
                                acceptedTopics = CookReviewPolicy.allTopics(pending),
                            ),
                        )
                    }
                }
            }
            maybeRefreshDiscoveryQueries()
            Log.i(
                TAG,
                "Cook finished in ${proposal.millis}ms: " +
                    "${menuPlan?.added ?: 0} menu item(s), ${menuPlan?.removed ?: 0} removed",
            )
        } catch (cancelled: CancellationException) {
            finishCancelled()
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Cook failed", error)
            finishError(error.message ?: "Cook failed")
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
        view: PromptView,
        expectedGeneration: Long?,
    ): TaskResult {
        val request = AiRequest(
            task = view.task,
            promptId = view.promptId,
            system = PromptRegistry.system(view.task),
            user = view.text,
            temperature = 0.0,
        )
        val first = generateBounded(request)
        var lastRaw = first.text
        if (abortRequested) return TaskResult.Failure("cancelled")
        if (first.text.isBlank()) {
            return TaskResult.Failure(first.message.ifBlank { "the model returned nothing" })
        }
        var validation = ModelOutputValidator.validate(
            view.task,
            first.text,
            expectedGeneration,
        )
        if (validation is ValidationResult.Rejected) {
            Log.d(TAG, "Repairing ${view.task.id}: ${validation.reason}")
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
            val second = generateBounded(repair)
            lastRaw = second.text
            if (abortRequested) return TaskResult.Failure("cancelled")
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
                        AiUpdatePolicy.describeShape(lastRaw),
                )
                TaskResult.Failure(result.reason)
            }
        }
    }

    private suspend fun generateBounded(request: AiRequest): TextGenerationService.Result {
        val watchdog = scope.launch {
            delay(AiUpdatePolicy.TASK_TIMEOUT_MS)
            abortRequested = true
            textService.cancel()
        }
        return try {
            textService.generate(request)
        } finally {
            watchdog.cancel()
        }
    }

    // ------------------------------------------------------------------
    // Status helpers
    // ------------------------------------------------------------------

    /**
     * Second naming pass over a validated menu: entity as subcategory, leaf as
     * topic. Returns null on failure (the first pass is kept).
     */
    private suspend fun polishMenu(output: MenuRebuildOutput): MenuRebuildOutput? {
        if (output.items.isEmpty()) return null
        val listing = output.items.joinToString("\n") {
            "- ${it.topic} [${it.category} / ${it.subcategory}]"
        }
        val text = buildString {
            append("POLISH THIS MENU (rename only, keep every item)\n")
            append(listing).append("\n\n")
            append("Rules: keep the same number of items and their category; ")
            append("subcategory = the ENTITY (a game, show, creator, tool, animal; 1-3 words); ")
            append("topic = the LEAF (the specific angle; 1-3 words, never repeats the entity). ")
            append("Examples: \"Minecraft Speedrun World Record\" -> subcategory \"Minecraft\", topic \"speedrun\"; ")
            append("\"Big Bang Theory Cold Opens\" -> subcategory \"Big Bang Theory\", topic \"cold opens\". ")
            append("Never use gameplay, compilation, music, programming, technology or animal behavior as a subcategory. ")
            append("Return {\"task\":\"menu_rebuild\",\"items\":[{\"topic\":...,\"subcategory\":...,")
            append("\"category\":...,\"portion\":1-5,\"weight\":0.0-1.0}]} and nothing else.")
        }
        val view = PromptView(
            task = AiTask.MenuRebuild,
            promptId = PromptId("menu-polish", 1),
            text = text,
            estimatedTokens = text.length / 4,
            truncated = false,
            includedSections = listOf("polish"),
        )
        return when (val result = runTask(view, expectedGeneration = null)) {
            is TaskResult.Success -> result.output as? MenuRebuildOutput
            is TaskResult.Failure -> {
                Log.w(TAG, "Menu polish skipped: ${result.reason}")
                null
            }
        }
    }

    /**
     * Embeds every eat's compact text with the on-device MiniLM model and
     * clusters the vectors into interests. Null when the embedding model is
     * not installed (the caller then uses raw batches).
     */
    private suspend fun buildDigest(
        events: List<StoredEatEvent>,
        evidenceFor: (StoredEatEvent) -> EatEvidence?,
    ): String? {
        if (events.size < 2) return null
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
            EmbeddingService.getInstance(appContext, storage).embedTexts(texts)
        } catch (error: Exception) {
            Log.w(TAG, "Digest embeddings failed", error)
            null
        } ?: return null
        if (vectors.size != selected.size) return null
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
        Log.i(
            TAG,
            "Digest: ${digest.clusters.size} interest(s) from ${digest.clustered} eats" +
                " (${digest.withoutVector} without vector)",
        )
        return digest.text.ifBlank { null }
    }

    /** Eats after the stored cursor; a shrunken log means start over. */
    private fun newEatList(events: List<StoredEatEvent>): List<StoredEatEvent> =
        CookTriggerPolicy.newEats(events, prefs.getInt(KEY_EAT_COUNT, 0))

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

    private fun publishProgress(stage: String) {
        val progress = CookPolicy.progress(
            stage = stage,
            step = doneSteps,
            totalSteps = totalSteps,
            startedAt = startedAt,
            nowMs = System.currentTimeMillis(),
        )
        _state.value = _state.value.copy(
            running = true,
            message = stage,
            progress = progress,
        )
    }

    private fun publish(status: Status) {
        _state.value = status
    }

    private fun finishError(message: String) {
        _state.value = _state.value.copy(
            running = false,
            message = "",
            error = message,
        )
        Log.w(TAG, "Cook stopped: $message")
    }

    private fun finishCancelled() {
        _state.value = _state.value.copy(
            running = false,
            message = "Cook cancelled",
            error = "",
        )
        Log.i(TAG, "Cook cancelled")
    }

    companion object {
        private const val TAG = "FeederCook"
        private const val PREFS = "ai_cook_state"
        private const val KEY_EAT_COUNT = "last_cooked_eat_count"
        private const val KEY_LAST_COOK_AT = "last_cook_at"
        private const val KEY_QUERIES_AT = "last_queries_at"
        private const val QUERY_REFRESH_MS = 6L * 60L * 60L * 1000L

        /** Seeds needed before the 6 h cooldown starts (one full routed mix). */
        private const val MIN_SEED_QUERIES = 60
        private const val KEY_IGNORE_THERMAL = "ignore_thermal"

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

        /** ON_STOP: stop the cook and its timers before the model unloads. */
        fun cancelIfInitialized() {
            instance?.let {
                it.foreground = false
                it.debounceJob?.cancel()
                it.autoApplyJob?.cancel()
                it.autoApplyJob = null
                it._state.value = it._state.value.copy(autoApplyAt = 0)
                it.cancel()
            }
        }
    }
}
