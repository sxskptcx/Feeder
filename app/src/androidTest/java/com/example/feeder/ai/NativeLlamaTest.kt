package com.example.feeder.ai

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Phase 3.1c S2 acceptance: the JNI wrapper really generates on the device.
 *
 * The Hexagon env vars are read once per process, so run one backend per
 * instrumentation invocation:
 *   adb shell am instrument -w -e class \
 *     com.example.feeder.ai.NativeLlamaTest#hexagonGenerates \
 *     com.example.feeder.test/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4::class)
class NativeLlamaTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun modelFile(): File? = listOf(
        "Qwen3-0.6B-Q4_K_M.gguf",
        "Qwen3-4B-Instruct-2507-abliterated.i1-Q4_K_M.gguf",
        "Qwen3-8B-Q4_K_M.gguf",
    ).map { File(context.filesDir, "models/$it") }
        .firstOrNull { it.exists() }

    @Test
    fun cpuGenerates() = generate("cpu")

    @Test
    fun hexagonGenerates() = generate("htp1")

    private fun generate(backend: String) {
        assumeTrue("native engine not available", NativeLlama.available)
        val model = modelFile()
        assumeTrue("no text model installed on the device", model != null)
        val handle = NativeLlama.nativeInit(model!!.absolutePath, backend, 2048, 4)
        assertTrue("nativeInit failed for $backend", handle != 0L)
        try {
            val output = NativeLlama.nativeGenerate(
                handle,
                prompt = "Reply with exactly one word: ready",
                maxTokens = 16,
                temperature = 0f,
                topP = 0.8f,
                topK = 20,
                repeatPenalty = 1.1f,
            )
            println("$backend -> $output")
            assertTrue("blank output from $backend", output.isNotBlank())
        } finally {
            NativeLlama.nativeFree(handle)
        }
    }
}
