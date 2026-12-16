package com.example.feeder.ai

import android.content.Context
import com.example.feeder.storage.FeedStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.CancellationException

/**
 * Installs, verifies and deletes on-device model files (3.0a).
 *
 * Layout:
 *  - bytes: `files/models/<catalog file name>` (app-private, never mirrored,
 *    never part of a backup - they can be downloaded again);
 *  - manifest: ai_models.json in the Feeder document store (mirrored,
 *    exported and restored like every other document).
 *
 * One [mutex] serializes installs/deletes so two downloads can never write the
 * same temp file or race the manifest. Progress callbacks run on the IO thread.
 */
class ModelStore(
    context: Context,
    private val storage: FeedStorage,
    private val downloader: ModelFileDownloader = ModelFileDownloader(),
) {
    private val modelsDir = File(context.applicationContext.filesDir, MODELS_DIR)
    private val mutex = Mutex()

    /** One catalog entry (or orphan manifest row) and its on-disk state. */
    data class State(
        val entry: ModelCatalogEntry?,
        val installed: InstalledModel?,
        val filePresent: Boolean,
        val status: ModelStatus,
    ) {
        val id: String get() = entry?.id ?: installed?.id.orEmpty()
        val displayName: String get() = entry?.displayName ?: installed?.id.orEmpty()
    }

    sealed class InstallOutcome {
        data class Installed(
            val model: InstalledModel,
            val previousVersion: Int? = null,
        ) : InstallOutcome()

        data object UpToDate : InstallOutcome()

        /** A downgrade or a same-version checksum change needs an explicit yes. */
        data class NeedsConfirmation(val plan: InstallPlan) : InstallOutcome()

        data class Failed(val message: String) : InstallOutcome()
    }

    /** Absolute folder holding the model bytes (diagnostics / tests). */
    fun directory(): File = modelsDir

    /** Catalog rows plus any manifest rows the catalog no longer knows. */
    suspend fun states(): List<State> = withContext(Dispatchers.IO) {
        val manifest = storage.loadAiModels()
        val byId = manifest.models.associateBy { it.id }
        val result = mutableListOf<State>()
        for (entry in ModelCatalog.all) {
            val installed = byId[entry.id]
            val present = installed != null && installedFileMatches(installed)
            result += State(
                entry = entry,
                installed = installed,
                filePresent = present,
                status = ModelStorePolicy.status(entry, installed, present),
            )
        }
        for (installed in manifest.models) {
            if (ModelCatalog.find(installed.id) != null) continue
            val present = installedFileMatches(installed)
            result += State(
                entry = null,
                installed = installed,
                filePresent = present,
                status = if (present) ModelStatus.ORPHAN else ModelStatus.MISSING,
            )
        }
        result
    }

    /**
     * Presence plus the exact size from the manifest. A restored manifest can
     * name a file that exists with another version's bytes under the same
     * name; the size check catches that cheaply (Verify does the full hash).
     */
    private fun installedFileMatches(installed: InstalledModel): Boolean {
        val file = File(modelsDir, installed.fileName)
        return file.isFile && file.length() == installed.sizeBytes
    }

    /**
     * Downloads [entry] unless the version rules block it.
     *
     * [allowDowngrade] and [force] are only ever set after the user confirmed a
     * [ModelStorePolicy.InstallPlan] that asked for it.
     */
    suspend fun install(
        entry: ModelCatalogEntry,
        allowDowngrade: Boolean = false,
        force: Boolean = false,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): InstallOutcome = mutex.withLock {
        withContext(Dispatchers.IO) {
            val manifest = storage.loadAiModels()
            val installed = ModelStorePolicy.find(manifest.models, entry.id)
            val filePresent = installed != null && installedFileMatches(installed)
            val plan = ModelStorePolicy.plan(
                entry = entry,
                installed = installed,
                filePresent = filePresent,
                allowDowngrade = allowDowngrade,
                force = force,
            )
            when (plan.action) {
                InstallAction.INVALID -> return@withContext InstallOutcome.Failed(plan.reason)
                InstallAction.BLOCKED, InstallAction.CONFLICT ->
                    return@withContext InstallOutcome.NeedsConfirmation(plan)
                InstallAction.UP_TO_DATE -> return@withContext InstallOutcome.UpToDate
                else -> Unit
            }

            try {
                val downloadContext = currentCoroutineContext()
                val pending = downloader.fetch(
                    url = entry.url,
                    targetDir = modelsDir,
                    fileName = entry.fileName,
                    expectedSha256 = entry.sha256,
                    expectedSizeBytes = entry.sizeBytes,
                    isCancelled = { !downloadContext.isActive },
                    onProgress = onProgress,
                )
                val model = InstalledModel(
                    id = entry.id,
                    version = entry.version,
                    fileName = entry.fileName,
                    sizeBytes = pending.sizeBytes,
                    sha256 = pending.sha256,
                    installedAt = System.currentTimeMillis(),
                    sourceUrl = entry.url,
                    license = entry.license,
                )
                val updated = ModelStorePolicy.upsert(manifest.models, model)
                try {
                    // Manifest first: if this fails the verified temp file is
                    // discarded and the previously installed model is intact.
                    storage.saveAiModels(StoredAiModels(models = updated))
                } catch (error: Exception) {
                    pending.discard()
                    return@withContext InstallOutcome.Failed(
                        "Could not save the model list: ${error.message ?: "storage error"}",
                    )
                }
                try {
                    pending.commit()
                } catch (error: Exception) {
                    // Roll the manifest back so it never names a missing file.
                    try {
                        storage.saveAiModels(manifest)
                    } catch (_: Exception) {
                        // The next states() call reports the file as missing.
                    }
                    return@withContext InstallOutcome.Failed(
                        error.message ?: "Could not store the model file",
                    )
                }
                if (installed != null && installed.fileName != entry.fileName) {
                    File(modelsDir, installed.fileName).delete()
                }
                InstallOutcome.Installed(model, installed?.version)
            } catch (error: CancellationException) {
                throw error
            } catch (error: ModelDownloadException) {
                InstallOutcome.Failed(error.message ?: "Download failed")
            } catch (error: Exception) {
                InstallOutcome.Failed(error.message ?: "Download failed")
            }
        }
    }

    /** Removes the manifest row and then the file. False when nothing was known. */
    suspend fun delete(id: String): Boolean = mutex.withLock {
        withContext(Dispatchers.IO) {
            val manifest = storage.loadAiModels()
            val model = ModelStorePolicy.find(manifest.models, id) ?: return@withContext false
            val updated = ModelStorePolicy.remove(manifest.models, id)
            try {
                storage.saveAiModels(StoredAiModels(models = updated))
            } catch (_: Exception) {
                // Keep the file: the manifest still points at it.
                return@withContext false
            }
            File(modelsDir, model.fileName).delete()
            true
        }
    }

    /** Re-hashes the installed file; never trusts its name or size alone. */
    suspend fun verify(id: String): VerifyResult = withContext(Dispatchers.IO) {
        val manifest = storage.loadAiModels()
        val model = ModelStorePolicy.find(manifest.models, id)
            ?: return@withContext VerifyResult.Missing
        downloader.verifyFile(
            file = File(modelsDir, model.fileName),
            expectedSha256 = model.sha256,
            expectedSizeBytes = model.sizeBytes,
        )
    }

    /**
     * Deletes every model byte (Settings -> Reset all data). The manifest is
     * removed by the storage reset; this only cleans the device-local files,
     * including leftovers from interrupted downloads.
     */
    suspend fun clearAllFiles(): Int = mutex.withLock {
        withContext(Dispatchers.IO) {
            val files = modelsDir.listFiles().orEmpty().filter { it.isFile }
            files.count { it.delete() }
        }
    }

    companion object {
        /** Device-local model bytes; excluded from backups on purpose. */
        const val MODELS_DIR: String = "models"
    }
}
