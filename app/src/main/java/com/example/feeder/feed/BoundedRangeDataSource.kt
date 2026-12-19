package com.example.feeder.feed

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.IOException

/**
 * Creates [BoundedRangeDataSource] instances around a regular HTTP factory.
 * Default headers (User-Agent, Referer, Cookie, ...) stay on the wrapped
 * factory and are forwarded to every bounded Range request.
 */
@UnstableApi
internal class BoundedRangeDataSourceFactory(
    private val upstreamFactory: HttpDataSource.Factory,
    private val chunkBytes: Long = RangeRequestPolicy.CHUNK_BYTES,
) : HttpDataSource.Factory {

    override fun createDataSource(): HttpDataSource =
        BoundedRangeDataSource(upstreamFactory.createDataSource(), chunkBytes)

    override fun setDefaultRequestProperties(
        defaultRequestProperties: Map<String, String>,
    ): HttpDataSource.Factory {
        upstreamFactory.setDefaultRequestProperties(defaultRequestProperties)
        return this
    }
}

/**
 * HTTP data source that fetches adaptive YouTube/googlevideo streams with
 * bounded `Range: bytes=start-end` requests.
 *
 * Why: Invidious returns `rqh=1` adaptive URLs whose CDN rejects ExoPlayer's
 * first request (position 0, unknown length -> no Range header) and open-ended
 * Range requests with HTTP 403. Bounded ranges work (206). This source asks for
 * at most [chunkBytes] per HTTP call and chains chunks transparently, so
 * ExoPlayer sees one normal continuous stream at any position.
 *
 * URLs that don't need Range handling pass straight through unchanged.
 */
