package com.depusic.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.net.URL
import java.nio.charset.StandardCharsets

internal data class LyricsRecord(
    val trackName: String,
    val artistName: String,
    val albumName: String,
    val plainLyrics: String?,
    val syncedLyrics: String?,
    val instrumental: Boolean
)

internal sealed interface LyricsLookupResult {
    data class Found(val record: LyricsRecord) : LyricsLookupResult
    data object NotFound : LyricsLookupResult
    data object Instrumental : LyricsLookupResult
    data class Failed(
        val message: String,
        val retryAfterSeconds: Long? = null
    ) : LyricsLookupResult
}

internal object LyricsRepository {
    private const val BASE_URL = "https://lrclib.net/api/get"
    private const val MAX_RESPONSE_BYTES = 1024 * 1024

    suspend fun findLyrics(
        trackName: String,
        artistName: String,
        albumName: String,
        durationMs: Long
    ): LyricsLookupResult = withContext(Dispatchers.IO) {
        val cleanTrack = trackName.trim()
        val cleanArtist = artistName.trim()
        if (cleanTrack.isBlank() || cleanArtist.isBlank()) {
            return@withContext LyricsLookupResult.Failed(
                "Track title and artist are required to search for lyrics."
            )
        }

        val query = buildList {
            add("track_name=" + encode(cleanTrack))
            add("artist_name=" + encode(cleanArtist))
            if (albumName.isNotBlank()) add("album_name=" + encode(albumName.trim()))
            val durationSeconds = durationMs / 1000L
            if (durationSeconds in 1L..3600L) add("duration=$durationSeconds")
        }.joinToString("&")

        var connection: HttpURLConnection? = null
        try {
            connection = (URL("$BASE_URL?$query").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 12_000
                setRequestProperty("Accept", "application/json")
                setRequestProperty(
                    "User-Agent",
                    "Depusic/1.0.0 (https://github.com/FarhadEnglishLabBot/Depusic)"
                )
            }

            val responseCode = connection.responseCode
            if (responseCode == HttpURLConnection.HTTP_NOT_FOUND) {
                return@withContext LyricsLookupResult.NotFound
            }
            if (responseCode == 429) {
                val retryAfter = connection.getHeaderField("Retry-After")
                    ?.toLongOrNull()?.coerceIn(1L, 300L)
                return@withContext LyricsLookupResult.Failed(
                    "Lyrics service is receiving too many requests. Please try again later.",
                    retryAfter
                )
            }
            if (responseCode !in 200..299) {
                return@withContext LyricsLookupResult.Failed(
                    "Lyrics service returned an error (HTTP $responseCode)."
                )
            }

            val contentType = connection.contentType.orEmpty()
            if (!contentType.contains("json", ignoreCase = true)) {
                return@withContext LyricsLookupResult.Failed(
                    "Lyrics service returned an unexpected response."
                )
            }

            val body = connection.inputStream.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_RESPONSE_BYTES) {
                        return@withContext LyricsLookupResult.Failed(
                            "Lyrics response was larger than expected."
                        )
                    }
                    output.write(buffer, 0, count)
                }
                output.toString(StandardCharsets.UTF_8.name())
            }

            val json = JSONObject(body)
            val instrumental = json.optBoolean("instrumental", false)
            val plain = json.optString("plainLyrics").takeUnless {
                it.isBlank() || it == "null"
            }
            val synced = json.optString("syncedLyrics").takeUnless {
                it.isBlank() || it == "null"
            }

            if (instrumental && plain == null && synced == null) {
                return@withContext LyricsLookupResult.Instrumental
            }
            if (plain == null && synced == null) {
                return@withContext LyricsLookupResult.NotFound
            }

            LyricsLookupResult.Found(
                LyricsRecord(
                    trackName = json.optString("trackName", cleanTrack),
                    artistName = json.optString("artistName", cleanArtist),
                    albumName = json.optString("albumName", albumName),
                    plainLyrics = plain,
                    syncedLyrics = synced,
                    instrumental = instrumental
                )
            )
        } catch (_: java.net.SocketTimeoutException) {
            LyricsLookupResult.Failed("Lyrics search timed out. Check your connection and try again.")
        } catch (_: java.io.IOException) {
            LyricsLookupResult.Failed("Could not connect to the lyrics service.")
        } catch (_: Exception) {
            LyricsLookupResult.Failed("Could not read the lyrics response.")
        } finally {
            connection?.disconnect()
        }
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())
}
