package com.example.feeder.menu

import android.content.Context

/**
 * Android adapter over the existing `ai_cook_state` SharedPreferences. All
 * state changes are committed in a single editor batch; legacy keys/types are
 * kept so older cursors keep working.
 */
class SharedPreferencesCookKeyValueStore(context: Context) : CookKeyValueStore {
    private val prefs = context.applicationContext.getSharedPreferences(
        CookStateStore.PREFS,
        Context.MODE_PRIVATE,
    )

    override fun readString(key: String): String? = try {
        prefs.getString(key, null)
    } catch (_: ClassCastException) {
        null
    }

    override fun readLong(key: String, default: Long): Long = try {
        prefs.getLong(key, default)
    } catch (_: ClassCastException) {
        default
    }

    override fun commit(
        strings: Map<String, String?>,
        longs: Map<String, Long>,
    ) {
        val editor = prefs.edit()
        for ((key, value) in strings) {
            if (value == null) editor.remove(key) else editor.putString(key, value)
        }
        for ((key, value) in longs) {
            editor.putLong(key, value)
        }
        editor.commit()
    }
}
