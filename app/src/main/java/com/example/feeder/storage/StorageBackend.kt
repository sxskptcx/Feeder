package com.example.feeder.storage

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

private const val BACKEND_TAG = "FeederStorage"

/**
 * Phase 2.7 - a minimal, testable file abstraction shared by the app-private
 * working store and the user-chosen durable folder (SAF).
 *
 * Only flat name -> text documents are supported (Feeder never stores media
 * in this layer, only JSON metadata), which keeps both backends tiny and
 * auditable. Implementations must never throw on read of a missing file.
 */
interface StorageBackend {
    /** Human-readable location, e.g. an absolute path or a SAF tree path. */
    val label: String

    suspend fun read(name: String): String?

    /** Replaces the whole document. Implementations make it as durable as possible. */
    suspend fun write(name: String, text: String)

    /**
     * Appends [text] to the document, creating it when missing. The default is
     * a read-modify-write so every backend works; [FileStorageBackend]
     * overrides it with a real append + fsync, which is what the Phase 2.8
     * journals need for O(new bytes) writes.
     */
    suspend fun append(name: String, text: String) {
        write(name, (read(name) ?: "") + text)
    }

    suspend fun delete(name: String)

    suspend fun exists(name: String): Boolean

    suspend fun list(): List<String>

    suspend fun size(name: String): Long?
}

/**
 * App-private directory backend (the default working store, and the backend
 * used by JVM tests against a temp dir).
 *
 * Writes go to a sibling temp file that is fsynced and then renamed over the
 * target, so a crash mid-write can never leave a half-written document at the
 * final path.
 */
class FileStorageBackend(private val root: File) : StorageBackend {

    override val label: String get() = root.absolutePath

    private fun file(name: String): File = File(root, name)

    override suspend fun read(name: String): String? = withContext(Dispatchers.IO) {
        val target = file(name)
        if (!target.isFile) return@withContext null
        try {
            target.readText()
        } catch (error: Exception) {
            Log.w(BACKEND_TAG, "Failed reading ${target.name}", error)
            null
        }
    }

    override suspend fun write(name: String, text: String) = withContext(Dispatchers.IO) {
        root.mkdirs()
        val target = file(name)
        val tmp = File(root, name + ".tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                // Rare filesystem without rename support: best-effort replace.
                target.writeText(text)
                tmp.delete()
            }
        } catch (error: Exception) {
            tmp.delete()
            throw IOException("Cannot write ${target.name}", error)
        }
    }

    override suspend fun delete(name: String) = withContext(Dispatchers.IO) {
        file(name).delete()
        Unit
    }

    override suspend fun append(name: String, text: String) = withContext(Dispatchers.IO) {
        root.mkdirs()
        val target = file(name)
        try {
            FileOutputStream(target, true).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
        } catch (error: Exception) {
            throw IOException("Cannot append ${target.name}", error)
        }
    }

    override suspend fun exists(name: String): Boolean = withContext(Dispatchers.IO) {
        file(name).isFile
    }

    override suspend fun list(): List<String> = withContext(Dispatchers.IO) {
        root.listFiles()?.filter { it.isFile }?.map { it.name }?.sorted().orEmpty()
    }

    override suspend fun size(name: String): Long? = withContext(Dispatchers.IO) {
        val target = file(name)
        if (target.isFile) target.length() else null
    }
}

/**
 * Storage Access Framework backend for a user-picked folder (Documents,
 * SD card, cloud provider...). Data here survives app uninstall, which is the
 * whole point of the durable vault.
 *
 * Uses [DocumentsContract] directly (no DocumentFile dependency): child
 * documents are queried once and their URIs cached; a stale cache entry
 * (folder edited outside the app) is invalidated on FileNotFound and retried.
 */
