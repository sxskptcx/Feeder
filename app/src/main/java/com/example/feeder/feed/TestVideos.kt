package com.example.feeder.feed

/**
 * Hardcoded Phase 1 test videos.
 *
 * Direct MP4 streams so Media3 ExoPlayer can play them without extraction.
 * Phase 2/3: page URLs from YouTube, Reddit, X, Instagram and TikTok will be
 * resolved to direct stream URLs just-in-time via YoutubeDL-Boom (yt-dlp)
 * and fed into the same pager.
 */
object TestVideos {
    // Public, direct MP4 streams (verified HTTP 200 + range requests).
    // NOTE: the old gtv-videos-bucket URLs now return 403 AccessDenied.
    val urls = listOf(
        "https://storage.googleapis.com/exoplayer-test-media-0/BigBuckBunny_320x180.mp4",
        "https://download.blender.org/durian/trailer/sintel_trailer-480p.mp4",
        // W3C bunny trailer.mp4 is 853x480 (odd width) — hardware MediaCodec
        // decoders reject it despite format_supported=YES. Use a 1280x720 H.264 instead.
        "https://test-videos.co.uk/vids/jellyfish/mp4/h264/720/Jellyfish_720_10s_1MB.mp4",
    )
}
