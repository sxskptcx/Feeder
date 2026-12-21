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
     * Live Fold 6 probe (2026-12-21): current ANDROID_VR/googlevideo URLs
     * return 206 for 1–3 MiB ranges but HTTP 403 for 4 MiB+ or open-ended
     * ranges. 2 MiB keeps every chunk safely below that ceiling.
     */
    const val CHUNK_BYTES = 2L * 1024L * 1024L

    /**
     * Whether [host]/[query] belongs to the YouTube CDN family that requires
     * bounded Range requests. `rqh=1` also covers Invidious-proxied URLs.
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
