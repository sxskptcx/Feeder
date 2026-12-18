package com.example.feeder.discovery

/**
 * Phase 3.5v - the bounded TikTok creator/tag snowball.
 *
 * Every discovered TikTok video contributes its creator handle and hashtags
 * for free. The graph is capped, deduplicated and ordered by discovered hits
 * then least-recently-polled - NEVER by watchtime, completion or skips.
 * Explicit eats/menu topics may only prioritize a creator through the caller.
 *
 * Pure JVM: persistence lives elsewhere.
 */
object TikTokSnowballPolicy {

    const val MAX_CREATORS: Int = 500
    const val MAX_TAGS: Int = 300

    data class Creator(
        val handle: String,
        val hits: Int = 0,
        val playable: Int = 0,
        val lastPolledAt: Long = 0,
        val consecutiveEmpty: Int = 0,
    )

    data class Graph(
        val creators: List<Creator> = emptyList(),
        val tags: List<String> = emptyList(),
    )

    /** "@User", "user", "https://tiktok.com/@user/video/1" -> "user". */
    fun handle(raw: String): String? {
        var text = raw.trim()
        if (text.startsWith("http", ignoreCase = true)) {
            text = Regex("@([A-Za-z0-9_.]+)").find(text)?.groupValues?.get(1).orEmpty()
        }
        text = text.removePrefix("@").trim()
        if (text.isEmpty() || text.length > 30) return null
        if (!text.matches(Regex("[A-Za-z0-9_.]+"))) return null
        return text.lowercase()
    }

    fun tag(raw: String): String? {
        val text = raw.trim().removePrefix("#").trim().lowercase()
        if (text.isEmpty() || text.length > 40) return null
        if (!text.matches(Regex("[\\p{L}\\p{N}_ ]+"))) return null
        return text
    }

    /** Adds discovered handles/tags, bounded and deduplicated. */
    fun merge(
        graph: Graph,
        handles: Collection<String>,
        tags: Collection<String>,
    ): Graph {
        val creators = LinkedHashMap<String, Creator>()
        for (creator in graph.creators) creators[creator.handle] = creator
        for (raw in handles) {
            val handle = handle(raw) ?: continue
            val existing = creators[handle]
            creators[handle] = (existing ?: Creator(handle)).copy(hits = (existing?.hits ?: 0) + 1)
        }
        val mergedCreators = creators.values
            .sortedWith(
                compareByDescending<Creator> { it.hits }
                    .thenBy { it.lastPolledAt }
                    .thenBy { it.handle },
            )
            .take(MAX_CREATORS)
        val mergedTags = (graph.tags + tags.mapNotNull { tag(it) })
            .distinct()
            .take(MAX_TAGS)
        return Graph(mergedCreators, mergedTags)
    }

    /** Creators to poll next: highest hits first, then least recently polled. */
    fun nextCreators(graph: Graph, count: Int): List<Creator> = graph.creators
        .filter { it.consecutiveEmpty < 6 }
        .sortedWith(
            compareByDescending<Creator> { it.hits }
                .thenBy { it.lastPolledAt }
                .thenBy { it.handle },
        )
        .take(count.coerceAtLeast(0))

    fun recordPoll(
        graph: Graph,
        handle: String,
        nowMs: Long,
        foundVideos: Int,
    ): Graph {
        val normalized = handle(handle) ?: return graph
        return graph.copy(
            creators = graph.creators.map {
                if (it.handle != normalized) {
                    it
                } else {
                    it.copy(
                        lastPolledAt = nowMs.coerceAtLeast(0),
                        playable = (it.playable + foundVideos.coerceAtLeast(0)),
                        consecutiveEmpty = if (foundVideos > 0) 0 else it.consecutiveEmpty + 1,
                    )
                }
            },
        )
    }

    /** Repairs a loaded graph: normalized handles, deduped tags, caps. */
    fun sanitize(graph: Graph): Graph {
        val creators = LinkedHashMap<String, Creator>()
        for (creator in graph.creators) {
            val handle = handle(creator.handle) ?: continue
            val clean = creator.copy(
                handle = handle,
                hits = creator.hits.coerceAtLeast(0),
                playable = creator.playable.coerceAtLeast(0),
                lastPolledAt = creator.lastPolledAt.coerceAtLeast(0),
                consecutiveEmpty = creator.consecutiveEmpty.coerceIn(0, 6),
            )
            val existing = creators[handle]
            creators[handle] = if (existing == null) {
                clean
            } else {
                existing.copy(
                    hits = existing.hits + clean.hits,
                    playable = existing.playable + clean.playable,
                    lastPolledAt = maxOf(existing.lastPolledAt, clean.lastPolledAt),
                )
            }
        }
        return Graph(
            creators = creators.values
                .sortedWith(compareByDescending<Creator> { it.hits }.thenBy { it.handle })
                .take(MAX_CREATORS),
            tags = graph.tags.mapNotNull { tag(it) }.distinct().take(MAX_TAGS),
        )
    }
}
