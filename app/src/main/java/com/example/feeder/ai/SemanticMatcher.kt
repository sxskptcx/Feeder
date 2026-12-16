package com.example.feeder.ai

import android.util.Log
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.CancellationException

/**
 * Phase 3.0c - the bounded, asynchronous candidate matcher.
 *
 * It turns candidate videos into vectors WITHOUT ever blocking the 250 ms
 * curation loop:
 *  - the feed enqueues only the candidates its non-semantic score already
 *    promoted into the prefetch window (bounded work per pass);
 *  - a background loop embeds a small batch at a time through the shared
 *    [EmbeddingService] and stores the normalized vector in a bounded
 *    session cache ([SemanticVectorCache]) - never on disk, because the
 *    unplayed pool is unbounded;
 *  - the curator reads [vectorFor] synchronously: a page is matched only once
 *    its vector exists, otherwise it keeps its lexical score.
 *
 * Only explicit eats + menu topics feed the interest index; candidate vectors
 * are text understanding, not a preference signal by themselves.
 */
class SemanticMatcher(
    private val embeddings: EmbeddingService,
    private val cache: SemanticVectorCache = SemanticVectorCache(),
    private val maxPending: Int = MAX_PENDING,
    private val maxBatch: Int = MAX_BATCH,
) : CandidateVectorSource {

    private val lock = Any()
    private val pending = LinkedHashSet<String>()
    private val texts = HashMap<String, String>()

    @Volatile
    private var index: SemanticIndex = SemanticIndex.EMPTY

    /** Incremented whenever a new candidate vector lands (for logging/tests). */
    @Volatile
    var version: Int = 0
        private set

    /** The current aggregated profile (an immutable snapshot). */
    val interests: SemanticIndex get() = index

    /** Replaces the profile after a backfill or a menu edit. */
    fun setInterests(list: List<SemanticInterest>) {
        index = SemanticIndex.of(list)
        Log.d(
            TAG,
            "Semantic index: ${index.size} interest(s)" +
                index.interests.take(3).joinToString(prefix = " [", postfix = "]") { it.label },
        )
    }

    override fun vectorFor(pageUrl: String): FloatArray? = cache.get(pageUrl)

    /** The semantic match of an already-embedded page (empty when absent). */
    fun match(pageUrl: String): SemanticMatch = index.match(cache.get(pageUrl))

    /**
     * Queues [item] for embedding unless it is cached or already queued.
     * The queue is bounded: the oldest entry is dropped, because it will be
     * re-enqueued by the next curation pass if it still matters.
     */
    fun enqueue(item: FeedItem) {
        val url = item.pageUrl
        if (url.isBlank() || cache.contains(url)) return
        val text = SemanticProfilePolicy.candidateText(
            title = item.title,
            creator = item.creator,
            description = item.description,
        )
        if (text.isBlank()) return
        synchronized(lock) {
            if (pending.contains(url)) {
                texts[url] = text
                return
            }
            if (pending.size >= maxPending) {
                val oldest = pending.firstOrNull()
                if (oldest != null) {
                    pending.remove(oldest)
                    texts.remove(oldest)
                }
            }
            pending.add(url)
            texts[url] = text
        }
    }

    /**
     * Embeds at most [maxBatch] queued candidates.
     * Returns how many vectors were stored; a missing model re-queues the
     * batch instead of losing it, and the caller backs off.
     */
    suspend fun runPending(): Int {
        val batch = synchronized(lock) {
            val urls = pending.take(maxBatch)
            urls.forEach { pending.remove(it) }
            urls.mapNotNull { url -> texts.remove(url)?.let { url to it } }
        }
        if (batch.isEmpty()) return 0
        val vectors = try {
            embeddings.embedTexts(batch.map { it.second })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Candidate embedding failed", error)
            null
        }
        if (vectors == null) {
            requeue(batch)
            return 0
        }
        var stored = 0
        batch.forEachIndexed { index, (url, _) ->
            val vector = SemanticProfilePolicy.normalize(vectors.getOrNull(index))
                ?: return@forEachIndexed
            cache.put(url, vector)
            stored++
            val match = this.index.match(vector)
            if (match.isMatch) {
                Log.d(TAG, "Candidate match ${(match.similarity * 100).toInt()}%: ${match.label}")
            }
        }
        if (stored > 0) {
            version++
            Log.d(TAG, "Embedded $stored candidate(s); cache=${cache.size()}")
        }
        return stored
    }

    fun pendingCount(): Int = synchronized(lock) { pending.size }

    fun cachedCount(): Int = cache.size()

    private fun requeue(batch: List<Pair<String, String>>) {
        synchronized(lock) {
            for ((url, text) in batch.asReversed()) {
                if (pending.size >= maxPending) {
                    val oldest = pending.firstOrNull() ?: break
                    pending.remove(oldest)
                    texts.remove(oldest)
                }
                pending.add(url)
                texts[url] = text
            }
        }
    }

    companion object {
        private const val TAG = "FeederSemantic"

        /** Bounded queue: a few screens of candidates, never the whole pool. */
        const val MAX_PENDING = 256

        /** ONNX is serialized; small batches keep latency predictable. */
        const val MAX_BATCH = 8
    }
}
