package com.example.feeder.storage

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Phase 2.7 - crash-safe read/write policy for Feeder documents on top of any
 * [StorageBackend].
 *
 * Every logical document `name` has two physical slots:
 *  - `name`      : the current generation (integrity envelope)
 *  - `name.bak`  : the previous known-good generation
 *
 * Write protocol (a crash at ANY point leaves at least one valid copy):
 *  1. read both slots and pick the newest valid generation;
 *  2. if the current slot is valid, copy it into the backup slot;
 *  3. write the new generation (current + 1) to the current slot;
 *  4. read it back and verify checksum + generation.
 *
 * Read protocol: valid current slot wins; otherwise the backup is used and
 * marked [Entry.fromBackup]; a document written by a NEWER schema is refused
 * (never downgraded); both-corrupt returns null after preserving the bytes in
 * `name.corrupt` for diagnosis.
 *
 * Deliberately Android-free (no Log) so every recovery path is unit-tested on
 * the JVM with [FileStorageBackend] (StorageDocumentStoreTest).
 */
class StorageDocumentStore(val backend: StorageBackend) {

    data class Entry(
        val name: String,
        val payload: String,
        val schema: Int,
        val generation: Long,
        val savedAt: Long,
        val fromBackup: Boolean,
    )

    private val writeMutex = Mutex()

    /** Reads the newest valid copy of [name], or null when missing/corrupt/newer. */
    suspend fun read(name: String): Entry? = writeMutex.withLock { readUnlocked(name) }

    private suspend fun readUnlocked(name: String): Entry? {
        val currentText = try {
            backend.read(name)
        } catch (_: Exception) {
            null
        }
        when (val current = StorageIntegrity.decode(currentText)) {
            is StorageIntegrity.Decoded.Current -> return current.document.toEntry(name, false)
            is StorageIntegrity.Decoded.NewerSchema -> {
                // Never touch a document written by a newer app version.
                return null
            }
            is StorageIntegrity.Decoded.Legacy -> {
                // Pre-2.7 raw JSON: accept as generation 0 so the next write
                // upgrades it to an envelope without losing anything.
                val payload = current.payload
                return Entry(
                    name = name,
                    payload = payload,
                    schema = 0,
                    generation = 0L,
                    savedAt = 0L,
                    fromBackup = false,
                )
            }
            StorageIntegrity.Decoded.Corrupt, StorageIntegrity.Decoded.Missing -> Unit
        }

        val backupText = try {
            backend.read(name + BACKUP_SUFFIX)
        } catch (_: Exception) {
            null
        }
        when (val backup = StorageIntegrity.decode(backupText)) {
            is StorageIntegrity.Decoded.Current -> return backup.document.toEntry(name, true)
            is StorageIntegrity.Decoded.Legacy -> {
                val payload = backup.payload
                return Entry(name, payload, 0, 0L, 0L, true)
            }
            is StorageIntegrity.Decoded.NewerSchema -> return null
            StorageIntegrity.Decoded.Corrupt, StorageIntegrity.Decoded.Missing -> Unit
        }

        if (currentText != null) {
            // Preserve the unreadable bytes instead of silently deleting them.
            try {
                backend.write(name + CORRUPT_SUFFIX, currentText)
            } catch (_: Exception) {
                // Diagnosis copy is best effort; never fail a read for it.
            }
        }
        return null
    }

    /**
     * Durably replaces [name] with [payload]. Throws [java.io.IOException] when
     * no copy could be written (disk full, SAF permission lost, ...).
     */
    suspend fun write(name: String, payload: String): Entry = writeMutex.withLock {
        require(payload.length <= StorageIntegrity.MAX_PAYLOAD_CHARS) { "payload too large for $name" }
        val existing = readUnlocked(name)
        val currentText = try {
            backend.read(name)
        } catch (_: Exception) {
            null
        }
        // Never downgrade a document written by a newer app version: both the
        // read above and this write must leave it untouched.
        if (StorageIntegrity.decode(currentText) is StorageIntegrity.Decoded.NewerSchema) {
            throw java.io.IOException("$name was written by a newer schema; refusing to overwrite")
        }
        val currentValid = StorageIntegrity.decode(currentText) as? StorageIntegrity.Decoded.Current

        // 1. Rotate the last known-good generation into the backup slot.
        if (currentValid != null && currentText != null) {
            try {
                backend.write(name + BACKUP_SUFFIX, currentText)
            } catch (_: Exception) {
                // A missing backup is not fatal: the new write is verified below.
            }
        }

        // 2. Write the new generation.
        val generation = (existing?.generation ?: 0L) + 1L
        val savedAt = System.currentTimeMillis()
        val envelope = StorageIntegrity.encode(payload, generation, savedAt)
        backend.write(name, envelope)

        // 3. Verify what actually landed on disk.
        val verify = StorageIntegrity.decode(backend.read(name)) as? StorageIntegrity.Decoded.Current
            ?: throw java.io.IOException("Verification failed after writing $name")
        if (verify.document.payload != payload) {
            throw java.io.IOException("Payload mismatch after writing $name")
        }
        Entry(
            name = name,
            payload = payload,
            schema = StorageIntegrity.SCHEMA,
            generation = verify.document.generation,
            savedAt = savedAt,
            fromBackup = false,
        )
    }

