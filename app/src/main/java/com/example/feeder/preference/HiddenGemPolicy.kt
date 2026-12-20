package com.example.feeder.preference

/**
 * Hidden-gem threshold used by [CurationPolicy]'s low-view popularity fade.
 */
object HiddenGemPolicy {

    /** A video counts as a hidden gem when its view count is at or below this. */
    const val HIDDEN_GEM_MAX_VIEWS = 1000L
}
