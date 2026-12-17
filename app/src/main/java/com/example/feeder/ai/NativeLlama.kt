package com.example.feeder.ai

import android.os.Build
import android.util.Log

/**
 * Phase 3.1c - the accelerated llama.cpp bridge.
 *
 * The arm64 build packages Qualcomm's Adreno OpenCL and Hexagon NPU backends
 * next to the CPU fallback. Other ABIs (the x86_64 emulator) load an empty stub
 * and [available] is false, so callers stay on the existing CPU runtime.
 */
object NativeLlama {

    private const val TAG = "FeederNative"

    private val loadError: String? = try {
        System.loadLibrary("feeder_llama")
        null
    } catch (error: Throwable) {
        Log.w(TAG, "Native engine unavailable", error)
        error.message ?: error.javaClass.simpleName
    }

    val available: Boolean
        get() = loadError == null && Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }

    fun loadError(): String? = loadError

    /**
     * Loads a model. [backend] is "cpu", "gpu" (Adreno OpenCL), "htp1" (one
     * Hexagon session) or "htp2" (two sessions for large models).
     * Returns 0 on failure.
     */
    external fun nativeInit(
        modelPath: String,
        backend: String,
        contextTokens: Int,
        threads: Int,
    ): Long

    external fun nativeGenerate(
        handle: Long,
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        topK: Int,
        repeatPenalty: Float,
    ): String

    external fun nativeCancel(handle: Long)

    external fun nativeFree(handle: Long)
}
