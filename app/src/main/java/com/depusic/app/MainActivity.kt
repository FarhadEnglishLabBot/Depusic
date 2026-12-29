package com.depusic.app

import android.Manifest
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.provider.OpenableColumns
import android.util.LruCache
import android.content.ComponentName
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaCodec
import android.media.MediaFormat
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.TextButton
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.util.UUID
import org.json.JSONArray
import java.security.MessageDigest

private val Ink = Color(0xFF11110F)
private val Panel = Color(0xFF1B1B18)
private val Gold = Color(0xFFE1C58B)
private val MainText = Color(0xFFEEEAE1)
private val Muted = Color(0xFF969388)

internal data class LocalTrack(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val folder: String,
    val albumId: Long,
    val duration: Long,
    val uri: Uri
)

private object HiddenTrackStore {
    private const val PREFS = "DepusicHiddenTracks"
    private const val KEY_URIS = "uris"

    fun load(context: Context): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_URIS, emptySet()).orEmpty().toSet()

    fun setHidden(context: Context, uri: Uri, hidden: Boolean): Set<String> {
        val saved = load(context).toMutableSet()
        if (hidden) saved.add(uri.toString()) else saved.remove(uri.toString())
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putStringSet(KEY_URIS, saved).apply()
        return saved
    }
}

private fun detectPotentialDuplicateGroups(tracks: List<LocalTrack>): List<List<LocalTrack>> {
    fun normalize(value: String): String =
        value.trim().lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")

    val candidates = tracks.filter { track ->
        val title = normalize(track.title)
        val artist = normalize(track.artist)
        title.isNotBlank() && artist.isNotBlank() &&
            title !in setOf("unknowntitle", "unknown") &&
            artist !in setOf("unknownartist", "unknown") &&
            track.duration > 0L
    }

    return candidates
        .groupBy { normalize(it.title) to normalize(it.artist) }
        .values
        .flatMap { sameSong ->
            val clusters = mutableListOf<MutableList<LocalTrack>>()
            sameSong.sortedBy { it.duration }.forEach { track ->
                val current = clusters.lastOrNull()
                if (current == null || track.duration - current.first().duration > 2500L) {
                    clusters.add(mutableListOf(track))
                } else {
                    current.add(track)
                }
            }
            clusters.filter { it.size > 1 }
        }
        .sortedWith(compareByDescending<List<LocalTrack>> { it.size }.thenBy { it.first().title.lowercase() })
}

private data class ExactDuplicateScanResult(
    val groups: List<List<LocalTrack>>,
    val unreadableCount: Int
)

private fun lyricsSourceFingerprint(sourceText: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(sourceText.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

private fun legacyLyricsSourceFingerprint(sourceText: String): String =
    sourceText.hashCode().toUInt().toString(16)

private fun lyricsTranslationCacheKey(trackId: Long, sourceText: String): String =
    "auto_google_stanza_v5_track_${trackId}_${lyricsSourceFingerprint(sourceText)}"

private fun obsoleteLyricsTranslationCacheKey(trackId: Long, sourceText: String): String =
    "auto_google_context8_v4_track_${trackId}_${lyricsSourceFingerprint(sourceText)}"

private fun legacyLyricsTranslationCacheKey(trackId: Long, sourceText: String): String =
    "auto_google_context8_v4_track_${trackId}_${legacyLyricsSourceFingerprint(sourceText)}"

private fun lyricsManualTranslationKey(trackId: Long, sourceText: String): String =
    "track_${trackId}_${lyricsSourceFingerprint(sourceText)}"

private fun legacyLyricsManualTranslationKey(trackId: Long, sourceText: String): String =
    "track_${trackId}_${legacyLyricsSourceFingerprint(sourceText)}"

private fun isCompleteAutomaticLyricsTranslation(sourceText: String, translatedText: String): Boolean {
    val sourceLines = sourceText.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    val translatedLines = translatedText.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    return sourceLines.size == translatedLines.size &&
        sourceLines.indices.all { index ->
            sourceLines[index].isBlank() || translatedLines[index].isNotBlank()
        }
}

private fun findExactDuplicateGroups(
    context: Context,
    candidateGroups: List<List<LocalTrack>>
): ExactDuplicateScanResult {
    val hashes = linkedMapOf<String, MutableList<LocalTrack>>()
    var unreadableCount = 0
    candidateGroups.flatten().distinctBy { it.uri.toString() }.forEach { track ->
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            context.contentResolver.openInputStream(track.uri)?.buffered()?.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > 0) digest.update(buffer, 0, count)
                }
                val hash = digest.digest().joinToString("") { byte -> "%02x".format(byte) }
                hashes.getOrPut(hash) { mutableListOf() }.add(track)
            } ?: run { unreadableCount++ }
        } catch (_: Exception) {
            unreadableCount++
        }
    }
    val groups = hashes.values
        .filter { it.size > 1 }
        .sortedWith(compareByDescending<List<LocalTrack>> { it.size }.thenBy { it.first().title.lowercase() })
    return ExactDuplicateScanResult(groups, unreadableCount)
}

private data class AudioStreamScanResult(
    val groups: List<List<LocalTrack>>,
    val unreadableCount: Int,
    val sizeLimitedCount: Int
)

private fun fingerprintAudioStream(context: Context, track: LocalTrack): String? {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(context, track.uri, null)
        val audioTrackIndex = (0 until extractor.trackCount).firstOrNull { index ->
            extractor.getTrackFormat(index).getString(android.media.MediaFormat.KEY_MIME)
                ?.startsWith("audio/") == true
        } ?: return null

        val format = extractor.getTrackFormat(audioTrackIndex)
        val mime = format.getString(android.media.MediaFormat.KEY_MIME) ?: return null
        extractor.selectTrack(audioTrackIndex)

        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(mime.toByteArray(Charsets.UTF_8))
        var buffer = java.nio.ByteBuffer.allocate(256 * 1024)
        var totalBytes = 0L
        var sampleCount = 0

        while (true) {
            val sampleSize = extractor.sampleSize
            if (sampleSize < 0L) break
            if (sampleSize > 4L * 1024L * 1024L ||
                totalBytes + sampleSize > 128L * 1024L * 1024L
            ) return null

            val required = sampleSize.toInt()
            if (buffer.capacity() < required) {
                buffer = java.nio.ByteBuffer.allocate(required)
            }
            buffer.clear()
            val read = extractor.readSampleData(buffer, 0)
            if (read < 0) break
            digest.update(buffer.array(), 0, read)
            totalBytes += read
            sampleCount++
            if (!extractor.advance()) break
        }

        if (sampleCount == 0 || totalBytes == 0L) return null
        return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    } finally {
        extractor.release()
    }
}

