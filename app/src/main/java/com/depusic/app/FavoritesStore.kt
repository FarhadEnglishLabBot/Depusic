package com.depusic.app

import android.content.Context
import org.json.JSONArray

class FavoritesStore(context: Context) {
    private val preferences = context.getSharedPreferences("depusic_favorites", Context.MODE_PRIVATE)

    fun load(): List<Long> {
        val raw = preferences.getString("favorite_track_ids", "[]") ?: "[]"
        return try {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val id = array.optLong(index, -1L)
                    if (id >= 0L) add(id)
                }
            }.distinct()
        } catch (_: Exception) {
            preferences.edit()
                .putString("favorite_track_ids_corrupt_backup", raw)
                .apply()
            emptyList()
        }
    }

    fun save(trackIds: List<Long>) {
        val array = JSONArray()
        trackIds.distinct().filter { it >= 0L }.forEach(array::put)
        preferences.edit()
            .putString("favorite_track_ids", array.toString())
            .apply()
    }
}
