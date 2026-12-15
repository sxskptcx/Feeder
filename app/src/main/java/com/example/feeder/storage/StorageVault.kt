package com.example.feeder.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private const val VAULT_TAG = "FeederVault"

/**
 * Phase 2.7 - the durable, user-owned copy of Feeder's data.
 *
 * Design contract:
 *  - The app-private working store is ALWAYS authoritative and always
 *    available; the app never depends on the SAF folder to run.
 *  - The vault is a verified mirror of the working store in a folder the user
 *    picks (Documents, SD card...). It survives uninstall; after reinstalling,
 *    the user points Feeder at the same folder and restores.
 *  - Mirror writes are coalesced and retried; a failure never blocks or
 *    corrupts the working store (FeedStorage catches everything).
 *  - Only Feeder-owned file names are ever written/deleted in that folder.
 *
 * The mirror is asynchronous (debounced ~1.2 s, flushed on every write burst),
 * and a full reconcile runs at app start, so the vault converges to the
 * working store even after a crash.
 */
class StorageVault private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var vaultUri: Uri? = prefs.getString(KEY_URI, null)?.let(Uri::parse)
    @Volatile private var vaultLabel: String = prefs.getString(KEY_LABEL, "").orEmpty()

    private val pendingLock = Any()
    private val pending = LinkedHashMap<String, String>()
    private val signal = Channel<Unit>(Channel.CONFLATED)
    private val flushMutex = Mutex()

    init {
        scope.launch {
            for (ignored in signal) {
                delay(MIRROR_DEBOUNCE_MS)
                try {
                    flushMutex.withLock { flushPendingLocked() }
                } catch (error: Exception) {
                    Log.w(VAULT_TAG, "Mirror flush failed; will retry", error)
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Location
    // ------------------------------------------------------------------

    fun currentUri(): Uri? = vaultUri

    fun currentLabel(): String = vaultLabel

    fun isConfigured(): Boolean = vaultUri != null

    /** True when a folder is configured AND the persisted grant still exists. */
    fun isAvailable(): Boolean {
        val uri = vaultUri ?: return false
        return SafStorageBackend.hasPermission(appContext, uri)
    }

    fun backend(): SafStorageBackend? {
        val uri = vaultUri ?: return null
        if (!SafStorageBackend.hasPermission(appContext, uri)) return null
        return SafStorageBackend(appContext, uri)
    }

    /** Adopts [uri] as the vault (persists the grant). Returns false when it cannot be persisted. */
    fun setVault(uri: Uri, label: String): Boolean {
        return try {
            appContext.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            vaultUri = uri
            vaultLabel = label
            prefs.edit().putString(KEY_URI, uri.toString()).putString(KEY_LABEL, label).apply()
            synchronized(pendingLock) { pending.clear() }
            true
        } catch (error: Exception) {
            Log.w(VAULT_TAG, "Cannot persist access to $uri", error)
            false
        }
    }

    fun clearVault() {
        vaultUri = null
        vaultLabel = ""
        prefs.edit().remove(KEY_URI).remove(KEY_LABEL).apply()
        synchronized(pendingLock) { pending.clear() }
    }

    // ------------------------------------------------------------------
    // Mirroring
    // ------------------------------------------------------------------

    /**
     * Queues [payload] to be mirrored. Called by FeedStorage after every
     * successful working-store write; must never throw or block the write.
     */
    fun enqueueMirror(name: String, payload: String) {
        if (!isConfigured()) return
        synchronized(pendingLock) { pending[name] = payload }
        signal.trySend(Unit)
    }

    /** Copies the current working store into the vault and clears the queue. */
    suspend fun syncAll(): SyncReport = withContext(Dispatchers.IO) {
        flushMutex.withLock {
            val backend = backend()
                ?: return@withLock SyncReport(0, 0, "No storage folder connected")
            val store = StorageDocumentStore(backend)
            val working = workingStore().readAllPayloads()
            var written = 0
            for ((name, payload) in working) {
                try {
                    store.write(name, payload)
                    written++
                } catch (error: Exception) {
                    Log.w(VAULT_TAG, "Sync failed for $name", error)
                    return@withLock SyncReport(written, working.size - written, error.message)
                }
            }
            synchronized(pendingLock) { pending.clear() }
            SyncReport(written, 0, null)
        }
    }

    private suspend fun flushPendingLocked() {
        val backend = backend() ?: return
        val store = StorageDocumentStore(backend)
        while (true) {
            val batch = synchronized(pendingLock) {
                if (pending.isEmpty()) return
                val copy = LinkedHashMap(pending)
                pending.clear()
                copy
            }
            for ((name, payload) in batch) {
                try {
                    store.write(name, payload)
                } catch (error: Exception) {
                    Log.w(VAULT_TAG, "Mirror write failed for $name", error)
                    synchronized(pendingLock) {
                        batch.forEach { (key, value) -> pending.putIfAbsent(key, value) }
                    }
                    return
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Folder inspection / transfer
    // ------------------------------------------------------------------

    /** Summary of what a folder contains, shown before restoring. */
    data class FolderPreview(
        val label: String,
        val files: List<String> = emptyList(),
        val corruptFiles: List<String> = emptyList(),
        val newerSchema: Boolean = false,
        val eatCount: Int = 0,
        val menuItems: Int = 0,
        val savedLinks: Int = 0,
        val candidates: Int = 0,
        val played: Int = 0,
        val rejected: Int = 0,
        val lastSavedAt: Long = 0L,
    ) {
        val hasFeederData: Boolean get() = files.isNotEmpty()
        val canRestore: Boolean get() = hasFeederData && !newerSchema
    }

    /** Reads (never writes) a candidate folder to decide restore vs adopt. */
    suspend fun previewFolder(uri: Uri): FolderPreview = withContext(Dispatchers.IO) {
        val backend = SafStorageBackend(appContext, uri)
        val preview = FolderPreview(label = backend.label)
        var lastSaved = 0L
        var corrupt = mutableListOf<String>()
        var newer = false
        val payloads = LinkedHashMap<String, String>()
        for (name in StorageFiles.all) {
            val text = try {
                backend.read(name)
            } catch (error: Exception) {
                Log.w(VAULT_TAG, "Cannot read $name while previewing", error)
                null
            }
            when (val decoded = StorageIntegrity.decode(text)) {
                is StorageIntegrity.Decoded.Current -> {
                    payloads[name] = decoded.document.payload
                    lastSaved = maxOf(lastSaved, decoded.document.savedAt)
                }
                is StorageIntegrity.Decoded.Legacy -> payloads[name] = decoded.payload
                is StorageIntegrity.Decoded.NewerSchema -> newer = true
                StorageIntegrity.Decoded.Corrupt -> corrupt += name
                StorageIntegrity.Decoded.Missing -> Unit
            }
        }
        val candidates = payloads[StorageFiles.CANDIDATES]?.let { parseCandidateFlags(it) }
        return@withContext preview.copy(
            files = payloads.keys.toList(),
            corruptFiles = corrupt,
            newerSchema = newer,
            eatCount = payloads[StorageFiles.EAT_EVENTS]?.let {
                StoragePreview.countArray(it, "items")
            } ?: 0,
            menuItems = payloads[StorageFiles.USER_MENU]?.let {
                StoragePreview.countArray(it, "menuItems")
            } ?: 0,
            savedLinks = payloads[StorageFiles.SAVED_LINKS]?.let {
                StoragePreview.countArray(it, "items")
            } ?: 0,
            candidates = candidates?.first ?: 0,
            played = candidates?.second ?: 0,
            rejected = candidates?.third ?: 0,
            lastSavedAt = lastSaved,
        )
    }

    /** Payloads stored in a folder (used by restore). Only valid documents are returned. */
    suspend fun readFolder(uri: Uri): Map<String, String> = withContext(Dispatchers.IO) {
        val backend = SafStorageBackend(appContext, uri)
        val result = LinkedHashMap<String, String>()
        for (name in StorageFiles.all) {
            StorageIntegrity.payloadOrNull(backend.read(name))?.let { result[name] = it }
        }
        result
    }

    /** Writes [payloads] into [uri] (each with envelope + backup slot). Returns the number written. */
    suspend fun writeToFolder(uri: Uri, payloads: Map<String, String>): TransferReport =
        withContext(Dispatchers.IO) {
            val backend = SafStorageBackend(appContext, uri)
            val store = StorageDocumentStore(backend)
            var written = 0
            for ((name, payload) in payloads) {
                try {
                    store.write(name, payload)
                    written++
                } catch (error: Exception) {
                    Log.w(VAULT_TAG, "Transfer failed for $name", error)
                    return@withContext TransferReport(written, payloads.size - written, error.message)
                }
            }
            TransferReport(written, 0, null)
        }

    /** Deletes only Feeder-owned files (and their backup slots) from [uri]. */
    suspend fun deleteFeederFiles(uri: Uri): Int = withContext(Dispatchers.IO) {
        val backend = SafStorageBackend(appContext, uri)
        val store = StorageDocumentStore(backend)
        var deleted = 0
        for (name in StorageFiles.all) {
            try {
                if (store.exists(name)) {
                    store.delete(name)
                    deleted++
                }
            } catch (error: Exception) {
                Log.w(VAULT_TAG, "Cannot delete $name from $uri", error)
            }
        }
        deleted
    }

    /**
     * Writes a portable ZIP export: plain JSON payloads (directly readable by
     * the user, an AI model or any script) plus a small manifest.
     */
    suspend fun exportZip(uri: Uri, payloads: Map<String, String>): ExportReport =
        withContext(Dispatchers.IO) {
            try {
                appContext.contentResolver.openOutputStream(uri)?.use { output ->
                    writeExportZip(output, payloads)
                } ?: return@withContext ExportReport(0, "Cannot open the export destination")
                ExportReport(payloads.size, null)
            } catch (error: Exception) {
                Log.w(VAULT_TAG, "Export failed", error)
                ExportReport(0, error.message ?: "Export failed")
            }
        }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun workingStore(): StorageDocumentStore =
        StorageDocumentStore(FileStorageBackend(File(appContext.filesDir, WORKING_DIR)))

    /** (total, played, rejected) candidate counts; null when unreadable. */
    private fun parseCandidateFlags(payload: String): Triple<Int, Int, Int>? =
        StoragePreview.parseCandidateFlags(payload)

    data class SyncReport(val written: Int, val failed: Int, val error: String?)
    data class TransferReport(val written: Int, val failed: Int, val error: String?)
    data class ExportReport(val files: Int, val error: String?)

    companion object {
        private const val PREFS_NAME = "feeder_storage_location"
        private const val KEY_URI = "vault_tree_uri"
        private const val KEY_LABEL = "vault_label"
        private const val MIRROR_DEBOUNCE_MS = 1_200L
        const val WORKING_DIR = "feeder_storage"

        /**
         * Writes the portable export archive: plain JSON payloads (directly
         * usable by the user, scripts or a future on-device LLM) plus a
         * manifest. Pure JVM so the archive layout is unit-tested.
         */
        fun writeExportZip(output: java.io.OutputStream, payloads: Map<String, String>) {
            ZipOutputStream(output).use { zip ->
                val manifest = buildString {
                    append("{\n")
                    append("  \"app\": \"Feeder\",\n")
                    append("  \"format\": \"feeder-export\",\n")
                    append("  \"schema\": ${StorageIntegrity.SCHEMA},\n")
                    append("  \"exportedAt\": ${System.currentTimeMillis()},\n")
                    append("  \"files\": [")
                    append(payloads.keys.joinToString { "\"$it\"" })
                    append("]\n}\n")
                }
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifest.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                for ((name, payload) in payloads) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(payload.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
        }

        @Volatile private var instance: StorageVault? = null

        fun get(context: Context): StorageVault =
            instance ?: synchronized(this) {
                instance ?: StorageVault(context.applicationContext).also { instance = it }
            }
    }
}

/**
 * Pure parsing helpers used to summarize a durable copy before restoring.
 * Kept outside [StorageVault] so they are unit-testable without Android.
 */
internal object StoragePreview {

    /** Number of entries in the root array or in the array under [key]. */
    fun countArray(payload: String, key: String): Int = try {
        val root = Json.parseToJsonElement(payload)
        when (root) {
            is JsonArray -> root.size
            is JsonObject -> (root[key] as? JsonArray)?.size ?: 0
            else -> 0
        }
    } catch (_: Exception) {
        0
    }

    /** (total, played, rejected) candidate counts; null when unreadable. */
    fun parseCandidateFlags(payload: String): Triple<Int, Int, Int>? = try {
        val root = Json.parseToJsonElement(payload).jsonObject
        val items = root["items"]?.jsonArray ?: return null
        var played = 0
        var rejected = 0
        for (item in items) {
            val obj = item.jsonObject
            if (obj["played"]?.jsonPrimitive?.booleanOrNull == true) played++
            if (obj["rejected"]?.jsonPrimitive?.booleanOrNull == true) rejected++
        }
        Triple(items.size, played, rejected)
    } catch (_: Exception) {
        null
    }
}
