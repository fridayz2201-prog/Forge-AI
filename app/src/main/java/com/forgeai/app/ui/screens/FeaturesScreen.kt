package com.forgeai.app.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.forgeai.app.download.DownloadStatus
import com.forgeai.app.download.ForgeDownloadStore
import com.forgeai.app.download.formatSpeed
import com.forgeai.app.music.ForgeMusicLibrary
import com.forgeai.app.music.ForgeMusicService
import com.forgeai.app.ui.navigation.ForgeRoute
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class FeatureTile(
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val accent: Color,
    val route: String
)

@Composable
fun FeaturesScreen(
    onNavigate: (String) -> Unit
) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { ForgeDownloadStore.ensureLoaded(ctx) }
    val musicLib by ForgeMusicLibrary.state.collectAsState()
    val musicPlay by ForgeMusicService.playback.collectAsState()
    val dlSnap by ForgeDownloadStore.snapshot.collectAsState()

    val dlActive = dlSnap.items.count { it.status == DownloadStatus.DOWNLOADING }
    val dlSpeed = dlSnap.items.filter { it.status == DownloadStatus.DOWNLOADING }.sumOf { it.speedBps }

    val now = remember { Date() }
    val clockLabel = remember { SimpleDateFormat("HH:mm • EEE, MMM d", Locale.getDefault()).format(now) }

    val musicSub = when {
        musicPlay.currentTrack != null && musicPlay.isPlaying -> "Playing: ${musicPlay.currentTrack!!.title}"
        musicPlay.currentTrack != null -> "Paused: ${musicPlay.currentTrack!!.title}"
        musicLib.songs.isNotEmpty() -> "${musicLib.songs.size} offline songs"
        else -> "Offline player & Driver Mode"
    }
    val dlSub = when {
        dlActive > 0 -> "$dlActive active • ${formatSpeed(dlSpeed)}"
        else -> "${dlSnap.completedCount} completed"
    }

    val tiles = listOf(
        FeatureTile("Music", musicSub, Icons.Filled.MusicNote, Color(0xFF7CA7F8), ForgeRoute.Music.route),
        FeatureTile("Downloads", dlSub, Icons.Filled.Download, Color(0xFF69C5A8), ForgeRoute.Downloads.route),
        FeatureTile("Time & Calendar", clockLabel, Icons.Filled.CalendarMonth, Color(0xFFE3B36B), ForgeRoute.TimeCalendar.route),
        FeatureTile("Files", "Browse, sizes & ZIP", Icons.Filled.Folder, Color(0xFFA78BFA), ForgeRoute.Files.route),
        FeatureTile("Benchmark", "Speed & RAM test", Icons.Filled.Speed, Color(0xFF79B8D1), ForgeRoute.Benchmark.route),
        FeatureTile("Storage", "AI models & cache", Icons.Filled.Storage, Color(0xFF9AA5B4), ForgeRoute.Storage.route)
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column {
            Text(
                "Features",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xFFDCE1E8)
            )
            Text(
                "Tools built into FORGE — lightweight and fast",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF7D8796)
            )
        }

        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            items(tiles) { tile ->
                Surface(
                    onClick = { onNavigate(tile.route) },
                    color = Color(0xFF1A202C),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth().height(124.dp)
                ) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(14.dp),
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        Box(
                            modifier = Modifier.size(38.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            Icon(
                                imageVector = tile.icon,
                                contentDescription = tile.title,
                                tint = tile.accent,
                                modifier = Modifier.size(28.dp)
                            )
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                tile.title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Medium,
                                color = Color(0xFFDCE1E8),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                tile.subtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF7D8796),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}
