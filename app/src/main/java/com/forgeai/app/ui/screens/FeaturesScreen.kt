package com.forgeai.app.ui.screens

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.speech.tts.TextToSpeech

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.DirectionsBike
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.RecordVoiceOver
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
import com.forgeai.app.core.ForgeShizukuBridge
import com.forgeai.app.core.ShizukuStatus
import com.forgeai.app.download.DownloadStatus
import com.forgeai.app.download.ForgeDownloadStore
import com.forgeai.app.download.formatSpeed
import com.forgeai.app.music.ForgeMusicLibrary
import com.forgeai.app.music.ForgeMusicService
import com.forgeai.app.overlay.ForgeOverlayService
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
    LaunchedEffect(Unit) {
        ForgeDownloadStore.ensureLoaded(ctx)
    }

    val musicLib by ForgeMusicLibrary.state.collectAsState()
    val musicPlay by ForgeMusicService.playback.collectAsState()
    val dlSnap by ForgeDownloadStore.snapshot.collectAsState()

    var driverOn by remember { mutableStateOf(ForgeMusicLibrary.loadDriverModePref(ctx)) }
    var driverVol by remember { mutableIntStateOf(ForgeMusicLibrary.loadDriverVolumePref(ctx)) }
    var shizukuStatus by remember { mutableStateOf(ForgeShizukuBridge.getStatus(ctx)) }
    val overlayPrefs = remember { ctx.getSharedPreferences("forge_overlay_prefs", Context.MODE_PRIVATE) }
    var showVoiceDialog by remember { mutableStateOf(false) }
    var savedVoiceName by remember { mutableStateOf(overlayPrefs.getString("voice_name", "").orEmpty()) }
    var voiceRate by remember { mutableFloatStateOf(overlayPrefs.getFloat("voice_rate", 1.0f)) }
    var voicePitch by remember { mutableFloatStateOf(overlayPrefs.getFloat("voice_pitch", 1.0f)) }
    var availableVoices by remember { mutableStateOf<List<String>>(emptyList()) }
    var previewTts by remember { mutableStateOf<TextToSpeech?>(null) }

    DisposableEffect(showVoiceDialog) {
        if (showVoiceDialog) {
            var localTts: TextToSpeech? = null
            localTts = TextToSpeech(ctx) { st ->
                if (st == TextToSpeech.SUCCESS) {
                    val list = runCatching {
                        localTts?.voices
                            ?.sortedBy { it.name }
                            ?.map { it.name }
                            .orEmpty()
                    }.getOrDefault(emptyList())
                    availableVoices = list
                }
            }
            previewTts = localTts
        }
        onDispose {
            runCatching { previewTts?.stop() }
            runCatching { previewTts?.shutdown() }
            previewTts = null
        }
    }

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
                    "Driver mode and tools built into FORGE",
                    style = MaterialTheme.typography.bodySmall,
                    color = mutedText
                )
            }
        }

        // ---- Driver Mode ----
        item {
            Surface(color = cardBg, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
                                    else "2x HUD, big music controls & volume lock",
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

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Shizuku Bridge", style = MaterialTheme.typography.titleSmall, color = softText)
                            Text(
                                when (shizukuStatus) {
                                    ShizukuStatus.READY -> "Connected — full device settings unlocked"
                                    ShizukuStatus.NEEDS_PERMISSION -> "Running — tap Allow to wire to FORGE"
                                    ShizukuStatus.NOT_RUNNING -> "Installed — start Shizuku to unlock settings"
                                    ShizukuStatus.NOT_INSTALLED -> "Not installed (optional for system toggles)"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (shizukuStatus == ShizukuStatus.READY) Color(0xFF69C5A8) else mutedText
                            )
                        }
                        TextButton(onClick = {
                            val st = ForgeShizukuBridge.getStatus(ctx)
                            shizukuStatus = st
                            if (st == ShizukuStatus.NEEDS_PERMISSION) {
                                ForgeShizukuBridge.requestPermission()
                            } else if (st == ShizukuStatus.NOT_RUNNING) {
                                ForgeShizukuBridge.openShizukuApp(ctx)
                            }
                        }) {
                            Text(
                                when (shizukuStatus) {
                                    ShizukuStatus.READY -> "Refresh"
                                    ShizukuStatus.NEEDS_PERMISSION -> "Allow"
                                    ShizukuStatus.NOT_RUNNING -> "Open"
                                    ShizukuStatus.NOT_INSTALLED -> "Check"
                                }
                            )
                        }
                    }

                    HorizontalDivider(color = Color(0xFF283142))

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
                            Icon(Icons.Filled.RecordVoiceOver, contentDescription = null, tint = driverBlue)
                            Column {
                                Text("HUD Voice", style = MaterialTheme.typography.titleSmall, color = softText)
                                Text(
                                    if (savedVoiceName.isBlank()) "System default • ${String.format(Locale.US, "%.1fx", voiceRate)}"
                                    else "${savedVoiceName.take(26)} • ${String.format(Locale.US, "%.1fx", voiceRate)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = mutedText,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        TextButton(onClick = { showVoiceDialog = true }) {
                            Text("Options")
                        }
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

    if (showVoiceDialog) {
        AlertDialog(
            onDismissRequest = { showVoiceDialog = false },
            title = { Text("HUD Voice Options") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Speed: ${String.format(Locale.US, "%.2fx", voiceRate)}",
                        style = MaterialTheme.typography.labelSmall
                    )
                    Slider(
                        value = voiceRate,
                        onValueChange = { v ->
                            voiceRate = v
                            overlayPrefs.edit().putFloat("voice_rate", v).apply()
                            ForgeOverlayService.instance?.applySavedVoice()
                        },
                        valueRange = 0.7f..1.6f
                    )
                    Text(
                        "Pitch: ${String.format(Locale.US, "%.2fx", voicePitch)}",
                        style = MaterialTheme.typography.labelSmall
                    )
                    Slider(
                        value = voicePitch,
                        onValueChange = { v ->
                            voicePitch = v
                            overlayPrefs.edit().putFloat("voice_pitch", v).apply()
                            ForgeOverlayService.instance?.applySavedVoice()
                        },
                        valueRange = 0.7f..1.4f
                    )
                    Text(
                        "Tip: Install Sherpa-ONNX TTS Engine with Kokoro-82M or Piper to get studio-grade offline voices right in this list.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 220.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        item {
                            TextButton(
                                onClick = {
                                    savedVoiceName = ""
                                    overlayPrefs.edit().remove("voice_name").apply()
                                    ForgeOverlayService.instance?.applySavedVoice()
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    if (savedVoiceName.isBlank()) "✓ System Default" else "System Default",
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                        items(availableVoices) { vName ->
                            TextButton(
                                onClick = {
                                    savedVoiceName = vName
                                    overlayPrefs.edit().putString("voice_name", vName).apply()
                                    ForgeOverlayService.instance?.applySavedVoice()
                                    val t = previewTts
                                    if (t != null) {
                                        val match = runCatching { t.voices?.firstOrNull { it.name == vName } }.getOrNull()
                                        if (match != null) runCatching { t.voice = match }
                                        runCatching { t.setSpeechRate(voiceRate); t.setPitch(voicePitch) }
                                        runCatching { t.speak("Yes sir, ready.", TextToSpeech.QUEUE_FLUSH, null, "preview") }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    if (savedVoiceName == vName) "✓ $vName" else vName,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showVoiceDialog = false }) { Text("Done") }
            },
            dismissButton = {
                TextButton(onClick = {
                    runCatching {
                        ctx.startActivity(Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }.onFailure {
                        runCatching {
                            ctx.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }
                }) { Text("TTS Engine") }
            }
        )
    }
}
