package com.example.feeder.feed

/** Origin platform of a feed item; drives the source badge in the UI. */
enum class Source(val badge: String) {
    YOUTUBE("YT"),
    REDDIT("REDDIT"),
    X("X"),
    INSTAGRAM("IG"),
    TIKTOK("TIKTOK"),
}
