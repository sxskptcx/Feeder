package com.example.feeder.ai

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CancellationException

/** Why a model transfer failed. Kept small so the UI can phrase it. */
enum class ModelDownloadReason {
    INVALID_URL,
    INVALID_CHECKSUM,
    UNSAFE_FILE,
    INVALID_SIZE,
    HTTP_ERROR,
    SIZE_MISMATCH,
    CHECKSUM_MISMATCH,
    IO,
}

class ModelDownloadException(
    val reason: ModelDownloadReason,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * A fully downloaded and checksum-verified file that has NOT yet replaced the
 * installed model. [commit] is the atomic rename; [discard] deletes the temp
 * file. The two-phase shape lets the manifest be saved before the old file is
 * replaced, so a failed manifest write can never destroy a working model.
 */
class PendingDownload internal constructor(
    val partFile: File,
    val targetFile: File,
    val sizeBytes: Long,
    val sha256: String,
    val elapsedMs: Long,
) {
    /** Atomically moves the verified temp file into place. */
    fun commit() {
        if (!partFile.isFile) {
            throw ModelDownloadException(ModelDownloadReason.IO, "Downloaded file disappeared")
        }
        try {
            Files.move(
                partFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
            return
        } catch (_: AtomicMoveNotSupportedException) {
            // Same directory on every real device; a plain replace is the fallback.
        } catch (_: Exception) {
            // Fall through to the plain rename below.
        }
        try {
            Files.move(
                partFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (error: Exception) {
            if (!partFile.renameTo(targetFile)) {
                partFile.delete()
                throw ModelDownloadException(
                    ModelDownloadReason.IO,
                    "Could not store the model file",
                    error,
                )
            }
        }
    }

    /** Deletes the temp file, keeping any previously installed model intact. */
    fun discard() {
        partFile.delete()
    }
}

/** Result of hashing an installed file. */
sealed class VerifyResult {
    data object Ok : VerifyResult()
    data object Missing : VerifyResult()
    data class SizeMismatch(val actual: Long, val expected: Long) : VerifyResult()
    data class ChecksumMismatch(val actual: String, val expected: String) : VerifyResult()
    data class Failed(val message: String) : VerifyResult()
}

/**
 * Streaming HTTP(S) download with SHA-256 verification (3.0a).
 *
 * Deliberately Android-free: the whole protocol (redirects, error status,
 * truncation, overrun, cancellation, atomic replace) is exercised on the JVM
 * against a real local HTTP server in ModelDownloaderTest.
 */
class ModelFileDownloader(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000,
    private val userAgent: String = "Feeder-Android/0.1 (model store)",
) {

    /**
     * Downloads [url] into [targetDir] as [fileName] and verifies size and
     * checksum. Nothing is installed yet: the returned [PendingDownload] must
     * be committed by the caller.
     */
    fun fetch(
        url: String,
        targetDir: File,
        fileName: String,
        expectedSha256: String,
        expectedSizeBytes: Long = 0,
        isCancelled: () -> Boolean = { false },
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): PendingDownload {
        val expectedSha = ModelStorePolicy.normalizeSha256(expectedSha256)
            ?: throw ModelDownloadException(
                ModelDownloadReason.INVALID_CHECKSUM,
                "Invalid expected checksum",
            )
        val safeName = ModelStorePolicy.safeFileName(fileName)
            ?: throw ModelDownloadException(
                ModelDownloadReason.UNSAFE_FILE,
                "Unsafe model file name",
            )
        if (expectedSizeBytes < 0 || expectedSizeBytes > ModelStorePolicy.MAX_MODEL_BYTES) {
            throw ModelDownloadException(ModelDownloadReason.INVALID_SIZE, "Invalid model size")
        }
        validateUrl(url)
        if (isCancelled()) throw CancellationException("Model download cancelled")
        if (!targetDir.isDirectory && !targetDir.mkdirs() && !targetDir.isDirectory) {
            throw ModelDownloadException(ModelDownloadReason.IO, "Could not create the model folder")
        }

        val target = File(targetDir, safeName)
        val part = File(targetDir, "$safeName.part")
        part.delete()
        val startedAt = System.currentTimeMillis()
        var connection: HttpURLConnection? = null

        try {
            connection = openFollowingRedirects(url)
            val code = connection.responseCode
            if (code !in 200..299) {
                val message = connection.responseMessage.orEmpty()
                connection.errorStream?.close()
                throw ModelDownloadException(
                    ModelDownloadReason.HTTP_ERROR,
                    "HTTP $code${if (message.isBlank()) "" else " $message"}",
                )
            }

            val contentLength = connection.contentLengthLong
            if (contentLength > ModelStorePolicy.MAX_MODEL_BYTES) {
                throw ModelDownloadException(
                    ModelDownloadReason.SIZE_MISMATCH,
                    "The server offers a file larger than the model limit",
                )
            }
            if (expectedSizeBytes > 0 && contentLength > 0 && contentLength != expectedSizeBytes) {
                throw ModelDownloadException(
                    ModelDownloadReason.SIZE_MISMATCH,
                    "Server reports $contentLength bytes, expected $expectedSizeBytes",
                )
            }
            val total = when {
                expectedSizeBytes > 0 -> expectedSizeBytes
                contentLength > 0 -> contentLength
                else -> -1L
            }
            val maxBytes = when {
                expectedSizeBytes > 0 -> expectedSizeBytes
                contentLength > 0 -> contentLength
                else -> ModelStorePolicy.MAX_MODEL_BYTES
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var read = 0L
            var lastProgressAt = 0L
            onProgress(0L, total)

            FileOutputStream(part).use { output ->
                connection.inputStream.use { input ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (true) {
                        if (isCancelled()) throw CancellationException("Model download cancelled")
                        val count = try {
                            input.read(buffer)
                        } catch (error: IOException) {
                            throw ModelDownloadException(
                                ModelDownloadReason.SIZE_MISMATCH,
                                "The download ended early after $read bytes",
                                error,
                            )
                        }
                        if (count < 0) break
                        if (count == 0) continue
                        read += count
                        if (read > maxBytes) {
                            throw ModelDownloadException(
                                ModelDownloadReason.SIZE_MISMATCH,
                                "The download exceeded the expected size",
                            )
                        }
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                        val now = System.nanoTime()
                        if (now - lastProgressAt >= PROGRESS_INTERVAL_NS) {
                            onProgress(read, total)
                            lastProgressAt = now
                        }
                    }
                }
                output.flush()
                output.fd.sync()
            }
            onProgress(read, total)

            if (expectedSizeBytes > 0 && read != expectedSizeBytes) {
                throw ModelDownloadException(
                    ModelDownloadReason.SIZE_MISMATCH,
                    "Downloaded $read bytes, expected $expectedSizeBytes",
                )
            }
            if (contentLength > 0 && read != contentLength) {
                throw ModelDownloadException(
                    ModelDownloadReason.SIZE_MISMATCH,
                    "Downloaded $read bytes, server announced $contentLength",
                )
            }

            val actualSha = digest.digest().toHex()
            if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                throw ModelDownloadException(
                    ModelDownloadReason.CHECKSUM_MISMATCH,
                    "Checksum mismatch: the downloaded file is not the catalog file",
                )
            }
            return PendingDownload(
                partFile = part,
                targetFile = target,
                sizeBytes = read,
                sha256 = actualSha,
                elapsedMs = System.currentTimeMillis() - startedAt,
            )
        } catch (error: Throwable) {
            part.delete()
            when (error) {
                is CancellationException -> throw error
                is ModelDownloadException -> throw error
                else -> throw ModelDownloadException(
                    ModelDownloadReason.IO,
                    error.message ?: "Download failed",
                    error,
                )
            }
        } finally {
            connection?.disconnect()
        }
    }

    /** Convenience: [fetch] followed by [PendingDownload.commit]. */
    fun download(
        url: String,
        targetDir: File,
        fileName: String,
        expectedSha256: String,
        expectedSizeBytes: Long = 0,
        isCancelled: () -> Boolean = { false },
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): PendingDownload {
        val pending = fetch(
            url = url,
            targetDir = targetDir,
            fileName = fileName,
            expectedSha256 = expectedSha256,
            expectedSizeBytes = expectedSizeBytes,
            isCancelled = isCancelled,
            onProgress = onProgress,
        )
        pending.commit()
        return pending
    }

    /** Re-hashes an installed file and compares it with the manifest. */
    fun verifyFile(
        file: File,
        expectedSha256: String,
        expectedSizeBytes: Long = 0,
    ): VerifyResult {
        if (!file.isFile) return VerifyResult.Missing
        val expectedSha = ModelStorePolicy.normalizeSha256(expectedSha256)
            ?: return VerifyResult.Failed("Invalid expected checksum")
        val length = file.length()
        if (expectedSizeBytes > 0 && length != expectedSizeBytes) {
            return VerifyResult.SizeMismatch(length, expectedSizeBytes)
        }
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > 0) digest.update(buffer, 0, count)
                }
            }
            val actual = digest.digest().toHex()
            if (actual.equals(expectedSha, ignoreCase = true)) {
                VerifyResult.Ok
            } else {
                VerifyResult.ChecksumMismatch(actual, expectedSha)
            }
        } catch (error: Exception) {
            VerifyResult.Failed(error.message ?: "Could not read the model file")
        }
    }

    private fun validateUrl(url: String) {
        val parsed = try {
            URL(url)
        } catch (_: Exception) {
            throw ModelDownloadException(ModelDownloadReason.INVALID_URL, "Invalid model URL")
        }
        if (parsed.protocol != "https" && parsed.protocol != "http") {
            throw ModelDownloadException(ModelDownloadReason.INVALID_URL, "Model URL must be HTTP(S)")
        }
        if (parsed.host.isNullOrBlank()) {
            throw ModelDownloadException(ModelDownloadReason.INVALID_URL, "Model URL has no host")
        }
    }

    /**
     * GET connection, following up to [MAX_REDIRECTS] redirects manually.
     * Manual redirects keep the request headers under our control and work
     * for host changes (Hugging Face redirects to its CDN).
     */
    private fun openFollowingRedirects(url: String): HttpURLConnection {
        var current = url
        repeat(MAX_REDIRECTS + 1) {
            val parsed = try {
                URL(current)
            } catch (_: Exception) {
                throw ModelDownloadException(ModelDownloadReason.INVALID_URL, "Invalid model URL")
            }
            val connection = (parsed.openConnection() as? HttpURLConnection)
                ?: throw ModelDownloadException(
                    ModelDownloadReason.INVALID_URL,
                    "Model URL is not HTTP(S)",
                )
            connection.instanceFollowRedirects = false
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.requestMethod = "GET"
            connection.setRequestProperty("User-Agent", userAgent)
            connection.setRequestProperty("Accept", "*/*")
            // Never let transparent gzip change the bytes we checksum.
            connection.setRequestProperty("Accept-Encoding", "identity")

            val code = try {
                connection.responseCode
            } catch (error: Exception) {
                connection.disconnect()
                throw ModelDownloadException(
                    ModelDownloadReason.IO,
                    error.message ?: "Could not reach the model server",
                    error,
                )
            }
            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank()) {
                    throw ModelDownloadException(
                        ModelDownloadReason.HTTP_ERROR,
                        "HTTP $code without a redirect target",
                    )
                }
                current = try {
                    URL(parsed, location).toString()
                } catch (_: Exception) {
                    throw ModelDownloadException(
                        ModelDownloadReason.INVALID_URL,
                        "Invalid redirect target",
                    )
                }
            } else {
                return connection
            }
        }
        throw ModelDownloadException(ModelDownloadReason.HTTP_ERROR, "Too many redirects")
    }

    private fun ByteArray.toHex(): String {
        val chars = CharArray(size * 2)
        val digits = "0123456789abcdef"
        for (index in indices) {
            val value = this[index].toInt() and 0xFF
            chars[index * 2] = digits[value ushr 4]
            chars[index * 2 + 1] = digits[value and 0x0F]
        }
        return String(chars).lowercase(Locale.US)
    }

    companion object {
        private const val BUFFER_BYTES = 64 * 1024
        private const val MAX_REDIRECTS = 5
        private const val PROGRESS_INTERVAL_NS = 100_000_000L
    }
}
