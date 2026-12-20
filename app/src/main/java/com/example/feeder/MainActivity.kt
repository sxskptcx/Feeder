package com.example.feeder

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import com.example.feeder.ai.CookService
import com.example.feeder.ai.TextGenerationService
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

    /**
     * Phase 2.7.1: flush buffered candidate flags and queued durable mirrors
     * when the app leaves the foreground, so nothing waits for the next start.
     */
    override fun onStop() {
        super.onStop()
        FeedStorage.flushOnStopIfInitialized()
        // Phase 3.1c: stop a running cook before the model is unloaded. The cook
        // checkpoint or finished proposal is persisted, so reopening resumes it.
        CookService.cancelIfInitialized()
        // Phase 3.1a: the text model and its KV cache are hundreds of MB; do
        // not keep them resident in the background.
        TextGenerationService.unloadOnStopIfInitialized()
    }
}
