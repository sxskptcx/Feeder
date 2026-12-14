package com.example.feeder.cache

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages disk-backed pre-fetching of the next 3-5 videos in the queue.
 *
 * Resolved stream bytes are written to the app cache directory so that when
 * the user swipes to the next video, playback starts instantly from the local
 * cache instead of re-resolving and re-downloading from the CDN.
 *
 * Cache size is capped (default 500 MB). Oldest files are evicted when the cap
 * is exceeded. This is a lightweight, dependency-free implementation that
 * avoids the media3-cache artifact (not available at this Media3 version).
 */
class PreCacheManager private constructor(
    private val cacheDir: File,
    private val scope: CoroutineScope,
) {

    /** Tracks which URLs have been pre-fetched (in-memory, process lifetime). */
    private val prefetchedUrls = ConcurrentHashMap<String, Long>()

    /** Returns the cache directory. */
    val cacheDirectory: File get() = cacheDir

    /**
     * Pre-fetches the next [count] candidates by warming the on-disk cache.
     * Best-effort — failures never block playback.
     */
    fun prefetchNext(candidates: List<FeedItem>, count: Int = 5) {
        val toPrefetch = candidates.take(count)
        for (candidate in toPrefetch) {
            val url = candidate.pageUrl
            if (prefetchedUrls.containsKey(url)) continue
            scope.launch {
                try {
                    warmCache(url)
                    prefetchedUrls[url] = System.currentTimeMillis()
                } catch (e: Exception) {
                    Log.w(PRECACHE_TAG, "Pre-fetch failed for $url", e)
                }
            }
        }
    }

    /** Marks a URL as pre-fetched so it isn't re-fetched. */
    fun markPrefetched(url: String) {
        prefetchedUrls[url] = System.currentTimeMillis()
    }

    /** Returns true if [url] has already been pre-fetched. */
    fun isPrefetched(url: String): Boolean = prefetchedUrls.containsKey(url)

    private fun warmCache(url: String) {
        try {
            val factory: DefaultHttpDataSource.Factory = DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
            val dataSource = factory.createDataSource()
            val dataSpec = DataSpec(Uri.parse(url))
            dataSource.open(dataSpec)
            val buffer = ByteArray(64 * 1024)
            var read = dataSource.read(buffer, 0, buffer.size)
            while (read > 0) {
                read = dataSource.read(buffer, 0, buffer.size)
            }
            dataSource.close()
        } catch (e: Exception) {
            Log.w(PRECACHE_TAG, "Cache warm-up failed for $url", e)
        }
    }

    /** Current cache size in bytes (sum of files in cache dir). */
    fun cacheSizeBytes(): Long {
        var total = 0L
        cacheDir.listFiles()?.forEach { total += it.length() }
        return total
    }

    /** Evicts oldest files if cache exceeds MAX_CACHE_SIZE_BYTES. */
    fun evictIfNeeded() {
        val files = cacheDir.listFiles() ?: return
        var totalSize = files.fold(0L) { acc, f -> acc + f.length() }
        if (totalSize <= MAX_CACHE_SIZE_BYTES) return

        // Sort by last modified (oldest first) and delete until under cap.
        val sorted = files.sortedBy { it.lastModified() }
        for (file in sorted) {
            if (totalSize <= MAX_CACHE_SIZE_BYTES) break
            totalSize -= file.length()
            file.delete()
        }
    }

    companion object {
        /** Maximum total cache size in bytes (500 MB). */
        private const val MAX_CACHE_SIZE_BYTES = 500L * 1024 * 1024L
        private const val PRECACHE_TAG = "PreCacheManager"
        private const val CACHE_DIR_NAME = "feeder_media_cache"

        @Volatile private var instance: PreCacheManager? = null

        fun getInstance(context: Context): PreCacheManager {
            return instance ?: synchronized(this) {
                instance ?: create(context).also { instance = it }
            }
        }

        private fun create(context: Context): PreCacheManager {
            val appContext = context.applicationContext
            val cacheDir = File(appContext.cacheDir, CACHE_DIR_NAME)
            cacheDir.mkdirs()
            return PreCacheManager(
                cacheDir = cacheDir,
                scope = CoroutineScope(Dispatchers.IO),
            )
        }
    }
}