@UnstableApi
internal class BoundedRangeDataSource(
    private val upstream: HttpDataSource,
    private val chunkBytes: Long = RangeRequestPolicy.CHUNK_BYTES,
) : HttpDataSource {

    private enum class Mode { IDLE, PASSTHROUGH, BOUNDED }

    private enum class ChunkResult { OPENED, EOF, FALLBACK_TO_PASSTHROUGH }

    private var mode = Mode.IDLE
    private var baseSpec: DataSpec? = null

    /** Absolute position of the next byte to deliver to the caller. */
    private var position = 0L

    /** Exclusive end requested by the caller, or [Long.MAX_VALUE] if unbounded. */
    private var overallEndExclusive = Long.MAX_VALUE

    /** Resource size learned from Content-Range/Content-Length, if known. */
    private var totalSize: Long? = null

    /** Bytes still readable from the currently open chunk response. */
    private var chunkRemaining = 0L
    private var chunkOpen = false

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun setRequestProperty(name: String, value: String) {
        upstream.setRequestProperty(name, value)
    }

    override fun clearRequestProperty(name: String) {
        upstream.clearRequestProperty(name)
    }

    override fun clearAllRequestProperties() {
        upstream.clearAllRequestProperties()
    }

    override fun getResponseCode(): Int = upstream.responseCode

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun getUri() = upstream.uri

    override fun open(dataSpec: DataSpec): Long {
        mode = Mode.IDLE
        chunkOpen = false
        chunkRemaining = 0L
        totalSize = null
        baseSpec = dataSpec
        position = dataSpec.position
        overallEndExclusive = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
            Long.MAX_VALUE
        } else {
            RangeRequestPolicy.endExclusive(dataSpec.position, dataSpec.length)
        }

        val bounded = RangeRequestPolicy.requiresBoundedRange(
            dataSpec.uri.host,
            dataSpec.uri.query,
        )
        if (!bounded) {
            mode = Mode.PASSTHROUGH
            return upstream.open(dataSpec)
        }

        when (openChunk(position)) {
            ChunkResult.OPENED -> mode = Mode.BOUNDED
            ChunkResult.EOF -> {
                mode = Mode.BOUNDED
                chunkRemaining = 0L
            }
            ChunkResult.FALLBACK_TO_PASSTHROUGH -> {
                // The server ignored Range. Reopen the original request without
                // our bounded DataSpec and stream normally.
                closeChunkQuietly()
                mode = Mode.PASSTHROUGH
                return upstream.open(dataSpec)
            }
        }

        if (dataSpec.length != C.LENGTH_UNSET.toLong()) return dataSpec.length
        val knownTotal = totalSize ?: return C.LENGTH_UNSET.toLong()
        return (knownTotal - dataSpec.position).coerceAtLeast(0L)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        when (mode) {
            Mode.PASSTHROUGH -> return upstream.read(buffer, offset, length)
            Mode.IDLE -> return C.RESULT_END_OF_INPUT
            Mode.BOUNDED -> Unit
        }

        while (chunkRemaining <= 0L) {
            val knownTotal = totalSize
            if (position >= overallEndExclusive ||
                (knownTotal != null && position >= knownTotal)
            ) {
                return C.RESULT_END_OF_INPUT
            }
            when (openChunk(position)) {
                ChunkResult.OPENED -> Unit
                ChunkResult.EOF -> return C.RESULT_END_OF_INPUT
                ChunkResult.FALLBACK_TO_PASSTHROUGH -> {
                    return if (switchToPassthroughAtCurrentPosition()) {
                        upstream.read(buffer, offset, length)
                    } else {
                        C.RESULT_END_OF_INPUT
                    }
                }
            }
        }

        val toRead = minOf(length.toLong(), chunkRemaining).toInt()
        if (toRead <= 0) return 0
        val read = upstream.read(buffer, offset, toRead)
        if (read == C.RESULT_END_OF_INPUT) {
            // The response ended before its advertised range. Let ExoPlayer
            // reopen at this position on its next load rather than spinning.
            chunkRemaining = 0L
            closeChunkQuietly()
            return C.RESULT_END_OF_INPUT
        }
        if (read > 0) {
            position += read
            chunkRemaining -= read
        }
        return read
    }

    override fun close() {
        mode = Mode.IDLE
        chunkOpen = false
        chunkRemaining = 0L
        baseSpec = null
        upstream.close()
    }

    /**
     * Opens one bounded Range request starting at [start]. The returned result
     * distinguishes a usable 206 chunk, EOF (nothing left to request) and a
     * server that ignored Range and returned 200.
     */
    private fun openChunk(start: Long): ChunkResult {
        closeChunkQuietly()
        chunkRemaining = 0L
        if (start >= overallEndExclusive) return ChunkResult.EOF
        val knownTotal = totalSize
        if (knownTotal != null && start >= knownTotal) return ChunkResult.EOF

        val spec = baseSpec
            ?: throw IOException("BoundedRangeDataSource is not open")
        val remainingOverall = if (overallEndExclusive == Long.MAX_VALUE) {
            -1L
        } else {
            (overallEndExclusive - start).coerceAtLeast(0L)
        }
        var want = RangeRequestPolicy.chunkLength(remainingOverall, chunkBytes)
        if (want <= 0L) return ChunkResult.EOF
        if (knownTotal != null) {
            want = want.coerceAtMost((knownTotal - start).coerceAtLeast(1L))
        }

        // A bounded length makes DefaultHttpDataSource emit
        // `Range: bytes=<start>-<start+want-1>` on every redirect hop.
        val chunkSpec = spec.buildUpon()
            .setPosition(start)
            .setLength(want)
            .build()
        upstream.open(chunkSpec)
        chunkOpen = true

        val code = upstream.responseCode
        if (code == 206) {
            val headers = upstream.responseHeaders
            val contentRange = RangeRequestPolicy.parseContentRange(
                headers.firstHeaderValue("Content-Range"),
            )
            if (contentRange != null && contentRange.start == start) {
                contentRange.total?.let { totalSize = it }
                chunkRemaining = contentRange.length.coerceIn(0L, want)
                return if (chunkRemaining > 0L) ChunkResult.OPENED else ChunkResult.EOF
            }
            val contentLength = headers.firstHeaderValue("Content-Length")
                ?.trim()
                ?.toLongOrNull()
            chunkRemaining = (contentLength ?: want).coerceIn(0L, want)
            return if (chunkRemaining > 0L) ChunkResult.OPENED else ChunkResult.EOF
        }

        if (code == 200) {
            // Server ignored Range. If this one response already covers the
            // whole rest of a small resource, consume it instead of reopening.
            val contentLength = upstream.responseHeaders
                .firstHeaderValue("Content-Length")
                ?.trim()
                ?.toLongOrNull()
            if (contentLength != null) {
                val availableFromStart = (contentLength - start).coerceAtLeast(0L)
                if (availableFromStart <= want) {
                    totalSize = contentLength
                    chunkRemaining = availableFromStart
                    return if (chunkRemaining > 0L) ChunkResult.OPENED else ChunkResult.EOF
                }
            }
            return ChunkResult.FALLBACK_TO_PASSTHROUGH
        }

        // Any non-206 2xx response (e.g. 204) means the bounded request was not
        // honored; fall back to the plain request. Errors already threw above.
        return ChunkResult.FALLBACK_TO_PASSTHROUGH
    }

    /**
     * Reopens the request without Range chunking at the current [position].
     * Used only when a server unexpectedly ignores a bounded Range request
     * after some bytes were already delivered.
     */
    private fun switchToPassthroughAtCurrentPosition(): Boolean {
        closeChunkQuietly()
        val spec = baseSpec ?: return false
        val knownTotal = totalSize
        if (knownTotal != null && position >= knownTotal) return false
        if (position >= overallEndExclusive) return false
        val remaining: Long = if (overallEndExclusive == Long.MAX_VALUE) {
            C.LENGTH_UNSET.toLong()
        } else {
            (overallEndExclusive - position).coerceAtLeast(0L)
        }
        val resumeSpec = spec.buildUpon()
            .setPosition(position)
            .setLength(remaining)
            .build()
        mode = Mode.PASSTHROUGH
        upstream.open(resumeSpec)
        return true
    }

    private fun closeChunkQuietly() {
        if (!chunkOpen) return
        chunkOpen = false
        try {
            upstream.close()
        } catch (_: IOException) {
            // A failed close before reopening the next chunk must not abort
            // playback; the next open creates a fresh connection.
        }
    }

    private fun Map<String, List<String>>.firstHeaderValue(name: String): String? {
        val direct = this[name]?.firstOrNull()
        if (direct != null) return direct
        return entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value
            ?.firstOrNull()
    }
}
