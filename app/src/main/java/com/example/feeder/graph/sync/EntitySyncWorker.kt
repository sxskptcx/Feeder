package com.example.feeder.graph.sync

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.feeder.FeederApplication
import com.example.feeder.graph.SeedImportResult
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * WorkManager entry point for entity graph hydration and incremental sync.
 *
 * - Immediate first-boot hydration (no network constraint) imports the bundled
 *   `entities_seed.bin` offline and is a fast no-op once current.
 * - Periodic incremental sync runs every 12 h with network + battery-not-low
 *   constraints and exponential backoff, doing at most one bounded batch per
 *   due source per tick while honoring persisted cooldowns/backoffs.
 * - [enqueueManualSync] is the hook for the future "Update now" action: it
 *   bypasses cadence but still honors backoff/rate limits.
 */
class EntitySyncWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val application = applicationContext as? FeederApplication ?: return Result.failure()
        val requestedMode = inputData.getString(KEY_MODE)
        return try {
            val summary = when (requestedMode) {
                MODE_MANUAL -> application.entitySync.runSync(mode = SyncMode.MANUAL)
                MODE_SYNC -> application.entitySync.runSync(mode = SyncMode.DELTA)
                MODE_HYDRATE, null -> application.entitySync.hydrateSeed()
                else -> application.entitySync.hydrateSeed()
            }
            val decision = EntitySyncCoordinator.retryDecision(
                summary = summary,
                runAttemptCount = runAttemptCount,
                maxAttempts = MAX_ATTEMPTS,
            )
            Log.i(
                TAG,
                buildString {
                    append("run mode=").append(requestedLabel(summary.mode))
                    append(" seed=").append(seedLabel(summary.seedResult))
                    append(" entities=").append(summary.finalEntityCount)
                    append(" relations=").append(summary.finalRelationCount)
                    append(" synced=").append(summary.syncedCount)
                    append(" notModified=").append(summary.notModifiedCount)
                    append(" skipped=").append(summary.skippedCount)
                    append(" rateLimited=").append(summary.rateLimitedCount)
                    append(" failed=").append(summary.failedCount)
                    append(" unavailable=").append(summary.unavailableCount)
                    append(" durationMs=").append(summary.durationMs)
                    append(" attempt=").append(runAttemptCount)
                    append(" decision=").append(decision)
                    if (summary.outcomes.isNotEmpty()) {
                        append(" sources=")
                        append(summary.outcomes.joinToString(",") { "${it.sourceId}:${it.status}" })
                    }
                },
            )
            when (decision) {
                SyncRetryDecision.RETRY -> Result.retry()
                SyncRetryDecision.SUCCESS -> Result.success()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "entity sync worker failed: ${error.javaClass.simpleName}: ${error.message}")
            if (runAttemptCount + 1 < MAX_ATTEMPTS) Result.retry() else Result.failure()
        }
    }

    private fun requestedLabel(mode: SyncMode?): String = when (mode) {
        SyncMode.MANUAL -> "manual"
        SyncMode.DELTA -> "delta"
        null -> "hydrate"
    }

    private fun seedLabel(result: SeedImportResult): String = when (result) {
        is SeedImportResult.AlreadyCurrent -> "already_current"
        is SeedImportResult.Imported -> "imported(${result.entityCount}/${result.relationCount})"
        is SeedImportResult.Failed -> "failed(${result.reason})"
    }

    companion object {
        private const val TAG = "EntitySyncWorker"
        const val KEY_MODE: String = "entity_sync_mode"
        const val MODE_HYDRATE: String = "hydrate"
        const val MODE_SYNC: String = "sync"
        const val MODE_MANUAL: String = "manual"

        const val HYDRATION_WORK_NAME: String = "entity_sync_initial_hydration"
        const val PERIODIC_WORK_NAME: String = "entity_sync_periodic"
        const val MANUAL_WORK_NAME: String = "entity_sync_manual"

        const val PERIODIC_INTERVAL_HOURS: Long = 12L
        const val MAX_ATTEMPTS: Int = EntitySyncCoordinator.DEFAULT_MAX_ATTEMPTS
        private const val BACKOFF_SECONDS: Long = 30L

        private val NETWORK_CONSTRAINTS = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true)
            .build()

        private val HYDRATION_CONSTRAINTS = Constraints.Builder().build()

        /** Unique offline-safe first-boot seed hydration; safe to call on every app start. */
        fun enqueueHydration(context: Context) {
            val request = OneTimeWorkRequestBuilder<EntitySyncWorker>()
                .setConstraints(HYDRATION_CONSTRAINTS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
                .setInputData(
                    androidx.work.Data.Builder()
                        .putString(KEY_MODE, MODE_HYDRATE)
                        .build(),
                )
                .addTag(TAG)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(HYDRATION_WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }

        /**
         * Periodic incremental delta sync with network + battery constraints.
         * First run is deferred by one period so first boot only hydrates the
         * bundled seed; the future Settings "Update now" hook can sync sooner.
         */
        fun enqueuePeriodicSync(context: Context) {
            val request = PeriodicWorkRequestBuilder<EntitySyncWorker>(
                PERIODIC_INTERVAL_HOURS,
                TimeUnit.HOURS,
            )
                .setInitialDelay(PERIODIC_INTERVAL_HOURS, TimeUnit.HOURS)
                .setConstraints(NETWORK_CONSTRAINTS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
                .setInputData(
                    androidx.work.Data.Builder()
                        .putString(KEY_MODE, MODE_SYNC)
                        .build(),
                )
                .addTag(TAG)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(
                    PERIODIC_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request,
                )
        }

        /** Immediate "Update now" hook for 2.8; bypasses cadence but honors backoff/rate limits. */
        fun enqueueManualSync(context: Context) {
            val request = OneTimeWorkRequestBuilder<EntitySyncWorker>()
                .setConstraints(NETWORK_CONSTRAINTS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
                .setInputData(
                    androidx.work.Data.Builder()
                        .putString(KEY_MODE, MODE_MANUAL)
                        .build(),
                )
                .addTag(TAG)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(MANUAL_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
