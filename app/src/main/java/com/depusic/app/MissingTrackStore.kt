package com.depusic.app

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

data class MissingTrack(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val folder: String,
    val duration: Long,
    val uri: Uri
)

object MissingTrackStore {
    private const val PREFS = "depusic_missing_tracks"
    private const val SNAPSHOT = "last_snapshot"
    private const val SOURCE_SIGNATURE = "source_signature"
    private const val MISSING = "missing_items"
    private const val RESTORED = "restored_items"

    internal fun update(context: Context, current: List<LocalTrack>, sourceSignature: String): List<MissingTrack> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val oldSignature = prefs.getString(SOURCE_SIGNATURE, null)
        val oldSnapshot = readSnapshot(prefs.getString(SNAPSHOT, "[]").orEmpty())
        val missing = readMissing(prefs.getString(MISSING, "[]").orEmpty())
            .associateBy { it.uri.toString() }.toMutableMap()
        val currentByUri = current.associateBy { it.uri.toString() }

        if (oldSignature == sourceSignature) {
            oldSnapshot.forEach { previous ->
                val key = previous.uri.toString()
                if (key !in currentByUri && key !in missing) {
                    missing[key] = previous
                }
            }
        }

        currentByUri.keys.forEach(missing::remove)
        prefs.edit()
            .putString(SOURCE_SIGNATURE, sourceSignature)
            .putString(SNAPSHOT, writeSnapshot(current))
            .putString(MISSING, writeMissing(missing.values.toList()))
            .apply()
        return missing.values.sortedBy { it.title.lowercase() }
    }

    fun load(context: Context): List<MissingTrack> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return readMissing(prefs.getString(MISSING, "[]").orEmpty())
            .sortedBy { it.title.lowercase() }
    }

    fun loadRestored(context: Context): List<MissingTrack> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return readMissing(prefs.getString(RESTORED, "[]").orEmpty())
    }

    fun restore(context: Context, oldUri: Uri, newUri: Uri): List<MissingTrack> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val missing = readMissing(prefs.getString(MISSING, "[]").orEmpty())
        val target = missing.firstOrNull { it.uri == oldUri } ?: return missing
        val restored = readMissing(prefs.getString(RESTORED, "[]").orEmpty())
            .filterNot { it.id == target.id || it.uri == newUri }
            .toMutableList()
        restored.add(target.copy(uri = newUri))
        val snapshot = readSnapshot(prefs.getString(SNAPSHOT, "[]").orEmpty())
            .filterNot { it.uri == oldUri || it.uri == newUri }
            .toMutableList()
        snapshot.add(target.copy(uri = newUri))
        val remaining = missing.filterNot { it.uri == oldUri }
        prefs.edit()
            .putString(RESTORED, writeMissing(restored))
            .putString(SNAPSHOT, writeMissing(snapshot))
            .putString(MISSING, writeMissing(remaining))
            .apply()
        return remaining
    }

    fun remove(context: Context, uri: Uri): List<MissingTrack> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val remaining = readMissing(prefs.getString(MISSING, "[]").orEmpty())
            .filterNot { it.uri == uri }
        prefs.edit().putString(MISSING, writeMissing(remaining)).apply()
        return remaining
    }

    private fun LocalTrack.toMissing() = MissingTrack(id, title, artist, album, folder, duration, uri)

    private fun readSnapshot(raw: String): List<MissingTrack> = readMissing(raw)

    private fun readMissing(raw: String): List<MissingTrack> = try {
        val array = JSONArray(raw)
        buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val uri = item.optString("uri")
                if (uri.isBlank()) continue
                add(
                    MissingTrack(
                        item.optLong("id", 0L),
                        item.optString("title", "Unknown title"),
                        item.optString("artist", "Unknown artist"),
                        item.optString("album", "Unknown album"),
                        item.optString("folder", "Unknown folder"),
                        item.optLong("duration", 0L),
                        Uri.parse(uri)
                    )
                )
            }
        }
    } catch (_: Exception) { emptyList() }

    private fun writeSnapshot(tracks: List<LocalTrack>): String =
        writeItems(tracks.map { it.toMissing() })

    private fun writeMissing(tracks: List<MissingTrack>): String = writeItems(tracks)

    private fun writeItems(tracks: List<MissingTrack>): String {
        val array = JSONArray()
        tracks.forEach { track ->
            array.put(JSONObject().apply {
                put("id", track.id)
                put("title", track.title)
                put("artist", track.artist)
                put("album", track.album)
                put("folder", track.folder)
                put("duration", track.duration)
                put("uri", track.uri.toString())
            })
        }
        return array.toString()
    }
}
