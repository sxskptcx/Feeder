package com.example.feeder.feed

/** Origin platform of a feed item; drives the source badge in the UI. */
enum class Source(val badge: String) {
    YOUTUBE("YT"),
    REDDIT("REDDIT"),
    X("X"),
    INSTAGRAM("IG"),
    TIKTOK("TIKTOK"),
}

/**
 * A feed item: the public video/post page URL. The direct stream URL is
 * resolved just-in-time by [StreamResolver] (embedded yt-dlp) — CDN stream
 * URLs expire within hours, so they are never hardcoded here.
 */
data class TestVideo(
    val pageUrl: String,
    val source: Source,
)

/**
 * Hardcoded Phase 1 test items — one real public video/post per platform.
 * Phase 2 replaces this list with the WorkManager candidate pool from Room.
 */
object TestVideos {
    val videos = listOf(
        TestVideo(
            // Big Buck Bunny 60fps 4K — official Blender Foundation short film.
            pageUrl = "https://www.youtube.com/watch?v=aqz-KE-bpKQ",
            source = Source.YOUTUBE,
        ),
        TestVideo(
            // "One of the best shots of all time" — video post on r/nextfuckinglevel.
            pageUrl = "https://www.reddit.com/r/nextfuckinglevel/comments/1yds5zn/one_of_the_best_shots_of_all_time",
            source = Source.REDDIT,
        ),
        TestVideo(
            // "Starship is reentering the atmosphere" — video post by @SpaceX.
            pageUrl = "https://x.com/SpaceX/status/2104595426099728734",
            source = Source.X,
        ),
        TestVideo(
            // Public Instagram reel.
            pageUrl = "https://www.instagram.com/reel/DJ4MEPMsSH7/",
            source = Source.INSTAGRAM,
        ),
        TestVideo(
            // "Summer" by @looooooooch — the most-liked TikTok video (80M+ likes).
            pageUrl = "https://www.tiktok.com/@looooooooch/video/7332342275151760642",
            source = Source.TIKTOK,
        ),
    )
}
