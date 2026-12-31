package com.example.feeder.menu

import com.example.feeder.storage.StoredCategory
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import com.example.feeder.util.StableHash

/**
 * Pure, persisted category management for the Menu screen.
 *
 * Structural guarantee: categories exist 100% for UI organization. Nothing in
 * this file is read by query generation, routing, subreddit discovery, the
 * scorer or the worker. `MenuCategoryPolicy` only mutates category metadata
 * (`StoredCategory` list + `StoredMenuItem.category`), keeping item order,
 * ids, topics, scopes, weights and discovery inputs untouched.
 */
object MenuCategoryPolicy {

    const val UNCATEGORIZED_NAME = "Uncategorized"
    const val MAX_CATEGORY_NAME = 40
    private val WHITESPACE = Regex("\\s+")

    data class CategoryGroupView(
        val id: String,
        val name: String,
        val collapsed: Boolean,
        val isUncategorized: Boolean,
        val items: List<StoredMenuItem>,
    ) {
        val activeCount: Int get() = items.count { it.weight > 0.0 }
    }

    fun normalizeName(raw: String): String =
        raw.trim().replace(WHITESPACE, " ").take(MAX_CATEGORY_NAME)

    fun idFor(name: String): String {
        val norm = normalizeName(name).lowercase()
        return "cat_" + StableHash.short(norm, 10)
    }

    /**
     * Ensures every non-blank item category has a persisted category entry and
     * every persisted category has a valid unique id/name. Idempotent; used on
     * load and after every mutation.
     */
    fun sanitize(profile: StoredUserProfile): StoredUserProfile {
        val out = ArrayList<StoredCategory>()
        val seenNames = HashSet<String>()
        val seenIds = HashSet<String>()
        fun add(rawName: String, rawId: String?, collapsed: Boolean): StoredCategory? {
            val name = normalizeName(rawName)
            if (name.isEmpty()) return null
            val key = name.lowercase()
            if (!seenNames.add(key)) return null
            var id = rawId?.trim().orEmpty()
            if (id.isEmpty() || !seenIds.add(id)) {
                id = idFor(name)
                var n = 0
                while (!seenIds.add(id)) {
                    n++
                    id = idFor(name) + "_$n"
                }
            }
            val cat = StoredCategory(id = id, name = name, collapsed = collapsed)
            out += cat
            return cat
        }
        for (cat in profile.categories) {
            add(cat.name, cat.id, cat.collapsed)
        }
        for (item in profile.menuItems) {
            val name = normalizeName(item.category)
            if (name.isNotEmpty()) add(name, null, false)
        }
        if (out == profile.categories) return profile
        return profile.copy(categories = out)
    }

    /** Canonical category name for an item, validated against existing categories. */
    fun canonicalCategory(profile: StoredUserProfile, raw: String): String {
        val name = normalizeName(raw)
        if (name.isEmpty()) return ""
        val synced = sanitize(profile)
        return synced.categories.firstOrNull { it.name.equals(name, ignoreCase = true) }?.name ?: name
    }

    fun createCategory(profile: StoredUserProfile, rawName: String): StoredUserProfile? {
        val name = normalizeName(rawName)
        if (name.isEmpty()) return null
        val synced = sanitize(profile)
        if (synced.categories.any { it.name.equals(name, ignoreCase = true) }) return null
        var id = idFor(name)
        var n = 0
        while (synced.categories.any { it.id == id }) {
            n++
            id = idFor(name) + "_$n"
        }
        return synced.copy(
            categories = synced.categories + StoredCategory(id = id, name = name, collapsed = false),
            lastUpdated = System.currentTimeMillis(),
        )
    }

