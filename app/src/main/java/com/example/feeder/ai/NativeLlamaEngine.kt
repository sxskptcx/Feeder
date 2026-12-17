package com.example.feeder.ai

/**
 * Phase 3.1c - the accelerated llama.cpp engine over [NativeLlama].
 *
 * Only usable on arm64 where the native bridge is packaged. The CPU fallback
 * (and every non-arm64 device) keeps using the Llamatik engine, so this class
 * only ever replaces the engine when the policy asked for acceleration.
 */
class NativeLlamaEngine : LlamaEngine {

    private var handle: Long = 0L
    private var loaded: Boolean = false

    override val isLoaded: Boolean get() = loaded

    override fun load(
        modelPath: String,
        contextTokens: Int,
        threads: Int,
        backend: String,
    ): Boolean {
        unload()
        handle = NativeLlama.nativeInit(modelPath, backend, contextTokens, threads)
        loaded = handle != 0L
        return loaded
    }

    override fun generate(
        prompt: String,
        sampling: TextGenerationPolicy.Sampling,
    ): String {
        check(loaded) { "The language model is not loaded" }
        return NativeLlama.nativeGenerate(
            handle = handle,
            prompt = prompt,
            maxTokens = sampling.maxTokens,
            temperature = sampling.temperature,
            topP = sampling.topP,
            topK = sampling.topK,
            repeatPenalty = sampling.repeatPenalty,
        )
    }

    override fun cancel() {
        if (handle != 0L) NativeLlama.nativeCancel(handle)
    }

    override fun unload() {
        if (handle != 0L) NativeLlama.nativeFree(handle)
        handle = 0L
        loaded = false
    }
}
