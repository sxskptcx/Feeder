package com.example.feeder.feed

/**
 * Pure planning/parsing helpers for [BoundedRangeDataSource].
 *
 * YouTube's googlevideo CDN marks adaptive URLs with `rqh=1`. Those URLs
 * reject requests without a Range header with HTTP 403 (and reject an
 * open-ended `Range: bytes=0-` too), while bounded byte ranges return 206.
 * The player therefore splits unknown/large requests into bounded chunks.
 * The wrapper is only applied to URLs that need it so other CDNs keep their
 * normal progressive requests.
 */
object RangeRequestPolicy {
    /**
     * Largest bounded Range request issued in one HTTP call.
     * Live probe (2026-12-30): direct iOS InnerTube googlevideo URLs
     * return 206 for ranges up to 384 KiB but HTTP 403 at 512 KiB+, while
     * ANDROID_VR URLs also reject open-ended ranges. 256 KiB stays safely
     * under both ceilings and keeps the chained-chunk reader bounded.
     */
    const val CHUNK_BYTES = 256L * 1024L

    /**
     * Whether [host]/[query] belongs to the YouTube CDN family that requires
     * bounded Range requests. `rqh=1` also covers adaptive/proxied URLs.
     */
    fun requiresBoundedRange(host: String?, query: String?): Boolean {
        val normalizedHost = host?.lowercase().orEmpty()
        if (normalizedHost == "googlevideo.com" || normalizedHost.endsWith(".googlevideo.com")) {
            return true
        }
        if (query.isNullOrEmpty()) return false
        return query.split('&').any { parameter ->
            val name = parameter.substringBefore('=')
            val value = parameter.substringAfter('=', "")
            name.equals("rqh", ignoreCase = true) && value == "1"
        }
    }

    /**
     * Last-byte Range spec (`start-end`) used to verify a googlevideo URL can
     * serve the whole file. Some iOS InnerTube responses yield CDN tokens that
     * only allow roughly the first minute (HTTP 403 for later offsets, including
     * the last byte); probing the final byte of `clen` detects those at resolve
     * time so they can be retried before reaching ExoPlayer.
     *
     * Returns null when the URL has no usable `clen` query value.
     */
    fun fullFileProbeRange(query: String?): String? {
        if (query.isNullOrEmpty()) return null
        val contentLength = query.split('&')
            .firstOrNull { parameter ->
                parameter.substringBefore('=').equals("clen", ignoreCase = true)
            }
            ?.substringAfter('=', "")
            ?.toLongOrNull()
            ?.takeIf { it > 1L }
            ?: return null
        val lastByte = contentLength - 1L
        return "$lastByte-$lastByte"
    }

    /**
     * Number of bytes to request in the next bounded range. [remainingOverall]
     * is -1 when the caller asked for an unbounded stream.
     */
    fun chunkLength(remainingOverall: Long, chunkBytes: Long = CHUNK_BYTES): Long {
        val safeChunk = chunkBytes.coerceAtLeast(1L)
        if (remainingOverall < 0) return safeChunk
        return remainingOverall.coerceIn(0L, safeChunk)
    }

    /** Saturating `position + length`; returns [Long.MAX_VALUE] on overflow. */
    fun endExclusive(position: Long, length: Long): Long {
        if (length < 0) return Long.MAX_VALUE
        val sum = position + length
        return if (sum < position) Long.MAX_VALUE else sum
    }

    data class ContentRange(
        val start: Long,
        val endInclusive: Long,
        val total: Long?,
    ) {
        val length: Long get() = endInclusive - start + 1
    }

    private val CONTENT_RANGE_REGEX =
        Regex("""^\s*bytes\s+(\d+)-(\d+)/(\d+|\*)\s*$""", RegexOption.IGNORE_CASE)

    /** Parses a 206 `Content-Range: bytes start-end/total` response header. */
    fun parseContentRange(header: String?): ContentRange? {
        val match = CONTENT_RANGE_REGEX.matchEntire(header ?: return null) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        if (end < start) return null
        val total = match.groupValues[3].toLongOrNull()
        return ContentRange(start, end, total)
    }
}
