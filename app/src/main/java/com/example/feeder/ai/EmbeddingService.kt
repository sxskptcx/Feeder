package com.example.feeder.ai

import android.content.Context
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
 * Phase 3.0b - Android coordinator that turns the installed embedding model
 * into vectors in `feed_embeddings.json`.
 *
 * Responsibilities:
 *  - own the ONNX session lifecycle (created lazily, reused, closed when the
 *    model file changes or disappears);
 *  - load the WordPiece vocabulary from the bundled asset;
 *  - run one incremental backfill at a time (mutex) and persist the result as
 *    a single document write.
 *
 * The decision logic lives in [EmbeddingBackfillPolicy] (pure JVM); this class
 * is only the glue to assets, the model store and storage. A missing model is
 * not an error: the backfill reports `skippedNoModel` and the app works
 * exactly as before.
 */
class EmbeddingService private constructor(
    context: Context,
    private val storage: FeedStorage,
) : Closeable {

    private val appContext: Context = context.applicationContext
    private val modelStore = ModelStore(appContext, storage)
    private val backfillMutex = Mutex()

    private var cachedEmbedder: OnnxEmbedder? = null
    private var cachedEmbedderKey: String = ""

    private val tokenizer: WordPieceTokenizer by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        WordPieceTokenizer(loadVocabulary())
    }

    /** What Settings shows without creating an inference session. */
    data class Status(
        val modelInstalled: Boolean = false,
        val modelName: String = "",
        val vectorModel: String = "",
        val dim: Int = 0,
        val vectors: Int = 0,
        val videoVectors: Int = 0,
        val topicVectors: Int = 0,
        val lastUpdatedAt: Long = 0,
    )

    /** Outcome of one backfill run. */
    data class Result(
        val embedded: Int = 0,
        val removed: Int = 0,
        val total: Int = 0,
        val skippedNoModel: Boolean = false,
        val message: String = "",
    ) {
        val changed: Boolean get() = embedded > 0 || removed > 0
    }

    suspend fun status(): Status = withContext(Dispatchers.IO) {
        val rows = storage.loadEmbeddings()
        val state = modelStore.states().firstOrNull { it.entry?.id == ModelCatalog.MINILM.id }
        Status(
            modelInstalled = state?.filePresent == true,
            modelName = ModelCatalog.MINILM.displayName,
            vectorModel = rows.firstOrNull()?.model.orEmpty(),
            dim = rows.firstOrNull()?.dim ?: 0,
            vectors = rows.size,
            videoVectors = rows.count { it.kind == EmbeddingBackfillPolicy.KIND_VIDEO },
            topicVectors = rows.count { it.kind == EmbeddingBackfillPolicy.KIND_TOPIC },
            lastUpdatedAt = rows.maxOfOrNull { it.updatedAt } ?: 0,
        )
    }

    /**
     * Incrementally fills the vector table for eats and menu topics. Safe to
     * call on every app start: with nothing new it does one read and no write.
     */
    suspend fun backfill(): Result = backfillMutex.withLock {
        withContext(Dispatchers.IO) {
            val state = modelStore.states().firstOrNull { it.entry?.id == ModelCatalog.MINILM.id }
            val installed = state?.installed
            if (state?.filePresent != true || installed == null) {
                closeEmbedder()
                Log.d(TAG, "Backfill skipped: embedding model not installed")
                return@withContext Result(
                    skippedNoModel = true,
                    message = "The embedding model is not installed",
                )
            }
            try {
                val embedder = embedderFor(installed)
                val enrichment = storage.loadEatEnrichment().associateBy { it.key }
                val eats = storage.loadEatEvents().map { event ->
                    val merged = EatEnrichmentPolicy.overlay(event, enrichment)
                    if (merged == null) event else event.copy(evidence = merged)
                }
                val profile = storage.loadUserProfile()
                val existing = storage.loadEmbeddings()
                val modelId = vectorSpaceId(installed)
                val plan = EmbeddingBackfillPolicy.plan(
                    eats = eats,
                    menuItems = profile.menuItems,
                    menuUpdatedAt = profile.lastUpdated,
                    existing = existing,
                    modelId = modelId,
                    dim = embedder.dimension,
                )
                if (!plan.needsWrite) {
                    Log.d(TAG, "Backfill: up to date (${existing.size} vectors)")
                    return@withContext Result(total = existing.size)
                }
                val vectors: Map<String, FloatArray> = if (plan.jobs.isEmpty()) {
                    emptyMap()
                } else {
                    val embedded = embedder.embed(plan.jobs.map { it.text })
                    plan.jobs.mapIndexedNotNull { index, job ->
                        embedded.getOrNull(index)?.let { job.key to it }
                    }.toMap()
                }
                val rows = EmbeddingBackfillPolicy.integrate(
                    existing = existing,
                    plan = plan,
                    vectors = vectors,
                    modelId = modelId,
                    dim = embedder.dimension,
                )
                storage.saveEmbeddings(rows, modelId, embedder.dimension)
                Log.i(
                    TAG,
                    "Backfill: embedded=${vectors.size} removed=${plan.droppedKeys.size} " +
                        "before=${existing.size} after=${rows.size}",
                )
                Result(
                    embedded = vectors.size,
                    removed = plan.droppedKeys.size,
                    total = rows.size,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "Embedding backfill failed", error)
                Result(message = error.message ?: "Embedding failed")
            }
        }
    }

    /** Creates (or reuses) the session for the currently installed model bytes. */
    private fun embedderFor(installed: InstalledModel): OnnxEmbedder {
        val file = File(modelStore.directory(), installed.fileName)
        val key = "${installed.id}:${installed.version}:${installed.sha256}:" +
            "${file.length()}:${file.lastModified()}"
        cachedEmbedder?.let { if (cachedEmbedderKey == key) return it }
        closeEmbedder()
        val created = OnnxEmbedder(
            modelFile = file,
            tokenizer = tokenizer,
            modelId = vectorSpaceId(installed),
        )
        cachedEmbedder = created
        cachedEmbedderKey = key
        return created
    }

    private fun closeEmbedder() {
        cachedEmbedder?.close()
        cachedEmbedder = null
        cachedEmbedderKey = ""
    }

    private fun loadVocabulary(): Map<String, Int> {
        val vocab = HashMap<String, Int>(32_000)
        appContext.assets.open(VOCAB_ASSET).bufferedReader(Charsets.UTF_8).useLines { lines ->
            var index = 0
            for (line in lines) {
                vocab[line] = index
                index++
            }
        }
        check(vocab.isNotEmpty()) { "Embedding vocabulary asset is empty" }
        return vocab
    }

    override fun close() {
        closeEmbedder()
    }

    companion object {
        private const val TAG = "FeederEmbedding"

        /** WordPiece vocabulary shipped with the app (232 KB, pinned by test). */
        const val VOCAB_ASSET: String = "ai/vocab.txt"

        @Volatile
        private var instance: EmbeddingService? = null

        fun getInstance(context: Context, storage: FeedStorage): EmbeddingService =
            instance ?: synchronized(this) {
                instance ?: EmbeddingService(context.applicationContext, storage).also { instance = it }
            }

        /**
         * Identity of the vector space a model version produces. Stored in
         * every row, so upgrading the model re-embeds instead of mixing
         * incompatible spaces.
         */
        fun vectorSpaceId(installed: InstalledModel): String = "${installed.id}:v${installed.version}"
    }
}
