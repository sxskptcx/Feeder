package com.example.feeder.saved

import android.app.ActivityManager
import android.content.Context
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import com.example.feeder.util.MemoryPressurePolicy
import okhttp3.OkHttpClient
import okio.Path.Companion.toPath
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * App-wide Coil 3 image loader (Saved Videos miniatures).
 *
 * One shared loader via [SingletonImageLoader.Factory] so every AsyncImage in
 * the app reuses the same memory/disk caches and request deduplication (Coil
 * 3+ dedupes concurrent requests for the same image key by default).
 *
 *  - Network goes through OkHttp with Feeder's User-Agent and clean timeouts,
 *    matching the discovery HTTP stack behaviour.
 *  - Memory cache: a modest share of available RAM (Coil 3.7 has no
 *    background-reduction knob; the default weak-reference eviction plus the
 *    small 15% cap keeps the footprint bounded).
 *  - Disk cache: bounded, under `cacheDir/image_cache` - deliberately
 *    separate from the pinned `files/saved_thumbs/` thumbnails, which are
 *    ordinary files the Saved Videos page owns directly (Coil's LRU disk
 *    cache may evict at any time, pinned copies never rot).
 */
class FeederImageLoaderFactory : SingletonImageLoader.Factory {
    override fun newImageLoader(context: Context): ImageLoader =
        ImageLoader.Builder(context)
            .components {
                add(
                    OkHttpNetworkFetcherFactory(
                        callFactory = { sharedHttpClient() },
                    ),
                )
            }
            .memoryCache {
                // Phase 8.0a: explicit bounded byte cap (<=24 MiB, ~1/8 of the
                // app memory class) instead of an implicit percentage.
                val activityManager =
                    context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE)
                        as? ActivityManager
                val memoryClassMb = activityManager?.memoryClass ?: 256
                MemoryCache.Builder()
                    .maxSizeBytes(MemoryPressurePolicy.imageCacheBytes(memoryClassMb))
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(context.cacheDir, "image_cache").absolutePath.toPath())
                    .maxSizeBytes(64L * 1024 * 1024) // 64 MiB bounded
                    .build()
            }
            .crossfade(true)
            .build()

    private fun sharedHttpClient(): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            // Feeder-style UA so CDNs treat image requests like the rest of the app.
            .addInterceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header("User-Agent", FEEDER_IMAGE_UA)
                        .build(),
                )
            }
            .build()

    companion object {
        /** Mirrors the discovery stack's mobile UA, with the Feeder suffix. */
        const val FEEDER_IMAGE_UA =
            "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/131.0.0.0 Mobile Safari/537.36 Feeder/0.1.0"
    }
}

/** Installs the shared loader factory once at app start (idempotent). */
fun installFeederImageLoader() {
    SingletonImageLoader.setSafe(FeederImageLoaderFactory())
}
