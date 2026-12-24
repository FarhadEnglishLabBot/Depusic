package com.depusic.app

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

data class ArtistProfile(
    val title: String,
    val summary: String,
    val imageUrl: String?,
    val pageUrl: String?
)

object ArtistProfileRepository {
    suspend fun fetch(artist: String): ArtistProfile? {
        val clean = artist.trim()
        if (clean.isBlank() || clean.equals("Unknown artist", true)) return null
        return try {
            val query = URLEncoder.encode("$clean musician", StandardCharsets.UTF_8.name())
            val search = requestJson("https://en.wikipedia.org/w/rest.php/v1/search/page?q=$query&limit=5")
            val pages = search.optJSONArray("pages") ?: return null
            if (pages.length() == 0) return null

            val page = (0 until pages.length())
                .mapNotNull { pages.optJSONObject(it) }
                .firstOrNull { it.optString("title").equals(clean, true) }
                ?: pages.optJSONObject(0)
                ?: return null

            val title = page.optString("title").takeIf { it.isNotBlank() } ?: clean
            val encodedTitle = URLEncoder.encode(title, StandardCharsets.UTF_8.name()).replace("+", "%20")
            val summary = requestJson("https://en.wikipedia.org/api/rest_v1/page/summary/$encodedTitle")
            val extract = summary.optString("extract").trim()
            if (extract.isBlank()) return null

            val thumbnail = summary.optJSONObject("thumbnail")?.optString("source")
                ?.takeIf { it.startsWith("https://upload.wikimedia.org/") }
            val pageUrl = summary.optJSONObject("content_urls")
                ?.optJSONObject("desktop")?.optString("page")
                ?.takeIf { it.startsWith("https://en.wikipedia.org/") }

            ArtistProfile(title, extract.take(1100), thumbnail, pageUrl)
        } catch (_: Exception) {
            null
        }
    }

    private fun requestJson(address: String): JSONObject {
        val connection = (URL(address).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 6000
            readTimeout = 8000
            setRequestProperty("Api-User-Agent", "Depusic/1.0 (Android music player)")
            setRequestProperty("Accept", "application/json")
        }
        try {
            if (connection.responseCode !in 200..299) error("Wikipedia request failed")
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            require(body.length <= 1_000_000) { "Response too large" }
            return JSONObject(body)
        } finally {
            connection.disconnect()
        }
    }
}
