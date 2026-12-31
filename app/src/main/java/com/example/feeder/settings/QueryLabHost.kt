package com.example.feeder.settings

import androidx.compose.runtime.Composable
import com.example.feeder.FeederApplication
import com.example.feeder.repository.FeedRepository

/**
 * Debug-only Query Lab bridge. The real implementation lives in the debug
 * source set (`com.example.feeder.debug.DebugQueryLabHost`) so release builds
 * never include the legacy planner/graph query-lab classes.
 */
interface QueryLabHost {
    @Composable
    fun QueryLabCard(repository: FeedRepository, app: FeederApplication?)
}

object QueryLabRegistry {
    @Volatile
    private var host: QueryLabHost? = null
    @Volatile
    private var loaded: Boolean = false

    fun hostOrNull(): QueryLabHost? {
        if (loaded) return host
        synchronized(this) {
            if (!loaded) {
                loaded = true
                host = runCatching {
                    Class.forName("com.example.feeder.debug.DebugQueryLabHost")
                        .getDeclaredConstructor()
                        .newInstance() as QueryLabHost
                }.getOrNull()
            }
        }
        return host
    }
}
