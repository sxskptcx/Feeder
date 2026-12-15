package com.example.feeder.feed

/**
 * Pure validation rules applied before a resolved stream is ever handed to
 * ExoPlayer. Keeping these rules here makes the "never show a broken video"
 * contract unit-testable on the JVM.
 */
object StreamValidation {

    /**
     * A preflight probe sends `Range: bytes=0-0` (GET) and only accepts a
     * 200/206 response. HTML/JSON/text bodies are error/challenge pages, not
     * media (except HLS playlists which some CDNs serve as text/plain).
     */
    fun isPlayableProbeResponse(
        responseCode: Int,
        contentType: String?,
        url: String,
    ): Boolean {
        if (responseCode != 200 && responseCode != 206) return false
        val mime = contentType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase()
            .orEmpty()
        if (mime.isEmpty()) return true // some media CDNs omit Content-Type
        if (mime == "text/html" || mime == "application/json" ||
            mime == "application/xml" || mime == "text/xml"
        ) {
            return false
        }
        if (mime == "text/plain") {
            // HLS manifests are sometimes served as text/plain. Other plain
            // text responses are usually CDN errors / rate-limit notices.
            return url.contains(".m3u8", ignoreCase = true) ||
                url.contains("playlist", ignoreCase = true)
        }
        return true
    }

    fun isSafeHttpUrl(url: String): Boolean =
        url.isNotBlank() &&
            url.startsWith("http", ignoreCase = true) &&
            url.none { character -> character.code < 0x20 || character.code == 0x7F }

    /** Classifies URLs that carry a Raw/Playable=true health check. */
    fun isHlsPlaylistUrl(url: String): Boolean =
        url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
}
