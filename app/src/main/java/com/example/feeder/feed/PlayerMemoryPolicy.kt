package com.example.feeder.feed

/** Bounded ExoPlayer buffering / decoder configuration for a scrolling feed. */
data class PlayerBufferConfig(
    val minBufferMs: Int,
    val maxBufferMs: Int,
    val bufferForPlaybackMs: Int,
    val bufferAfterRebufferMs: Int,
    val targetBufferBytes: Int,
    val prioritizeTimeOverSizeThresholds: Boolean,
)

/**
 * Phase 8.0a: the feed owns exactly one shared ExoPlayer (one hardware decoder
 * pool entry) and bounds both time and byte buffering so a queued/adaptive
 * stream can never balloon native media buffers. Unit-tested in
 * Phase8MemoryFixTest.
 */
object PlayerMemoryPolicy {
    /** The feed must never keep offscreen/warm ExoPlayer instances decoding. */
    const val MAX_CONCURRENT_PLAYERS: Int = 1

    /** 24 MiB hard cap across video + audio sample queues per player. */
    const val TARGET_BUFFER_BYTES: Int = 24 * 1024 * 1024

    /** Cap adaptive video decode size/bitrate for a phone-sized scrolling feed. */
    const val MAX_VIDEO_WIDTH: Int = 1280
    const val MAX_VIDEO_HEIGHT: Int = 1280
    const val MAX_VIDEO_BITRATE: Int = 4_000_000

    val BUFFER_CONFIG: PlayerBufferConfig = PlayerBufferConfig(
        minBufferMs = 4_000,
        maxBufferMs = 12_000,
        bufferForPlaybackMs = 800,
        bufferAfterRebufferMs = 1_500,
        targetBufferBytes = TARGET_BUFFER_BYTES,
        prioritizeTimeOverSizeThresholds = false,
    )

    /** Defensive invariant used by tests: no unbounded time/size threshold. */
    fun isBounded(config: PlayerBufferConfig): Boolean =
        config.minBufferMs in 1..config.maxBufferMs &&
            config.maxBufferMs <= 15_000 &&
            config.bufferForPlaybackMs in 1..config.maxBufferMs &&
            config.bufferAfterRebufferMs in 1..config.maxBufferMs &&
            config.targetBufferBytes in (4 * 1024 * 1024)..(32 * 1024 * 1024) &&
            !config.prioritizeTimeOverSizeThresholds
}