    /** Deletes both slots (and any corrupt copy) of [name]. */
    suspend fun delete(name: String) = writeMutex.withLock {
        backend.delete(name)
        backend.delete(name + BACKUP_SUFFIX)
        backend.delete(name + CORRUPT_SUFFIX)
    }

    suspend fun exists(name: String): Boolean = writeMutex.withLock {
        backend.exists(name) || backend.exists(name + BACKUP_SUFFIX)
    }

    /** Payloads of all readable Feeder documents in the backend. */
    suspend fun readAllPayloads(): Map<String, String> = writeMutex.withLock {
        val result = linkedMapOf<String, String>()
        for (name in backend.list()) {
            if (!StorageFiles.isDataFile(name)) continue
            readUnlocked(name)?.let { result[name] = it.payload }
        }
        result
    }

    private fun StorageIntegrity.StoredDocument.toEntry(name: String, fromBackup: Boolean) = Entry(
        name = name,
        payload = payload,
        schema = schema,
        generation = generation,
        savedAt = savedAt,
        fromBackup = fromBackup,
    )

    companion object {
        const val BACKUP_SUFFIX = ".bak"
        const val CORRUPT_SUFFIX = ".corrupt"
    }
}

/**
 * Canonical file names of everything Feeder persists. The working store, the
 * durable vault, export archives and restore all share this list, so a new
 * data type only has to be added in one place.
 */
object StorageFiles {
    const val CANDIDATES = "feed_candidates.json"
    const val WATCH_HISTORY = "feed_watch_history.json"
    const val INTERESTS = "feed_interests.json"
    const val EAT_EVENTS = "eat_events.json"
    const val EAT_ENRICHMENT = "eat_enrichment.json"
    const val USER_MENU = "user_menu.json"
    /** Legacy retired profile document; read once for blacklist migration, never written. */
    const val USER_IMAGE = "user_image.json"
    /** Legacy profile-revision log; never written. */
    const val AI_REVISIONS = "ai_revisions.json"
    const val AI_MENU_CHANGES = "ai_menu_changes.json"
    const val TIKTOK_GRAPH = "tiktok_graph.json"
    const val AI_MODELS = "ai_models.json"
    const val SAVED_LINKS = "saved_links.json"
    const val APP_SETTINGS = "user_settings.json"
    const val EMBEDDINGS = "feed_embeddings.json"

    /** Every logical document, in a stable display order. */
    val all: List<String> = listOf(
        CANDIDATES,
        EAT_EVENTS,
        EAT_ENRICHMENT,
        USER_MENU,
        USER_IMAGE,
        AI_REVISIONS,
        AI_MENU_CHANGES,
        TIKTOK_GRAPH,
        AI_MODELS,
        SAVED_LINKS,
        WATCH_HISTORY,
        APP_SETTINGS,
        EMBEDDINGS,
        INTERESTS,
    )

    /**
     * True for every document Feeder owns: the static list plus monthly eat
     * archive shards (dynamic names recognised by [EatArchivePolicy]).
     */
    fun isDataFile(name: String): Boolean = name in all || EatArchivePolicy.isArchiveName(name)

    /**
     * Known documents present in a folder listing, static ones first and
     * archive shards oldest-first. Used by preview/restore/delete so dynamic
     * shards are never skipped.
     */
    fun dataFilesIn(names: List<String>): List<String> {
        val present = names.toSet()
        val known = all.filter { it in present }
        val archives = names.filter { EatArchivePolicy.isArchiveName(it) }.distinct().sorted()
        return known + archives
    }
}
