package com.example.feeder.ai

import android.content.Context
import android.app.ActivityManager
import android.content.pm.ApplicationInfo
import android.os.Build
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
    private val engine: LlamaEngine = defaultEngine(),
) : Closeable {

    private val appContext: Context = context.applicationContext
    private val modelStore = ModelStore(appContext, storage)
    private val mutex = Mutex()
    private val devPrefs = appContext.getSharedPreferences(DEV_PREFS, Context.MODE_PRIVATE)

    private var loadedKey: String = ""

    /** The catalog entry backing the loaded session (null when unloaded). */
    private var activeEntry: ModelCatalogEntry? = null
    private var activeBackend: String = ""
    private var activeContextTokens: Int = TextGenerationPolicy.DEFAULT_CONTEXT_TOKENS

    /**
     * Set if Hexagon FastRPC mmap/load fails in this process (e.g. VA pressure
     * after long uptime); subsequent loads automatically use CPU fallback.
     */
    @Volatile
    private var hexagonFallbackToCpu: Boolean = false

    @Volatile
    private var generating: Boolean = false

    @Volatile
    private var cancelRequested: Boolean = false

    @Volatile
    private var unloadRequested: Boolean = false

    /** Blocking host-server request that [cancel] can interrupt. */
    @Volatile
    private var activeHttp: java.net.HttpURLConnection? = null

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
        val backend: String = "",
        val backendLabel: String = "",
        val loaded: Boolean = false,
        val contextTokens: Int = TextGenerationPolicy.DEFAULT_CONTEXT_TOKENS,
        val threads: Int = 0,
        /** Routed model for discovery queries (light abliterated 0.6B when installed). */
        val queryModelId: String = "",
        val queryModelName: String = "",
        val queryContextTokens: Int = TextGenerationPolicy.DEFAULT_CONTEXT_TOKENS,
        /** Debug-only: a host llama.cpp server replacing the on-device model. */
        val devServerUrl: String = "",
    )

    /** Outcome of one generation. Empty [message] means success. */
    data class Result(
        val text: String = "",
        val modelId: String = "",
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
        val devUrl = devServerUrl()
        val states = runCatching { modelStore.states() }.getOrNull().orEmpty()
            .filter { it.entry?.kind == ModelKind.TEXT_GENERATION }
        val installedIds = states
            .filter { it.installed != null && it.filePresent }
            .mapNotNullTo(HashSet()) { it.entry?.id }
        val selected = runCatching { storage.loadAppSettings().activeTextModelId }
            .getOrDefault("")
        val ram = totalRamMb()
        val device = device()
        val choice = ModelSelectionPolicy.choose(selected, installedIds, device)
        val queryChoice = ModelSelectionPolicy.route(
            AiTask.RandomQueries,
            selected,
            installedIds,
            device,
        )
        val active = choice.activeId?.let { ModelCatalog.find(it) }
        val queryActive = queryChoice.activeId?.let { ModelCatalog.find(it) }
        if (devUrl.isNotEmpty()) {
            // The host server has no local file, but it can run every task.
            return@withContext Status(
                modelInstalled = true,
                modelName = "Host server",
                activeModelId = DEV_MODEL_ID,
                selectedModelId = choice.selectedId,
                selectionReason = "Developer host server: $devUrl",
                installedModelIds = installedIds.sorted(),
                deviceRamMb = ram,
                recommendedModelId = ModelSelectionPolicy.recommendedId(device),
                loaded = engine.isLoaded,
                contextTokens = DEV_CONTEXT_TOKENS,
                threads = 0,
                queryModelId = DEV_MODEL_ID,
                queryModelName = "Host server",
                queryContextTokens = DEV_CONTEXT_TOKENS,
                devServerUrl = devUrl,
            )
        }
        Status(
            modelInstalled = active != null || queryActive != null,
            modelName = active?.displayName.orEmpty(),
            activeModelId = active?.id.orEmpty(),
            selectedModelId = choice.selectedId,
            selectionReason = choice.reason,
            installedModelIds = installedIds.sorted(),
            deviceRamMb = ram,
            recommendedModelId = ModelSelectionPolicy.recommendedId(device),
            backend = active?.let {
                DeviceBackendPolicy.backendFor(device, it.sizeBytes, it.contextTokens)
            }.orEmpty(),
            backendLabel = active?.let {
                DeviceBackendPolicy.describe(
                    device,
                    DeviceBackendPolicy.backendFor(device, it.sizeBytes, it.contextTokens),
                )
            }.orEmpty(),
            loaded = engine.isLoaded,
            contextTokens = active?.contextTokens
                ?: TextGenerationPolicy.DEFAULT_CONTEXT_TOKENS,
            threads = active?.let { threadsFor(it) } ?: 0,
            queryModelId = queryActive?.id.orEmpty(),
            queryModelName = queryActive?.displayName.orEmpty(),
            queryContextTokens = queryActive?.contextTokens
                ?: TextGenerationPolicy.DEFAULT_CONTEXT_TOKENS,
        )
    }

    /** Runs one registered AI task through the model with per-task thinking. */
    suspend fun generate(request: AiRequest): Result {
        val thinking = TextGenerationPolicy.thinkingFor(request.task)
        return generateInternal(
            task = request.task,
            requestedModelId = request.modelId,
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
        task = null,
        requestedModelId = "",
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
        task: AiTask?,
        requestedModelId: String,
        system: String,
        user: String,
        thinking: Boolean,
        sampling: TextGenerationPolicy.Sampling,
    ): Result = mutex.withLock {
        withContext(Dispatchers.Default) {
            val devUrl = devServerUrl()
            if (devUrl.isEmpty()) {
                if (unloadRequested) unloadLocked()
                val loaded = ensureLoadedLocked(task, requestedModelId)
                if (loaded == null) {
                    Log.d(TAG, "Generation skipped: text model not installed")
                    return@withContext Result(
                        skippedNoModel = true,
                        message = "The language model is not installed",
                    )
                }
            }
            val entry = if (devUrl.isEmpty()) activeEntry else null
            val modelId = if (devUrl.isNotEmpty()) DEV_MODEL_ID else entry?.id.orEmpty()
            val effectiveContextTokens = if (devUrl.isNotEmpty()) {
                DEV_CONTEXT_TOKENS
            } else {
                activeContextTokens.takeIf { it > 0 }
                    ?: entry?.contextTokens
                    ?: TextGenerationPolicy.DEFAULT_CONTEXT_TOKENS
            }
            val charBudget = TextGenerationPolicy.promptCharBudget(
                contextTokens = effectiveContextTokens,
                maxOutputTokens = sampling.maxTokens,
            )
            val systemLimit = maxOf(
                charBudget / 3,
                minOf(system.length, charBudget * 3 / 5),
            )
            val boundedSystem = TextGenerationPolicy.fitText(system, systemLimit)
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
                val raw = if (devUrl.isNotEmpty()) {
                    generateOverHttp(devUrl, prompt, sampling)
                } else {
                    try {
                        engine.generate(prompt, sampling)
                    } catch (nativeError: Exception) {
                        if (activeBackend != DeviceBackendPolicy.CPU && !cancelRequested) {
                            Log.w(
                                TAG,
                                "Accelerated generation on $activeBackend failed " +
                                    "(${nativeError.message}); falling back to CPU",
                                nativeError,
                            )
                            hexagonFallbackToCpu = true
                            unloadLocked()
                            val reloaded = ensureLoadedLocked(task, requestedModelId, forceCpu = true)
                            if (reloaded == null) throw nativeError
                            engine.generate(prompt, sampling)
                        } else {
                            throw nativeError
                        }
                    }
                }
                if (devUrl.isNotEmpty()) {
                    // Debug-only diagnosis: the host server is a development tool.
                    Log.d(TAG, "Host raw: ${raw.replace('\n', ' ').take(500)}")
                }
                val elapsed = SystemClock.elapsedRealtime() - started
                val text = TextGenerationPolicy.cleanOutput(raw, thinking, family)
                Log.i(
                    TAG,
                    "Generated ${TextGenerationPolicy.estimateTokens(text)} tokens in " +
                        "${elapsed}ms (task=${task?.id ?: "freeform"}, model=$modelId, " +
                        "thinking=$thinking)",
                )
                Result(
                    text = text,
                    modelId = modelId,
                    promptTokens = TextGenerationPolicy.estimateTokens(prompt),
                    outputTokens = TextGenerationPolicy.estimateTokens(text),
                    millis = elapsed,
                    cancelled = cancelRequested && text.isBlank(),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "Text generation failed", error)
                Result(modelId = modelId, message = error.message ?: "Generation failed")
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
        activeHttp?.let {
            try {
                it.disconnect()
            } catch (_: Exception) {
                // Best-effort cancel of the active HTTP call.
            }
        }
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

    // ------------------------------------------------------------------
    // Debug-only host server (emulator development)
    // ------------------------------------------------------------------

    /**
     * The host llama.cpp URL, read only in debuggable builds. A release build
     * always returns "" so a stray preference can never route user data off
     * the device.
     */
    fun devServerUrl(): String {
        val debuggable =
            (appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) return ""
        return devPrefs.getString(KEY_DEV_URL, "").orEmpty().trim()
    }

    fun setDevServerUrl(url: String) {
        devPrefs.edit().putString(KEY_DEV_URL, url.trim()).apply()
    }

    /**
     * One blocking request to llama-server's raw /completion endpoint. The
     * prompt is already rendered by [ChatPromptPolicy], so no chat template is
     * applied twice. [activeHttp] lets [cancel] disconnect the socket.
     */
    private fun generateOverHttp(
        baseUrl: String,
        prompt: String,
        sampling: TextGenerationPolicy.Sampling,
    ): String {
        val endpoint = baseUrl.trimEnd('/') + "/completion"
        val payload = kotlinx.serialization.json.buildJsonObject {
            put("prompt", kotlinx.serialization.json.JsonPrimitive(prompt))
            put("n_predict", kotlinx.serialization.json.JsonPrimitive(sampling.maxTokens))
            put("temperature", kotlinx.serialization.json.JsonPrimitive(sampling.temperature))
            put("top_p", kotlinx.serialization.json.JsonPrimitive(sampling.topP))
            put("top_k", kotlinx.serialization.json.JsonPrimitive(sampling.topK))
            put(
                "repeat_penalty",
                kotlinx.serialization.json.JsonPrimitive(sampling.repeatPenalty),
            )
            put("stream", kotlinx.serialization.json.JsonPrimitive(false))
            put("cache_prompt", kotlinx.serialization.json.JsonPrimitive(true))
        }.toString()
        val connection = java.net.URL(endpoint).openConnection() as java.net.HttpURLConnection
        activeHttp = connection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 5_000
            connection.readTimeout = 600_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(payload.toByteArray()) }
            val code = connection.responseCode
            val body = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()
                ?.use { it.readText() }
                .orEmpty()
            if (code !in 200..299) {
                throw java.io.IOException("Host server HTTP $code: ${body.take(200)}")
            }
            val objectBody = kotlinx.serialization.json.Json
                .parseToJsonElement(body) as? kotlinx.serialization.json.JsonObject
                ?: throw java.io.IOException("Host server returned non-JSON")
            return (objectBody["content"] as? kotlinx.serialization.json.JsonPrimitive)
                ?.content
                .orEmpty()
        } finally {
            activeHttp = null
            try {
                connection.disconnect()
            } catch (_: Exception) {
                // Best-effort disconnect.
            }
        }
    }

    /**
     * Loads the model routed for [task] (or [requestedModelId] when set).
     * Only one session is kept alive at a time: switching tasks unloads the
     * previous model first, preserving the single Hexagon session rule.
     */
    private suspend fun ensureLoadedLocked(
        task: AiTask?,
        requestedModelId: String,
        forceCpu: Boolean = false,
    ): ModelCatalogEntry? {
        val states = runCatching { modelStore.states() }.getOrNull().orEmpty()
            .filter { it.entry?.kind == ModelKind.TEXT_GENERATION }
        val installedIds = states
            .filter { it.installed != null && it.filePresent }
            .mapNotNullTo(HashSet()) { it.entry?.id }
        val selected = runCatching { storage.loadAppSettings().activeTextModelId }
            .getOrDefault("")
        val device = device()
        val requested = requestedModelId.trim()
        val override = requested.takeIf { it.isNotEmpty() }?.let { id ->
            val entry = ModelCatalog.find(id)
            if (entry != null && id in installedIds &&
                ModelSelectionPolicy.fits(entry, device.totalRamMb)
            ) {
                ModelSelectionPolicy.Choice(id, id, fellBack = false, reason = "Requested model")
            } else {
                null
            }
        }
        val choice = override ?: ModelSelectionPolicy.route(task, selected, installedIds, device)
        val entry = choice.activeId?.let { ModelCatalog.find(it) }
        val installed = states.firstOrNull { it.entry?.id == entry?.id }?.installed
        if (entry == null || installed == null) {
            unloadLocked()
            return null
        }
        val file = File(modelStore.directory(), installed.fileName)
        val preferredBackend = if (forceCpu || hexagonFallbackToCpu) {
            DeviceBackendPolicy.CPU
        } else {
            DeviceBackendPolicy.backendFor(
                device,
                file.length(),
                entry.contextTokens,
            )
        }
        val key = "${entry.id}:${entry.version}:${entry.sha256}:" +
            "${file.length()}:${file.lastModified()}:$preferredBackend"
        if (key == loadedKey && engine.isLoaded) {
            activeEntry = entry
            return entry
        }
        unloadLocked()
        // A ~2.5 GB model (Qwen3 4B) plus 4096 f16 KV cache (~576 MB) plus HTP
        // scratch (~163 MB) crowds the single ~3.5 GB Hexagon VA ceiling and
        // triggers fastrpc_mmap EFAULT after app uptime. Capping HTP1 context
        // to 2048 for >2 GB models cuts KV cache in half (~288 MB headroom).
        fun contextFor(backend: String): Int =
            if (backend == DeviceBackendPolicy.HTP1 && file.length() >= LARGE_HTP_MODEL_BYTES) {
                minOf(entry.contextTokens, LARGE_HTP_SAFE_CONTEXT_TOKENS)
            } else {
                entry.contextTokens
            }

        fun tryLoad(backend: String): Boolean {
            val ctx = contextFor(backend)
            Log.i(
                TAG,
                "Loading ${entry.displayName} on ${DeviceBackendPolicy.describe(device, backend)} " +
                    "(task=${task?.id ?: "freeform"}, ctx=$ctx)",
            )
            val ok = runCatching {
                engine.load(
                    modelPath = file.absolutePath,
                    contextTokens = ctx,
                    threads = threadsFor(entry),
                    backend = backend,
                )
            }.getOrElse { error ->
                Log.w(TAG, "Could not load the language model on $backend", error)
                false
            }
            if (ok) {
                activeBackend = backend
                activeContextTokens = ctx
            }
            return ok
        }

        var chosenBackend = preferredBackend
        var loaded = tryLoad(chosenBackend)
        if (!loaded && chosenBackend != DeviceBackendPolicy.CPU) {
            Log.w(TAG, "Accelerated load failed on $chosenBackend; retrying on CPU")
            hexagonFallbackToCpu = true
            chosenBackend = DeviceBackendPolicy.CPU
            loaded = tryLoad(chosenBackend)
        }
        loadedKey = if (loaded) {
            "${entry.id}:${entry.version}:${entry.sha256}:" +
                "${file.length()}:${file.lastModified()}:$chosenBackend"
        } else {
            ""
        }
        activeEntry = if (loaded) entry else null
        if (!loaded) {
            activeBackend = ""
            activeContextTokens = TextGenerationPolicy.DEFAULT_CONTEXT_TOKENS
            Log.w(TAG, "The runtime rejected ${file.name}")
        }
        return if (loaded) entry else null
    }

    private fun threadsFor(entry: ModelCatalogEntry): Int =
        entry.threads.coerceIn(
            1,
            minOf(TextGenerationPolicy.MAX_THREADS, Runtime.getRuntime().availableProcessors()),
        )

    /** Device facts for the backend policy; SoC properties need API 31. */
    private fun device(): DeviceBackendPolicy.Device = DeviceBackendPolicy.Device(
        socModel = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else "",
        socManufacturer = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER else "",
        totalRamMb = totalRamMb(),
        abis = Build.SUPPORTED_ABIS.toList(),
        nativeAvailable = NativeLlama.available,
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
        activeBackend = ""
        activeContextTokens = TextGenerationPolicy.DEFAULT_CONTEXT_TOKENS
        unloadRequested = false
    }

    override fun close() {
        unloadOnStop()
    }

    companion object {
        private const val TAG = "FeederTextGen"
        private const val LARGE_HTP_MODEL_BYTES: Long = 2_000_000_000L
        private const val LARGE_HTP_SAFE_CONTEXT_TOKENS: Int = 4_096

        /**
         * arm64 packages the accelerated llama.cpp bridge; everywhere else
         * (the x86_64 emulator) keeps the proven Llamatik CPU runtime.
         */
        private fun defaultEngine(): LlamaEngine =
            if (NativeLlama.available) NativeLlamaEngine() else LlamatikEngine()

        /** Debug-only host server setting (SharedPreferences, never a backup). */
        private const val DEV_PREFS = "ai_dev"
        private const val KEY_DEV_URL = "server_url"
        const val DEV_MODEL_ID = "dev-host-server"
        const val DEV_CONTEXT_TOKENS = 8192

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
