package com.example.feeder

import android.app.Application
import com.example.feeder.feed.StreamResolver

/** Starts the app-scoped resolver before any feed URL can be resolved. */
class FeederApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        StreamResolver.initialize(this)
    }
}
