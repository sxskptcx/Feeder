package com.example.feeder.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.nio.LongBuffer

/**
 * Phase 3.0b - the real embedding runtime behind [Embedder], running the
 * installed all-MiniLM-L6-v2 int8 ONNX model with ONNX Runtime on the CPU.
 *
 * The pinned graph takes `input_ids`, `attention_mask` and `token_type_ids`
 * (int64) and outputs only `last_hidden_state`; the sentence vector is the
 * masked mean of the token rows, L2-normalized (see [EmbeddingMath]).
 *
 * Resource notes:
 *  - one [OrtSession] holds the 23 MB of weights plus activations; instances
 *    are cached by [EmbeddingService] and closed when the model changes;
 *  - inference is serialized by [mutex] (a backfill is a single consumer, and
 *    one run at a time keeps memory/thermals predictable);
 *  - intra-op threads are capped so a backfill does not saturate the device.
 */
class OnnxEmbedder(
    modelFile: File,
    private val tokenizer: WordPieceTokenizer,
    override val modelId: String,
    private val maxTokens: Int = WordPieceTokenizer.DEFAULT_MAX_LENGTH,
    threads: Int = DEFAULT_THREADS,
) : Embedder, Closeable {

    private val environment: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inputNames: Set<String>
    private val mutex = Mutex()

    /** Hidden size of the model output (384 for all-MiniLM-L6-v2). */
    override val dimension: Int

    init {
        require(modelFile.isFile) { "Embedding model file is missing: ${modelFile.name}" }
        val options = OrtSession.SessionOptions()
        try {
            options.setIntraOpNumThreads(threads.coerceAtLeast(1))
            options.setInterOpNumThreads(1)
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            session = environment.createSession(modelFile.absolutePath, options)
        } finally {
            options.close()
        }
        inputNames = session.inputNames
        require(KNOWN_INPUTS.containsAll(inputNames) && "input_ids" in inputNames) {
            "Unsupported embedding model inputs: $inputNames"
        }
        dimension = session.outputInfo.values.firstOrNull()
            ?.let { it.info as? ai.onnxruntime.TensorInfo }
            ?.shape?.lastOrNull()
            ?.takeIf { it > 0 }?.toInt() ?: DEFAULT_DIMENSION
    }

    override suspend fun embed(texts: List<String>): List<FloatArray> =
        withContext(Dispatchers.Default) {
            mutex.withLock { texts.map { embedOne(it) } }
        }

    private fun embedOne(text: String): FloatArray {
        val tokens = tokenizer.tokenize(text, maxTokens)
        val shape = longArrayOf(1L, tokens.length.toLong())
        val inputs = HashMap<String, OnnxTensor>()
        try {
            inputs["input_ids"] = OnnxTensor.createTensor(
                environment,
                LongBuffer.wrap(tokens.ids),
                shape,
            )
            if ("attention_mask" in inputNames) {
                inputs["attention_mask"] = OnnxTensor.createTensor(
                    environment,
                    LongBuffer.wrap(tokens.attentionMask),
                    shape,
                )
            }
            if ("token_type_ids" in inputNames) {
                inputs["token_type_ids"] = OnnxTensor.createTensor(
                    environment,
                    LongBuffer.wrap(LongArray(tokens.length)),
                    shape,
                )
            }
            session.run(inputs).use { result ->
                val output = result[0] as OnnxTensor
                val buffer = output.floatBuffer
                val hidden = Array(tokens.length) { FloatArray(dimension) { buffer.get() } }
                return EmbeddingMath.sentenceVector(hidden, tokens.attentionMask)
            }
        } finally {
            inputs.values.forEach {
                try {
                    it.close()
                } catch (_: Exception) {
                    // Best-effort tensor cleanup.
                }
            }
        }
    }

    override fun close() {
        try {
            session.close()
        } catch (_: Exception) {
            // Best-effort session cleanup.
        }
    }

    companion object {
        const val DEFAULT_THREADS: Int = 2
        const val DEFAULT_DIMENSION: Int = 384
        private val KNOWN_INPUTS = setOf("input_ids", "attention_mask", "token_type_ids")
    }
}
