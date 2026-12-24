package com.depusic.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class SavedPlaylist(
    val id: String,
    val name: String,
    val trackIds: List<Long>
)

class PlaylistStore(context: Context) {
    private val preferences = context.getSharedPreferences("depusic_playlists", Context.MODE_PRIVATE)

    fun load(): List<SavedPlaylist> {
        val raw = preferences.getString("playlists", "[]") ?: "[]"
        return try {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val ids = item.optJSONArray("trackIds") ?: JSONArray()
                    val trackIds = buildList {
                        for (trackIndex in 0 until ids.length()) {
                            val rawId = ids.opt(trackIndex)
                            if (rawId is Number) add(rawId.toLong())
                        }
                    }
                    val id = item.optString("id")
                    val name = item.optString("name").trim()
                    if (id.isNotBlank() && name.isNotBlank()) {
                        add(SavedPlaylist(id, name, trackIds.distinct()))
                    }
                }
            }
        } catch (_: Exception) {
            // Preserve the original payload for possible recovery.
            preferences.edit()
                .putString("playlists_corrupt_backup", raw)
                .apply()
            emptyList()
        }
    }

    fun save(playlists: List<SavedPlaylist>) {
        val array = JSONArray()
        playlists.forEach { playlist ->
            val item = JSONObject()
            item.put("id", playlist.id)
            item.put("name", playlist.name)
            val ids = JSONArray()
            playlist.trackIds.distinct().forEach(ids::put)
            item.put("trackIds", ids)
            array.put(item)
        }
        preferences.edit().putString("playlists", array.toString()).apply()
    }
}
