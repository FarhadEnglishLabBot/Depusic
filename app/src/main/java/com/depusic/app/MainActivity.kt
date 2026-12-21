package com.depusic.app

import android.Manifest
import android.content.ComponentName
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.launch

private val Ink = Color(0xFF11110F)
private val Panel = Color(0xFF1B1B18)
private val Gold = Color(0xFFE1C58B)
private val MainText = Color(0xFFEEEAE1)
private val Muted = Color(0xFF969388)

private data class LocalTrack(
    val id: Long,
    val title: String,
    val artist: String,
    val duration: Long,
    val uri: Uri
)

class MainActivity : ComponentActivity() {
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private val tracks = mutableStateListOf<LocalTrack>()
    private val controllerReady = mutableStateOf(false)
    private val nowPlaying = mutableStateOf("Nothing playing")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        connectPlaybackService()

        val permission = audioPermission()
        val granted = ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED

        if (granted) loadLocalTracks()

        setContent {
            DepusicApp(
                tracks = tracks,
                nowPlaying = nowPlaying.value,
                onPlay = { track -> playTrack(track) },
                onScan = { loadLocalTracks() },
                permissionGranted = {
                    ContextCompat.checkSelfPermission(this, audioPermission()) ==
                        PackageManager.PERMISSION_GRANTED
                },
                onPermissionResult = { allowed ->
                    if (allowed) loadLocalTracks()
                },
                controllerReady = controllerReady.value
            )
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
                controllerReady.value = true
            } catch (_: Exception) {
                controllerReady.value = false
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun loadLocalTracks() {
        lifecycleScope.launch {
            val result = mutableListOf<LocalTrack>()
            val collection = MediaStore.Audio.Media.getContentUri(
                MediaStore.VOLUME_EXTERNAL
            )
            val projection = arrayOf(
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.DURATION
            )
            val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
            val sort = "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC"

            try {
                contentResolver.query(collection, projection, selection, null, sort)?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                    val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                    val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                    val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)

                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idCol)
                        val title = cursor.getString(titleCol) ?: "Unknown title"
                        val artist = cursor.getString(artistCol)
                            ?.takeUnless { it == "<unknown>" } ?: "Unknown artist"
                        val duration = cursor.getLong(durationCol)
                        val uri = Uri.withAppendedPath(collection, id.toString())
                        result += LocalTrack(id, title, artist, duration, uri)
                    }
                }
            } catch (_: SecurityException) {
                // Permission may have been revoked while scanning.
            }

            tracks.clear()
            tracks.addAll(result)
        }
    }

    private fun playTrack(track: LocalTrack) {
        val controller = mediaController ?: return
        val metadata = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .build()
        controller.setMediaItem(
            MediaItem.Builder()
                .setUri(track.uri)
                .setMediaMetadata(metadata)
                .build()
        )
        controller.prepare()
        controller.play()
        nowPlaying.value = track.title
    }

    override fun onDestroy() {
        controllerFuture?.let { MediaController.releaseFuture(it) }
        mediaController = null
        super.onDestroy()
    }
}

@Composable
private fun DepusicApp(
    tracks: List<LocalTrack>,
    nowPlaying: String,
    onPlay: (LocalTrack) -> Unit,
    onScan: () -> Unit,
    permissionGranted: () -> Boolean,
    onPermissionResult: (Boolean) -> Unit,
    controllerReady: Boolean
) {
    var selectedTab by remember { mutableStateOf(1) }
    var hasPermission by remember { mutableStateOf(permissionGranted()) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasPermission = granted
        onPermissionResult(granted)
    }
    val tabs = listOf("Home", "Library", "Playlists", "Settings")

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
                                Text(
                                    title,
                                    color = if (selectedTab == index) Gold else Muted
                                )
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
                Text(
                    tabs[selectedTab],
                    color = MainText,
                    fontSize = 29.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(16.dp))

                if (selectedTab == 1) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("${tracks.size} local tracks", color = Muted, fontSize = 12.sp)
                        Button(onClick = {
                            if (hasPermission) onScan()
                            else permissionLauncher.launch(
                                if (Build.VERSION.SDK_INT >= 33)
                                    Manifest.permission.READ_MEDIA_AUDIO
                                else Manifest.permission.READ_EXTERNAL_STORAGE
                            )
                        }) {
                            Text(if (hasPermission) "Rescan" else "Allow music access")
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    if (!hasPermission) {
                        Text(
                            "Allow access to audio files to show music stored on this device.",
                            color = Muted
                        )
                    } else if (tracks.isEmpty()) {
                        Text(
                            "No music files found. Add audio files to your device and scan again.",
                            color = Muted
                        )
                    } else {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(tracks, key = { it.id }) { track ->
                                Surface(
                                    color = Panel,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onPlay(track) }
                                ) {
                                    Column(Modifier.padding(14.dp)) {
                                        Text(track.title, color = MainText, fontWeight = FontWeight.Medium)
                                        Text(track.artist, color = Muted, fontSize = 12.sp)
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
                            Text(
                                when (selectedTab) {
                                    0 -> "Your music, your mood."
                                    2 -> "Playlists are next."
                                    else -> "Settings are being prepared."
                                },
                                color = MainText,
                                fontSize = 18.sp
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                if (selectedTab == 0) "Explore your local collection in Library."
                                else "This section will be implemented in the next milestone.",
                                color = Muted,
                                fontSize = 13.sp
                            )
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = Panel,
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Column(Modifier.padding(14.dp)) {
                        Text("NOW PLAYING", color = Gold, fontSize = 10.sp, letterSpacing = 1.5.sp)
                        Text(nowPlaying, color = MainText, fontSize = 14.sp)
                        Text(
                            if (controllerReady) "Playback engine ready" else "Connecting playback engine…",
                            color = Muted,
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }
    }
}
