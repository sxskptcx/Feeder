package com.example.feeder.storage

/**
 * Pure list rules for on-device saved links. [FeedStorage] supplies the mutex
 * and atomic file write; these functions decide what the file should contain.
 */
internal object SavedLinkPolicy {

    /**
     * No product cap: saved links are user data and must not silently
     * disappear. The document-size guard is the only practical bound.
     */
    const val MAX_SAVED_LINKS = Int.MAX_VALUE

    /**
     * Adds [incoming] as the newest entry. A URL is stored at most once: saving
     * it again refreshes its title/creator/source and moves it to the top.
     * Blank URLs are ignored so a malformed feed row can never create junk.
     */
    fun add(
        existing: List<StoredSavedLink>,
        incoming: StoredSavedLink,
        maxEntries: Int = MAX_SAVED_LINKS,
    ): List<StoredSavedLink> {
        val url = incoming.pageUrl.trim()
        if (url.isEmpty() || maxEntries <= 0) return existing
        val refreshed = incoming.copy(pageUrl = url)
        val withoutDuplicate = existing.filterNot { it.pageUrl == url }
        return (listOf(refreshed) + withoutDuplicate).take(maxEntries)
    }

    /** Removes every row for [pageUrl]; other rows keep their order. */
    fun remove(existing: List<StoredSavedLink>, pageUrl: String): List<StoredSavedLink> {
        val url = pageUrl.trim()
        if (url.isEmpty()) return existing
        return existing.filterNot { it.pageUrl == url }
    }
}
