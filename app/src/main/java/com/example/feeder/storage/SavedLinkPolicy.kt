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

    // ------------------------------------------------------------------
    // Saved Videos display (Phase 2.6)
    // ------------------------------------------------------------------

    /**
     * Strict newest-saved-first display order:
     *  1. Rows with `savedAt > 0` sorted by `savedAt` descending.
     *  2. Legacy rows (`savedAt == 0`) below them, in reversed insertion
     *     order: storage prepends each newly saved link, so the stored order
     *     already runs newest-inserted-first. Preserve that order.
     *
     * The stored list order itself is untouched; this is a pure view sort.
     */
    fun sortForDisplay(links: List<StoredSavedLink>): List<StoredSavedLink> {
        val timestamped = links.filter { it.savedAt > 0L }.sortedByDescending { it.savedAt }
        val legacy = links.filter { it.savedAt <= 0L }
        return timestamped + legacy
    }

    /**
     * Re-inserts a removed [link] at its exact original display position.
     * `savedAt` is preserved so Undo snaps the row back into the same spot
     * under [sortForDisplay]. Rows newer than it stay above, older below.
     */
    fun restore(
        existing: List<StoredSavedLink>,
        link: StoredSavedLink,
    ): List<StoredSavedLink> = add(existing, link)

    /**
     * Merges backfilled metadata into the row for [pageUrl] WITHOUT changing
     * its position or `savedAt`: only blank/missing fields are filled in, and
     * a real metadata value is never overwritten with a null/blank one.
     */
    fun mergeMetadata(
        existing: List<StoredSavedLink>,
        pageUrl: String,
        update: StoredSavedLink,
    ): List<StoredSavedLink> {
        return existing.map { row ->
            if (row.pageUrl != pageUrl) {
                row
            } else {
                row.copy(
                    title = row.title.takeIf { it.isNotBlank() } ?: update.title,
                    creator = row.creator.takeIf { it.isNotBlank() } ?: update.creator,
                    source = row.source.takeIf { it.isNotBlank() } ?: update.source,
                    platform = row.platform ?: update.platform,
                    creatorHandle = row.creatorHandle ?: update.creatorHandle,
                    thumbnailUrl = row.thumbnailUrl?.takeIf { it.isNotBlank() }
                        ?: update.thumbnailUrl?.takeIf { it.isNotBlank() },
                    localThumbPath = row.localThumbPath ?: update.localThumbPath,
                    durationMs = row.durationMs ?: update.durationMs,
                    viewCount = row.viewCount ?: update.viewCount,
                    likeCount = row.likeCount ?: update.likeCount,
                    metadataFetchedAt = update.metadataFetchedAt.takeIf { it > 0L }
                        ?: row.metadataFetchedAt,
                )
            }
        }
    }

    /** True when the row is missing data the background backfill can fetch. */
    fun needsBackfill(link: StoredSavedLink): Boolean =
        link.thumbnailUrl.isNullOrBlank() ||
            link.title.isBlank() ||
            link.durationMs == null ||
            link.viewCount == null ||
            link.likeCount == null
}
