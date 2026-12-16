package com.example.feeder.ai

import android.content.Context
import android.app.ActivityManager
import android.os.SystemClock
import android.util.Log
import com.example.feeder.storage.FeedStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File

/**
 * Phase 3.1a - owns the Qwen3 0.6B runtime lifecycle.
 *
 * Mirrors [EmbeddingService]:
 *  - one app-scoped instance, one [Mutex] around load/generate/unload;
 *  - the model file comes from [ModelStore] (already checksum-verified), and a
 *    changed/missing file invalidates the loaded session;
 *  - a missing model is reported, never thrown at the feed.
 *
 * Generation is CPU-only and blocking in native code, so every call runs on
 * [Dispatchers.Default] and exactly one generation runs at a time. [cancel]
 * deliberately bypasses the mutex: it must be able to interrupt the call that
 * holds it.
 */
class TextGenerationService private constructor(
    context: Context,
    private val storage: FeedStorage,
    private val engine: LlamaEngine = LlamatikEngine(),
) : Closeable {

    private val appContext: Context = context.applicationContext
    private val modelStore = ModelStore(appContext, storage)
    private val mutex = Mutex()

    private var loadedKey: String = ""

    /** The catalog entry backing the loaded session (null when unloaded). */
    private var activeEntry: ModelCatalogEntry? = null

    @Volatile
    private var generating: Boolean = false

    @Volatile
    private var cancelRequested: Boolean = false

    @Volatile
    private var unloadRequested: Boolean = false

    /** What the Settings card shows without loading anything. */
    data class Status(
        val modelInstalled: Boolean = false,
        val modelName: String = "",
        val activeModelId: String = "",
        val selectedModelId: String = "",
        val selectionReason: String = "",
        val installedModelIds: List<String> = emptyList(),
        val deviceRamMb: Int = 0,
        val recommendedModelId: String = "",
        val loaded: Boolean = false,
        val contextTokens: Int = TextGenerationPolicy.DEFAULT_CONTEXT_TOKENS,
        val threads: Int = 0,
    )

    /** Outcome of one generation. Empty [message] means success. */
    data class Result(
        val text: String = "",
        val promptTokens: Int = 0,
        val outputTokens: Int = 0,
        val millis: Long = 0,
        val cancelled: Boolean = false,
        val skippedNoModel: Boolean = false,
        val message: String = "",
    ) {
        val success: Boolean get() = message.isBlank() && text.isNotBlank()

        val tokensPerSecond: Double
            get() = if (millis <= 0) 0.0 else outputTokens * 1000.0 / millis
    }

    suspend fun status(): Status = withContext(Dispatchers.IO) {
        val states = runCatching { modelStore.states() }.getOrNull().orEmpty()
            .filter { it.entry?.kind == ModelKind.TEXT_GENERATION }
        val installedIds = states
            .filter { it.installed != null && it.filePresent }
            .mapNotNullTo(HashSet()) { it.entry?.id }
        val selected = runCatching { storage.loadAppSettings().activeTextModelId }
            .getOrDefault("")
        val ram = totalRamMb()
        val choice = ModelSelectionPolicy.choose(selected, installedIds, ram)
        val active = choice.activeId?.let { ModelCatalog.find(it) }
        Status(
            modelInstalled = active != null,
            modelName = active?.displayName.orEmpty(),
            activeModelId = active?.id.orEmpty(),
            selectedModelId = choice.selectedId,
            selectionReason = choice.reason,
            installedModelIds = installedIds.sorted(),
            deviceRamMb = ram,
            recommendedModelId = ModelSelectionPolicy.recommendedId(ram),
            loaded = engine.isLoaded,
            contextTokens = active?.contextTokens
                ?: TextGenerationPolicy.DEFAULT_CONTEXT_TOKENS,
            threads = active?.let { threadsFor(it) } ?: 0,
        )
    }

    /** Runs one registered AI task through the model with per-task thinking. */
    suspend fun generate(request: AiRequest): Result {
        val thinking = TextGenerationPolicy.thinkingFor(request.task)
        return generateInternal(
            system = request.system,
            user = request.user,
            thinking = thinking,
            sampling = TextGenerationPolicy.samplingFor(request, thinking),
        )
    }

    /**
     * Free-form generation for the Settings smoke test. Not used by the feed:
     * product tasks go through [generate] so their prompt ids stay versioned.
     */
    suspend fun generateFreeform(
        system: String,
        user: String,
        thinking: Boolean,
        maxTokens: Int = DEFAULT_SMOKE_TOKENS,
    ): Result = generateInternal(
        system = system,
        user = user,
        thinking = thinking,
        sampling = TextGenerationPolicy.samplingFor(
            maxTokens = maxTokens,
            temperature = 0.0,
            thinking = thinking,
            hardCap = MAX_SMOKE_TOKENS,
        ),
    )

    private suspend fun generateInternal(
        system: String,
        user: String,
        thinking: Boolean,
        sampling: TextGenerationPolicy.Sampling,
    ): Result = mutex.withLock {
        withContext(Dispatchers.Default) {
            if (unloadRequested) unloadLocked()
            if (!ensureLoadedLocked()) {
                Log.d(TAG, "Generation skipped: text model not installed")
                return@withContext Result(
                    skippedNoModel = true,
                    message = "The language model is not installed",
                )
            }
            val entry = activeEntry
            val charBudget = TextGenerationPolicy.promptCharBudget(
                contextTokens = entry?.contextTokens
                    ?: TextGenerationPolicy.DEFAULT_CONTEXT_TOKENS,
                maxOutputTokens = sampling.maxTokens,
            )
            val boundedSystem = TextGenerationPolicy.fitText(system, charBudget / 3)
            val maxUserChars = (charBudget - boundedSystem.length - TURN_OVERHEAD_CHARS)
                .coerceAtLeast(0)
            val family = entry?.family ?: ModelFamily.QWEN3
            val prompt = ChatPromptPolicy.render(
                family = family,
                system = boundedSystem,
                user = user,
                thinking = thinking,
                maxUserChars = maxUserChars,
            )
            val started = SystemClock.elapsedRealtime()
            generating = true
            cancelRequested = false
            try {
                // Plain generation: the runtime's native JSON grammar crashed
                // the process on this model (see LlamaEngine.generateJson).
                val raw = engine.generate(prompt, sampling)
                val elapsed = SystemClock.elapsedRealtime() - started
                val text = TextGenerationPolicy.cleanOutput(raw, thinking, family)
                Log.i(
                    TAG,
                    "Generated ${TextGenerationPolicy.estimateTokens(text)} tokens in " +
                        "${elapsed}ms (thinking=$thinking)",
                )
                Result(
                    text = text,
                    promptTokens = TextGenerationPolicy.estimateTokens(prompt),
                    outputTokens = TextGenerationPolicy.estimateTokens(text),
                    millis = elapsed,
                    cancelled = cancelRequested && text.isBlank(),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "Text generation failed", error)
                Result(message = error.message ?: "Generation failed")
            } finally {
                generating = false
                cancelRequested = false
                if (unloadRequested) unloadLocked()
            }
        }
    }

    /**
     * Interrupts the running generation. Does not take the mutex: the native
     * call holding it is exactly what must be stopped.
     */
    fun cancel() {
        cancelRequested = true
        engine.cancel()
    }

    /** Explicit unload from Settings; waits for an in-flight generation. */
    suspend fun unload() = mutex.withLock {
        withContext(Dispatchers.Default) { unloadLocked() }
    }

    /**
     * Phase 3.1a ON_STOP hook: the model plus its KV cache are hundreds of MB,
     * so they must not stay resident while the app is in the background.
     * If a generation is running, cancel it and let that call unload on exit.
     */
    fun unloadOnStop() {
        if (!engine.isLoaded) return
        unloadRequested = true
        engine.cancel()
        if (!generating && mutex.tryLock()) {
            try {
                unloadLocked()
            } finally {
                mutex.unlock()
            }
        }
    }

    private suspend fun ensureLoadedLocked(): Boolean {
        val states = runCatching { modelStore.states() }.getOrNull().orEmpty()
            .filter { it.entry?.kind == ModelKind.TEXT_GENERATION }
        val installedIds = states
            .filter { it.installed != null && it.filePresent }
            .mapNotNullTo(HashSet()) { it.entry?.id }
        val selected = runCatching { storage.loadAppSettings().activeTextModelId }
            .getOrDefault("")
        val choice = ModelSelectionPolicy.choose(selected, installedIds, totalRamMb())
        val entry = choice.activeId?.let { ModelCatalog.find(it) }
        val installed = states.firstOrNull { it.entry?.id == entry?.id }?.installed
        if (entry == null || installed == null) {
            unloadLocked()
            return false
        }
        val file = File(modelStore.directory(), installed.fileName)
        val key = "${entry.id}:${entry.version}:${entry.sha256}:" +
            "${file.length()}:${file.lastModified()}"
        if (key == loadedKey && engine.isLoaded) {
            activeEntry = entry
            return true
        }
        unloadLocked()
        val loaded = runCatching {
            engine.load(
                modelPath = file.absolutePath,
                contextTokens = entry.contextTokens,
                threads = threadsFor(entry),
            )
        }.getOrElse { error ->
            Log.w(TAG, "Could not load the language model", error)
            false
        }
        loadedKey = if (loaded) key else ""
        activeEntry = if (loaded) entry else null
        if (!loaded) Log.w(TAG, "The runtime rejected ${file.name}")
        return loaded
    }

    private fun threadsFor(entry: ModelCatalogEntry): Int =
        entry.threads.coerceIn(
            1,
            minOf(TextGenerationPolicy.MAX_THREADS, Runtime.getRuntime().availableProcessors()),
        )

    /** Total device RAM in MB (a model is never run on a device it cannot fit). */
    private fun totalRamMb(): Int {
        val manager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return 0
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        return (info.totalMem / (1024L * 1024L)).toInt()
    }

    private fun unloadLocked() {
        engine.unload()
        loadedKey = ""
        activeEntry = null
        unloadRequested = false
    }

    override fun close() {
        unloadOnStop()
    }

    companion object {
        private const val TAG = "FeederTextGen"

        /** Smoke-test bounds; product tasks use their own AiTask limits. */
        const val DEFAULT_SMOKE_TOKENS: Int = 96
        const val MAX_SMOKE_TOKENS: Int = 256

        /** Room for ChatML turn headers, the assistant prefix and the think prefill. */
        private const val TURN_OVERHEAD_CHARS: Int = 64

        @Volatile
        private var instance: TextGenerationService? = null

        fun getInstance(context: Context, storage: FeedStorage): TextGenerationService =
            instance ?: synchronized(this) {
                instance ?: TextGenerationService(context.applicationContext, storage)
                    .also { instance = it }
            }

        /** Called from Activity.onStop; no-op when the model never loaded. */
        fun unloadOnStopIfInitialized() {
            instance?.unloadOnStop()
        }
    }
}

/**
 * [TextGenerator] adapter for the 2.9c AI contract: the same service, exposed
 * to future task runners without leaking its lifecycle.
 */
class LlamaTextGenerator(
    private val service: TextGenerationService,
    override val modelId: String = ModelCatalog.QWEN3_0_6B.id,
) : TextGenerator {
    override suspend fun generate(request: AiRequest): AiResponse {
        val result = service.generate(request)
        return AiResponse(
            text = result.text,
            modelId = modelId,
            promptTokens = result.promptTokens,
            outputTokens = result.outputTokens,
        )
    }
}