private fun decodeAudioEnvelope(
    context: Context,
    track: LocalTrack,
    bins: Int = 96
): FloatArray? {
    if (track.duration <= 0L || track.duration > 15L * 60L * 1000L) return null
    val extractor = MediaExtractor()
    var decoder: MediaCodec? = null
    try {
        extractor.setDataSource(context, track.uri, null)
        val audioIndex = (0 until extractor.trackCount).firstOrNull { index ->
            extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: return null
        val format = extractor.getTrackFormat(audioIndex)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
        extractor.selectTrack(audioIndex)
        decoder = MediaCodec.createDecoderByType(mime)
        decoder.configure(format, null, null, 0)
        decoder.start()

        val energy = DoubleArray(bins)
        val samples = LongArray(bins)
        val info = MediaCodec.BufferInfo()
        var inputEnded = false
        var outputEnded = false
        var totalDecodedSamples = 0L
        val durationUs = track.duration * 1000L

        while (!outputEnded) {
            if (!inputEnded) {
                val inputIndex = decoder.dequeueInputBuffer(10_000)
                if (inputIndex >= 0) {
                    val inputBuffer = decoder.getInputBuffer(inputIndex) ?: return null
                    inputBuffer.clear()
                    val sampleSize = extractor.sampleSize
                    if (sampleSize < 0L) {
                        decoder.queueInputBuffer(
                            inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        inputEnded = true
                    } else {
                        if (sampleSize > 4L * 1024L * 1024L) return null
                        val read = extractor.readSampleData(inputBuffer, 0)
                        if (read < 0) {
                            decoder.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEnded = true
                        } else {
                            decoder.queueInputBuffer(
                                inputIndex, 0, read, extractor.sampleTime, 0
                            )
                            extractor.advance()
                        }
                    }
                }
            }

            val outputIndex = decoder.dequeueOutputBuffer(info, 10_000)
            if (outputIndex >= 0) {
                if (info.size > 0) {
                    val outputFormat = decoder.outputFormat
                    val channels = outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                    val sampleRate = outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(1)
                    val encoding = if (outputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    } else {
                        android.media.AudioFormat.ENCODING_PCM_16BIT
                    }
                    val output = decoder.getOutputBuffer(outputIndex)
                    if (output != null) {
                        output.position(info.offset)
                        output.limit(info.offset + info.size)
                        val pcm = output.slice().order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        val bytesPerSample = when (encoding) {
                            android.media.AudioFormat.ENCODING_PCM_FLOAT -> 4
                            android.media.AudioFormat.ENCODING_PCM_16BIT -> 2
                            else -> 0
                        }
                        if (bytesPerSample == 0) {
                            decoder.releaseOutputBuffer(outputIndex, false)
                            return null
                        }
                        val frameBytes = channels * bytesPerSample
                        val frameCount = pcm.remaining() / frameBytes
                        if (frameCount > 0) {
                            val timeUs = info.presentationTimeUs.coerceAtLeast(0L)
                            val bin = ((timeUs.toDouble() / durationUs.toDouble()) * bins)
                                .toInt().coerceIn(0, bins - 1)
                            var chunkEnergy = 0.0
                            var sampleValues = 0
                            repeat(frameCount) {
                                repeat(channels) {
                                    val value = when (encoding) {
                                        android.media.AudioFormat.ENCODING_PCM_FLOAT ->
                                            pcm.float.coerceIn(-1f, 1f).toDouble()
                                        else -> pcm.short.toDouble() / 32768.0
                                    }
                                    chunkEnergy += value * value
                                    sampleValues++
                                }
                            }
                            energy[bin] += chunkEnergy
                            samples[bin] += sampleValues
                            totalDecodedSamples += sampleValues
                            if (totalDecodedSamples > 90_000_000L) {
                                decoder.releaseOutputBuffer(outputIndex, false)
                                return null
                            }
                        }
                    }
                }
                val ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                decoder.releaseOutputBuffer(outputIndex, false)
                if (ended) outputEnded = true
            } else if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER && inputEnded) {
                // Keep draining until the decoder emits its end-of-stream flag.
            }
        }

        if (totalDecodedSamples == 0L) return null
        val envelope = FloatArray(bins) { index ->
            if (samples[index] == 0L) 0f
            else kotlin.math.sqrt(energy[index] / samples[index]).toFloat()
        }
        val peak = envelope.maxOrNull() ?: return null
        if (peak <= 0.0001f) return null
        return FloatArray(bins) { index -> envelope[index] / peak }
    } finally {
        try { decoder?.stop() } catch (_: Exception) {}
        decoder?.release()
        extractor.release()
    }
}

private fun envelopeSimilarity(first: FloatArray, second: FloatArray): Float {
    if (first.size != second.size || first.isEmpty()) return 0f
    var dot = 0.0
    var firstPower = 0.0
    var secondPower = 0.0
    var absoluteDifference = 0.0
    for (index in first.indices) {
        dot += first[index] * second[index]
        firstPower += first[index] * first[index]
        secondPower += second[index] * second[index]
        absoluteDifference += kotlin.math.abs(first[index] - second[index])
    }
    if (firstPower <= 0.000001 || secondPower <= 0.000001) return 0f
    val cosine = dot / kotlin.math.sqrt(firstPower * secondPower)
    val differencePenalty = (absoluteDifference / first.size).coerceIn(0.0, 1.0)
    return (cosine * (1.0 - differencePenalty * 0.35)).toFloat()
}

private data class ApproximateAudioScanResult(
    val groups: List<List<LocalTrack>>,
    val unreadableCount: Int,
    val skippedCount: Int
)

private fun findApproximateAudioMatches(
    context: Context,
    candidateGroups: List<List<LocalTrack>>
): ApproximateAudioScanResult {
    val tracks = candidateGroups.flatten().distinctBy { it.uri.toString() }
    val fingerprints = linkedMapOf<LocalTrack, FloatArray>()
    var unreadable = 0
    var skipped = 0
    tracks.forEach { track ->
        try {
            val fingerprint = decodeAudioEnvelope(context, track)
            if (fingerprint == null) skipped++ else fingerprints[track] = fingerprint
        } catch (_: Exception) {
            unreadable++
        }
    }

    val parent = fingerprints.keys.associateWith { it }.toMutableMap()
    fun root(track: LocalTrack): LocalTrack {
        var current = track
        while (parent[current] != current) current = parent[current] ?: current
        return current
    }
    val entries = fingerprints.entries.toList()
    for (i in entries.indices) {
        for (j in i + 1 until entries.size) {
            val first = entries[i].key
            val second = entries[j].key
            val longer = maxOf(first.duration, second.duration).toFloat()
            val durationDifference = kotlin.math.abs(first.duration - second.duration).toFloat()
            if (longer <= 0f || durationDifference / longer > 0.015f) continue
            if (envelopeSimilarity(entries[i].value, entries[j].value) >= 0.985f) {
                val firstRoot = root(first)
                val secondRoot = root(second)
                if (firstRoot != secondRoot) parent[secondRoot] = firstRoot
            }
        }
    }
    val groups = fingerprints.keys.groupBy { root(it) }.values
        .filter { it.size > 1 }
        .sortedWith(compareByDescending<List<LocalTrack>> { it.size }.thenBy { it.first().title.lowercase() })
    return ApproximateAudioScanResult(groups, unreadable, skipped)
}

private fun findMatchingAudioStreams(
    context: Context,
    candidateGroups: List<List<LocalTrack>>
): AudioStreamScanResult {
    val hashes = linkedMapOf<String, MutableList<LocalTrack>>()
    var unreadableCount = 0
    var sizeLimitedCount = 0
    candidateGroups.flatten().distinctBy { it.uri.toString() }.forEach { track ->
        try {
            val fingerprint = fingerprintAudioStream(context, track)
            if (fingerprint == null) {
                sizeLimitedCount++
            } else {
                hashes.getOrPut(fingerprint) { mutableListOf() }.add(track)
            }
        } catch (_: Exception) {
            unreadableCount++
        }
    }
    val groups = hashes.values
        .filter { it.size > 1 }
        .sortedWith(compareByDescending<List<LocalTrack>> { it.size }.thenBy { it.first().title.lowercase() })
    return AudioStreamScanResult(groups, unreadableCount, sizeLimitedCount)
}


class MainActivity : ComponentActivity() {
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private val tracks = mutableStateListOf<LocalTrack>()
    private val missingTracks = mutableStateListOf<MissingTrack>()
    private val hiddenTrackUris = mutableStateListOf<String>()
    private val folderSources = mutableStateListOf<String>()
    private val unavailableFolderSources = mutableStateListOf<String>()
    private val queue = mutableStateListOf<LocalTrack>()
    private val playlists = mutableStateListOf<SavedPlaylist>()
    private val favorites = mutableStateListOf<Long>()
    private val currentTrackId = mutableStateOf<Long?>(null)
    private val lyricsRecord = mutableStateOf<LyricsRecord?>(null)
    private val translatedLyrics = mutableStateOf<String?>(null)
    private val translatedLyricsIsManual = mutableStateOf(false)
    private val translationMessage = mutableStateOf("")
    private val lyricsMessage = mutableStateOf("Play a song to search for its lyrics.")
    private val lyricsDisplayMode = mutableStateOf("three")
    private val lyricsActiveColor = mutableStateOf(Color(0xFFE1C58B))
    private val lyricsInactiveColor = mutableStateOf(Color(0xFFEEEAE1))
    private var lyricsLookupJob: Job? = null
    private val controllerReady = mutableStateOf(false)
    private val nowPlaying = mutableStateOf("Nothing playing")
    private val isPlaying = mutableStateOf(false)
    private val shuffleEnabled = mutableStateOf(false)
    private val repeatMode = mutableStateOf(Player.REPEAT_MODE_OFF)
    private val playbackSpeed = mutableStateOf(1f)
    private val sleepTimerRemainingSeconds = mutableStateOf(0L)
    private var sleepTimerJob: Job? = null
    private val currentPosition = mutableStateOf(0L)
    private val totalDuration = mutableStateOf(0L)
    private val currentQueueIndex = mutableStateOf(-1)
    private val artworkResults = mutableStateListOf<ArtworkResult>()
    private val artworkSearchLoading = mutableStateOf(false)
    private val artworkSearchMessage = mutableStateOf("")
    private val artworkRevision = mutableStateOf(0)
    private var pendingGalleryExport: Triple<Long, String, String>? = null
    private var pendingMissingRestoreUri: Uri? = null
    private val missingRestoreMessage = mutableStateOf("")
    private val playlistPlaybackNotice = mutableStateOf("")
    private val backupMessage = mutableStateOf("")
    private val libraryScanMessage = mutableStateOf("Library scan has not started.")
    private var lastLibraryScanAt = 0L
    private var libraryScanJob: Job? = null
    private var playbackRestoreAttempted = false

    private val backupExportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) {
            backupMessage.value = "Backup export cancelled."
        } else {
            try {
                val json = BackupStore.create(this)
                contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use {
                    it.write(json)
                } ?: throw IllegalStateException("Could not write the backup file.")
                backupMessage.value = "Backup created successfully."
            } catch (_: Exception) {
                backupMessage.value = "Could not create the backup file."
            }
        }
    }

    private val backupImportLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) {
            backupMessage.value = "Restore cancelled."
        } else {
            try {
                val json = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
                    it.readText()
                } ?: throw IllegalStateException("Could not read the selected file.")
                val summary = BackupStore.restore(this, json)
                favorites.clear()
                favorites.addAll(FavoritesStore(this).load())
                playlists.clear()
                playlists.addAll(PlaylistStore(this).load())
                hiddenTrackUris.clear()
                hiddenTrackUris.addAll(HiddenTrackStore.load(this).sorted())
                missingTracks.clear()
                missingTracks.addAll(MissingTrackStore.load(this))
                backupMessage.value = "Restored: ${summary.favoriteCount} favorites, ${summary.playlistCount} playlists, ${summary.hiddenTrackCount} hidden tracks, ${summary.missingTrackCount} missing-file records."
                loadLocalTracks()
            } catch (error: Exception) {
                backupMessage.value = error.message?.take(160)?.let { "Restore failed: $it" }
                    ?: "Restore failed. The backup file may be invalid."
            }
        }
    }

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
                val saved = getSharedPreferences("DepusicFolderSources", MODE_PRIVATE)
                    .getStringSet("uris", emptySet()).orEmpty().toMutableSet()
                val uriString = uri.toString()
                val alreadySelected = uriString in saved
                val persistedReadGrant = contentResolver.persistedUriPermissions.any {
                    it.uri == uri && it.isReadPermission
                }
                if (!persistedReadGrant) {
                    return@registerForActivityResult
                }
                if (!alreadySelected) saved.add(uriString)
                getSharedPreferences("DepusicFolderSources", MODE_PRIVATE)
                    .edit().putStringSet("uris", saved).apply()
                folderSources.clear()
                folderSources.addAll(saved.sorted())
                unavailableFolderSources.remove(uriString)
                loadLocalTracks()
            } catch (_: SecurityException) {
                // Do not save a folder unless Android grants persistent read access.
            }
        }
    }

    private val missingFilePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val oldUri = pendingMissingRestoreUri
        pendingMissingRestoreUri = null
        if (uri != null && oldUri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
                val readable = contentResolver.openInputStream(uri)?.use { true } ?: false
                if (!readable) throw SecurityException("Selected file is not readable")
                missingTracks.clear()
                missingTracks.addAll(MissingTrackStore.restore(this, oldUri, uri))
                missingRestoreMessage.value = "File linked successfully. The original playlist and favorite IDs were preserved."
                loadLocalTracks()
            } catch (_: Exception) {
                missingRestoreMessage.value = "Could not access that file. Choose an audio file you can open."
            }
        } else {
            missingRestoreMessage.value = "No file selected."
        }
    }

    private val galleryPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val request = pendingGalleryExport
        pendingGalleryExport = null
        if (granted && request != null) {
            exportArtworkToGallery(request.first, request.second, request.third)
        } else if (!granted) {
            artworkSearchMessage.value = "Storage permission denied. The cover was not exported."
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val controller = mediaController
            nowPlaying.value = mediaItem?.mediaMetadata?.title?.toString() ?: "Nothing playing"
            currentTrackId.value = mediaItem?.mediaId?.toLongOrNull()
            loadLyricsForMediaItem(mediaItem)
            currentQueueIndex.value = controller?.currentMediaItemIndex ?: -1
            isPlaying.value = controller?.isPlaying == true
            currentPosition.value = controller?.currentPosition ?: 0L
            totalDuration.value = controller?.duration?.takeIf { it > 0 } ?: 0L
            savePlaybackState()
        }

        override fun onIsPlayingChanged(playing: Boolean) {
            isPlaying.value = playing
            if (!playing) savePlaybackState()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val duration = mediaController?.duration ?: 0L
            totalDuration.value = duration.takeIf { it > 0 } ?: 0L
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val playbackPreferences = getSharedPreferences("DepusicPlaybackSettings", MODE_PRIVATE)
        shuffleEnabled.value = playbackPreferences.getBoolean("shuffleEnabled", false)
        repeatMode.value = playbackPreferences.getInt("repeatMode", Player.REPEAT_MODE_OFF)
            .takeIf { it in Player.REPEAT_MODE_OFF..Player.REPEAT_MODE_ALL } ?: Player.REPEAT_MODE_OFF
        playbackSpeed.value = playbackPreferences.getFloat("playbackSpeed", 1f)
            .takeIf { it in listOf(0.75f, 1f, 1.25f, 1.5f, 2f) } ?: 1f
        lyricsDisplayMode.value = playbackPreferences.getString("lyricsDisplayMode", "three")
            ?.takeIf { it in setOf("three", "single", "full", "karaoke") } ?: "three"
        lyricsActiveColor.value = Color(playbackPreferences.getInt("lyricsActiveColor", 0xFFE1C58B.toInt()))
        lyricsInactiveColor.value = Color(playbackPreferences.getInt("lyricsInactiveColor", 0xFFEEEAE1.toInt()))
        resumeSleepTimer()
        connectPlaybackService()

        val permission = audioPermission()
        val granted = ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED
        val savedFolderUris = getSharedPreferences("DepusicFolderSources", MODE_PRIVATE)
            .getStringSet("uris", emptySet()).orEmpty().toSet()
        val persistedReadUris = contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .mapTo(mutableSetOf()) { it.uri.toString() }
        folderSources.addAll(savedFolderUris.sorted())
        unavailableFolderSources.addAll(savedFolderUris.filter { it !in persistedReadUris }.sorted())
        if (granted || folderSources.any { it !in unavailableFolderSources }) loadLocalTracks()

        setContent {
            DepusicApp(
                tracks = tracks,
                missingTracks = missingTracks,
                hiddenTrackUris = hiddenTrackUris,
                onHideTrack = { track ->
                    hiddenTrackUris.clear()
                    hiddenTrackUris.addAll(HiddenTrackStore.setHidden(this, track.uri, true).sorted())
                },
                onRestoreHiddenTrack = { track ->
                    hiddenTrackUris.clear()
                    hiddenTrackUris.addAll(HiddenTrackStore.setHidden(this, track.uri, false).sorted())
                },
                onRemoveMissingTrack = { uri ->
                    missingTracks.clear()
                    missingTracks.addAll(MissingTrackStore.remove(this, uri))
                },
                onRestoreMissingTrack = { uri ->
                    pendingMissingRestoreUri = uri
                    missingRestoreMessage.value = ""
                    missingFilePickerLauncher.launch(arrayOf("audio/*"))
                },
                missingRestoreMessage = missingRestoreMessage.value,
                libraryScanMessage = libraryScanMessage.value,
                playlistPlaybackNotice = playlistPlaybackNotice.value,
                onDismissPlaylistNotice = { playlistPlaybackNotice.value = "" },
                backupMessage = backupMessage.value,
                onCreateBackup = {
                    backupMessage.value = ""
                    backupExportLauncher.launch("Depusic-backup.json")
                },
                onRestoreBackup = {
                    backupMessage.value = ""
                    backupImportLauncher.launch(arrayOf("application/json", "text/*", "*/*"))
                },
                folderSources = folderSources,
                unavailableFolderSources = unavailableFolderSources,
                onSelectFolder = { folderPickerLauncher.launch(null) },
                onRemoveFolder = { uriString -> removeFolderSource(uriString) },
                queue = queue,
                playlists = playlists,
                favorites = favorites,
                currentTrackId = currentTrackId.value,
                lyricsRecord = lyricsRecord.value,
                translatedLyrics = translatedLyrics.value,
                translationMessage = translationMessage.value,
                onRetryTranslation = { retryTranslationForCurrentTrack() },
                translationIsManual = translatedLyricsIsManual.value,
                onSaveTranslation = { editedText ->
                    val trackId = mediaController?.currentMediaItem?.mediaId?.toLongOrNull()
                    val record = lyricsRecord.value
                    val sourceText = record?.syncedLyrics?.let { synced ->
                        parseTimedLyrics(synced).joinToString("\n") { it.text }
                    }?.takeIf { it.isNotBlank() } ?: record?.plainLyrics.orEmpty()
                    if (trackId != null && sourceText.isNotBlank() && editedText.isNotBlank()) {
                        val key = lyricsManualTranslationKey(trackId, sourceText)
                        val legacyKey = legacyLyricsManualTranslationKey(trackId, sourceText)
                        getSharedPreferences("DepusicLyricsTranslations", MODE_PRIVATE)
                            .edit()
                            .putString("manual_$key", editedText)
                            .remove("manual_$legacyKey")
                            .apply()
                        translatedLyrics.value = editedText
                        translatedLyricsIsManual.value = true
                    }
                },
                onResetTranslation = {
                    val trackId = mediaController?.currentMediaItem?.mediaId?.toLongOrNull()
                    val record = lyricsRecord.value
                    val sourceText = record?.syncedLyrics?.let { synced ->
                        parseTimedLyrics(synced).joinToString("\n") { it.text }
                    }?.takeIf { it.isNotBlank() } ?: record?.plainLyrics.orEmpty()
                    if (trackId != null && sourceText.isNotBlank()) {
                        val key = lyricsTranslationCacheKey(trackId, sourceText)
                        val manualKey = lyricsManualTranslationKey(trackId, sourceText)
                        val legacyManualKey = legacyLyricsManualTranslationKey(trackId, sourceText)
                        val prefs = getSharedPreferences("DepusicLyricsTranslations", MODE_PRIVATE)
                        prefs.edit()
                            .remove("manual_$manualKey")
                            .remove("manual_$legacyManualKey")
                            .apply()
                        translatedLyrics.value = prefs.getString(key, null)
                        translatedLyricsIsManual.value = false
                    }
                },
                lyricsMessage = lyricsMessage.value,
                lyricsDisplayMode = lyricsDisplayMode.value,
                onLyricsDisplayModeChange = { mode ->
                    if (mode in setOf("three", "single", "full", "karaoke")) {
                        lyricsDisplayMode.value = mode
                        getSharedPreferences("DepusicPlaybackSettings", MODE_PRIVATE)
                            .edit().putString("lyricsDisplayMode", mode).apply()
                    }
                },
                lyricsActiveColor = lyricsActiveColor.value,
                lyricsInactiveColor = lyricsInactiveColor.value,
                onLyricsActiveColorChange = { color ->
                    lyricsActiveColor.value = color
                    getSharedPreferences("DepusicPlaybackSettings", MODE_PRIVATE)
                        .edit().putInt("lyricsActiveColor", color.toArgb()).apply()
                },
                onLyricsInactiveColorChange = { color ->
                    lyricsInactiveColor.value = color
                    getSharedPreferences("DepusicPlaybackSettings", MODE_PRIVATE)
                        .edit().putInt("lyricsInactiveColor", color.toArgb()).apply()
                },
                nowPlaying = nowPlaying.value,
                isPlaying = isPlaying.value,
                shuffleEnabled = shuffleEnabled.value,
                repeatMode = repeatMode.value,
                playbackSpeed = playbackSpeed.value,
                sleepTimerRemainingSeconds = sleepTimerRemainingSeconds.value,
                onStartSleepTimer = { minutes -> startSleepTimer(minutes) },
                onCancelSleepTimer = { cancelSleepTimer() },
                onToggleShuffle = { toggleShuffle() },
                onCycleRepeatMode = { cycleRepeatMode() },
                onCyclePlaybackSpeed = { cyclePlaybackSpeed() },
                position = currentPosition.value,
                duration = totalDuration.value,
                currentQueueIndex = currentQueueIndex.value,
                onPlay = { track -> playTrack(track) },
                onAddToQueue = { track -> addToQueue(track) },
                onPlayQueueItem = { index -> playQueueItem(index) },
                onRemoveQueueItem = { index -> removeQueueItem(index) },
                onMoveQueueItem = { from, to -> moveQueueItem(from, to) },
                onClearQueue = { clearQueue() },
                onCreatePlaylist = { createPlaylist(it) },
                onAddToPlaylist = { track, id -> addTrackToPlaylist(track, id) },
                onPlayPlaylist = { playPlaylist(it) },
                onDeletePlaylist = { deletePlaylist(it) },
                onToggleFavorite = { toggleFavorite(it) },
                onPlayPause = { togglePlayback() },
                onNext = { skipNext() },
                onPrevious = { skipPrevious() },
                onSeek = { position -> mediaController?.seekTo(position) },
                onScan = { loadLocalTracks() },
                permissionGranted = {
                    ContextCompat.checkSelfPermission(this, audioPermission()) ==
                        PackageManager.PERMISSION_GRANTED
                },
                onPermissionResult = { allowed ->
                    if (allowed) loadLocalTracks()
                },
                controllerReady = controllerReady.value,
                artworkResults = artworkResults,
                artworkSearchLoading = artworkSearchLoading.value,
                artworkSearchMessage = artworkSearchMessage.value,
                artworkRevision = artworkRevision.value,
                onSearchArtwork = { album, artist -> searchArtwork(album, artist) },
                onUseOnlineArtwork = { albumId, url -> useOnlineArtwork(albumId, url) },
                onSaveLocalArtwork = { albumId, uri -> saveLocalArtwork(albumId, uri) },
                onRestoreArtwork = { albumId -> restoreArtwork(albumId) },
                onExportArtwork = { albumId, album, artist ->
                    exportArtworkToGallery(albumId, album, artist)
                }
            )
        }

        // Defer saved collection reads until after the first UI frame.
        lifecycleScope.launch {
            val loadedPlaylists = withContext(Dispatchers.IO) { PlaylistStore(this@MainActivity).load() }
            playlists.addAll(loadedPlaylists)
            val loadedFavorites = withContext(Dispatchers.IO) { FavoritesStore(this@MainActivity).load() }
            favorites.addAll(loadedFavorites)
            val loadedMissing = withContext(Dispatchers.IO) { MissingTrackStore.load(this@MainActivity) }
            missingTracks.addAll(loadedMissing)
            val loadedHidden = withContext(Dispatchers.IO) { HiddenTrackStore.load(this@MainActivity).sorted() }
            hiddenTrackUris.addAll(loadedHidden)
        }

        lifecycleScope.launch {
            var lastPlaybackCheckpointAt = 0L
            while (true) {
                val controller = mediaController
                if (controller != null) {
                    val position = controller.currentPosition.coerceAtLeast(0L)
                    val duration = controller.duration.takeIf { it > 0 } ?: 0L
                    val playing = controller.isPlaying
                    val queueIndex = controller.currentMediaItemIndex
                    val trackId = controller.currentMediaItem?.mediaId?.toLongOrNull()

                    if (currentPosition.value != position) currentPosition.value = position
                    if (totalDuration.value != duration) totalDuration.value = duration
                    if (isPlaying.value != playing) isPlaying.value = playing
                    if (currentQueueIndex.value != queueIndex) currentQueueIndex.value = queueIndex
                    if (currentTrackId.value != trackId) currentTrackId.value = trackId

                    // Persist checkpoints less often; pause, track changes, onStop and onDestroy
                    // still save immediately, so resume accuracy and safety are retained.
                    val now = System.currentTimeMillis()
                    if (playing && now - lastPlaybackCheckpointAt >= 5000L) {
                        savePlaybackState()
                        lastPlaybackCheckpointAt = now
                    }
                }
                delay(1000)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val hasAudioPermission = ContextCompat.checkSelfPermission(this, audioPermission()) ==
            PackageManager.PERMISSION_GRANTED
        val hasSelectedFolderAccess = folderSources.any { source ->
            contentResolver.persistedUriPermissions.any {
                it.uri.toString() == source && it.isReadPermission
            }
        }
        val now = System.currentTimeMillis()
        if ((hasAudioPermission || hasSelectedFolderAccess) &&
            lastLibraryScanAt > 0L && now - lastLibraryScanAt >= 5000L
        ) {
            loadLocalTracks()
        }
    }

    private fun loadLyricsForMediaItem(mediaItem: MediaItem?) {
        lyricsLookupJob?.cancel()
        lyricsRecord.value = null
        translatedLyrics.value = null
        translatedLyricsIsManual.value = false
        translationMessage.value = ""
        if (mediaItem == null) {
            lyricsMessage.value = "Play a song to search for its lyrics."
            return
        }
        val trackId = mediaItem.mediaId.toLongOrNull()
        val track = tracks.firstOrNull { it.id == trackId }
        if (track == null) {
            lyricsMessage.value = "Lyrics are unavailable for this track."
            return
        }
        lyricsMessage.value = "Searching for lyrics…"
        lyricsLookupJob = lifecycleScope.launch {
            val result = LyricsRepository.findLyrics(
                trackName = track.title,
                artistName = track.artist,
                albumName = track.album,
                durationMs = track.duration
            )
            if (mediaController?.currentMediaItem?.mediaId != mediaItem.mediaId) return@launch
            when (result) {
                is LyricsLookupResult.Found -> {
                    lyricsRecord.value = result.record
                    lyricsMessage.value = ""
                    val timedSourceLines = result.record.syncedLyrics?.let { synced ->
                        parseTimedLyrics(synced).map { it.text }
                    }.orEmpty()
                    val sourceText = timedSourceLines.joinToString("\n")
                        .takeIf { it.isNotBlank() } ?: result.record.plainLyrics.orEmpty()
                    if (sourceText.isNotBlank()) {
                        val cacheKey = lyricsTranslationCacheKey(track.id, sourceText)
                        val manualCacheKey = lyricsManualTranslationKey(track.id, sourceText)
                        val translationPrefs = getSharedPreferences("DepusicLyricsTranslations", MODE_PRIVATE)
                        val expectedLineCount = sourceText.replace("\r\n", "\n").replace('\r', '\n')
                            .split('\n').size
                        val legacyManualCacheKey = legacyLyricsManualTranslationKey(track.id, sourceText)
                        val manualTranslation = translationPrefs.getString("manual_$manualCacheKey", null)
                            ?: translationPrefs.getString("manual_$legacyManualCacheKey", null)?.also { legacyValue ->
                                translationPrefs.edit()
                                    .putString("manual_$manualCacheKey", legacyValue)
                                    .remove("manual_$legacyManualCacheKey")
                                    .apply()
                            }
                        val manualTranslationValid = !manualTranslation.isNullOrBlank() &&
                            manualTranslation.replace("\r\n", "\n").replace('\r', '\n')
                                .split('\n').size == expectedLineCount
                        if (manualTranslationValid) {
                            translatedLyrics.value = manualTranslation.orEmpty()
                            translatedLyricsIsManual.value = true
                            translationMessage.value = ""
                            return@launch
                        }
                        // The stanza-aware translation strategy changes request context.
                        // Discard older automatic translations so they are regenerated with v5.
                        val obsoleteCacheKey = obsoleteLyricsTranslationCacheKey(track.id, sourceText)
                        val legacyCacheKey = legacyLyricsTranslationCacheKey(track.id, sourceText)
                        translationPrefs.edit()
                            .remove(obsoleteCacheKey)
                            .remove(legacyCacheKey)
                            .apply()
                        val cachedTranslation = translationPrefs.getString(cacheKey, null)
                        val cachedTranslationValid = !cachedTranslation.isNullOrBlank() &&
                            isCompleteAutomaticLyricsTranslation(sourceText, cachedTranslation)
                        if (cachedTranslationValid) {
                            translatedLyrics.value = cachedTranslation.orEmpty()
                            translatedLyricsIsManual.value = false
                            translationMessage.value = ""
                            return@launch
                        }
                        if (!cachedTranslation.isNullOrBlank()) {
                            // Remove invalid automatic cache data; retain manual edits for recovery.
                            translationPrefs.edit()
                                .remove(cacheKey)
                                .remove(obsoleteCacheKey)
                                .remove(legacyCacheKey)
                                .apply()
                        }
                        translationMessage.value = "در حال آماده‌سازی ترجمه فارسی…"
                        val sourceLines = sourceText.replace("\r\n", "\n").replace('\r', '\n')
                            .split('\n')
                        val translationResult =
                            LyricsTranslationRepository.translateLinesToPersian(sourceLines)
                        when (val translation = translationResult) {
                            is LyricsTranslationResult.Translated -> {
                                if (mediaController?.currentMediaItem?.mediaId != mediaItem.mediaId) return@launch
                                translatedLyrics.value = translation.text
                                translatedLyricsIsManual.value = false
                                translationPrefs.edit().putString(cacheKey, translation.text).apply()
                                translationMessage.value = ""
                            }
                            LyricsTranslationResult.EmptyInput -> translationMessage.value = "متنی برای ترجمه وجود ندارد."
                            is LyricsTranslationResult.Failed -> translationMessage.value = translation.message
                        }
                    }
                }
                LyricsLookupResult.NotFound ->
                    lyricsMessage.value = "No lyrics found for this track."
                LyricsLookupResult.Instrumental ->
                    lyricsMessage.value = "This track is marked as instrumental."
                is LyricsLookupResult.Failed ->
                    lyricsMessage.value = result.message
            }
        }
    }

    private fun retryTranslationForCurrentTrack() {
        val mediaItem = mediaController?.currentMediaItem ?: return
        val trackId = mediaItem.mediaId.toLongOrNull() ?: return
        val track = tracks.firstOrNull { it.id == trackId } ?: return
        val record = lyricsRecord.value ?: return
        val timedSourceLines = record.syncedLyrics?.let { synced ->
            parseTimedLyrics(synced).map { it.text }
        }.orEmpty()
        val sourceText = timedSourceLines.joinToString("\n")
            .takeIf { it.isNotBlank() } ?: record.plainLyrics.orEmpty()
        if (sourceText.isBlank()) {
            translationMessage.value = "متنی برای ترجمه وجود ندارد."
            return
        }

        lyricsLookupJob?.cancel()
        translationMessage.value = "در حال آماده‌سازی ترجمه فارسی…"
        lyricsLookupJob = lifecycleScope.launch {
            val sourceLines = sourceText.replace("\r\n", "\n").replace('\r', '\n')
                .split('\n')
            val result = LyricsTranslationRepository.translateLinesToPersian(sourceLines)
            if (mediaController?.currentMediaItem?.mediaId != mediaItem.mediaId) return@launch
            val cacheKey = lyricsTranslationCacheKey(track.id, sourceText)
            val preferences = getSharedPreferences("DepusicLyricsTranslations", MODE_PRIVATE)
            when (result) {
                is LyricsTranslationResult.Translated -> {
                    translatedLyrics.value = result.text
                    translatedLyricsIsManual.value = false
                    preferences.edit().putString(cacheKey, result.text).apply()
                    translationMessage.value = ""
                }
                LyricsTranslationResult.EmptyInput ->
                    translationMessage.value = "متنی برای ترجمه وجود ندارد."
                is LyricsTranslationResult.Failed ->
                    translationMessage.value = result.message
            }
        }
    }

    private fun searchArtwork(album: String, artist: String) {
        artworkResults.clear()
        artworkSearchMessage.value = "Searching…"
        artworkSearchLoading.value = true
        lifecycleScope.launch {
            val results = withContext(Dispatchers.IO) {
                try { ArtworkRepository.search(album, artist) } catch (_: Exception) { emptyList() }
            }
            artworkResults.clear()
            artworkResults.addAll(results)
            artworkSearchLoading.value = false
            artworkSearchMessage.value = if (results.isEmpty()) "No matching covers found. Try another spelling."
                else "${results.size} results found."
        }
    }

    private fun useOnlineArtwork(albumId: Long, imageUrl: String) {
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                ArtworkRepository.saveSelectedArtwork(this@MainActivity, albumId, imageUrl)
            }
            if (saved) {
                AlbumArtworkCache.remove(albumId)
                artworkRevision.value++
                artworkSearchMessage.value = "Cover saved."
            } else artworkSearchMessage.value = "Could not save this cover. Try another result."
        }
    }

    private fun saveLocalArtwork(albumId: Long, uri: Uri) {
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                ArtworkRepository.saveLocalArtwork(this@MainActivity, albumId, uri)
            }
            if (saved) {
                AlbumArtworkCache.remove(albumId)
                artworkRevision.value++
                artworkSearchMessage.value = "Cover updated from your phone."
            } else artworkSearchMessage.value = "Could not use this image."
        }
    }

    private fun restoreArtwork(albumId: Long) {
        lifecycleScope.launch(Dispatchers.IO) {
            ArtworkRepository.removeSavedArtwork(this@MainActivity, albumId)
            withContext(Dispatchers.Main) {
                AlbumArtworkCache.remove(albumId)
                artworkRevision.value++
                artworkSearchMessage.value = "Original artwork restored."
            }
        }
    }

    private fun exportArtworkToGallery(albumId: Long, album: String, artist: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingGalleryExport = Triple(albumId, album, artist)
            galleryPermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        lifecycleScope.launch {
            val exported = withContext(Dispatchers.IO) {
                ArtworkRepository.exportSavedArtworkToGallery(
                    this@MainActivity, albumId, album, artist
                )
            }
            artworkSearchMessage.value = if (exported) {
                "Cover exported to Pictures/Depusic in your gallery."
            } else {
                "Could not export the cover. Select and save a cover first."
            }
        }
    }

    private fun audioPermission(): String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    private fun connectPlaybackService() {
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            try {
                mediaController = future.get()
                mediaController?.addListener(playerListener)
                mediaController?.shuffleModeEnabled = shuffleEnabled.value
                mediaController?.repeatMode = repeatMode.value
                mediaController?.setPlaybackSpeed(playbackSpeed.value)
                controllerReady.value = true
                nowPlaying.value = mediaController?.currentMediaItem
                    ?.mediaMetadata?.title?.toString() ?: "Nothing playing"
                isPlaying.value = mediaController?.isPlaying == true
                restorePlaybackStateIfReady()
            } catch (_: Exception) {
                controllerReady.value = false
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun removeFolderSource(uriString: String) {
        val uri = Uri.parse(uriString)
        val hasPersistedReadGrant = contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission
        }
        if (hasPersistedReadGrant) {
            try {
                contentResolver.releasePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {
            }
        }
        unavailableFolderSources.remove(uriString)
        val saved = getSharedPreferences("DepusicFolderSources", MODE_PRIVATE)
            .getStringSet("uris", emptySet()).orEmpty().toMutableSet()
        saved.remove(uriString)
        getSharedPreferences("DepusicFolderSources", MODE_PRIVATE)
            .edit().putStringSet("uris", saved).apply()
        folderSources.clear()
        folderSources.addAll(saved.sorted())
        loadLocalTracks()
    }

    private fun loadLocalTracks() {
        lastLibraryScanAt = System.currentTimeMillis()
        libraryScanMessage.value = "Scanning device audio…"
        val selectedFolderUris = folderSources.toList()
        libraryScanJob?.cancel()
        libraryScanJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val collected = mutableListOf<LocalTrack>()
                val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
                } else {
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                }
                val folderPathColumn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    MediaStore.MediaColumns.RELATIVE_PATH
                } else {
                    MediaStore.MediaColumns.DATA
                }
                val projection = arrayOf(
                    MediaStore.Audio.Media._ID,
                    MediaStore.Audio.Media.TITLE,
                    MediaStore.Audio.Media.ARTIST,
                    MediaStore.Audio.Media.ALBUM,
                    folderPathColumn,
                    MediaStore.Audio.Media.ALBUM_ID,
                    MediaStore.Audio.Media.DURATION,
                    MediaStore.MediaColumns.DISPLAY_NAME
                )
                val sort = "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC"
                var mediaStoreScanSucceeded = false
                val existingTrackKeys = mutableSetOf<String>()
                fun trackKey(folder: String, fileName: String): String =
                    (folder.trim('/') + "/" + fileName.trim('/'))
                        .lowercase().replace('\\\\', '/')

                val hasAudioPermission = ContextCompat.checkSelfPermission(
                    this@MainActivity, audioPermission()
                ) == PackageManager.PERMISSION_GRANTED

                // MediaStore is the fast, system-indexed source for the device music library.
                // A failed query must not prevent the independent SAF folder scan.
                if (hasAudioPermission) {
                    try {
                        val cursor = contentResolver.query(collection, projection, null, null, sort)
                        if (cursor != null) {
                            cursor.use {
                                mediaStoreScanSucceeded = true
                                val idCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                                val titleCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                                val artistCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                                val albumCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                                val folderCol = it.getColumnIndexOrThrow(folderPathColumn)
                                val albumIdCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
                                val durationCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                                val displayNameCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)

                                while (it.moveToNext()) {
                                    val rawFolder = it.getString(folderCol).orEmpty()
                                    val displayName = it.getString(displayNameCol).orEmpty()
                                    existingTrackKeys.add(trackKey(rawFolder, displayName))
                                    val id = it.getLong(idCol)
                                    val title = it.getString(titleCol)
                                        ?.takeIf { value -> value.isNotBlank() } ?: displayName.substringBeforeLast('.', displayName)
                                    val artist = it.getString(artistCol)
                                        ?.takeUnless { value -> value == "<unknown>" || value.isBlank() }
                                        ?: "Unknown artist"
                                    val album = it.getString(albumCol)
                                        ?.takeUnless { value -> value == "<unknown>" || value.isBlank() }
                                        ?: "Unknown album"
                                    val folder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                        rawFolder.trim('/')
                                    } else {
                                        rawFolder.substringBeforeLast('/')
                                            .removePrefix(android.os.Environment.getExternalStorageDirectory().absolutePath)
                                            .trim('/')
                                    }.ifBlank { "Unknown folder" }
                                    val uri = Uri.withAppendedPath(collection, id.toString())
                                    collected += LocalTrack(
                                        id, title, artist, album, folder,
                                        it.getLong(albumIdCol), it.getLong(durationCol), uri
                                    )
                                }
                            }
                        }
                    } catch (_: Exception) {
                        mediaStoreScanSucceeded = false
                    }
                }

                val existingUris = collected.mapTo(mutableSetOf()) { it.uri.toString() }
                val usedTrackIds = collected.mapTo(mutableSetOf()) { it.id }
                var folderScanComplete = true
                val shouldUseFolderFallback = !mediaStoreScanSucceeded || collected.isEmpty()

                if (shouldUseFolderFallback && selectedFolderUris.isNotEmpty()) {
                    val roots = selectedFolderUris.mapNotNull { source ->
                        try {
                            val treeUri = Uri.parse(source)
                            val root = DocumentFile.fromTreeUri(this@MainActivity, treeUri)
                                ?: return@mapNotNull null
                            val documentId = try {
                                DocumentsContract.getTreeDocumentId(treeUri)
                            } catch (_: Exception) {
                                ""
                            }
                            val rootPath = when {
                                documentId.startsWith("raw:", ignoreCase = true) ->
                                    documentId.removePrefix("raw:")
                                        .removePrefix(android.os.Environment.getExternalStorageDirectory().absolutePath)
                                        .trim('/')
                                ':' in documentId -> documentId.substringAfter(':').trim('/')
                                else -> root.name?.takeIf { it.isNotBlank() } ?: "Selected folder"
                            }.ifBlank { root.name?.takeIf { it.isNotBlank() } ?: "Selected folder" }
                            root to rootPath
                        } catch (_: Exception) {
                            null
                        }
                    }
                    if (roots.size != selectedFolderUris.size) folderScanComplete = false

                    val stack = ArrayDeque<Pair<DocumentFile, String>>()
                    roots.forEach { (root, rootPath) -> stack.add(root to rootPath) }
                    var scannedCount = 0
                    var visitedEntries = 0
                    while (stack.isNotEmpty()) {
                        if (scannedCount >= 5000 || visitedEntries >= 10000) {
                            folderScanComplete = false
                            break
                        }
                        val (directory, path) = stack.removeLast()
                        val children = try {
                            directory.listFiles()
                        } catch (_: Exception) {
                            folderScanComplete = false
                            continue
                        }
                        for (child in children) {
                            visitedEntries++
                            if (scannedCount >= 5000 || visitedEntries >= 10000) {
                                folderScanComplete = false
                                break
                            }
                            if (child.isDirectory) {
                                stack.add(child to "$path/${child.name ?: "Folder"}")
                            } else if (child.isFile) {
                                val name = child.name.orEmpty()
                                val extension = name.substringAfterLast('.', "").lowercase()
                                val isAudio = child.type.orEmpty().startsWith("audio/") ||
                                    extension in setOf(
                                        "mp3", "m4a", "aac", "flac", "ogg", "opus",
                                        "wav", "wma", "aiff", "aif", "amr", "3gp",
                                        "mp4", "mka", "mid", "midi"
                                    )
                                if (!isAudio) continue
                                val uri = child.uri
                                if (!existingUris.add(uri.toString())) continue
                                if (!existingTrackKeys.add(trackKey(path, name))) continue

                                scannedCount++
                                var title = name.substringBeforeLast('.', name)
                                var artist = "Unknown artist"
                                var album = "Unknown album"
                                var duration = 0L
                                val metadata = MediaMetadataRetriever()
                                try {
                                    metadata.setDataSource(this@MainActivity, uri)
                                    title = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                                        ?.takeIf { it.isNotBlank() } ?: title
                                    artist = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                                        ?.takeIf { it.isNotBlank() } ?: artist
                                    album = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                                        ?.takeIf { it.isNotBlank() } ?: album
                                    duration = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                                        ?.toLongOrNull() ?: 0L
                                } catch (_: Exception) {
                                } finally {
                                    try { metadata.release() } catch (_: Exception) {}
                                }

                                var stableId = -(uri.toString().hashCode().toLong().let { kotlin.math.abs(it) + 1L })
                                while (!usedTrackIds.add(stableId)) {
                                    stableId = if (stableId == Long.MIN_VALUE) -1L else stableId - 1L
                                }
                                collected += LocalTrack(stableId, title, artist, album, path, -1L, duration, uri)
                            }
                        }
                    }
                    if (stack.isNotEmpty()) folderScanComplete = false
                }

                val restoredItems = MissingTrackStore.loadRestored(this@MainActivity)
                if (!mediaStoreScanSucceeded && selectedFolderUris.isEmpty() && restoredItems.isEmpty()) {
                    return@withContext null
                }
                restoredItems.forEach { restored ->
                    if (collected.any { it.id == restored.id && it.uri != restored.uri }) return@forEach
                    val readable = try {
                        contentResolver.openInputStream(restored.uri)?.use { true } ?: false
                    } catch (_: Exception) {
                        false
                    }
                    if (!readable) return@forEach
                    collected.removeAll { it.uri == restored.uri }
                    collected.add(
                        LocalTrack(
                            restored.id, restored.title, restored.artist, restored.album,
                            "Restored files", -1L, restored.duration, restored.uri
                        )
                    )
                }

                val scanComplete = when {
                    mediaStoreScanSucceeded && !shouldUseFolderFallback -> true
                    mediaStoreScanSucceeded && shouldUseFolderFallback -> folderScanComplete
                    else -> selectedFolderUris.isNotEmpty() && folderScanComplete
                }
                collected.sortedBy { it.title.lowercase() } to scanComplete
            }

            if (result != null) {
                val tracksFound = result.first
                val scanComplete = result.second
                libraryScanMessage.value = when {
                    tracksFound.isNotEmpty() && scanComplete -> "Scan complete · ${tracksFound.size} audio files found."
                    tracksFound.isNotEmpty() -> "Found ${tracksFound.size} files. Some folders could not be read; missing-file detection was paused."
                    scanComplete -> "Scan complete · no audio files found. Check that music access is allowed and files are stored locally."
                    else -> "No files could be confirmed. Check audio permission and selected-folder access, then rescan."
                }
                val hasAudioAccess = ContextCompat.checkSelfPermission(
                    this@MainActivity, audioPermission()
                ) == PackageManager.PERMISSION_GRANTED
                val sourceSignature = buildString {
                    append("audio=").append(hasAudioAccess)
                    selectedFolderUris.sorted().forEach { append("|folder=").append(it) }
                }
                // An incomplete scan may still contribute playable tracks, but must never
                // overwrite the last complete snapshot or create false "missing" entries.
                val updatedMissing = if (scanComplete) {
                    MissingTrackStore.update(this@MainActivity, tracksFound, sourceSignature)
                } else {
                    MissingTrackStore.load(this@MainActivity)
                }
                tracks.clear()
                tracks.addAll(tracksFound)
                missingTracks.clear()
                missingTracks.addAll(updatedMissing)
                restorePlaybackStateIfReady()
            } else {
                libraryScanMessage.value = "Scan could not complete. Check music permission and selected folders."
            }
        }
    }

    private fun restorePlaybackStateIfReady() {
        if (playbackRestoreAttempted) return
        val controller = mediaController ?: return
        if (tracks.isEmpty()) return
        val prefs = getSharedPreferences("DepusicPlaybackSettings", MODE_PRIVATE)
        val savedQueueJson = prefs.getString("resumeQueueUris", null)
        if (savedQueueJson.isNullOrBlank()) {
            playbackRestoreAttempted = true
            return
        }
        try {
            val savedUris = JSONArray(savedQueueJson)
            val restoredTracks = mutableListOf<LocalTrack>()
            for (index in 0 until savedUris.length()) {
                val uri = savedUris.optString(index)
                tracks.firstOrNull { it.uri.toString() == uri }?.let { track ->
                    if (restoredTracks.none { it.uri == track.uri }) restoredTracks.add(track)
                }
            }
            if (restoredTracks.isEmpty()) {
                playbackRestoreAttempted = true
                return
            }
            val savedCurrentUri = prefs.getString("resumeCurrentUri", null)
            val currentIndex = restoredTracks.indexOfFirst { it.uri.toString() == savedCurrentUri }
                .takeIf { it >= 0 } ?: 0
            val savedPosition = prefs.getLong("resumePositionMs", 0L).coerceAtLeast(0L)
            val selectedTrack = restoredTracks[currentIndex]
            val safePosition = if (selectedTrack.duration > 0L) {
                savedPosition.coerceAtMost((selectedTrack.duration - 1000L).coerceAtLeast(0L))
            } else savedPosition
            queue.clear()
            queue.addAll(restoredTracks)
            controller.setMediaItems(restoredTracks.map { mediaItem(it) }, currentIndex, safePosition)
            controller.prepare()
            controller.pause()
            currentQueueIndex.value = currentIndex
            currentTrackId.value = selectedTrack.id
            currentPosition.value = safePosition
            totalDuration.value = selectedTrack.duration
            nowPlaying.value = selectedTrack.title
            isPlaying.value = false
            playbackRestoreAttempted = true
        } catch (_: Exception) {
            playbackRestoreAttempted = true
        }
    }

    private fun clearSavedPlaybackState() {
        getSharedPreferences("DepusicPlaybackSettings", MODE_PRIVATE).edit()
            .remove("resumeQueueUris")
            .remove("resumeCurrentUri")
            .remove("resumePositionMs")
            .apply()
    }

    private fun savePlaybackState() {
        val controller = mediaController ?: return
        if (controller.mediaItemCount <= 0 || queue.isEmpty()) return
        val currentUri = controller.currentMediaItem?.localConfiguration?.uri?.toString() ?: return
        val queueUris = JSONArray()
        queue.forEach { queueUris.put(it.uri.toString()) }
        getSharedPreferences("DepusicPlaybackSettings", MODE_PRIVATE).edit()
            .putString("resumeQueueUris", queueUris.toString())
            .putString("resumeCurrentUri", currentUri)
            .putLong("resumePositionMs", controller.currentPosition.coerceAtLeast(0L))
            .apply()
    }

    private fun mediaItem(track: LocalTrack): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .build()
        return MediaItem.Builder()
            .setMediaId(track.id.toString())
            .setUri(track.uri)
            .setMediaMetadata(metadata)
            .build()
    }

    private fun playTrack(track: LocalTrack) {
        val controller = mediaController ?: return
        val index = tracks.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        val orderedTracks = tracks.toList()
        queue.clear()
        queue.addAll(orderedTracks)
        controller.setMediaItems(orderedTracks.map { mediaItem(it) }, index, 0L)
        controller.prepare()
        controller.play()
        currentQueueIndex.value = index
        nowPlaying.value = track.title
    }

    private fun addToQueue(track: LocalTrack) {
        val controller = mediaController ?: return
        val wasEmpty = controller.mediaItemCount == 0
        controller.addMediaItem(mediaItem(track))
        queue.add(track)
        if (wasEmpty) {
            controller.prepare()
            controller.play()
        }
    }

    private fun playQueueItem(index: Int) {
        val controller = mediaController ?: return
        if (index !in 0 until controller.mediaItemCount) return
        controller.seekTo(index, 0L)
        controller.play()
    }

    private fun removeQueueItem(index: Int) {
        val controller = mediaController ?: return
        if (index !in 0 until controller.mediaItemCount) return
        controller.removeMediaItem(index)
        if (index in queue.indices) queue.removeAt(index)
        if (controller.mediaItemCount == 0) {
            clearSavedPlaybackState()
            nowPlaying.value = "Nothing playing"
            isPlaying.value = false
            currentPosition.value = 0L
            totalDuration.value = 0L
            currentQueueIndex.value = -1
            currentTrackId.value = null
        }
    }

    private fun moveQueueItem(from: Int, to: Int) {
        val controller = mediaController ?: return
        if (from !in queue.indices || to !in queue.indices || from == to) return
        controller.moveMediaItem(from, to)
        val moved = queue.removeAt(from)
        queue.add(to, moved)
        currentQueueIndex.value = controller.currentMediaItemIndex
    }

    private fun clearQueue() {
        mediaController?.clearMediaItems()
        clearSavedPlaybackState()
        queue.clear()
        nowPlaying.value = "Nothing playing"
        isPlaying.value = false
        currentPosition.value = 0L
        totalDuration.value = 0L
        currentQueueIndex.value = -1
    }

    private fun createPlaylist(name: String) {
        val cleanName = name.trim().take(50)
        if (cleanName.isBlank() || playlists.any { it.name.equals(cleanName, true) }) return
        playlists.add(SavedPlaylist(UUID.randomUUID().toString(), cleanName, emptyList()))
        PlaylistStore(this).save(playlists)
    }

    private fun addTrackToPlaylist(track: LocalTrack, playlistId: String) {
        val index = playlists.indexOfFirst { it.id == playlistId }
        if (index < 0) return
        val playlist = playlists[index]
        if (track.id !in playlist.trackIds) {
            playlists[index] = playlist.copy(trackIds = playlist.trackIds + track.id)
            PlaylistStore(this).save(playlists)
        }
    }

    private fun playPlaylist(playlist: SavedPlaylist) {
        val controller = mediaController ?: return
        val selected = playlist.trackIds.mapNotNull { id -> tracks.firstOrNull { it.id == id } }
        val unavailableCount = playlist.trackIds.size - selected.size
        if (selected.isEmpty()) {
            playlistPlaybackNotice.value = "None of the tracks in “${playlist.name}” are currently available. Restore missing files or rescan your music folders."
            return
        }
        if (unavailableCount > 0) {
            playlistPlaybackNotice.value = "${selected.size} tracks will play. $unavailableCount saved playlist entries are currently unavailable; they have not been removed."
        } else {
            playlistPlaybackNotice.value = ""
        }
        queue.clear()
        queue.addAll(selected)
        controller.setMediaItems(selected.map { mediaItem(it) }, 0, 0L)
        controller.prepare()
        controller.play()
        currentQueueIndex.value = 0
        nowPlaying.value = selected.first().title
    }

    private fun toggleFavorite(trackId: Long) {
        if (trackId in favorites) favorites.remove(trackId)
        else favorites.add(trackId)
        FavoritesStore(this).save(favorites)
    }

    private fun deletePlaylist(playlist: SavedPlaylist) {
        playlists.removeAll { it.id == playlist.id }
        PlaylistStore(this).save(playlists)
    }

    private fun togglePlayback() {
        val controller = mediaController ?: return
        if (controller.isPlaying) controller.pause()
        else if (controller.mediaItemCount > 0) controller.play()
    }

    private fun toggleShuffle() {
        val enabled = !shuffleEnabled.value
        shuffleEnabled.value = enabled
        mediaController?.shuffleModeEnabled = enabled
        getSharedPreferences("DepusicPlaybackSettings", MODE_PRIVATE)
            .edit().putBoolean("shuffleEnabled", enabled).apply()
    }

    private fun cycleRepeatMode() {
        val nextMode = when (repeatMode.value) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ONE
            Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_ALL
            else -> Player.REPEAT_MODE_OFF
        }
        repeatMode.value = nextMode
        mediaController?.repeatMode = nextMode
        getSharedPreferences("DepusicPlaybackSettings", MODE_PRIVATE)
            .edit().putInt("repeatMode", nextMode).apply()
    }

    private fun cyclePlaybackSpeed() {
        val speeds = listOf(0.75f, 1f, 1.25f, 1.5f, 2f)
        val currentIndex = speeds.indexOf(playbackSpeed.value).takeIf { it >= 0 } ?: 1
        val nextSpeed = speeds[(currentIndex + 1) % speeds.size]
        playbackSpeed.value = nextSpeed
        mediaController?.setPlaybackSpeed(nextSpeed)
        getSharedPreferences("DepusicPlaybackSettings", MODE_PRIVATE)
            .edit().putFloat("playbackSpeed", nextSpeed).apply()
    }

    private fun startSleepTimer(minutes: Int) {
        if (minutes !in listOf(15, 30, 45, 60)) return
        val deadline = System.currentTimeMillis() + minutes * 60_000L
        getSharedPreferences("DepusicPlaybackSettings", MODE_PRIVATE).edit()
            .putLong("sleepTimerDeadline", deadline).apply()
        runSleepTimerUntil(deadline)
    }

    private fun resumeSleepTimer() {
        val deadline = getSharedPreferences("DepusicPlaybackSettings", MODE_PRIVATE)
            .getLong("sleepTimerDeadline", 0L)
        if (deadline > System.currentTimeMillis()) runSleepTimerUntil(deadline)
        else cancelSleepTimer()
    }

    private fun runSleepTimerUntil(deadline: Long) {
        sleepTimerJob?.cancel()
        sleepTimerJob = lifecycleScope.launch {
            while (true) {
                val remaining = ((deadline - System.currentTimeMillis()).coerceAtLeast(0L) + 999L) / 1000L
                sleepTimerRemainingSeconds.value = remaining
                if (remaining <= 0L) break
                delay(1000L)
            }
            mediaController?.pause()
            sleepTimerRemainingSeconds.value = 0L
            getSharedPreferences("DepusicPlaybackSettings", MODE_PRIVATE).edit()
                .remove("sleepTimerDeadline").apply()
        }
    }

    private fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        sleepTimerRemainingSeconds.value = 0L
        getSharedPreferences("DepusicPlaybackSettings", MODE_PRIVATE).edit()
            .remove("sleepTimerDeadline").apply()
    }

    private fun skipNext() {
        val controller = mediaController ?: return
        if (controller.hasNextMediaItem()) controller.seekToNextMediaItem()
    }

    private fun skipPrevious() {
        val controller = mediaController ?: return
        if (controller.currentPosition > 3000L) controller.seekTo(0L)
        else if (controller.hasPreviousMediaItem()) controller.seekToPreviousMediaItem()
    }

    override fun onStop() {
        savePlaybackState()
        super.onStop()
    }

    override fun onDestroy() {
        savePlaybackState()
        mediaController?.removeListener(playerListener)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        mediaController = null
        super.onDestroy()
    }
}

