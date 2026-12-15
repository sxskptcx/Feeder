package com.example.feeder.storage

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Phase 2.7.1 - reading Feeder backup ZIPs (the inverse of
 * [StorageVault.writeExportZip]).
 *
 * The export contains plain JSON payloads plus a manifest, while a copy of the
 * durable folder contains envelopes. Both are accepted: each entry is reduced
 * to its payload through [StorageIntegrity].
 *
 * Safety rules:
 *  - only canonical Feeder data names are imported (archives included);
 *  - path separators / `..` are rejected (zip-slip), directories skipped;
 *  - per-entry and total uncompressed size are capped (zip-bomb guard);
 *  - a corrupt entry is skipped, never imported as garbage;
 *  - a truncated archive returns everything read so far plus an error.
 *
 * Pure JVM (no Android) so every malformed-archive case is unit-tested.
 */
object BackupArchive {

    const val MANIFEST = "manifest.json"

    /** Same defensive bound as a single stored document. */
    const val MAX_ENTRY_BYTES: Long = StorageIntegrity.MAX_PAYLOAD_CHARS.toLong()

    /** A full backup of every document, with headroom. */
    const val MAX_TOTAL_BYTES: Long = 64L * 1024 * 1024

    data class Imported(
        val payloads: Map<String, String> = emptyMap(),
        val skipped: List<String> = emptyList(),
        val error: String? = null,
    ) {
        val hasData: Boolean get() = payloads.isNotEmpty()
    }

    fun read(
        input: InputStream,
        maxEntryBytes: Long = MAX_ENTRY_BYTES,
        maxTotalBytes: Long = MAX_TOTAL_BYTES,
    ): Imported {
        val payloads = LinkedHashMap<String, String>()
        val skipped = mutableListOf<String>()
        var total = 0L
        var sawEntry = false
        try {
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    sawEntry = true
                    val name = entry.name
                    if (entry.isDirectory) continue
                    if (name == MANIFEST) continue
                    if (!isSafeEntryName(name)) {
                        skipped += name
                        continue
                    }
                    if (!StorageFiles.isDataFile(name)) {
                        skipped += name
                        continue
                    }
                    val bytes = readEntry(zip, maxEntryBytes)
                    if (bytes == null) {
                        skipped += "$name (too large)"
                        continue
                    }
                    total += bytes.size
                    if (total > maxTotalBytes) {
                        return Imported(payloads, skipped, "Archive is too large")
                    }
                    val payload = StorageIntegrity.payloadOrNull(bytes.toString(Charsets.UTF_8))
                    if (payload == null) {
                        skipped += "$name (unreadable)"
                        continue
                    }
                    if (name in payloads) skipped += "$name (duplicate)"
                    payloads[name] = payload
                }
            }
        } catch (error: Exception) {
            return Imported(
                payloads = payloads,
                skipped = skipped,
                error = error.message ?: "Unreadable archive",
            )
        }
        // ZipInputStream silently treats arbitrary bytes as an empty archive;
        // an archive with no entries at all is never a Feeder backup.
        val error = if (!sawEntry && payloads.isEmpty()) "Not a Feeder backup archive" else null
        return Imported(payloads, skipped, error)
    }

    /** Rejects path traversal and nested names: Feeder documents are flat. */
    fun isSafeEntryName(name: String): Boolean =
        name.isNotBlank() &&
            name == name.trim() &&
            '/' !in name &&
            '\\' !in name &&
            name != "." &&
            name != ".." &&
            !name.contains("..")

    private fun readEntry(zip: ZipInputStream, limit: Long): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val read = zip.read(buffer)
            if (read <= 0) break
            total += read
            if (total > limit) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}
