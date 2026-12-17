package com.example.feeder.ai

import android.content.Context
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

    data class Status(
        val running: Boolean = false,
        val message: String = "",
        val error: String = "",
        val progress: CookPolicy.Progress? = null,
        val proposal: CookProposal? = null,
        val lastResult: CookApplyResult? = null,
    )

    private val appContext: Context = context.applicationContext
    private val textService = TextGenerationService.getInstance(appContext, storage)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(Status())
    val state: StateFlow<Status> = _state.asStateFlow()

    private var job: Job? = null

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
    fun cook() {
        if (job?.isActive == true) return
        job = scope.launch { runCook() }
    }

    /** Stops the native call and prevents any retry/apply. */
    fun cancel() {
        abortRequested = true
        textService.cancel()
    }

    fun discardProposal() {
        _state.value = _state.value.copy(proposal = null)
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
        _state.value = _state.value.copy(proposal = null, lastResult = result)
        return result
    }

    // ------------------------------------------------------------------
    // The pipeline
    // ------------------------------------------------------------------

    private suspend fun runCook() {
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
            val events = repository.getEatEvents()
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
            val digest = buildDigest(events, ::evidenceFor)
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
                        menuOutput = output
                        menuPlan = MenuRebuildPolicy.plan(
                            menuBefore,
                            output,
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
                trigger = "manual",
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
            publish(
                Status(
                    running = false,
                    message = "Cook finished",
                    proposal = proposal,
                ),
            )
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

        /** ON_STOP: stop the cook before the runtime unloads the model. */
        fun cancelIfInitialized() {
            instance?.cancel()
        }
    }
}