class SafStorageBackend(
    context: Context,
    private val treeUri: Uri,
) : StorageBackend {

    private val resolver = context.applicationContext.contentResolver
    private val treeDocumentId: String = DocumentsContract.getTreeDocumentId(treeUri)
    private val parentUri: Uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocumentId)
    private val childrenUri: Uri =
        DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocumentId)
    private val uriCache = ConcurrentHashMap<String, Uri>()

    override val label: String = treeDocumentId
        .substringAfter(':')
        .ifBlank { treeUri.toString() }

    private class Child(val name: String, val uri: Uri, val size: Long?)

    private fun queryChildren(): List<Child> {
        val children = mutableListOf<Child>()
        try {
            resolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_SIZE,
                ),
                null,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val documentId = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    val size = if (cursor.isNull(2)) null else cursor.getLong(2)
                    children += Child(
                        name = name,
                        uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId),
                        size = size,
                    )
                }
            }
        } catch (error: Exception) {
            Log.w(BACKEND_TAG, "Cannot query SAF folder $treeUri", error)
        }
        return children
    }

    private fun findChild(name: String): Uri? {
        uriCache[name]?.let { return it }
        val child = queryChildren().firstOrNull { it.name == name } ?: return null
        uriCache[name] = child.uri
        return child.uri
    }

    private fun ensureChild(name: String): Uri {
        findChild(name)?.let { return it }
        val mime = if (name.endsWith(".json")) "application/json" else "application/octet-stream"
        val created = try {
            DocumentsContract.createDocument(resolver, parentUri, mime, name)
        } catch (error: Exception) {
            Log.w(BACKEND_TAG, "Cannot create SAF document $name", error)
            null
        } ?: throw IOException("Cannot create $name in $treeUri")
        uriCache[name] = created
        return created
    }

    override suspend fun read(name: String): String? = withContext(Dispatchers.IO) {
        var uri = findChild(name) ?: return@withContext null
        try {
            resolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        } catch (error: Exception) {
            // The cached URI can be stale if the document was changed outside
            // the app: drop it and retry once against a fresh query.
            uriCache.remove(name)
            val fresh = findChild(name) ?: return@withContext null
            try {
                resolver.openInputStream(fresh)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            } catch (retryError: Exception) {
                Log.w(BACKEND_TAG, "Failed reading SAF document $name", retryError)
                null
            }
        }
    }

    override suspend fun write(name: String, text: String) = withContext(Dispatchers.IO) {
        writeBytes(name, text.toByteArray(Charsets.UTF_8))
    }

    /**
     * Writes raw bytes to a Feeder-owned document. Used for rotating ZIP
     * snapshots, which are binary and never part of the document store.
     */
    suspend fun writeBytes(name: String, bytes: ByteArray) = withContext(Dispatchers.IO) {
        val uri = ensureChild(name)
        try {
            resolver.openOutputStream(uri, "wt")?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: throw IOException("openOutputStream returned null")
        } catch (error: Exception) {
            uriCache.remove(name)
            throw IOException("Cannot write SAF document $name", error)
        }
    }

    override suspend fun delete(name: String) = withContext(Dispatchers.IO) {
        val uri = findChild(name) ?: return@withContext
        try {
            DocumentsContract.deleteDocument(resolver, uri)
        } catch (error: Exception) {
            Log.w(BACKEND_TAG, "Cannot delete SAF document $name", error)
        }
        uriCache.remove(name)
    }

    override suspend fun exists(name: String): Boolean = withContext(Dispatchers.IO) {
        findChild(name) != null
    }

    override suspend fun list(): List<String> = withContext(Dispatchers.IO) {
        queryChildren().map { it.name }.sorted()
    }

    override suspend fun size(name: String): Long? = withContext(Dispatchers.IO) {
        queryChildren().firstOrNull { it.name == name }?.size
    }

    companion object {
        /** True when the app still holds a persisted read+write grant for [treeUri]. */
        fun hasPermission(context: Context, treeUri: Uri): Boolean =
            context.contentResolver.persistedUriPermissions.any {
                it.uri == treeUri && it.isWritePermission && it.isReadPermission
            }
    }
}
