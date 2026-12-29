package com.example.feeder.discovery

import android.content.Context

/** Persists Reddit scoped-query rotation (metadata only, no user secrets). */
class RedditScopedRotationStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): RedditSlotPlanner.RotationState {
        val indices = LinkedHashMap<String, Int>()
        val modes = LinkedHashMap<String, Boolean>()
        prefs.getString(KEY_INDEX, "").orEmpty().lineSequence().forEach { line ->
            val sep = line.lastIndexOf(':')
            if (sep <= 0) return@forEach
            val sub = line.substring(0, sep).trim()
            val idx = line.substring(sep + 1).trim().toIntOrNull() ?: return@forEach
            if (sub.isNotEmpty()) indices[sub] = idx.coerceAtLeast(0)
        }
        prefs.getString(KEY_MODE, "").orEmpty().lineSequence().forEach { line ->
            val sep = line.lastIndexOf(':')
            if (sep <= 0) return@forEach
            val sub = line.substring(0, sep).trim()
            val mode = when (line.substring(sep + 1).trim()) {
                "1", "true" -> true
                "0", "false" -> false
                else -> return@forEach
            }
            if (sub.isNotEmpty()) modes[sub] = mode
        }
        return RedditSlotPlanner.RotationState(
            lastSearchIndexBySub = indices,
            lastModeSearchBySub = modes,
        )
    }

    fun save(state: RedditSlotPlanner.RotationState) {
        val indices = state.lastSearchIndexBySub.entries
            .joinToString("\n") { "${it.key}:${it.value}" }
        val modes = state.lastModeSearchBySub.entries
            .joinToString("\n") { "${it.key}:${if (it.value) 1 else 0}" }
        prefs.edit()
            .putString(KEY_INDEX, indices)
            .putString(KEY_MODE, modes)
            .apply()
    }

    companion object {
        private const val PREFS = "reddit_scoped_rotation"
        private const val KEY_INDEX = "last_search_index"
        private const val KEY_MODE = "last_mode"
    }
}
