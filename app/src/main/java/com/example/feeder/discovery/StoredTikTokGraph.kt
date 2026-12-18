package com.example.feeder.discovery

import kotlinx.serialization.Serializable

/** Persisted snowball graph (derived data; rebuilt from discovery). */
@Serializable
data class StoredTikTokGraph(
    val format: String = FORMAT,
    val version: Int = VERSION,
    val creators: List<StoredCreator> = emptyList(),
    val tags: List<String> = emptyList(),
) {
    @Serializable
    data class StoredCreator(
        val handle: String = "",
        val hits: Int = 0,
        val playable: Int = 0,
        val lastPolledAt: Long = 0,
        val consecutiveEmpty: Int = 0,
    )

    fun toGraph(): TikTokSnowballPolicy.Graph = TikTokSnowballPolicy.sanitize(
        TikTokSnowballPolicy.Graph(
            creators = creators.map {
                TikTokSnowballPolicy.Creator(
                    handle = it.handle,
                    hits = it.hits,
                    playable = it.playable,
                    lastPolledAt = it.lastPolledAt,
                    consecutiveEmpty = it.consecutiveEmpty,
                )
            },
            tags = tags,
        ),
    )

    companion object {
        const val FORMAT = "feeder-tiktok-graph"
        const val VERSION = 1

        fun from(graph: TikTokSnowballPolicy.Graph): StoredTikTokGraph {
            val safe = TikTokSnowballPolicy.sanitize(graph)
            return StoredTikTokGraph(
                creators = safe.creators.map {
                    StoredCreator(it.handle, it.hits, it.playable, it.lastPolledAt, it.consecutiveEmpty)
                },
                tags = safe.tags,
            )
        }
    }
}
