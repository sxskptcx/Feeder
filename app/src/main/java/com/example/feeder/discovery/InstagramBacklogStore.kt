package com.example.feeder.discovery

import android.content.Context
import android.content.SharedPreferences
import com.example.feeder.storage.FeedItem
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Tiny SharedPreferences-backed rolling Instagram backlog (derived discovery
 * state, never a StorageIntegrity document). Cleared by Reset data/factory.
 */
class InstagramBacklogStore(context: Context) {
    private val prefs: SharedPreferences = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun load(): List<FeedItem> {
        val raw = prefs.getString(KEY_ITEMS, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<FeedItem>>(raw) }
            .getOrDefault(emptyList())
            .filter { it.source == "INSTAGRAM" && InstagramBacklogPolicy.canonical(it.pageUrl) != null }
    }

    fun append(candidates: List<FeedItem>) {
        val fresh = candidates.filter {
            it.source == "INSTAGRAM" && InstagramBacklogPolicy.canonical(it.pageUrl) != null
        }
        if (fresh.isEmpty()) return
        val existing = load()
        val urls = InstagramBacklogPolicy.merge(
            existing = existing.map { it.pageUrl },
            incoming = fresh.map { it.pageUrl },
        )
        val byUrl = LinkedHashMap<String, FeedItem>()
        for (item in fresh) {
            val canonical = InstagramBacklogPolicy.canonical(item.pageUrl) ?: continue
            byUrl.putIfAbsent(canonical, item.copy(pageUrl = canonical))
        }
        for (item in existing) {
            val canonical = InstagramBacklogPolicy.canonical(item.pageUrl) ?: continue
            byUrl.putIfAbsent(canonical, item.copy(pageUrl = canonical))
        }
        val ordered = urls.mapNotNull { byUrl[it] }
        prefs.edit().putString(KEY_ITEMS, json.encodeToString(ordered)).apply()
    }

    fun clear() {
        prefs.edit().remove(KEY_ITEMS).apply()
    }

    companion object {
        const val PREFS_NAME = "instagram_backlog"
        private const val KEY_ITEMS = "items"
    }
}
