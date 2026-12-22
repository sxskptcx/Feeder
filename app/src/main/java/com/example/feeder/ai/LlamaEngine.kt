package com.example.feeder.ai

import com.llamatik.core.platform.LlamaBridge

/**
 * Phase 3.1a - the seam between Feeder and the native llama.cpp runtime.
 *
 * The interface exists so the generation service's lifecycle rules can be
 * reasoned about (and faked) without loading a 400 MB model, exactly like
 * [Embedder] abstracts ONNX Runtime. [LlamatikEngine] is the only production
 * implementation.
 */
interface LlamaEngine {
    val isLoaded: Boolean

    /** Loads [modelPath]; false when the runtime rejects the file. */
    fun load(
        modelPath: String,
        contextTokens: Int,
        threads: Int,
        backend: String = "cpu",
    ): Boolean

    /** Blocking generation of one already-rendered prompt. */
    fun generate(prompt: String, sampling: TextGenerationPolicy.Sampling): String

    /**
     * Generation with the runtime's JSON grammar (3.1b). The default falls
     * back to plain generation. Deliberately NOT overridden by the pinned
     * Llamatik runtime: its native `generateJson` aborted the process in
     * `llama_grammar_accept_token` on the emulator (Dec 2026), so the grammar
     * path stays reserved for a runtime version that proves it safe. The
     * prompt + strict validator + one repair retry is the shipping path.
     */
    fun generateJson(
        prompt: String,
        jsonSchema: String?,
        sampling: TextGenerationPolicy.Sampling,
    ): String = generate(prompt, sampling)

    /** Asks an in-flight generation to stop; returns its partial text. */
    fun cancel()

    /** Frees the model and its KV cache. Safe to call when not loaded. */
    fun unload()
}

/**
 * llama.cpp through Llamatik (`com.llamatik:core`, MIT, pinned at 2.2.2 - the
 * newest Kotlin-2.3-metadata release this project's Kotlin 2.2 compiler reads).
 *
 * Everything here runs on a worker thread: [LlamaBridge] methods are blocking
 * JNI calls. The service serializes access; this class only forwards.
 */
class LlamatikEngine : LlamaEngine {

    private var loaded: Boolean = false
    private var contextTokens: Int = TextGenerationPolicy.DEFAULT_CONTEXT_TOKENS
    private var threads: Int = TextGenerationPolicy.threads()

    override val isLoaded: Boolean get() = loaded

    override fun load(
        modelPath: String,
        contextTokens: Int,
        threads: Int,
        backend: String,
    ): Boolean {
        this.contextTokens = contextTokens.coerceAtLeast(128)
        this.threads = threads.coerceAtLeast(1)
        // Context/thread/mmap/batch only take effect at init time.
        applyParams(
            TextGenerationPolicy.samplingFor(
                maxTokens = 256,
                temperature = 0.0,
                thinking = false,
                hardCap = 256,
            ),
        )
        val ok = LlamaBridge.initGenerateModel(modelPath)
        loaded = ok
        return ok
    }

    override fun generate(prompt: String, sampling: TextGenerationPolicy.Sampling): String {
        check(loaded) { "The language model is not loaded" }
        applyParams(sampling)
        return LlamaBridge.generate(prompt)
    }

    override fun cancel() {
        if (loaded) LlamaBridge.nativeCancelGenerate()
    }

    override fun unload() {
        if (loaded) {
            try {
                LlamaBridge.shutdown()
            } catch (_: Exception) {
                // Best-effort native unload.
            }
        }
        loaded = false
    }

    private fun applyParams(sampling: TextGenerationPolicy.Sampling) {
        LlamaBridge.updateGenerateParams(
            temperature = sampling.temperature,
            maxTokens = sampling.maxTokens,
            topP = sampling.topP,
            topK = sampling.topK,
            repeatPenalty = sampling.repeatPenalty,
            contextLength = contextTokens,
            numThreads = threads,
            useMmap = true,
            flashAttention = false,
            batchSize = TextGenerationPolicy.BATCH_TOKENS,
            gpuLayers = 0,
        )
    }
}
