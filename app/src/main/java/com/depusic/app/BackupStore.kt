package com.depusic.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class BackupSummary(
    val favoriteCount: Int,
    val playlistCount: Int,
    val hiddenTrackCount: Int,
    val missingTrackCount: Int
)

object BackupStore {
    private const val FORMAT = "depusic-backup"
    private const val VERSION = 1

    fun create(context: Context): String {
        val favorites = context.getSharedPreferences("depusic_favorites", Context.MODE_PRIVATE)
        val playlists = context.getSharedPreferences("depusic_playlists", Context.MODE_PRIVATE)
        val hidden = context.getSharedPreferences("DepusicHiddenTracks", Context.MODE_PRIVATE)
        val missing = context.getSharedPreferences("depusic_missing_tracks", Context.MODE_PRIVATE)

        val data = JSONObject().apply {
            put("favorites", favorites.getString("favorite_track_ids", "[]") ?: "[]")
            put("playlists", playlists.getString("playlists", "[]") ?: "[]")
            put("hiddenUris", JSONArray().apply {
                hidden.getStringSet("uris", emptySet()).orEmpty().sorted().forEach(::put)
            })
            put("missingSnapshot", missing.getString("last_snapshot", "[]") ?: "[]")
            put("missingSourceSignature", missing.getString("source_signature", "") ?: "")
            put("missingItems", missing.getString("missing_items", "[]") ?: "[]")
            put("restoredItems", missing.getString("restored_items", "[]") ?: "[]")
        }

        return JSONObject().apply {
            put("format", FORMAT)
            put("version", VERSION)
            put("createdAt", System.currentTimeMillis())
            put("data", data)
        }.toString(2)
    }

    fun restore(context: Context, raw: String): BackupSummary {
        require(raw.length <= 5_000_000) { "Backup file is too large." }
        val root = JSONObject(raw)
        require(root.optString("format") == FORMAT) { "This is not a Depusic backup." }
        require(root.optInt("version", -1) == VERSION) { "Unsupported backup version." }
        val data = root.optJSONObject("data") ?: error("Backup data is missing.")

        val favoritesRaw = data.getString("favorites")
        val playlistsRaw = data.getString("playlists")
        val hiddenArray = data.getJSONArray("hiddenUris")
        val snapshotRaw = data.getString("missingSnapshot")
        val missingRaw = data.getString("missingItems")
        val restoredRaw = data.getString("restoredItems")

        val favoriteArray = JSONArray(favoritesRaw)
        val playlistArray = JSONArray(playlistsRaw)
        val snapshotArray = JSONArray(snapshotRaw)
        val missingArray = JSONArray(missingRaw)
        val restoredArray = JSONArray(restoredRaw)

        for (index in 0 until favoriteArray.length()) {
            require(favoriteArray.opt(index) is Number) { "Backup contains an invalid favorite entry." }
        }
        for (index in 0 until playlistArray.length()) {
            val item = playlistArray.optJSONObject(index)
                ?: error("Backup contains an invalid playlist.")
            require(item.optString("id").isNotBlank() && item.optString("name").isNotBlank()) {
                "Backup contains a playlist without a valid name or ID."
            }
            val ids = item.optJSONArray("trackIds")
                ?: error("Backup contains an invalid playlist track list.")
            for (trackIndex in 0 until ids.length()) {
                require(ids.opt(trackIndex) is Number) { "Backup contains an invalid playlist track ID." }
            }
        }
        fun validateTrackRecords(array: JSONArray) {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index)
                    ?: error("Backup contains an invalid missing-file record.")
                require(item.optString("uri").isNotBlank()) {
                    "Backup contains a missing-file record without a URI."
                }
            }
        }
        validateTrackRecords(snapshotArray)
        validateTrackRecords(missingArray)
        validateTrackRecords(restoredArray)

        val hiddenUris = buildSet {
            for (index in 0 until hiddenArray.length()) {
                val value = hiddenArray.optString(index)
                require(value.startsWith("content://")) { "Backup contains an invalid hidden-track URI." }
                add(value)
            }
        }

        val favoriteCount = favoriteArray.length()
        val playlistCount = playlistArray.length()
        val hiddenCount = hiddenUris.size
        val missingCount = missingArray.length()

        val favoritesPrefs = context.getSharedPreferences("depusic_favorites", Context.MODE_PRIVATE)
        val playlistsPrefs = context.getSharedPreferences("depusic_playlists", Context.MODE_PRIVATE)
        val hiddenPrefs = context.getSharedPreferences("DepusicHiddenTracks", Context.MODE_PRIVATE)
        val missingPrefs = context.getSharedPreferences("depusic_missing_tracks", Context.MODE_PRIVATE)

        check(favoritesPrefs.edit().putString("favorite_track_ids", favoriteArray.toString()).commit())
        check(playlistsPrefs.edit().putString("playlists", playlistArray.toString()).commit())
        check(hiddenPrefs.edit().putStringSet("uris", hiddenUris).commit())
        check(missingPrefs.edit()
            .putString("last_snapshot", snapshotRaw)
            .putString("source_signature", data.optString("missingSourceSignature", ""))
            .putString("missing_items", missingArray.toString())
            .putString("restored_items", restoredArray.toString())
            .commit())

        return BackupSummary(favoriteCount, playlistCount, hiddenCount, missingCount)
    }
}