    /** Renames a category and updates every item's UI label. No item order/scope changes. */
    fun renameCategory(profile: StoredUserProfile, categoryId: String, rawNewName: String): StoredUserProfile? {
        val newName = normalizeName(rawNewName)
        if (newName.isEmpty()) return null
        val synced = sanitize(profile)
        val target = synced.categories.firstOrNull { it.id == categoryId } ?: return null
        if (synced.categories.any { it.id != categoryId && it.name.equals(newName, ignoreCase = true) }) {
            return null
        }
        val oldName = target.name
        return synced.copy(
            categories = synced.categories.map {
                if (it.id == categoryId) it.copy(name = newName) else it
            },
            menuItems = synced.menuItems.map {
                if (it.category.equals(oldName, ignoreCase = true)) {
                    it.copy(category = newName, categorySource = MenuPolicy.CATEGORY_SOURCE_USER)
                } else {
                    it
                }
            },
            lastUpdated = System.currentTimeMillis(),
        )
    }

    /** Deletes a category definition; its items survive and become Uncategorized. */
    fun deleteCategory(profile: StoredUserProfile, categoryId: String): StoredUserProfile {
        val synced = sanitize(profile)
        val target = synced.categories.firstOrNull { it.id == categoryId } ?: return synced
        return synced.copy(
            categories = synced.categories.filterNot { it.id == categoryId },
            menuItems = synced.menuItems.map {
                if (it.category.equals(target.name, ignoreCase = true)) {
                    it.copy(category = "", categorySource = "")
                } else {
                    it
                }
            },
            lastUpdated = System.currentTimeMillis(),
        )
    }

    /** Moves one item to a category id (blank = Uncategorized). Item order is preserved. */
    fun moveItem(profile: StoredUserProfile, itemId: String, categoryId: String?): StoredUserProfile {
        val synced = sanitize(profile)
        val target = synced.categories.firstOrNull { it.id == categoryId }
        val newName = target?.name.orEmpty()
        var changed = false
        val items = synced.menuItems.map { item ->
            if (item.id != itemId) return@map item
            if (item.category == newName && item.categorySource ==
                (if (newName.isEmpty()) "" else MenuPolicy.CATEGORY_SOURCE_USER)
            ) return@map item
            changed = true
            item.copy(
                category = newName,
                categorySource = if (newName.isEmpty()) "" else MenuPolicy.CATEGORY_SOURCE_USER,
            )
        }
        if (!changed) return synced
        return synced.copy(menuItems = items, lastUpdated = System.currentTimeMillis())
    }

    /** Persists collapse/expand state for a category. */
    fun setCollapsed(profile: StoredUserProfile, categoryId: String, collapsed: Boolean): StoredUserProfile {
        val synced = sanitize(profile)
        if (synced.categories.none { it.id == categoryId }) return synced
        val updated = synced.categories.map {
            if (it.id == categoryId) it.copy(collapsed = collapsed) else it
        }
        if (updated == synced.categories) return synced
        return synced.copy(categories = updated)
    }

    /**
     * UI view of categories + uncategorized items. Category order = persisted
     * list order; Uncategorized appears last only when it has items.
     */
    fun grouped(profile: StoredUserProfile): List<CategoryGroupView> {
        val synced = sanitize(profile)
        val byCategory = LinkedHashMap<String, MutableList<StoredMenuItem>>()
        for (cat in synced.categories) byCategory[cat.name.lowercase()] = ArrayList()
        val uncategorized = ArrayList<StoredMenuItem>()
        for (item in synced.menuItems) {
            val name = normalizeName(item.category)
            if (name.isEmpty()) {
                uncategorized += item
            } else {
                byCategory.getOrPut(name.lowercase()) { ArrayList() } += item
            }
        }
        val out = ArrayList<CategoryGroupView>()
        for (cat in synced.categories) {
            out += CategoryGroupView(
                id = cat.id,
                name = cat.name,
                collapsed = cat.collapsed,
                isUncategorized = false,
                items = byCategory[cat.name.lowercase()].orEmpty(),
            )
        }
        if (uncategorized.isNotEmpty()) {
            out += CategoryGroupView(
                id = UNCATEGORIZED_ID,
                name = UNCATEGORIZED_NAME,
                collapsed = UNCATEGORIZED_COLLAPSED,
                isUncategorized = true,
                items = uncategorized,
            )
        }
        return out
    }

    /** True if an item belongs to the synthetic uncategorized bucket. */
    const val UNCATEGORIZED_ID: String = "\u0000uncategorized"
    const val UNCATEGORIZED_COLLAPSED: Boolean = false
}
