package com.example.feeder

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import com.example.feeder.discovery.PrefetchScheduler
import com.example.feeder.feed.VideoFeedScreen
import com.example.feeder.storage.FeedStorage
import com.example.feeder.ui.theme.FeederTheme

class MainActivity : ComponentActivity() {
    @OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            FeederTheme {
                val windowSizeClass = calculateWindowSizeClass(this)
                VideoFeedScreen(windowSizeClass = windowSizeClass)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        PrefetchScheduler.markForeground(true)
    }

    /**
     * Phase 2.7.1: flush buffered candidate flags and queued durable mirrors
     * when the app leaves the foreground, so nothing waits for the next start.
     * Phase 7.6: background prefetch is foreground-only.
     */
    override fun onStop() {
        super.onStop()
        PrefetchScheduler.markForeground(false)
        FeedStorage.flushOnStopIfInitialized()
    }
}