@Composable
private fun DepusicApp(
    tracks: List<LocalTrack>,
    missingTracks: List<MissingTrack>,
    hiddenTrackUris: List<String>,
    onHideTrack: (LocalTrack) -> Unit,
    onRestoreHiddenTrack: (LocalTrack) -> Unit,
    onRemoveMissingTrack: (Uri) -> Unit,
    onRestoreMissingTrack: (Uri) -> Unit,
    missingRestoreMessage: String,
    libraryScanMessage: String,
    playlistPlaybackNotice: String,
    onDismissPlaylistNotice: () -> Unit,
    backupMessage: String,
    onCreateBackup: () -> Unit,
    onRestoreBackup: () -> Unit,
    queue: List<LocalTrack>,
    playlists: List<SavedPlaylist>,
    favorites: List<Long>,
    currentTrackId: Long?,
    lyricsRecord: LyricsRecord?,
    translatedLyrics: String?,
    translationMessage: String,
    onRetryTranslation: () -> Unit,
    translationIsManual: Boolean,
    onSaveTranslation: (String) -> Unit,
    onResetTranslation: () -> Unit,
    lyricsMessage: String,
    lyricsDisplayMode: String,
    onLyricsDisplayModeChange: (String) -> Unit,
    lyricsActiveColor: Color,
    lyricsInactiveColor: Color,
    onLyricsActiveColorChange: (Color) -> Unit,
    onLyricsInactiveColorChange: (Color) -> Unit,
    nowPlaying: String,
    isPlaying: Boolean,
    shuffleEnabled: Boolean,
    repeatMode: Int,
    playbackSpeed: Float,
    sleepTimerRemainingSeconds: Long,
    onStartSleepTimer: (Int) -> Unit,
    onCancelSleepTimer: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeatMode: () -> Unit,
    onCyclePlaybackSpeed: () -> Unit,
    position: Long,
    duration: Long,
    currentQueueIndex: Int,
    onPlay: (LocalTrack) -> Unit,
    onAddToQueue: (LocalTrack) -> Unit,
    onPlayQueueItem: (Int) -> Unit,
    onRemoveQueueItem: (Int) -> Unit,
    onMoveQueueItem: (Int, Int) -> Unit,
    onClearQueue: () -> Unit,
    onCreatePlaylist: (String) -> Unit,
    onAddToPlaylist: (LocalTrack, String) -> Unit,
    onPlayPlaylist: (SavedPlaylist) -> Unit,
    onDeletePlaylist: (SavedPlaylist) -> Unit,
    onToggleFavorite: (Long) -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSeek: (Long) -> Unit,
    onScan: () -> Unit,
    permissionGranted: () -> Boolean,
    onPermissionResult: (Boolean) -> Unit,
    controllerReady: Boolean,
    artworkResults: List<ArtworkResult>,
    artworkSearchLoading: Boolean,
    artworkSearchMessage: String,
    artworkRevision: Int,
    folderSources: List<String>,
    unavailableFolderSources: List<String>,
    onSelectFolder: () -> Unit,
    onRemoveFolder: (String) -> Unit,
    onSearchArtwork: (String, String) -> Unit,
    onUseOnlineArtwork: (Long, String) -> Unit,
    onSaveLocalArtwork: (Long, Uri) -> Unit,
    onRestoreArtwork: (Long) -> Unit,
    onExportArtwork: (Long, String, String) -> Unit
) {
    var selectedTab by remember { mutableStateOf(0) }
    var hasPermission by remember { mutableStateOf(permissionGranted()) }
    var showQueue by remember { mutableStateOf(false) }
    var seekValue by remember(position) { mutableStateOf(position.toFloat()) }
    var showCreatePlaylist by remember { mutableStateOf(false) }
    var newPlaylistName by remember { mutableStateOf("") }
    var trackToAdd by remember { mutableStateOf<LocalTrack?>(null) }
    var trackDetails by remember { mutableStateOf<LocalTrack?>(null) }
    var playlistToDelete by remember { mutableStateOf<SavedPlaylist?>(null) }
    var showFavoritesOnly by remember { mutableStateOf(false) }
    var showMissingFiles by remember { mutableStateOf(false) }
    var showPotentialDuplicates by remember { mutableStateOf(false) }
    var showHiddenTracks by remember { mutableStateOf(false) }
    var showRestoreBackupConfirm by remember { mutableStateOf(false) }
    var libraryQuery by remember { mutableStateOf("") }
    var librarySort by remember { mutableStateOf(0) }
    var artistViewMode by remember { mutableStateOf(0) }
    var libraryCategory by remember { mutableStateOf("Songs") }
    var selectedLibraryGroup by remember { mutableStateOf<String?>(null) }
    var selectedFolderPath by remember { mutableStateOf("") }
    var selectedArtistAlbum by remember { mutableStateOf<String?>(null) }
    var artworkAlbum by remember { mutableStateOf<LocalTrack?>(null) }
    var editingLyricsColor by remember { mutableStateOf<String?>(null) }

    val localArtworkPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val target = artworkAlbum
        if (uri != null && target != null) onSaveLocalArtwork(target.albumId, uri)
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasPermission = granted
        onPermissionResult(granted)
    }
    val permissionContext = LocalContext.current
    LaunchedEffect(Unit) {
        val prefs = permissionContext.getSharedPreferences("DepusicPermissions", Context.MODE_PRIVATE)
        val alreadyRequested = prefs.getBoolean("audioPermissionRequested", false)
        if (!hasPermission && !alreadyRequested) {
            prefs.edit().putBoolean("audioPermissionRequested", true).apply()
            permissionLauncher.launch(
                if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
                else Manifest.permission.READ_EXTERNAL_STORAGE
            )
        }
    }
    val tabs = listOf("Home", "Library", "Playlists", "Settings")
    val hiddenUriSet = remember(hiddenTrackUris) { hiddenTrackUris.toSet() }
    val libraryTracks = remember(tracks, hiddenUriSet) {
        tracks.filterNot { it.uri.toString() in hiddenUriSet }
    }
    val hiddenTracks = remember(tracks, hiddenUriSet) {
        tracks.filter { it.uri.toString() in hiddenUriSet }
    }
    var potentialDuplicateGroups by remember { mutableStateOf(emptyList<List<LocalTrack>>()) }
    LaunchedEffect(libraryTracks, showPotentialDuplicates) {
        if (showPotentialDuplicates) {
            potentialDuplicateGroups = withContext(Dispatchers.Default) {
                detectPotentialDuplicateGroups(libraryTracks)
            }
        } else {
            potentialDuplicateGroups = emptyList()
        }
    }
    var exactDuplicateGroups by remember(tracks.map { it.id }) {
        mutableStateOf(emptyList<List<LocalTrack>>())
    }
    var exactDuplicateMessage by remember(tracks.map { it.id }) { mutableStateOf("") }
    var audioStreamDuplicateGroups by remember(tracks.map { it.id }) {
        mutableStateOf(emptyList<List<LocalTrack>>())
    }
    var audioStreamMessage by remember(tracks.map { it.id }) { mutableStateOf("") }
    var isVerifyingDuplicates by remember { mutableStateOf(false) }
    var isCheckingAudioStreams by remember { mutableStateOf(false) }
    var isCheckingApproximateAudio by remember { mutableStateOf(false) }
    var approximateAudioGroups by remember(tracks.map { it.id }) {
        mutableStateOf(emptyList<List<LocalTrack>>())
    }
    var approximateAudioMessage by remember(tracks.map { it.id }) { mutableStateOf("") }
    val duplicateScope = rememberCoroutineScope()
    val duplicateContext = LocalContext.current
    val normalizedLibraryQuery = remember(libraryQuery) { libraryQuery.trim() }
    val filteredTracks = remember(libraryTracks, favorites, showFavoritesOnly, normalizedLibraryQuery, selectedTab) {
        if (selectedTab != 1) emptyList() else libraryTracks.filter { track ->
            (!showFavoritesOnly || track.id in favorites) &&
                (normalizedLibraryQuery.isBlank() ||
                    track.title.contains(normalizedLibraryQuery, ignoreCase = true) ||
                    track.artist.contains(normalizedLibraryQuery, ignoreCase = true) ||
                    track.album.contains(normalizedLibraryQuery, ignoreCase = true) ||
                    track.folder.contains(normalizedLibraryQuery, ignoreCase = true))
        }
    }
    val visibleTracks = remember(filteredTracks, librarySort, selectedTab) {
        if (selectedTab != 1) emptyList() else when (librarySort) {
            1 -> filteredTracks.sortedBy { it.artist.lowercase() }
            2 -> filteredTracks.sortedByDescending { it.duration }
            else -> filteredTracks.sortedBy { it.title.lowercase() }
        }
    }
    val sortLabel = when (librarySort) {
        1 -> "Artist"
        2 -> "Longest"
        else -> "Title"
    }
    val libraryGroups = remember(visibleTracks, libraryCategory, selectedTab) {
        if (selectedTab != 1) emptyMap() else when (libraryCategory) {
            "Albums" -> visibleTracks.groupBy { it.album }.toSortedMap(String.CASE_INSENSITIVE_ORDER)
            "Artists" -> visibleTracks.groupBy { it.artist }.toSortedMap(String.CASE_INSENSITIVE_ORDER)
            "Folders" -> visibleTracks.groupBy { it.folder }.toSortedMap(String.CASE_INSENSITIVE_ORDER)
            else -> emptyMap()
        }
    }
    val selectedGroupTracks = remember(selectedLibraryGroup, libraryGroups) {
        selectedLibraryGroup?.let { libraryGroups[it].orEmpty() }.orEmpty()
    }
    val folderPrefix = if (selectedFolderPath.isBlank()) "" else "$selectedFolderPath/"
    val childFolders = remember(visibleTracks, libraryCategory, folderPrefix) {
        if (libraryCategory == "Folders") {
            visibleTracks.mapNotNull { track ->
                val path = track.folder.trim('/')
                if (!path.startsWith(folderPrefix, ignoreCase = true)) null
                else {
                    val remainder = path.substring(folderPrefix.length)
                    remainder.substringBefore('/').takeIf { it.isNotBlank() }
                        ?.let { folderPrefix + it }
                }
            }.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
        } else emptyList()
    }
    val directFolderTracks = remember(visibleTracks, libraryCategory, selectedFolderPath) {
        if (libraryCategory == "Folders") {
            visibleTracks.filter { it.folder.trim('/').equals(selectedFolderPath.trim('/'), ignoreCase = true) }
        } else emptyList()
    }
    val childFolderTrackCounts = remember(visibleTracks, childFolders) {
        childFolders.associateWith { path ->
            visibleTracks.count {
                val trackPath = it.folder.trim('/')
                trackPath.equals(path, ignoreCase = true) ||
                    trackPath.startsWith("$path/", ignoreCase = true)
            }
        }
    }
    val libraryGroupEntries = remember(libraryGroups) { libraryGroups.toList() }
    val artistGridRows = remember(libraryGroups) { libraryGroups.toList().chunked(2) }
    val artistAlbumGroups = remember(libraryCategory, selectedLibraryGroup, selectedGroupTracks) {
        if (libraryCategory == "Artists" && selectedLibraryGroup != null) {
            selectedGroupTracks.groupBy { it.album }.toSortedMap(String.CASE_INSENSITIVE_ORDER)
        } else emptyMap()
    }
    val artistTracksToShow = remember(selectedArtistAlbum, artistAlbumGroups, selectedGroupTracks) {
        selectedArtistAlbum?.let { artistAlbumGroups[it].orEmpty() } ?: selectedGroupTracks
    }
    val artistAlbumEntries = remember(artistAlbumGroups) { artistAlbumGroups.toList() }
    val safeDuration = duration.coerceAtLeast(0L)
    val progress = if (safeDuration > 0) {
        position.coerceIn(0L, safeDuration).toFloat()
    } else 0f

    MaterialTheme {
        androidx.compose.material3.Scaffold(
            containerColor = Ink,
            bottomBar = {
                NavigationBar(containerColor = Panel) {
                    tabs.forEachIndexed { index, title ->
                        NavigationBarItem(
                            selected = selectedTab == index,
                            onClick = { selectedTab = index },
                            icon = {},
                            label = {
                                Text(title, color = if (selectedTab == index) Gold else Muted)
                            }
                        )
                    }
                }
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Ink)
                    .padding(padding)
                    .padding(horizontal = 20.dp, vertical = 20.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("DEPUSIC", color = Gold, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                    Text("Music for every mood", color = Muted, fontSize = 11.sp)
                }

                Spacer(Modifier.height(26.dp))
                Text(tabs[selectedTab], color = MainText, fontSize = 29.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(16.dp))

                artworkAlbum?.let { targetAlbum ->
                    var searchAlbum by remember(targetAlbum.id) { mutableStateOf(targetAlbum.album) }
                    var searchArtist by remember(targetAlbum.id) { mutableStateOf(targetAlbum.artist) }
                    AlertDialog(
                        onDismissRequest = { artworkAlbum = null },
                        title = { Text("Manage album cover", color = MainText) },
                        text = {
                            Column {
                                Text(targetAlbum.album, color = Gold, fontWeight = FontWeight.SemiBold)
                                OutlinedTextField(value = searchAlbum, onValueChange = { searchAlbum = it },
                                    label = { Text("Album") }, singleLine = true, colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = MainText,
                            unfocusedTextColor = MainText,
                            disabledTextColor = Muted,
                            cursorColor = Gold,
                            focusedBorderColor = Gold,
                            unfocusedBorderColor = Muted,
                            focusedLabelColor = Gold,
                            unfocusedLabelColor = Muted
                        ))
                                OutlinedTextField(value = searchArtist, onValueChange = { searchArtist = it },
                                    label = { Text("Artist") }, singleLine = true, colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = MainText,
                            unfocusedTextColor = MainText,
                            disabledTextColor = Muted,
                            cursorColor = Gold,
                            focusedBorderColor = Gold,
                            unfocusedBorderColor = Muted,
                            focusedLabelColor = Gold,
                            unfocusedLabelColor = Muted
                        ))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(onClick = { onSearchArtwork(searchAlbum, searchArtist) }) {
                                        Text(if (artworkSearchLoading) "Searching…" else "Find online", color = Gold)
                                    }
                                    TextButton(onClick = { localArtworkPicker.launch(arrayOf("image/*")) }) {
                                        Text("Choose from phone", color = Gold)
                                    }
                                }
                                Text(artworkSearchMessage, color = Muted, fontSize = 12.sp)
                                TextButton(
                                    onClick = {
                                        onExportArtwork(
                                            targetAlbum.albumId,
                                            targetAlbum.album,
                                            targetAlbum.artist
                                        )
                                    }
                                ) {
                                    Text("Save selected cover to phone gallery", color = Gold)
                                }
                                if (artworkResults.isNotEmpty()) {
                                    LazyColumn(modifier = Modifier.height(250.dp)) {
                                        itemsIndexed(artworkResults) { _, result ->
                                            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp),
                                                verticalAlignment = Alignment.CenterVertically) {
                                                ArtworkPreview(result.imageUrl, Modifier.size(58.dp))
                                                Spacer(Modifier.size(10.dp))
                                                Column(Modifier.weight(1f)) {
                                                    Text(result.title, color = MainText, fontSize = 13.sp)
                                                    Text(result.artist, color = Muted, fontSize = 11.sp)
                                                }
                                                TextButton(onClick = {
                                                    onUseOnlineArtwork(targetAlbum.albumId, result.imageUrl)
                                                }) { Text("Use", color = Gold) }
                                            }
                                        }
                                    }
                                }
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { artworkAlbum = null }) { Text("Done", color = Gold) }
                        },
                        dismissButton = {
                            Row {
                                TextButton(onClick = { onRestoreArtwork(targetAlbum.albumId) }) {
                                    Text("Restore original", color = Muted)
                                }
                                TextButton(onClick = { artworkAlbum = null }) { Text("Close", color = MainText) }
                            }
                        },
                        containerColor = Panel
                    )
                }

                if (showCreatePlaylist) {
                    AlertDialog(
                        onDismissRequest = { showCreatePlaylist = false },
                        title = { Text("New playlist", color = MainText) },
                        text = {
                            OutlinedTextField(
                                value = newPlaylistName,
                                onValueChange = { newPlaylistName = it.take(50) },
                                label = { Text("Playlist name") },
                                singleLine = true,
                                colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = MainText,
                            unfocusedTextColor = MainText,
                            disabledTextColor = Muted,
                            cursorColor = Gold,
                            focusedBorderColor = Gold,
                            unfocusedBorderColor = Muted,
                            focusedLabelColor = Gold,
                            unfocusedLabelColor = Muted
                        )
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                onCreatePlaylist(newPlaylistName)
                                newPlaylistName = ""
                                showCreatePlaylist = false
                            }) { Text("Create", color = Gold) }
                        },
                        dismissButton = {
                            TextButton(onClick = { showCreatePlaylist = false }) { Text("Cancel") }
                        },
                        containerColor = Panel
                    )
                }
                editingLyricsColor?.let { target ->
                    LyricsColorPickerDialog(
                        title = if (target == "active") "Active lyric color" else "Inactive lyric color",
                        initialColor = if (target == "active") lyricsActiveColor else lyricsInactiveColor,
                        onDismiss = { editingLyricsColor = null },
                        onApply = { selectedColor ->
                            if (target == "active") onLyricsActiveColorChange(selectedColor)
                            else onLyricsInactiveColorChange(selectedColor)
                            editingLyricsColor = null
                        }
                    )
                }
                if (showRestoreBackupConfirm) {
                    AlertDialog(
                        onDismissRequest = { showRestoreBackupConfirm = false },
                        title = { Text("Replace saved data?", color = MainText) },
                        text = {
                            Text(
                                "Restoring a backup replaces the current favorites, playlists, hidden-track list and missing-file records on this device. This cannot be undone from Depusic. Continue only if you trust this backup.",
                                color = Muted
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                showRestoreBackupConfirm = false
                                onRestoreBackup()
                            }) { Text("Choose backup", color = Gold) }
                        },
                        dismissButton = {
                            TextButton(onClick = { showRestoreBackupConfirm = false }) {
                                Text("Cancel", color = MainText)
                            }
                        },
                        containerColor = Panel
                    )
                }
                if (playlistPlaybackNotice.isNotBlank()) {
                    AlertDialog(
                        onDismissRequest = onDismissPlaylistNotice,
                        title = { Text("Playlist playback", color = MainText) },
                        text = { Text(playlistPlaybackNotice, color = Muted) },
                        confirmButton = {
                            TextButton(onClick = onDismissPlaylistNotice) { Text("OK", color = Gold) }
                        },
                        containerColor = Panel
                    )
                }
                playlistToDelete?.let { selectedPlaylist ->
                    AlertDialog(
                        onDismissRequest = { playlistToDelete = null },
                        title = { Text("Delete playlist?", color = MainText) },
                        text = { Text("Delete \"${selectedPlaylist.name}\"? The audio files will not be deleted.", color = Muted) },
                        confirmButton = {
                            TextButton(onClick = {
                                onDeletePlaylist(selectedPlaylist)
                                playlistToDelete = null
                            }) { Text("Delete", color = Gold) }
                        },
                        dismissButton = {
                            TextButton(onClick = { playlistToDelete = null }) { Text("Cancel", color = MainText) }
                        },
                        containerColor = Panel
                    )
                }
                trackDetails?.let { selectedTrack ->
                    AlertDialog(
                        onDismissRequest = { trackDetails = null },
                        title = { Text("Track details", color = Gold) },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                                Text(selectedTrack.title, color = MainText, fontWeight = FontWeight.SemiBold)
                                DetailLine("Artist", selectedTrack.artist)
                                DetailLine("Album", selectedTrack.album)
                                DetailLine("Folder", selectedTrack.folder)
                                DetailLine("Duration", formatTime(selectedTrack.duration))
                                DetailLine("Media ID", selectedTrack.id.toString())
                                DetailLine("Source", "Audio stored on this device")
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { trackDetails = null }) {
                                Text("Close", color = Gold)
                            }
                        },
                        containerColor = Panel
                    )
                }
                trackToAdd?.let { selectedTrack ->
                    AlertDialog(
                        onDismissRequest = { trackToAdd = null },
                        title = { Text("Add to playlist", color = MainText) },
                        text = {
                            Column {
                                if (playlists.isEmpty()) Text("Create a playlist first.", color = Muted)
                                playlists.forEach { playlist ->
                                    Text(
                                        playlist.name + " (" + playlist.trackIds.size + ")",
                                        color = MainText,
                                        modifier = Modifier.fillMaxWidth().clickable {
                                            onAddToPlaylist(selectedTrack, playlist.id)
                                            trackToAdd = null
                                        }.padding(vertical = 10.dp)
                                    )
                                }
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { trackToAdd = null }) { Text("Close", color = Gold) }
                        },
                        containerColor = Panel
                    )
                }

                if (selectedTab == 0) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            color = Panel,
                            shape = RoundedCornerShape(20.dp)
                        ) {
                            Column(Modifier.padding(20.dp)) {
                                Text("Your music, your mood.", color = MainText, fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
                                Spacer(Modifier.height(6.dp))
                                Text("Your personal music space.", color = Muted, fontSize = 13.sp)
                                Spacer(Modifier.height(18.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(tracks.size.toString(), color = Gold, fontSize = 25.sp, fontWeight = FontWeight.Bold)
                                        Text("Songs", color = Muted, fontSize = 12.sp)
                                    }
                                    Column(Modifier.weight(1f)) {
                                        Text(favorites.size.toString(), color = Gold, fontSize = 25.sp, fontWeight = FontWeight.Bold)
                                        Text("Favorites", color = Muted, fontSize = 12.sp)
                                    }
                                    Column(Modifier.weight(1f)) {
                                        Text(playlists.size.toString(), color = Gold, fontSize = 25.sp, fontWeight = FontWeight.Bold)
                                        Text("Playlists", color = Muted, fontSize = 12.sp)
                                    }
                                }
                            }
                        }

                        Text("QUICK ACCESS", color = Gold, fontSize = 11.sp, letterSpacing = 1.4.sp)
                        Surface(
                            modifier = Modifier.fillMaxWidth().clickable { selectedTab = 1 },
                            color = Panel,
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Music Library", color = MainText, fontWeight = FontWeight.Medium)
                                    Text("Browse and play songs on this device", color = Muted, fontSize = 12.sp)
                                }
                                Text("→", color = Gold, fontSize = 20.sp)
                            }
                        }
                        Surface(
                            modifier = Modifier.fillMaxWidth().clickable {
                                showFavoritesOnly = true
                                selectedTab = 1
                            },
                            color = Panel,
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Favorites", color = MainText, fontWeight = FontWeight.Medium)
                                    Text("Your saved tracks", color = Muted, fontSize = 12.sp)
                                }
                                Text("♥", color = Gold, fontSize = 20.sp)
                            }
                        }
                        Surface(
                            modifier = Modifier.fillMaxWidth().clickable { selectedTab = 2 },
                            color = Panel,
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Playlists", color = MainText, fontWeight = FontWeight.Medium)
                                    Text("Organize your music your way", color = Muted, fontSize = 12.sp)
                                }
                                Text("→", color = Gold, fontSize = 20.sp)
                            }
                        }
                        if (!hasPermission) {
                            Text(
                                "Allow music access in Library to scan songs stored on this device.",
                                color = Muted,
                                fontSize = 12.sp
                            )
                        }
                    }
                } else if (selectedTab == 1) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                if (showFavoritesOnly) "${visibleTracks.size} favorite tracks" else "${libraryTracks.size} local tracks",
                                color = Muted,
                                fontSize = 12.sp
                            )
                            if (libraryScanMessage.isNotBlank()) {
                                Text(libraryScanMessage, color = Muted, fontSize = 10.sp, maxLines = 2)
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (showFavoritesOnly) "All songs" else "Favorites (${favorites.size})",
                                color = Gold,
                                fontSize = 11.sp,
                                modifier = Modifier.clickable { showFavoritesOnly = !showFavoritesOnly }.padding(end = 8.dp)
                            )
                            val hasSelectedFolderAccess = folderSources.any { it !in unavailableFolderSources }
                            Button(onClick = {
                                if (hasPermission || hasSelectedFolderAccess) onScan()
                                else permissionLauncher.launch(
                                    if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
                                    else Manifest.permission.READ_EXTERNAL_STORAGE
                                )
                            }) {
                                Text(if (hasPermission || hasSelectedFolderAccess) "Rescan" else "Allow music access")
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (showMissingFiles || showPotentialDuplicates || showHiddenTracks) "‹ Back to library"
                            else "Missing files (" + missingTracks.size + ")",
                            color = Gold,
                            fontSize = 12.sp,
                            modifier = Modifier.clickable {
                                if (showMissingFiles || showPotentialDuplicates || showHiddenTracks) {
                                    showMissingFiles = false
                                    showPotentialDuplicates = false
                                    showHiddenTracks = false
                                } else {
                                    showMissingFiles = true
                                    showPotentialDuplicates = false
                                    showFavoritesOnly = false
                                }
                            }.padding(vertical = 7.dp)
                        )
                        if (!showMissingFiles && !showPotentialDuplicates && !showHiddenTracks) {
                            Text(
                                "Hidden from library (" + hiddenTrackUris.size + ")",
                                color = Gold,
                                fontSize = 12.sp,
                                modifier = Modifier.clickable {
                                    showHiddenTracks = true
                                    showMissingFiles = false
                                    showPotentialDuplicates = false
                                    showFavoritesOnly = false
                                }.padding(vertical = 7.dp)
                            )
                            Text(
                                "Potential duplicates (" + potentialDuplicateGroups.size + ")",
                                color = Gold,
                                fontSize = 12.sp,
                                modifier = Modifier.clickable {
                                    showPotentialDuplicates = true
                                    showMissingFiles = false
                                    showFavoritesOnly = false
                                }.padding(vertical = 7.dp)
                            )
                        }
                    }
                    if (folderSources.isNotEmpty() && !showMissingFiles) {
                        val folderContext = LocalContext.current
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text("SELECTED FOLDERS", color = Gold, fontSize = 10.sp, letterSpacing = 1.1.sp)
                            folderSources.forEach { source ->
                                val isUnavailable = source in unavailableFolderSources
                                val folderLabel = try {
                                    DocumentFile.fromTreeUri(
                                        folderContext,
                                        Uri.parse(source)
                                    )?.name ?: "Selected folder"
                                } catch (_: Exception) {
                                    "Selected folder"
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("▰", color = Gold, fontSize = 14.sp)
                                    Text(
                                        folderLabel,
                                        color = if (isUnavailable) Color(0xFFE0A36A) else MainText,
                                        fontSize = 12.sp,
                                        modifier = Modifier.weight(1f).padding(start = 8.dp),
                                        maxLines = 1
                                    )
                                    if (isUnavailable) {
                                        Text(
                                            "Access lost — select again",
                                            color = Color(0xFFE0A36A),
                                            fontSize = 10.sp,
                                            modifier = Modifier.padding(end = 4.dp)
                                        )
                                    }
                                    Text(
                                        "Remove",
                                        color = Muted,
                                        fontSize = 11.sp,
                                        modifier = Modifier.clickable { onRemoveFolder(source) }.padding(6.dp)
                                    )
                                }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        Text(
                            "+ Select folders",
                            color = Gold,
                            fontSize = 12.sp,
                            modifier = Modifier.clickable { onSelectFolder() }.padding(vertical = 8.dp)
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = libraryQuery,
                        onValueChange = { libraryQuery = it; selectedLibraryGroup = null },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Search songs, artists, albums or folders") },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = MainText,
                            unfocusedTextColor = MainText,
                            disabledTextColor = Muted,
                            cursorColor = Gold,
                            focusedBorderColor = Gold,
                            unfocusedBorderColor = Muted,
                            focusedLabelColor = Gold,
                            unfocusedLabelColor = Muted
                        )
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            listOf("Songs", "Albums", "Artists", "Folders").forEach { category ->
                                Text(
                                    category,
                                    color = if (libraryCategory == category) Gold else Muted,
                                    fontSize = 12.sp,
                                    fontWeight = if (libraryCategory == category) FontWeight.Bold else FontWeight.Normal,
                                    modifier = Modifier.clickable {
                                        libraryCategory = category
                                        selectedLibraryGroup = null
                                        selectedFolderPath = ""
                                        selectedArtistAlbum = null
                                    }.padding(vertical = 8.dp)
                                )
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (libraryCategory == "Artists") {
                                Text(
                                    if (artistViewMode == 0) "Grid" else "List",
                                    color = Gold,
                                    fontSize = 11.sp,
                                    modifier = Modifier.clickable { artistViewMode = 1 - artistViewMode }.padding(6.dp)
                                )
                            }
                            Text(
                                "Sort: $sortLabel ↻",
                                color = Gold,
                                fontSize = 11.sp,
                                modifier = Modifier.clickable { librarySort = (librarySort + 1) % 3 }.padding(6.dp)
                            )
                        }
                    }
                    if (libraryCategory == "Folders" && selectedFolderPath.isNotBlank()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("‹  Folders", color = Gold, fontSize = 12.sp,
                                modifier = Modifier.clickable {
                                    selectedFolderPath = selectedFolderPath.substringBeforeLast('/', "")
                                }.padding(vertical = 8.dp))
                            Text("  /  ${selectedFolderPath.substringAfterLast('/')}", color = Muted, fontSize = 12.sp)
                        }
                    } else if (selectedLibraryGroup != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("‹  All $libraryCategory", color = Gold, fontSize = 12.sp,
                                modifier = Modifier.clickable { selectedLibraryGroup = null; selectedArtistAlbum = null }.padding(vertical = 8.dp))
                            Text("  /  $selectedLibraryGroup", color = Muted, fontSize = 12.sp)
                            if (selectedArtistAlbum != null) {
                                Text("  /  $selectedArtistAlbum", color = Muted, fontSize = 12.sp)
                            }
                        }
                    }
                    if (showPotentialDuplicates) {
                        Text(
                            "First, matches are grouped by song title, artist and similar duration. Verify exact matches compares the actual file contents using SHA-256. Only byte-for-byte identical files are confirmed; files with different tags or audio encoding may not match. Nothing is deleted or changed.",
                            color = Muted,
                            fontSize = 12.sp
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                if (isVerifyingDuplicates) "Comparing file contents…" else "Exact matches: ${exactDuplicateGroups.size} groups",
                                color = Gold,
                                fontSize = 12.sp
                            )
                            Text(
                                if (isVerifyingDuplicates) "Please wait" else "Verify exact matches",
                                color = if (isVerifyingDuplicates) Muted else Gold,
                                fontSize = 11.sp,
                                modifier = Modifier.clickable(enabled = !isVerifyingDuplicates) {
                                    isVerifyingDuplicates = true
                                    exactDuplicateGroups = emptyList()
                                    exactDuplicateMessage = ""
                                    duplicateScope.launch {
                                        val result = withContext(Dispatchers.IO) {
                                            findExactDuplicateGroups(duplicateContext, potentialDuplicateGroups)
                                        }
                                        exactDuplicateGroups = result.groups
                                        exactDuplicateMessage = buildString {
                                            append("Checked ")
                                            append(potentialDuplicateGroups.flatten().distinctBy { it.uri.toString() }.size)
                                            append(" candidate files. ")
                                            if (result.unreadableCount > 0) {
                                                append(result.unreadableCount)
                                                append(" could not be read.")
                                            }
                                            if (result.groups.isEmpty()) append(" No byte-for-byte identical files found.")
                                        }
                                        isVerifyingDuplicates = false
                                    }
                                }.padding(7.dp)
                            )
                        }
                        if (exactDuplicateMessage.isNotBlank()) {
                            Text(exactDuplicateMessage, color = Muted, fontSize = 11.sp)
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "For files with different tags or container metadata, compare the encoded audio stream:",
                            color = Muted,
                            fontSize = 11.sp
                        )
                        Text(
                            if (isCheckingAudioStreams) "Comparing audio streams…" else "Compare audio streams",
                            color = if (isCheckingAudioStreams) Muted else Gold,
                            fontSize = 12.sp,
                            modifier = Modifier.clickable(enabled = !isCheckingAudioStreams && !isVerifyingDuplicates) {
                                isCheckingAudioStreams = true
                                audioStreamDuplicateGroups = emptyList()
                                audioStreamMessage = ""
                                duplicateScope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        findMatchingAudioStreams(duplicateContext, potentialDuplicateGroups)
                                    }
                                    audioStreamDuplicateGroups = result.groups
                                    audioStreamMessage = buildString {
                                        append("Found ")
                                        append(result.groups.size)
                                        append(" matching audio-stream groups. ")
                                        if (result.unreadableCount > 0) {
                                            append(result.unreadableCount)
                                            append(" files could not be read. ")
                                        }
                                        if (result.sizeLimitedCount > 0) {
                                            append(result.sizeLimitedCount)
                                            append(" files exceeded the safety limits or had no readable audio stream. ")
                                        }
                                        if (result.groups.isEmpty()) append("No matching encoded audio streams found.")
                                    }
                                    isCheckingAudioStreams = false
                                }
                            }.padding(vertical = 8.dp)
                        )
                        if (audioStreamMessage.isNotBlank()) {
                            Text(audioStreamMessage, color = Muted, fontSize = 11.sp)
                        }
                        Text(
                            if (isCheckingApproximateAudio) "Analyzing decoded audio…" else "Find similar audio after re-encoding",
                            color = if (isCheckingApproximateAudio) Muted else Gold,
                            fontSize = 12.sp,
                            modifier = Modifier.clickable(enabled = !isCheckingApproximateAudio && !isCheckingAudioStreams && !isVerifyingDuplicates) {
                                isCheckingApproximateAudio = true
                                approximateAudioGroups = emptyList()
                                approximateAudioMessage = ""
                                duplicateScope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        findApproximateAudioMatches(duplicateContext, potentialDuplicateGroups)
                                    }
                                    approximateAudioGroups = result.groups
                                    approximateAudioMessage = buildString {
                                        append("Approximate matches: ")
                                        append(result.groups.size)
                                        append(" groups. ")
                                        if (result.unreadableCount > 0) append(result.unreadableCount).append(" unreadable. ")
                                        if (result.skippedCount > 0) append(result.skippedCount).append(" unsupported or over the analysis limit. ")
                                        if (result.groups.isEmpty()) append("No strong audio-envelope matches found.")
                                    }
                                    isCheckingApproximateAudio = false
                                }
                            }.padding(vertical = 8.dp)
                        )
                        if (approximateAudioMessage.isNotBlank()) {
                            Text(approximateAudioMessage, color = Muted, fontSize = 11.sp)
                            Text("This is an approximate loudness-pattern comparison, not proof that recordings are identical. Review every result before taking action.", color = Muted, fontSize = 10.sp)
                        }
                        approximateAudioGroups.forEachIndexed { index, group ->
                            Surface(color = Panel, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(12.dp)) {
                                    Text("Possible re-encoded match ${index + 1} · ${group.size} files", color = Gold, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    group.forEach { track ->
                                        Text(track.title + " · " + track.artist, color = MainText, fontSize = 12.sp)
                                        Text(track.folder + " · " + formatTime(track.duration), color = Muted, fontSize = 10.sp)
                                    }
                                }
                            }
                        }
                        if (audioStreamDuplicateGroups.isNotEmpty()) {
                            Text("MATCHING AUDIO STREAMS", color = Gold, fontSize = 10.sp, letterSpacing = 1.sp)
                            audioStreamDuplicateGroups.forEachIndexed { index, group ->
                                Surface(color = Panel, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(12.dp)) {
                                        Text("Same encoded audio · ${group.size} files", color = Gold, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                        group.forEach { track ->
                                            Text(track.title + " · " + track.artist, color = MainText, fontSize = 12.sp)
                                            Text(track.folder + " · " + formatTime(track.duration), color = Muted, fontSize = 10.sp)
                                        }
                                    }
                                }
                            }
                        }
                        if (exactDuplicateGroups.isNotEmpty()) {
                            Text("CONFIRMED IDENTICAL FILES", color = Gold, fontSize = 10.sp, letterSpacing = 1.sp)
                            exactDuplicateGroups.forEachIndexed { index, group ->
                                Surface(color = Panel, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(12.dp)) {
                                        Text("Identical file group ${index + 1} · ${group.size} copies", color = Gold, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                        group.forEach { track ->
                                            Text(track.title + " · " + track.artist, color = MainText, fontSize = 12.sp)
                                            Text(track.folder + " · " + formatTime(track.duration), color = Muted, fontSize = 10.sp)
                                        }
                                    }
                                }
                            }
                        }
                        if (potentialDuplicateGroups.isEmpty()) {
                            Text("No potential duplicate groups found.", color = Muted, fontSize = 13.sp)
                        } else {
                            LazyColumn(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                itemsIndexed(
                                    potentialDuplicateGroups,
                                    key = { index, group -> group.firstOrNull()?.id ?: index.toLong() }
                                ) { index, group ->
                                    Surface(
                                        color = Panel,
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column(Modifier.padding(13.dp)) {
                                            Text(
                                                "Possible match ${index + 1} · ${group.size} files",
                                                color = Gold,
                                                fontWeight = FontWeight.SemiBold,
                                                fontSize = 12.sp
                                            )
                                            group.forEach { track ->
                                                Spacer(Modifier.height(7.dp))
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Column(Modifier.weight(1f)) {
                                                        Text(track.title, color = MainText, fontWeight = FontWeight.Medium)
                                                        Text(
                                                            track.artist + " · " + track.album + " · " + formatTime(track.duration),
                                                            color = Muted,
                                                            fontSize = 11.sp
                                                        )
                                                        Text(track.folder, color = Muted, fontSize = 10.sp, maxLines = 2)
                                                    }
                                                    Text(
                                                        "Play",
                                                        color = Gold,
                                                        fontSize = 11.sp,
                                                        modifier = Modifier.clickable { onPlay(track) }.padding(6.dp)
                                                    )
                                                    Text(
                                                        "Details",
                                                        color = Muted,
                                                        fontSize = 10.sp,
                                                        modifier = Modifier.clickable { trackDetails = track }.padding(6.dp)
                                                    )
                                                    Text(
                                                        "Hide",
                                                        color = Gold,
                                                        fontSize = 10.sp,
                                                        modifier = Modifier.clickable { onHideTrack(track) }.padding(6.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else if (showHiddenTracks) {
                        Text(
                            "These tracks are hidden only inside Depusic. Their audio files remain on your device, and playlist/favorite references are preserved.",
                            color = Muted,
                            fontSize = 12.sp
                        )
                        if (hiddenTracks.isEmpty()) {
                            Text("No hidden tracks are currently available to restore.", color = Muted, fontSize = 13.sp)
                        } else {
                            LazyColumn(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                itemsIndexed(hiddenTracks, key = { _, track -> track.uri.toString() }) { _, track ->
                                    Surface(color = Panel, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(13.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(Modifier.weight(1f)) {
                                                Text(track.title, color = MainText, fontWeight = FontWeight.Medium)
                                                Text(track.artist + " · " + track.album, color = Muted, fontSize = 11.sp)
                                                Text(track.folder + " · " + formatTime(track.duration), color = Muted, fontSize = 10.sp)
                                            }
                                            Text(
                                                "Restore",
                                                color = Gold,
                                                fontSize = 11.sp,
                                                modifier = Modifier.clickable { onRestoreHiddenTrack(track) }.padding(8.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else if (showMissingFiles) {
                        if (missingRestoreMessage.isNotBlank()) {
                            Text(missingRestoreMessage, color = Gold, fontSize = 11.sp)
                        }
                        if (missingTracks.isEmpty()) {
                            Text(
                                "No missing files detected. Depusic compares successful scans with your previous library snapshot.",
                                color = Muted,
                                fontSize = 13.sp
                            )
                        } else {
                            Text(
                                "These tracks were present in an earlier successful scan but are no longer accessible. Removing an entry here does not delete the audio file or alter playlists.",
                                color = Muted,
                                fontSize = 12.sp
                            )
                            LazyColumn(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                itemsIndexed(missingTracks, key = { _, track -> track.uri.toString() }) { _, track ->
                                    Surface(
                                        color = Panel,
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(13.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(Modifier.weight(1f)) {
                                                Text(track.title, color = MainText, fontWeight = FontWeight.Medium)
                                                Text(track.artist + " · " + track.album, color = Muted, fontSize = 11.sp)
                                                Text(track.folder, color = Muted, fontSize = 10.sp, maxLines = 1)
                                            }
                                            Column(horizontalAlignment = Alignment.End) {
                                                Text(
                                                    "Locate file",
                                                    color = Gold,
                                                    fontSize = 11.sp,
                                                    modifier = Modifier.clickable { onRestoreMissingTrack(track.uri) }.padding(6.dp)
                                                )
                                                Text(
                                                    "Remove entry",
                                                    color = Muted,
                                                    fontSize = 10.sp,
                                                    modifier = Modifier.clickable { onRemoveMissingTrack(track.uri) }.padding(6.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (!showMissingFiles && !showPotentialDuplicates && selectedLibraryGroup != null && libraryCategory == "Artists") {
                        ArtistProfileCard(artistName = selectedLibraryGroup.orEmpty())
                        val artistTracks = selectedGroupTracks
                        val albumCount = artistAlbumGroups.size
                        Surface(color = Panel, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp)) {
                                Text(selectedLibraryGroup ?: "", color = Gold, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                                Spacer(Modifier.height(6.dp))
                                Text("${artistTracks.size} songs  ·  $albumCount albums", color = Muted, fontSize = 12.sp)
                                Spacer(Modifier.height(12.dp))
                                Text("ALBUMS", color = Gold, fontSize = 10.sp, letterSpacing = 1.2.sp)
                                Spacer(Modifier.height(8.dp))
                                androidx.compose.foundation.lazy.LazyRow(
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    itemsIndexed(artistAlbumEntries, key = { _, album -> album.first }) { _, albumEntry ->
                                        val albumName = albumEntry.first
                                        val albumTracks = albumEntry.second
                                        Surface(
                                            color = if (selectedArtistAlbum == albumName) Color(0xFF302B20) else Color(0xFF24241F),
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier.width(132.dp).clickable {
                                                selectedArtistAlbum = if (selectedArtistAlbum == albumName) null else albumName
                                            }
                                        ) {
                                            Column(Modifier.padding(9.dp)) {
                                                AlbumArtwork(
                                                    albumId = albumTracks.firstOrNull()?.albumId ?: -1L,
                                                    artworkRevision = artworkRevision,
                                                    modifier = Modifier.fillMaxWidth().height(104.dp)
                                                )
                                                Spacer(Modifier.height(7.dp))
                                                Text(albumName, color = MainText, fontSize = 12.sp, maxLines = 2)
                                                Text("${albumTracks.size} tracks", color = Muted, fontSize = 10.sp)
                                            }
                                        }
                                    }
                                }
                                if (selectedArtistAlbum != null) {
                                    TextButton(onClick = { selectedArtistAlbum = null }) {
                                        Text("Show all artist tracks", color = Gold)
                                    }
                                }
                            }
                        }
                    }
                    if (!showMissingFiles && !showPotentialDuplicates && !hasPermission && folderSources.isEmpty()) {
                        Text("Allow audio access or select a folder to add music to Depusic.", color = Muted)
                    } else if (!showMissingFiles && !showPotentialDuplicates && visibleTracks.isEmpty()) {
                        Text(
                            if (showFavoritesOnly) "No favorites yet. Tap the heart beside a song to save it here."
                            else "No music files found. Add audio files to your device and scan again.",
                            color = Muted
                        )
                    } else if (!showMissingFiles && !showPotentialDuplicates && libraryCategory == "Folders") {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (childFolders.isEmpty() && directFolderTracks.isEmpty()) {
                                Text("No subfolders or tracks in this folder.", color = Muted, fontSize = 12.sp)
                            } else {
                                LazyColumn(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    itemsIndexed(childFolders, key = { _, path -> path }) { _, path ->
                                        val folderName = path.substringAfterLast('/')
                                        val count = childFolderTrackCounts[path] ?: 0
                                        Surface(
                                            color = Panel,
                                            shape = RoundedCornerShape(14.dp),
                                            modifier = Modifier.fillMaxWidth().clickable { selectedFolderPath = path }
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth().padding(15.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text("▰", color = Gold, fontSize = 22.sp)
                                                Spacer(Modifier.width(12.dp))
                                                Column(Modifier.weight(1f)) {
                                                    Text(folderName, color = MainText, fontWeight = FontWeight.Medium)
                                                    Text("$count tracks in this folder and its subfolders", color = Muted, fontSize = 11.sp)
                                                }
                                                Text("›", color = Gold, fontSize = 22.sp)
                                            }
                                        }
                                    }
                                    itemsIndexed(directFolderTracks, key = { _, track -> track.id }) { _, track ->
                                        Surface(color = Panel, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                                            Row(
                                                modifier = Modifier.padding(start = 14.dp, end = 5.dp, top = 7.dp, bottom = 7.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Column(Modifier.weight(1f).clickable { onPlay(track) }.padding(vertical = 6.dp)) {
                                                    Text(track.title, color = MainText, fontWeight = FontWeight.Medium)
                                                    Text(track.artist + " · " + track.album, color = Muted, fontSize = 11.sp)
                                                }
                                                FavoriteHeart(
                                                    isFavorite = track.id in favorites,
                                                    onClick = { onToggleFavorite(track.id) },
                                                    fontSize = 18.sp,
                                                    modifier = Modifier.padding(horizontal = 6.dp)
                                                )
                                                Text("+ Queue", color = Gold, fontSize = 11.sp,
                                                    modifier = Modifier.clickable { onAddToQueue(track) }.padding(6.dp))
                                                Text("Details", color = Muted, fontSize = 10.sp,
                                                    modifier = Modifier.clickable { trackDetails = track }.padding(6.dp))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else if (!showMissingFiles && !showPotentialDuplicates && libraryCategory != "Songs" && selectedLibraryGroup == null) {
                        if (libraryCategory == "Artists" && artistViewMode == 1) {
                            LazyColumn(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                itemsIndexed(artistGridRows, key = { _, pair -> pair.firstOrNull()?.first.orEmpty() }) { _, pair ->
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                                        pair.forEach { entry ->
                                            val artistName = entry.first
                                            val artistTracks = entry.second
                                            Surface(
                                                color = Panel,
                                                shape = RoundedCornerShape(16.dp),
                                                modifier = Modifier.weight(1f).clickable { selectedLibraryGroup = artistName; selectedArtistAlbum = null }
                                            ) {
                                                Column(Modifier.padding(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                                    Surface(color = Color(0xFF292821), shape = RoundedCornerShape(50.dp), modifier = Modifier.size(58.dp)) {
                                                        Box(contentAlignment = Alignment.Center) {
                                                            Text(artistName.take(1).uppercase(), color = Gold, fontSize = 23.sp, fontWeight = FontWeight.SemiBold)
                                                        }
                                                    }
                                                    Spacer(Modifier.height(9.dp))
                                                    Text(artistName, color = MainText, fontWeight = FontWeight.Medium, maxLines = 1)
                                                    Text("${artistTracks.size} tracks", color = Muted, fontSize = 11.sp)
                                                }
                                            }
                                        }
                                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                                    }
                                }
                            }
                        } else {
                        LazyColumn(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            itemsIndexed(libraryGroupEntries, key = { _, entry -> entry.first }) { _, entry ->
                                val groupName = entry.first
                                val groupTracks = entry.second
                                Surface(
                                    color = Panel,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.fillMaxWidth().clickable { selectedLibraryGroup = groupName; selectedArtistAlbum = null }
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (libraryCategory == "Albums") {
                                            AlbumArtwork(
                                                albumId = groupTracks.firstOrNull()?.albumId ?: -1L,
                                                artworkRevision = artworkRevision,
                                                modifier = Modifier.size(54.dp)
                                            )
                                            Spacer(Modifier.size(12.dp))
                                        }
                                        Column(Modifier.weight(1f)) {
                                            Text(groupName, color = MainText, fontWeight = FontWeight.Medium)
                                            Text("${groupTracks.size} tracks", color = Muted, fontSize = 12.sp)
                                        }
                                        if (libraryCategory == "Albums" && (groupTracks.firstOrNull()?.albumId ?: -1L) > 0L) {
                                            TextButton(onClick = { artworkAlbum = groupTracks.firstOrNull() }) {
                                                Text("Cover", color = Gold, fontSize = 11.sp)
                                            }
                                        }
                                        Text("›", color = Gold, fontSize = 22.sp)
                                    }
                                }
                            }
                        }
                        }
                    } else if (!showMissingFiles && !showPotentialDuplicates) {
                        val tracksToShow = if (libraryCategory == "Songs") visibleTracks else if (libraryCategory == "Artists") artistTracksToShow else selectedGroupTracks
                        if (tracksToShow.isEmpty()) {
                            Text("No tracks in this section.", color = Muted)
                        } else {
                            LazyColumn(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                itemsIndexed(tracksToShow, key = { _, track -> track.id }) { _, track ->
                                    Surface(
                                        color = Panel,
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(
                                                modifier = Modifier.weight(1f).clickable { onPlay(track) }.padding(vertical = 6.dp)
                                            ) {
                                                Text(track.title, color = MainText, fontWeight = FontWeight.Medium)
                                                Text(track.artist + " · " + track.album, color = Muted, fontSize = 12.sp)
                                            }
                                            FavoriteHeart(
                                                isFavorite = track.id in favorites,
                                                onClick = { onToggleFavorite(track.id) },
                                                fontSize = 18.sp,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                                            )
                                            Text(
                                                "+ Queue",
                                                color = Gold,
                                                fontSize = 12.sp,
                                                modifier = Modifier.clickable { onAddToQueue(track) }.padding(7.dp)
                                            )
                                            Text(
                                                "+ Playlist",
                                                color = Gold,
                                                fontSize = 11.sp,
                                                modifier = Modifier.clickable { trackToAdd = track }.padding(7.dp)
                                            )
                                            Text(
                                                "Details",
                                                color = Muted,
                                                fontSize = 11.sp,
                                                modifier = Modifier.clickable { trackDetails = track }.padding(7.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else if (selectedTab == 2) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(playlists.size.toString() + " playlists", color = Muted, fontSize = 12.sp)
                        Button(onClick = { showCreatePlaylist = true }) { Text("Create playlist") }
                    }
                    Spacer(Modifier.height(10.dp))
                    if (playlists.isEmpty()) {
                        Text("No playlists yet. Create one to organize your music.", color = Muted)
                    } else {
                        LazyColumn(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            itemsIndexed(playlists, key = { _, playlist -> playlist.id }) { _, playlist ->
                                Surface(color = Panel, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f).clickable { onPlayPlaylist(playlist) }) {
                                            Text(playlist.name, color = MainText, fontWeight = FontWeight.Medium)
                                            val availableCount = playlist.trackIds.count { id -> tracks.any { it.id == id } }
                                            val unavailableCount = playlist.trackIds.size - availableCount
                                            Text(
                                                if (unavailableCount > 0) "$availableCount available · $unavailableCount unavailable"
                                                else playlist.trackIds.size.toString() + " tracks",
                                                color = if (unavailableCount > 0) Color(0xFFE0A36A) else Muted,
                                                fontSize = 12.sp
                                            )
                                        }
                                        Text("Delete", color = Muted,
                                            modifier = Modifier.clickable { playlistToDelete = playlist }.padding(8.dp))
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = Panel,
                        shape = RoundedCornerShape(20.dp)
                    ) {
                        Column(Modifier.padding(20.dp)) {
                            Text("Playback", color = MainText, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "These options are saved on this device and apply to your playback queue.",
                                color = Muted,
                                fontSize = 12.sp
                            )
                            Spacer(Modifier.height(10.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("Shuffle", color = MainText, fontSize = 14.sp)
                                    Text("Play queued tracks in random order.", color = Muted, fontSize = 11.sp)
                                }
                                TextButton(onClick = onToggleShuffle) {
                                    Text(if (shuffleEnabled) "On" else "Off", color = if (shuffleEnabled) Gold else Muted)
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("Repeat", color = MainText, fontSize = 14.sp)
                                    Text("Choose how playback behaves at the end.", color = Muted, fontSize = 11.sp)
                                }
                                TextButton(onClick = onCycleRepeatMode) {
                                    Text(
                                        when (repeatMode) {
                                            Player.REPEAT_MODE_ONE -> "One"
                                            Player.REPEAT_MODE_ALL -> "All"
                                            else -> "Off"
                                        },
                                        color = Gold
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("Playback speed", color = MainText, fontSize = 14.sp)
                                    Text("Adjust the speed without changing the saved queue.", color = Muted, fontSize = 11.sp)
                                }
                                TextButton(onClick = onCyclePlaybackSpeed) {
                                    Text("${playbackSpeed}×", color = Gold)
                                }
                            }
                            Spacer(Modifier.height(14.dp))
                            Text("Lyrics appearance", color = MainText, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                            Text("Choose separate colors for the current line and the other lyrics.", color = Muted, fontSize = 11.sp)
                            Spacer(Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("Active line", color = MainText, fontSize = 12.sp)
                                    Text("Preview", color = lyricsActiveColor, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                                    TextButton(onClick = { editingLyricsColor = "active" }) {
                                        Text("Choose color", color = Gold)
                                    }
                                }
                                Column(Modifier.weight(1f)) {
                                    Text("Other lines", color = MainText, fontSize = 12.sp)
                                    Text("Preview", color = lyricsInactiveColor, fontSize = 15.sp)
                                    TextButton(onClick = { editingLyricsColor = "inactive" }) {
                                        Text("Choose color", color = Gold)
                                    }
                                }
                            }
                            Spacer(Modifier.height(14.dp))
                            Text("Sleep timer", color = MainText, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                if (sleepTimerRemainingSeconds > 0L)
                                    "Playback will pause in ${sleepTimerRemainingSeconds / 60}:${(sleepTimerRemainingSeconds % 60).toString().padStart(2, '0')}."
                                else "Automatically pause playback after the selected time.",
                                color = if (sleepTimerRemainingSeconds > 0L) Gold else Muted,
                                fontSize = 11.sp
                            )
                            Spacer(Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                listOf(15, 30, 45, 60).forEach { minutes ->
                                    TextButton(
                                        onClick = { onStartSleepTimer(minutes) },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("${minutes}m", color = Gold, fontSize = 12.sp)
                                    }
                                }
                            }
                            if (sleepTimerRemainingSeconds > 0L) {
                                TextButton(onClick = onCancelSleepTimer) {
                                    Text("Cancel timer", color = Muted)
                                }
                            }
                            Spacer(Modifier.height(14.dp))
                            Text("Backup & Restore", color = MainText, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "Export your favorites, playlists, hidden-track list and missing-file records to a JSON backup. Audio files are not included.",
                                color = Muted,
                                fontSize = 13.sp
                            )
                            Spacer(Modifier.height(14.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Button(onClick = onCreateBackup, modifier = Modifier.weight(1f)) {
                                    Text("Create backup")
                                }
                                Button(onClick = { showRestoreBackupConfirm = true }, modifier = Modifier.weight(1f)) {
                                    Text("Restore backup")
                                }
                            }
                            if (backupMessage.isNotBlank()) {
                                Spacer(Modifier.height(10.dp))
                                Text(backupMessage, color = if (backupMessage.startsWith("Restore failed") || backupMessage.startsWith("Could not")) Color(0xFFE0A36A) else Gold, fontSize = 12.sp)
                            }
                            Spacer(Modifier.height(10.dp))
                            Text(
                                "Restoring replaces the saved Depusic lists on this device. Folder access permissions and audio files must be set up separately.",
                                color = Muted,
                                fontSize = 11.sp
                            )
                        }
                    }
                    if (selectedTab != 1) Spacer(Modifier.weight(1f))
                }

                if (selectedTab == 1) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = Panel,
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("NOW PLAYING", color = Gold, fontSize = 9.sp, letterSpacing = 1.sp)
                                    Text(
                                        nowPlaying,
                                        color = MainText,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1
                                    )
                                }
                                IconButton(onClick = onPrevious, enabled = controllerReady) {
                                    Text("|◀", color = MainText, fontSize = 16.sp)
                                }
                                IconButton(onClick = onPlayPause, enabled = controllerReady) {
                                    Text(if (isPlaying) "Ⅱ" else "▶", color = Gold, fontSize = 21.sp)
                                }
                                IconButton(onClick = onNext, enabled = controllerReady) {
                                    Text("▶|", color = MainText, fontSize = 16.sp)
                                }
                            }
                            Slider(
                                value = progress,
                                onValueChange = { seekValue = it },
                                onValueChangeFinished = { onSeek(seekValue.toLong()) },
                                valueRange = 0f..safeDuration.coerceAtLeast(1L).toFloat(),
                                enabled = safeDuration > 0
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(formatTime(position), color = Muted, fontSize = 9.sp)
                                Text(
                                    "Queue (" + queue.size + ")",
                                    color = Gold,
                                    fontSize = 10.sp,
                                    modifier = Modifier.clickable { showQueue = !showQueue }
                                )
                                Text(formatTime(duration), color = Muted, fontSize = 9.sp)
                            }
                        }
                    }
                } else {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = Panel,
                    shape = RoundedCornerShape(18.dp)
                ) {
                    Column(Modifier.padding(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("NOW PLAYING", color = Gold, fontSize = 10.sp, letterSpacing = 1.5.sp)
                            Text(
                                if (controllerReady) "Engine ready" else "Connecting…",
                                color = Muted,
                                fontSize = 10.sp
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(nowPlaying, color = MainText, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                            if (currentTrackId != null) {
                                FavoriteHeart(
                                    isFavorite = currentTrackId in favorites,
                                    onClick = { onToggleFavorite(currentTrackId) },
                                    fontSize = 20.sp,
                                    modifier = Modifier.padding(start = 10.dp)
                                )
                            }
                        }
                        Slider(
                            value = progress,
                            onValueChange = { seekValue = it },
                            onValueChangeFinished = { onSeek(seekValue.toLong()) },
                            valueRange = 0f..safeDuration.coerceAtLeast(1L).toFloat(),
                            enabled = safeDuration > 0
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(formatTime(position), color = Muted, fontSize = 10.sp)
                            Text(formatTime(duration), color = Muted, fontSize = 10.sp)
                        }
                        LyricsPanel(
                            record = lyricsRecord,
                            translatedText = translatedLyrics,
                            translationMessage = translationMessage,
                            onRetryTranslation = onRetryTranslation,
                            translationIsManual = translationIsManual,
                            onSaveTranslation = onSaveTranslation,
                            onResetTranslation = onResetTranslation,
                            message = lyricsMessage,
                            positionMs = position,
                            displayMode = lyricsDisplayMode,
                            onDisplayModeChange = onLyricsDisplayModeChange,
                            activeColor = lyricsActiveColor,
                            inactiveColor = lyricsInactiveColor
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Speed ${playbackSpeed}×",
                                color = if (playbackSpeed == 1f) Muted else Gold,
                                fontSize = 10.sp,
                                modifier = Modifier.clickable(onClick = onCyclePlaybackSpeed).padding(6.dp)
                            )
                            Text(
                                "Shuffle ${if (shuffleEnabled) "On" else "Off"}",
                                color = if (shuffleEnabled) Gold else Muted,
                                fontSize = 10.sp,
                                modifier = Modifier.clickable(onClick = onToggleShuffle).padding(6.dp)
                            )
                            Text(
                                "Repeat " + when (repeatMode) {
                                    Player.REPEAT_MODE_ONE -> "One"
                                    Player.REPEAT_MODE_ALL -> "All"
                                    else -> "Off"
                                },
                                color = if (repeatMode == Player.REPEAT_MODE_OFF) Muted else Gold,
                                fontSize = 10.sp,
                                modifier = Modifier.clickable(onClick = onCycleRepeatMode).padding(6.dp)
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(onClick = onPrevious, enabled = controllerReady) {
                                Text("|◀", color = MainText, fontSize = 20.sp)
                            }
                            IconButton(onClick = onPlayPause, enabled = controllerReady) {
                                Text(if (isPlaying) "Ⅱ" else "▶", color = Gold, fontSize = 27.sp)
                            }
                            IconButton(onClick = onNext, enabled = controllerReady) {
                                Text("▶|", color = MainText, fontSize = 20.sp)
                            }
                            Text(
                                if (showQueue) "Hide queue" else "Queue (${queue.size})",
                                color = Gold,
                                fontSize = 11.sp,
                                modifier = Modifier.clickable { showQueue = !showQueue }.padding(start = 8.dp)
                            )
                        }
                        if (showQueue) {
                            Spacer(Modifier.height(6.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("UP NEXT", color = Gold, fontSize = 10.sp, letterSpacing = 1.sp)
                                if (queue.isNotEmpty()) {
                                    Text("Clear", color = Muted, fontSize = 11.sp,
                                        modifier = Modifier.clickable { onClearQueue() }.padding(6.dp))
                                }
                            }
                            if (queue.isEmpty()) {
                                Text("Queue is empty.", color = Muted, fontSize = 12.sp)
                            } else {
                                queue.forEachIndexed { index, track ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            (if (index == currentQueueIndex) "♪ " else "") + track.title + " — " + track.artist,
                                            color = if (index == currentQueueIndex) Gold else Muted,
                                            fontSize = 11.sp,
                                            modifier = Modifier.weight(1f).clickable { onPlayQueueItem(index) }.padding(vertical = 5.dp)
                                        )
                                        Text("↑", color = if (index > 0) Gold else Muted,
                                            modifier = Modifier.clickable(enabled = index > 0) { onMoveQueueItem(index, index - 1) }.padding(horizontal = 7.dp, vertical = 4.dp))
                                        Text("↓", color = if (index < queue.lastIndex) Gold else Muted,
                                            modifier = Modifier.clickable(enabled = index < queue.lastIndex) { onMoveQueueItem(index, index + 1) }.padding(horizontal = 7.dp, vertical = 4.dp))
                                        Text("×", color = Muted,
                                            modifier = Modifier.clickable { onRemoveQueueItem(index) }.padding(horizontal = 7.dp, vertical = 4.dp))
                                    }
                                }
                            }
                        }
                    }
                }
                }
            }
        }
    }
}

private data class TimedLyricLine(val timeMs: Long, val text: String)

private fun parseTimedLyrics(source: String): List<TimedLyricLine> {
    val timestampPattern = Regex("""\[(\d{2}):(\d{2})(?:\.(\d{1,3}))?]""")
    return source.lineSequence().flatMap { line ->
        val matches = timestampPattern.findAll(line).toList()
        val text = timestampPattern.replace(line, "").trim()
        if (matches.isEmpty() || text.isBlank()) emptySequence()
        else matches.asSequence().map { match ->
            val minutes = match.groupValues[1].toLongOrNull() ?: 0L
            val seconds = match.groupValues[2].toLongOrNull() ?: 0L
            val fraction = match.groupValues[3].padEnd(3, '0').take(3).toLongOrNull() ?: 0L
            TimedLyricLine((minutes * 60L + seconds) * 1000L + fraction, text)
        }
    }.sortedBy { it.timeMs }.toList()
}

@Composable
private fun LyricsColorPickerDialog(
    title: String,
    initialColor: Color,
    onDismiss: () -> Unit,
    onApply: (Color) -> Unit
) {
    val initialHsv = remember(initialColor) {
        FloatArray(3).also { android.graphics.Color.colorToHSV(initialColor.toArgb(), it) }
    }
    var hue by remember(initialColor) { mutableStateOf(initialHsv[0]) }
    var saturation by remember(initialColor) { mutableStateOf(initialHsv[1].coerceIn(0.15f, 1f)) }
    var brightness by remember(initialColor) { mutableStateOf(initialHsv[2].coerceIn(0.20f, 1f)) }
    val previewColor = Color.hsv(hue, saturation, brightness)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, color = MainText) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(
                    modifier = Modifier.fillMaxWidth().height(42.dp),
                    color = previewColor,
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text("Aa  Lyric preview", color = Color.Black, fontWeight = FontWeight.SemiBold)
                    }
                }
                Text("Color spectrum", color = MainText, fontSize = 12.sp)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    (0..23).forEach { step ->
                        val swatchHue = step * 15f
                        Box(
                            modifier = Modifier
                                .size(25.dp)
                                .background(Color.hsv(swatchHue, saturation, brightness), CircleShape)
                                .clickable { hue = swatchHue }
                        )
                    }
                }
                Text("Hue · " + hue.toInt() + "°", color = Muted, fontSize = 11.sp)
                Slider(value = hue, onValueChange = { hue = it }, valueRange = 0f..360f)
                Text("Color intensity · " + (saturation * 100).toInt() + "%", color = Muted, fontSize = 11.sp)
                Slider(
                    value = saturation,
                    onValueChange = { saturation = it },
                    valueRange = 0.15f..1f
                )
                Text("Brightness · " + (brightness * 100).toInt() + "%", color = Muted, fontSize = 11.sp)
                Slider(
                    value = brightness,
                    onValueChange = { brightness = it },
                    valueRange = 0.20f..1f
                )
                Text("Adjust intensity for vividness and brightness for darker or lighter shades.", color = Muted, fontSize = 10.sp)
            }
        },
        confirmButton = {
            TextButton(onClick = { onApply(previewColor) }) { Text("Apply", color = Gold) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = Muted) }
        },
        containerColor = Panel
    )
}

@Composable
private fun LyricsPanel(
    record: LyricsRecord?,
    translatedText: String?,
    translationMessage: String,
    onRetryTranslation: () -> Unit,
    translationIsManual: Boolean,
    onSaveTranslation: (String) -> Unit,
    onResetTranslation: () -> Unit,
    message: String,
    positionMs: Long,
    displayMode: String,
    onDisplayModeChange: (String) -> Unit,
    activeColor: Color,
    inactiveColor: Color
) {
    var showTranslationEditor by remember(record?.trackName, record?.artistName) { mutableStateOf(false) }
    var editedTranslation by remember(translatedText) { mutableStateOf(translatedText.orEmpty()) }
    var translationEditError by remember(translatedText) { mutableStateOf<String?>(null) }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = Color(0xFF20201C),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("LYRICS", color = Gold, fontSize = 10.sp, letterSpacing = 1.3.sp)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(
                        "three" to "3 lines",
                        "single" to "1 line",
                        "full" to "Full",
                        "karaoke" to "Karaoke"
                    ).forEach { (mode, label) ->
                            Text(
                                label,
                                color = if (displayMode == mode) Gold else Muted,
                                fontSize = 9.sp,
                                fontWeight = if (displayMode == mode) FontWeight.SemiBold else FontWeight.Normal,
                                modifier = Modifier.clickable { onDisplayModeChange(mode) }.padding(3.dp)
                            )
                        }
                }
            }
            if (record == null) {
                Text(message, color = Muted, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
            } else {
                val timedLines = remember(record.syncedLyrics) {
                    record.syncedLyrics?.let { parseTimedLyrics(it) }.orEmpty()
                }
                val plainText = record.plainLyrics?.takeIf { it.isNotBlank() }
                    ?: timedLines.joinToString("\n") { it.text }
                if (record.instrumental && plainText.isBlank()) {
                    Text("Instrumental track", color = Muted, fontSize = 12.sp)
                } else if (timedLines.isNotEmpty()) {
                    val activeIndex = timedLines.indexOfLast { it.timeMs <= positionMs }
                        .coerceAtLeast(0)
                    val visibleLines = when (displayMode) {
                        "single" -> listOf(activeIndex).filter { it in timedLines.indices }
                        "full" -> timedLines.indices.toList()
                        else -> (activeIndex - 1..activeIndex + 1).filter { it in timedLines.indices }
                    }
                    if (displayMode == "karaoke") {
                        val line = timedLines[activeIndex]
                        val nextTimeMs = timedLines.getOrNull(activeIndex + 1)?.timeMs
                            ?: (line.timeMs + 4000L)
                        val lineDurationMs = (nextTimeMs - line.timeMs).coerceAtLeast(1000L)
                        val progress = (
                            (positionMs - line.timeMs).toFloat() / lineDurationMs.toFloat()
                        ).coerceIn(0f, 1f)
                        val revealedChars = (line.text.length * progress)
                            .toInt().coerceIn(0, line.text.length)
                        val karaokeText = androidx.compose.ui.text.buildAnnotatedString {
                            pushStyle(androidx.compose.ui.text.SpanStyle(color = activeColor))
                            append(line.text.take(revealedChars))
                            pop()
                            pushStyle(androidx.compose.ui.text.SpanStyle(color = inactiveColor))
                            append(line.text.drop(revealedChars))
                            pop()
                        }
                        Text(
                            karaokeText,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            lineHeight = 24.sp,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp)
                        )
                    } else if (displayMode == "full") {
                        val lyricsListState = rememberLazyListState()
                        LaunchedEffect(record.trackName, activeIndex, displayMode) {
                            if (timedLines.isNotEmpty()) {
                                lyricsListState.animateScrollToItem((activeIndex - 2).coerceAtLeast(0))
                            }
                        }
                        LazyColumn(
                            state = lyricsListState,
                            modifier = Modifier.fillMaxWidth().height(220.dp),
                            verticalArrangement = Arrangement.spacedBy(7.dp)
                        ) {
                            itemsIndexed(timedLines) { index, line ->
                                Text(
                                    line.text,
                                    color = if (index == activeIndex) activeColor else inactiveColor,
                                    fontSize = if (index == activeIndex) 14.sp else 12.sp,
                                    fontWeight = if (index == activeIndex) FontWeight.SemiBold else FontWeight.Normal,
                                    lineHeight = 18.sp,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            visibleLines.forEach { index ->
                                Text(
                                    timedLines[index].text,
                                    color = if (index == activeIndex) activeColor else inactiveColor,
                                    fontSize = if (index == activeIndex) 14.sp else 12.sp,
                                    fontWeight = if (index == activeIndex) FontWeight.SemiBold else FontWeight.Normal,
                                    lineHeight = 18.sp
                                )
                            }
                        }
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(
                            when (displayMode) {
                                "single" -> plainText.lineSequence().firstOrNull().orEmpty()
                                "full", "karaoke" -> plainText
                                else -> plainText.lineSequence().take(3).joinToString("\n")
                            },
                            color = inactiveColor,
                            fontSize = 12.sp,
                            lineHeight = 18.sp
                        )
                        if (displayMode == "karaoke") {
                            Text(
                                "Karaoke mode requires synchronized lyrics.",
                                color = Muted,
                                fontSize = 10.sp
                            )
                        }
                    }
                }
                if (!translatedText.isNullOrBlank()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (translationIsManual) "ترجمهٔ ویرایش‌شده" else "ترجمهٔ خودکار",
                            color = Muted,
                            fontSize = 9.sp
                        )
                        Text(
                            "ویرایش ترجمه",
                            color = Gold,
                            fontSize = 10.sp,
                            modifier = Modifier.clickable {
                                editedTranslation = translatedText
                                showTranslationEditor = true
                            }
                        )
                        if (translationIsManual) {
                            Text(
                                "بازگشت",
                                color = Muted,
                                fontSize = 10.sp,
                                modifier = Modifier.clickable(onClick = onResetTranslation)
                            )
                        }
                    }
                    val translatedLines = translatedText.split('\n')
                    val alignedToTimedLyrics = timedLines.isNotEmpty() &&
                        translatedLines.size == timedLines.size
                    Text(
                        "ترجمه فارسی",
                        color = Gold,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 10.dp, bottom = 4.dp)
                    )
                    if (alignedToTimedLyrics) {
                        val translationIndices = when (displayMode) {
                            "single", "karaoke" -> listOf(
                                timedLines.indexOfLast { it.timeMs <= positionMs }.coerceAtLeast(0)
                            )
                            "full" -> translatedLines.indices.toList()
                            else -> {
                                val active = timedLines.indexOfLast { it.timeMs <= positionMs }.coerceAtLeast(0)
                                (active - 1..active + 1).filter { it in translatedLines.indices }
                            }
                        }
                        if (displayMode == "karaoke") {
                            val activeTranslationIndex = timedLines.indexOfLast { it.timeMs <= positionMs }.coerceAtLeast(0)
                            val activeOriginalLine = timedLines[activeTranslationIndex]
                            val nextLineTime = timedLines.getOrNull(activeTranslationIndex + 1)?.timeMs
                                ?: (activeOriginalLine.timeMs + 4000L)
                            val estimatedLineDuration = (nextLineTime - activeOriginalLine.timeMs).coerceAtLeast(1000L)
                            val lineProgress = (
                                (positionMs - activeOriginalLine.timeMs).toFloat() / estimatedLineDuration.toFloat()
                            ).coerceIn(0f, 1f)
                            val translatedCurrentLine = translatedLines.getOrElse(activeTranslationIndex) { "" }
                            val translatedRevealedChars = (translatedCurrentLine.length * lineProgress)
                                .toInt().coerceIn(0, translatedCurrentLine.length)
                            val translatedKaraokeText = androidx.compose.ui.text.buildAnnotatedString {
                                pushStyle(androidx.compose.ui.text.SpanStyle(color = activeColor))
                                append(translatedCurrentLine.take(translatedRevealedChars))
                                pop()
                                pushStyle(androidx.compose.ui.text.SpanStyle(color = inactiveColor))
                                append(translatedCurrentLine.drop(translatedRevealedChars))
                                pop()
                            }
                            Text(
                                translatedKaraokeText,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                lineHeight = 22.sp,
                                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)
                            )
                            Text(
                                "هماهنگی ترجمه به‌صورت تقریبی و بر اساس زمان‌بندی هر سطر است.",
                                color = Muted,
                                fontSize = 9.sp
                            )
                        } else if (displayMode == "full") {
                            val translatedListState = rememberLazyListState()
                            val activeTranslationIndex = timedLines.indexOfLast { it.timeMs <= positionMs }.coerceAtLeast(0)
                            LaunchedEffect(record.trackName, activeTranslationIndex, displayMode) {
                                translatedListState.animateScrollToItem((activeTranslationIndex - 2).coerceAtLeast(0))
                            }
                            LazyColumn(
                                state = translatedListState,
                                modifier = Modifier.fillMaxWidth().height(170.dp),
                                verticalArrangement = Arrangement.spacedBy(7.dp)
                            ) {
                                itemsIndexed(translatedLines) { index, line ->
                                    Text(
                                        line,
                                        color = if (index == activeTranslationIndex) activeColor else inactiveColor,
                                        fontSize = if (index == activeTranslationIndex) 13.sp else 11.sp,
                                        fontWeight = if (index == activeTranslationIndex) FontWeight.SemiBold else FontWeight.Normal,
                                        lineHeight = 19.sp,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                translationIndices.forEach { index ->
                                    Text(
                                        translatedLines.getOrElse(index) { "" },
                                        color = if (index == timedLines.indexOfLast { it.timeMs <= positionMs }.coerceAtLeast(0)) activeColor else inactiveColor,
                                        fontSize = 12.sp,
                                        lineHeight = 19.sp,
                                        fontWeight = if (index == timedLines.indexOfLast { it.timeMs <= positionMs }.coerceAtLeast(0)) FontWeight.SemiBold else FontWeight.Normal
                                    )
                                }
                            }
                        }
                    } else {
                        val normalizedTranslation = translatedText
                            .replace("\r\n", "\n")
                            .replace('\r', '\n')
                        val untimedTranslationLines = normalizedTranslation.split('\n')
                        val visibleTranslationLines = when (displayMode) {
                            "single" -> untimedTranslationLines.take(1)
                            "three" -> untimedTranslationLines.take(3)
                            else -> untimedTranslationLines
                        }
                        if (displayMode == "full") {
                            val untimedTranslationState = rememberLazyListState()
                            LazyColumn(
                                state = untimedTranslationState,
                                modifier = Modifier.fillMaxWidth().height(170.dp),
                                verticalArrangement = Arrangement.spacedBy(7.dp)
                            ) {
                                itemsIndexed(untimedTranslationLines) { _, line ->
                                    Text(
                                        line,
                                        color = inactiveColor,
                                        fontSize = 12.sp,
                                        lineHeight = 19.sp,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                visibleTranslationLines.forEach { line ->
                                    Text(
                                        line,
                                        color = inactiveColor,
                                        fontSize = 12.sp,
                                        lineHeight = 19.sp,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                        }
                        if (displayMode == "karaoke" && timedLines.isEmpty()) {
                            Text(
                                "این آهنگ زمان‌بندی سطر ندارد؛ هماهنگی کاراوکه برای ترجمه ممکن نیست.",
                                color = Muted,
                                fontSize = 9.sp
                            )
                        }
                        if (timedLines.isNotEmpty()) {
                            Text(
                                "تعداد سطرهای ترجمه با متن زمان‌بندی‌شده برابر نیست؛ ترجمه جداگانه و سطر‌به‌سطر نمایش داده می‌شود.",
                                color = Muted,
                                fontSize = 9.sp
                            )
                        }
                    }
                } else if (translationMessage.isNotBlank()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(translationMessage, color = Muted, fontSize = 10.sp, modifier = Modifier.weight(1f))
                        if (!translationMessage.contains("در حال")) {
                            Text(
                                "تلاش دوباره",
                                color = Gold,
                                fontSize = 10.sp,
                                modifier = Modifier.clickable(onClick = onRetryTranslation).padding(start = 8.dp)
                            )
                        }
                    }
                }
                Text(
                    "${record.trackName} · ${record.artistName}",
                    color = Muted,
                    fontSize = 9.sp,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
    if (showTranslationEditor) {
        AlertDialog(
            onDismissRequest = { showTranslationEditor = false },
            title = { Text("ویرایش ترجمهٔ فارسی", color = MainText) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "ترجمه را طبیعی‌تر و متناسب با مفهوم آهنگ اصلاح کن. این نسخه فقط برای همین آهنگ ذخیره می‌شود.",
                        color = Muted,
                        fontSize = 11.sp
                    )
                    OutlinedTextField(
                        value = editedTranslation,
                        onValueChange = {
                            editedTranslation = it
                            translationEditError = null
                        },
                        modifier = Modifier.fillMaxWidth().height(260.dp),
                        minLines = 6,
                        maxLines = 12,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = MainText,
                            unfocusedTextColor = MainText,
                            disabledTextColor = Muted,
                            cursorColor = Gold,
                            focusedBorderColor = Gold,
                            unfocusedBorderColor = Muted,
                            focusedLabelColor = Gold,
                            unfocusedLabelColor = Muted
                        )
                    )
                    translationEditError?.let { error ->
                        Text(error, color = Color(0xFFE0A070), fontSize = 10.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val expectedLines = record?.let { currentRecord ->
                            val syncedCount = currentRecord.syncedLyrics?.let { parseTimedLyrics(it).size } ?: 0
                            if (syncedCount > 0) syncedCount
                            else currentRecord.plainLyrics.orEmpty().replace("\r\n", "\n").replace('\r', '\n').split('\n').size
                        } ?: 0
                        val editedLines = editedTranslation.replace("\r\n", "\n").replace('\r', '\n').split('\n').size
                        if (expectedLines > 0 && editedLines != expectedLines) {
                            translationEditError = "برای حفظ ترتیب سطرها، ترجمه باید دقیقاً $expectedLines سطر داشته باشد؛ اکنون $editedLines سطر دارد."
                        } else {
                            onSaveTranslation(editedTranslation.trim())
                            showTranslationEditor = false
                        }
                    },
                    enabled = editedTranslation.isNotBlank()
                ) { Text("ذخیره", color = Gold) }
            },
            dismissButton = {
                TextButton(onClick = { showTranslationEditor = false }) {
                    Text("انصراف", color = Muted)
                }
            },
            containerColor = Panel
        )
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(label, color = Muted, fontSize = 11.sp)
        Spacer(Modifier.width(12.dp))
        Text(value, color = MainText, fontSize = 11.sp, textAlign = androidx.compose.ui.text.style.TextAlign.End)
    }
}

@Composable
private fun ArtistProfileCard(artistName: String) {
    val context = LocalContext.current
    val profile = produceState<ArtistProfile?>(
        initialValue = null,
        key1 = artistName
    ) {
        value = withContext(Dispatchers.IO) {
            ArtistProfileRepository.fetch(artistName)
        }
    }

    Surface(
        color = Panel,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        val data = profile.value
        if (data == null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("ARTIST PROFILE", color = Gold, fontSize = 10.sp, letterSpacing = 1.2.sp)
                Spacer(Modifier.width(10.dp))
                Text("Loading information…", color = Muted, fontSize = 11.sp)
            }
        } else {
            Column(Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ArtistPortrait(data.imageUrl, Modifier.size(88.dp))
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(data.title, color = Gold, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                        Text("ARTIST PROFILE", color = Muted, fontSize = 9.sp, letterSpacing = 1.2.sp)
                        Text("Source: English Wikipedia", color = Muted, fontSize = 10.sp)
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(data.summary, color = MainText, fontSize = 12.sp, lineHeight = 18.sp)
                if (data.pageUrl != null) {
                    Text(
                        "Read source article ↗",
                        color = Gold,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .clickable {
                                try {
                                    context.startActivity(
                                        android.content.Intent(
                                            android.content.Intent.ACTION_VIEW,
                                            Uri.parse(data.pageUrl)
                                        )
                                    )
                                } catch (_: Exception) { }
                            }
                            .padding(top = 8.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ArtistPortrait(imageUrl: String?, modifier: Modifier = Modifier) {
    val bitmap = produceState<androidx.compose.ui.graphics.ImageBitmap?>(
        initialValue = null,
        key1 = imageUrl
    ) {
        value = if (imageUrl.isNullOrBlank()) null else withContext(Dispatchers.IO) {
            try {
                if (!imageUrl.startsWith("https://upload.wikimedia.org/")) null
                else {
                    val connection = java.net.URL(imageUrl).openConnection().apply {
                        connectTimeout = 5000
                        readTimeout = 7000
                    }
                    connection.getInputStream().use { stream ->
                        val options = BitmapFactory.Options().apply { inSampleSize = 2 }
                        BitmapFactory.decodeStream(stream, null, options)?.asImageBitmap()
                    }
                }
            } catch (_: Exception) {
                null
            }
        }
    }
    Surface(modifier = modifier, color = Color(0xFF292821), shape = RoundedCornerShape(12.dp)) {
        bitmap.value?.let {
            androidx.compose.foundation.Image(
                bitmap = it,
                contentDescription = "Artist portrait",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } ?: Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("♫", color = Gold, fontSize = 26.sp)
        }
    }
}

@Composable
private fun ArtworkPreview(url: String, modifier: Modifier = Modifier) {
    val bitmap = produceState<androidx.compose.ui.graphics.ImageBitmap?>(
        initialValue = null, key1 = url
    ) {
        value = withContext(Dispatchers.IO) {
            try { ArtworkRepository.loadPreview(url)?.asImageBitmap() } catch (_: Exception) { null }
        }
    }
    Surface(modifier = modifier, color = Panel, shape = RoundedCornerShape(8.dp)) {
        bitmap.value?.let {
            androidx.compose.foundation.Image(bitmap = it, contentDescription = "Artwork preview",
                contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } ?: Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("♫", color = Gold)
        }
    }
}

@Composable
private fun FavoriteHeart(
    isFavorite: Boolean,
    onClick: () -> Unit,
    fontSize: androidx.compose.ui.unit.TextUnit,
    modifier: Modifier = Modifier
) {
    val scale = remember { Animatable(1f) }
    var previousFavorite by remember { mutableStateOf(isFavorite) }
    val heartColor by animateColorAsState(
        targetValue = if (isFavorite) Gold else Muted,
        animationSpec = tween(durationMillis = 180),
        label = "favoriteHeartColor"
    )

    LaunchedEffect(isFavorite) {
        if (previousFavorite != isFavorite) {
            if (isFavorite) {
                scale.animateTo(1.28f, animationSpec = tween(durationMillis = 110))
                scale.animateTo(
                    1f,
                    animationSpec = spring(dampingRatio = 0.42f, stiffness = 650f)
                )
            } else {
                scale.animateTo(0.9f, animationSpec = tween(durationMillis = 75))
                scale.animateTo(
                    1f,
                    animationSpec = spring(dampingRatio = 0.55f, stiffness = 700f)
                )
            }
            previousFavorite = isFavorite
        }
    }

    Text(
        text = if (isFavorite) "♥" else "♡",
        color = heartColor,
        fontSize = fontSize,
        modifier = modifier
            .graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
            }
            .clickable(onClick = onClick)
            .padding(2.dp)
    )
}

private fun formatTime(milliseconds: Long): String {
    if (milliseconds <= 0L) return "0:00"
    val totalSeconds = milliseconds / 1000L
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return "$minutes:${seconds.toString().padStart(2, '0')}"
}



private object AlbumArtworkCache {
    private val cache = object : LruCache<Long, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: Long, value: Bitmap): Int = value.byteCount
    }

    fun get(albumId: Long): Bitmap? = cache.get(albumId)

    fun put(albumId: Long, bitmap: Bitmap) {
        if (albumId > 0L && !bitmap.isRecycled) cache.put(albumId, bitmap)
    }

    fun remove(albumId: Long) { cache.remove(albumId) }
}

@Composable
private fun AlbumArtwork(albumId: Long, artworkRevision: Int, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val bitmap = produceState<androidx.compose.ui.graphics.ImageBitmap?>(
        initialValue = null,
        key1 = albumId to artworkRevision
    ) {
        value = if (albumId <= 0L) null else withContext(Dispatchers.IO) {
            try {
                val saved = ArtworkRepository.loadSavedArtwork(context, albumId)
                val cached = if (saved == null) AlbumArtworkCache.get(albumId) else null
                val decoded = saved ?: cached ?: run {
                    val artworkUri = Uri.parse("content://media/external/audio/albumart/$albumId")
                    context.contentResolver.openInputStream(artworkUri)?.use { stream ->
                        val options = BitmapFactory.Options().apply { inSampleSize = 4 }
                        BitmapFactory.decodeStream(stream, null, options)
                    }
                }
                if (decoded != null && cached == null && saved == null) AlbumArtworkCache.put(albumId, decoded)
                decoded?.asImageBitmap()
            } catch (_: Exception) {
                null
            }
        }
    }
    Surface(modifier = modifier, color = Color(0xFF292821), shape = RoundedCornerShape(10.dp)) {
        val image = bitmap.value
        if (image != null) {
            androidx.compose.foundation.Image(
                bitmap = image,
                contentDescription = "Album artwork",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("♫", color = Gold, fontSize = 22.sp)
            }
        }
    }
}
