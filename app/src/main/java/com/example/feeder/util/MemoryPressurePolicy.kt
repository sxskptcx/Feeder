package com.example.feeder.util

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure policy for `ComponentCallbacks2.onTrimMemory` / `onLowMemory` hygiene.
 * Values mirror `android.content.ComponentCallbacks2` so unit tests stay
 * Android-free.
 */
object MemoryPressurePolicy {
    const val TRIM_RUNNING_MODERATE: Int = 5
    const val TRIM_RUNNING_LOW: Int = 10
    const val TRIM_RUNNING_CRITICAL: Int = 15
    const val TRIM_UI_HIDDEN: Int = 20
    const val TRIM_BACKGROUND: Int = 40
    const val TRIM_MODERATE: Int = 60
    const val TRIM_COMPLETE: Int = 80

    /** How long a trim/low-memory signal defers background prefetch. */
    const val PRESSURE_WINDOW_MS: Long = 120_000L

    /** Cache a modest bounded share of the app memory class, never > 24 MiB. */
    const val MAX_IMAGE_CACHE_BYTES: Long = 24L * 1024L * 1024L
    const val MIN_IMAGE_CACHE_BYTES: Long = 4L * 1024L * 1024L

    fun imageCacheBytes(memoryClassMb: Int): Long {
        val classBytes = memoryClassMb.coerceAtLeast(16).toLong() * 1024L * 1024L
        return (classBytes / 8L).coerceIn(MIN_IMAGE_CACHE_BYTES, MAX_IMAGE_CACHE_BYTES)
    }

    /** True for memory-pressure trim levels that should defer background prefetch. */
    fun isPressureTrimLevel(level: Int): Boolean = when (level) {
        TRIM_RUNNING_LOW, TRIM_RUNNING_CRITICAL, TRIM_MODERATE, TRIM_COMPLETE -> true
        else -> false
    }

    fun shouldDeferPrefetch(
        foreground: Boolean,
        lowMemory: Boolean,
        pressureAgeMs: Long?,
    ): Boolean {
        if (!foreground) return true
        if (lowMemory) return true
        return pressureAgeMs != null && pressureAgeMs in 0..PRESSURE_WINDOW_MS
    }

    fun shouldTrimImageCache(level: Int): Boolean = level >= TRIM_RUNNING_MODERATE
    fun shouldClearImageCache(level: Int): Boolean = level >= TRIM_RUNNING_LOW
    fun shouldClearNetworkCaches(level: Int): Boolean = level >= TRIM_RUNNING_LOW
    fun shouldDropPlannerCaches(level: Int): Boolean =
        level == TRIM_RUNNING_LOW || level == TRIM_RUNNING_CRITICAL ||
            level >= TRIM_UI_HIDDEN
    fun shouldReleaseBackgroundPlayback(level: Int): Boolean =
        level == TRIM_RUNNING_LOW || level == TRIM_RUNNING_CRITICAL ||
            level == TRIM_UI_HIDDEN || level == TRIM_COMPLETE
}

/** Side effects invoked by [MemoryPressureCoordinator]; faked in unit tests. */
interface MemoryPressureActions {
    fun releaseBackgroundPlayback()
    fun trimImageCache(clear: Boolean)
    fun clearNetworkCaches()
    fun dropPlannerCaches()
}

/**
 * Tracks process-wide trim/low-memory pressure so background prefetch can
 * defer cleanly without losing any persisted state or bumping menuRevision.
 */
class MemoryPressureCoordinator(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Volatile
    private var lastPressureAtMs: Long = 0L

    @Volatile
    private var lastLevel: Int = 0

    @Volatile
    private var lowMemory: Boolean = false

    fun lastTrimLevel(): Int = lastLevel

    fun pressureAgeMs(nowMs: Long = clock()): Long? {
        val at = lastPressureAtMs
        if (at <= 0L) return null
        return (nowMs - at).coerceAtLeast(0L)
    }

    fun shouldDeferPrefetch(foreground: Boolean, nowMs: Long = clock()): Boolean {
        val age = pressureAgeMs(nowMs)
        val activeLowMemory = lowMemory &&
            age != null && age <= MemoryPressurePolicy.PRESSURE_WINDOW_MS
        return MemoryPressurePolicy.shouldDeferPrefetch(
            foreground = foreground,
            lowMemory = activeLowMemory,
            pressureAgeMs = age,
        )
    }

    fun onTrimMemory(level: Int, actions: MemoryPressureActions) {
        val now = clock()
        lastLevel = level
        if (MemoryPressurePolicy.isPressureTrimLevel(level)) lastPressureAtMs = now
        if (MemoryPressurePolicy.shouldReleaseBackgroundPlayback(level)) {
            actions.releaseBackgroundPlayback()
        }
        if (MemoryPressurePolicy.shouldTrimImageCache(level)) {
            actions.trimImageCache(clear = MemoryPressurePolicy.shouldClearImageCache(level))
        }
        if (MemoryPressurePolicy.shouldClearNetworkCaches(level)) {
            actions.clearNetworkCaches()
        }
        if (MemoryPressurePolicy.shouldDropPlannerCaches(level)) {
            actions.dropPlannerCaches()
        }
    }

    fun onLowMemory(actions: MemoryPressureActions) {
        lastPressureAtMs = clock()
        lowMemory = true
        actions.releaseBackgroundPlayback()
        actions.trimImageCache(clear = true)
        actions.clearNetworkCaches()
        actions.dropPlannerCaches()
    }

    /** Test hook: clears sticky flags. */
    internal fun reset() {
        lastPressureAtMs = 0L
        lastLevel = 0
        lowMemory = false
    }
}

/** Process-wide pressure coordinator shared by Application and DiscoveryWorker. */
object AppMemoryPressure {
    val coordinator = MemoryPressureCoordinator()

    private val playbackHooks = CopyOnWriteArrayList<() -> Unit>()

    fun addBackgroundPlaybackHook(hook: () -> Unit) = playbackHooks.add(hook)
    fun removeBackgroundPlaybackHook(hook: () -> Unit) = playbackHooks.remove(hook)

    /** Called on trim/low-memory; hooks decide whether a player is non-visible. */
    fun releaseBackgroundPlayback() {
        for (hook in playbackHooks) {
            try {
                hook()
            } catch (_: Exception) {
                // A stale/failed hook must never break trim-memory handling.
            }
        }
    }
}
