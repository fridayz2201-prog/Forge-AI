package com.forgeai.app.ui.screens

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatterySaver
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DirectionsBike
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Warning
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
import com.forgeai.app.core.ForgeMonkMode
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
    onNavigate: (String) -> Unit,
    onUnloadAi: () -> Unit = {}
) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) {
        ForgeDownloadStore.ensureLoaded(ctx)
        ForgeMonkMode.scan(ctx)
    }

    val musicLib by ForgeMusicLibrary.state.collectAsState()
    val musicPlay by ForgeMusicService.playback.collectAsState()
    val dlSnap by ForgeDownloadStore.snapshot.collectAsState()
    val monkReport by ForgeMonkMode.report.collectAsState()

    var driverOn by remember { mutableStateOf(ForgeMusicLibrary.loadDriverModePref(ctx)) }
    var driverVol by remember { mutableIntStateOf(ForgeMusicLibrary.loadDriverVolumePref(ctx)) }
    var showMonkDetails by remember { mutableStateOf(false) }

    val dlActive = dlSnap.items.count { it.status == DownloadStatus.DOWNLOADING }
    val dlSpeed = dlSnap.items.filter { it.status == DownloadStatus.DOWNLOADING }.sumOf { it.speedBps }

    val now = remember { Date() }
    val clockLabel = remember { SimpleDateFormat("HH:mm • EEE, MMM d", Locale.getDefault()).format(now) }

    val musicSub = when {
        musicPlay.currentTrack != null && musicPlay.isPlaying -> "Playing: ${musicPlay.currentTrack!!.title}"
        musicPlay.currentTrack != null -> "Paused: ${musicPlay.currentTrack!!.title}"
        musicLib.songs.isNotEmpty() -> "${musicLib.songs.size} offline songs"
        else -> "Offline player"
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

    val cardBg = Color(0xFF1A202C)
    val softText = Color(0xFFDCE1E8)
    val mutedText = Color(0xFF7D8796)
    val monkGreen = Color(0xFF69C5A8)
    val driverBlue = Color(0xFF7CA7F8)

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column {
                Text(
                    "Features",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = softText
                )
                Text(
                    "Quick modes and tools built into FORGE",
                    style = MaterialTheme.typography.bodySmall,
                    color = mutedText
                )
            }
        }

        // ---- Quick Modes: Driver Mode + Monk Mode ----
        item {
            Surface(color = cardBg, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    // Driver Mode row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Filled.DirectionsBike, contentDescription = null, tint = if (driverOn) driverBlue else mutedText)
                            Column {
                                Text("Driver Mode", style = MaterialTheme.typography.titleSmall, color = softText)
                                Text(
                                    if (driverOn) "Locks volume back to $driverVol% (1s after spike)"
                                    else "Stops delivery notif volume spikes",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = mutedText
                                )
                            }
                        }
                        Switch(
                            checked = driverOn,
                            onCheckedChange = { on ->
                                driverOn = on
                                ForgeMusicService.setDriverMode(ctx, on)
                            }
                        )
                    }

                    if (driverOn) {
                        Column {
                            Text(
                                "Target volume: $driverVol%",
                                style = MaterialTheme.typography.labelSmall,
                                color = driverBlue
                            )
                            Slider(
                                value = driverVol.toFloat(),
                                onValueChange = { v ->
                                    driverVol = v.toInt()
                                    ForgeMusicLibrary.saveDriverVolumePref(ctx, driverVol)
                                },
                                valueRange = 5f..100f
                            )
                        }
                    }

                    HorizontalDivider(color = Color(0xFF283142))

                    // Monk Mode row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Filled.BatterySaver, contentDescription = null, tint = if (monkReport.enabled) monkGreen else mutedText)
                            Column {
                                Text("Monk Mode", style = MaterialTheme.typography.titleSmall, color = softText)
                                Text(
                                    "Score ${monkReport.efficiencyScore}/100 • ${monkReport.batteryPct}% • ${String.format(Locale.getDefault(), "%.1f°C", monkReport.tempC)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (monkReport.enabled) monkGreen else mutedText
                                )
                            }
                        }
                        Switch(
                            checked = monkReport.enabled,
                            onCheckedChange = { on ->
                                ForgeMonkMode.setEnabled(ctx, on, unloadAi = onUnloadAi)
                                showMonkDetails = on
                            }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = {
                            ForgeMonkMode.scan(ctx)
                            showMonkDetails = !showMonkDetails
                        }) {
                            Text(if (showMonkDetails) "Hide Battery Scan" else "Show Battery Scan & Tips")
                        }
                        IconButton(onClick = {
                            ForgeMonkMode.scan(ctx)
                            showMonkDetails = true
                        }) {
                            Icon(Icons.Filled.Refresh, contentDescription = "Rescan", tint = monkGreen, modifier = Modifier.size(18.dp))
                        }
                    }

                    if (showMonkDetails) {
                        if (monkReport.autoActionsDone.isNotEmpty()) {
                            Surface(color = Color(0xFF142420), shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("Applied automatically:", style = MaterialTheme.typography.labelMedium, color = monkGreen)
                                    monkReport.autoActionsDone.forEach { act ->
                                        Text("• $act", style = MaterialTheme.typography.labelSmall, color = softText)
                                    }
                                }
                            }
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            monkReport.tips.forEach { tip ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        if (tip.ok) Icons.Filled.CheckCircle else Icons.Filled.Warning,
                                        contentDescription = null,
                                        tint = if (tip.ok) monkGreen else Color(0xFFE3B36B),
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(tip.title, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = softText)
                                        Text(tip.detail, style = MaterialTheme.typography.labelSmall, color = mutedText)
                                    }
                                    if (tip.actionLabel != null && tip.actionIntent != null) {
                                        TextButton(onClick = {
                                            runCatching {
                                                ctx.startActivity(Intent(tip.actionIntent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                            }
                                        }) {
                                            Text(tip.actionLabel, style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                }
                            }
                        }

                        Text(
                            "Tip: ~1%/hr is realistic in screen-off standby with Mobile Data, GPS, and Bluetooth off.",
                            style = MaterialTheme.typography.labelSmall,
                            color = mutedText
                        )
                    }
                }
            }
        }

        // ---- Feature Cards (2-column pairs) ----
        items(tiles.chunked(2)) { pair ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                pair.forEach { tile ->
                    Surface(
                        onClick = { onNavigate(tile.route) },
                        color = cardBg,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f).height(118.dp)
                    ) {
                        Column(
                            modifier = Modifier.fillMaxSize().padding(14.dp),
                            verticalArrangement = Arrangement.SpaceBetween
                        ) {
                            Icon(
                                imageVector = tile.icon,
                                contentDescription = tile.title,
                                tint = tile.accent,
                                modifier = Modifier.size(26.dp)
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    tile.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = softText,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    tile.subtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = mutedText,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}
