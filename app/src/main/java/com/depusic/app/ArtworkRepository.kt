package com.depusic.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class ArtworkResult(
    val releaseId: String,
    val title: String,
    val artist: String,
    val imageUrl: String
)

object ArtworkRepository {
    private const val USER_AGENT = "Depusic/1.0 (Android music player)"
    private const val CONNECT_TIMEOUT = 10000
    private const val READ_TIMEOUT = 15000
    private const val MAX_RESULTS = 6
    private const val MAX_IMAGE_BYTES = 8 * 1024 * 1024

    fun search(album: String, artist: String): List<ArtworkResult> {
        val cleanAlbum = album.trim()
        if (cleanAlbum.isEmpty()) return emptyList()

        val query = if (artist.isBlank() || artist.equals("Unknown artist", true)) {
            "release:\"$cleanAlbum\""
        } else {
            "release:\"$cleanAlbum\" AND artist:\"${artist.trim()}\""
        }
        val encoded = URLEncoder.encode(query, "UTF-8")
        val endpoint = URL(
            "https://musicbrainz.org/ws/2/release/?query=$encoded&fmt=json&limit=$MAX_RESULTS"
        )
        val connection = (endpoint.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT
            readTimeout = READ_TIMEOUT
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
        }

        return try {
            if (connection.responseCode !in 200..299) return emptyList()
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val releases = JSONObject(body).optJSONArray("releases") ?: return emptyList()
            buildList {
                for (index in 0 until minOf(releases.length(), MAX_RESULTS)) {
                    val release = releases.optJSONObject(index) ?: continue
                    val id = release.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val title = release.optString("title").ifBlank { cleanAlbum }
                    val credits = release.optJSONArray("artist-credit")
                    val artistName = if (credits != null && credits.length() > 0) {
                        credits.optJSONObject(0)?.optJSONObject("artist")?.optString("name")
                            .orEmpty().ifBlank { artist }
                    } else artist
                    add(
                        ArtworkResult(
                            releaseId = id,
                            title = title,
                            artist = artistName,
                            imageUrl = "https://coverartarchive.org/release/$id/front-250"
                        )
                    )
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    fun loadPreview(imageUrl: String): Bitmap? {
        if (!imageUrl.startsWith("https://coverartarchive.org/")) return null
        val connection = (URL(imageUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT
            readTimeout = READ_TIMEOUT
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "image/*")
        }
        return try {
            if (connection.responseCode !in 200..299 ||
                !connection.contentType.orEmpty().startsWith("image/")) return null
            val bytes = connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > 2 * 1024 * 1024) return null
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val options = BitmapFactory.Options().apply {
                inSampleSize = calculateSampleSize(bounds.outWidth, bounds.outHeight, 240, 240)
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    fun saveSelectedArtwork(context: Context, albumId: Long, imageUrl: String): Boolean {
        if (albumId <= 0L || !imageUrl.startsWith("https://coverartarchive.org/")) return false
        return try {
            val connection = (URL(imageUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT
                readTimeout = READ_TIMEOUT
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "image/*")
            }
            try {
                if (connection.responseCode !in 200..299) return false
                if (!connection.contentType.orEmpty().startsWith("image/")) return false
                val bytes = connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_IMAGE_BYTES) return false
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
                val sample = calculateSampleSize(bounds.outWidth, bounds.outHeight, 1200, 1200)
                val options = BitmapFactory.Options().apply { inSampleSize = sample }
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return false
                persistBitmap(context, albumId, bitmap)
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun saveLocalArtwork(context: Context, albumId: Long, source: android.net.Uri): Boolean {
        if (albumId <= 0L) return false
        return try {
            val resolver = context.contentResolver
            val bounds = resolver.openInputStream(source)?.use { stream ->
                BitmapFactory.Options().apply { inJustDecodeBounds = true }.also {
                    BitmapFactory.decodeStream(stream, null, it)
                }
            } ?: return false
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
            val sample = calculateSampleSize(bounds.outWidth, bounds.outHeight, 1200, 1200)
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val bitmap = resolver.openInputStream(source)?.use {
                BitmapFactory.decodeStream(it, null, options)
            } ?: return false
            persistBitmap(context, albumId, bitmap)
        } catch (_: Exception) {
            false
        }
    }

    fun loadSavedArtwork(context: Context, albumId: Long): Bitmap? {
        if (albumId <= 0L) return null
        val file = artworkFile(context, albumId)
        if (!file.isFile) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val options = BitmapFactory.Options().apply {
                inSampleSize = calculateSampleSize(bounds.outWidth, bounds.outHeight, 256, 256)
            }
            BitmapFactory.decodeFile(file.absolutePath, options)
        } catch (_: Exception) {
            null
        }
    }

    fun exportSavedArtworkToGallery(
        context: Context,
        albumId: Long,
        album: String,
        artist: String
    ): Boolean {
        if (albumId <= 0L) return false
        val source = artworkFile(context, albumId)
        if (!source.isFile) return false
        val safeName = (album.ifBlank { "Depusic cover" } + " - " + artist)
            .replace('/', '_')
            .replace('\\\\', '_')
            .replace(':', '_')
            .replace('*', '_')
            .replace('?', '_')
            .replace('"', '_')
            .replace('<', '_')
            .replace('>', '_')
            .replace('|', '_')
            .trim()
            .take(100)
            .ifBlank { "Depusic cover" }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "$safeName.jpg")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/Depusic"
                    )
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val destination = resolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    values
                ) ?: return false
                try {
                    resolver.openOutputStream(destination)?.use { output ->
                        source.inputStream().use { input -> input.copyTo(output) }
                    } ?: throw IllegalStateException("Could not open gallery destination")
                    val ready = ContentValues().apply {
                        put(MediaStore.Images.Media.IS_PENDING, 0)
                    }
                    resolver.update(destination, ready, null, null) > 0
                } catch (error: Exception) {
                    resolver.delete(destination, null, null)
                    throw error
                }
            } else {
                val directory = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "Depusic"
                )
                if (!directory.exists() && !directory.mkdirs()) return false
                val destination = File(directory, "$safeName.jpg")
                source.copyTo(destination, overwrite = true)
                android.media.MediaScannerConnection.scanFile(
                    context,
                    arrayOf(destination.absolutePath),
                    arrayOf("image/jpeg"),
                    null
                )
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    fun removeSavedArtwork(context: Context, albumId: Long) {
        if (albumId > 0L) artworkFile(context, albumId).delete()
    }

    private fun persistBitmap(context: Context, albumId: Long, bitmap: Bitmap): Boolean {
        val file = artworkFile(context, albumId)
        val temporary = File(file.parentFile, "${file.name}.tmp")
        return try {
            file.parentFile?.mkdirs()
            val saved = temporary.outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)
            }
            if (!saved) return false
            // Rename the completed temporary file over the previous cover in one operation.
            if (!temporary.renameTo(file)) return false
            true
        } catch (_: Exception) {
            false
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
            if (temporary.exists()) temporary.delete()
        }
    }

    private fun artworkFile(context: Context, albumId: Long): File =
        File(File(context.filesDir, "album-artwork"), "$albumId.jpg")

    private fun calculateSampleSize(width: Int, height: Int, reqWidth: Int, reqHeight: Int): Int {
        var sample = 1
        if (height > reqHeight || width > reqWidth) {
            var halfHeight = height / 2
            var halfWidth = width / 2
            while (halfHeight / sample >= reqHeight || halfWidth / sample >= reqWidth) {
                sample *= 2
            }
        }
        return sample.coerceAtLeast(1)
    }
}
