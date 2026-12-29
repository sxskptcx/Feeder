package com.example.feeder.evidence

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.feeder.feed.StreamResolver
import com.example.feeder.storage.EvidencePolicy
import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.FeedStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Best-effort backfill of the eat evidence sidecar (2.9a.1).
 *
 * Only legacy eats with no embedded evidence are processed: new eats already
 * capture resolver metadata at eat time. Each run:
 *  - respects a 30-minute cooldown and a battery/network constraint,
 *  - resolves at most [MAX_PER_RUN] page URLs through [StreamResolver],
 *  - stores bounded evidence in eat_enrichment.json (never rewrites the eat),
 *  - rotates through the legacy list so one dead URL cannot block the rest,
 *  - prunes sidecar entries whose eat no longer exists.
 *
 * Failures are logged and skipped; the next app start enqueues another run.
 */
class EvidenceEnrichmentWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    private val storage = FeedStorage.getInstance(
        context.applicationContext,
        CoroutineScope(Dispatchers.IO),
    )

    override suspend fun doWork(): Result {
        if (!RUNNING.compareAndSet(false, true)) return Result.success()
        return try {
            withContext(Dispatchers.IO) { enrich() }
        } finally {
            RUNNING.set(false)
        }
    }

    private suspend fun enrich(): Result {
        val prefs = applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(KEY_LAST_RUN, 0L) < COOLDOWN_MS) return Result.success()

        val events = storage.loadEatEvents()
        if (events.isEmpty()) return Result.success()

        // Events without resolver metadata (legacy, or a thin 2.9a capture).
        // A successful attempt writes a sidecar entry, so each event is tried
        // once even when the platform exposes nothing.
        val enrichedKeys = storage.loadEatEnrichment().mapTo(HashSet()) { it.key }
        val selection = EatEnrichmentPolicy.selectBackfill(
            events = events,
            enrichedKeys = enrichedKeys,
            cursor = prefs.getInt(KEY_CURSOR, 0),
            maxPerRun = MAX_PER_RUN,
        )
        if (selection.events.isEmpty()) {
            storage.pruneEatEnrichment()
            return Result.success()
        }

        prefs.edit().putLong(KEY_LAST_RUN, now).apply()

        var enriched = 0
        for (event in selection.events) {
            try {
                val stream = StreamResolver.resolve(event.pageUrl)
                val item = FeedItem(
                    id = 0L,
                    pageUrl = event.pageUrl,
                    source = event.platform,
                    title = event.title,
                    creator = event.creator,
                    durationSec = stream.durationSec,
                    viewCount = stream.viewCount,
                    likeCount = stream.likeCount,
                    description = stream.description,
                )
                val evidence = EvidencePolicy.from(
                    item = item,
                    nowMs = now,
                    tags = stream.tags,
                    categories = stream.categories,
                    language = stream.language,
                    creatorSubscribers = stream.creatorSubscribers,
                    chapters = stream.chapters,
                    transcriptSnippet = stream.transcriptSnippet,
                )
                storage.saveEatEnrichmentEntry(
                    StoredEnrichmentEntry(
                        key = EatEnrichmentPolicy.eventKey(event),
                        evidence = evidence,
                        updatedAt = now,
                    ),
                )
                enriched++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Could not enrich ${event.pageUrl}", error)
            }
        }

        prefs.edit().putInt(KEY_CURSOR, selection.nextCursor).apply()
        storage.pruneEatEnrichment()
        Log.i(
            TAG,
            "enriched $enriched/${selection.events.size} legacy eat(s) " +
                "(${selection.pending} pending)",
        )
        return Result.success()
    }

    companion object {
        private const val TAG = "EvidenceEnrichment"
        private const val PREFS_NAME = "eat_enrichment"
        private const val KEY_LAST_RUN = "last_run_ms"
        private const val KEY_CURSOR = "cursor"
        private const val COOLDOWN_MS = 30L * 60L * 1000L
        private const val MAX_PER_RUN = 3
        private const val ONE_OFF_NAME = "eat_enrichment_one_off"
        private val RUNNING = AtomicBoolean(false)

        private val CONSTRAINTS = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true)
            .build()

        /** Deduplicated one-off backfill run; safe to call on every app start. */
        fun enqueue(context: Context) {
            WorkManager.getInstance(context)
                .enqueueUniqueWork(
                    ONE_OFF_NAME,
                    ExistingWorkPolicy.KEEP,
                    OneTimeWorkRequestBuilder<EvidenceEnrichmentWorker>()
                        .setConstraints(CONSTRAINTS)
                        .addTag(TAG)
                        .build(),
                )
        }
    }
}
