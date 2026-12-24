package com.forgeai.app.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.forgeai.app.download.*
import java.io.File
import java.util.Locale

@Composable
fun DownloadsScreen() {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { ForgeDownloadStore.ensureLoaded(ctx) }
    val snap by ForgeDownloadStore.snapshot.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) }
    var showAddDialog by remember { mutableStateOf(false) }
    var urlInput by remember { mutableStateOf("") }
    var nameInput by remember { mutableStateOf("") }
    var urlError by remember { mutableStateOf<String?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf<DownloadCategory?>(null) }
    var pendingDelete by remember { mutableStateOf<DownloadItem?>(null) }

    val activeItems = remember(snap.items) {
        snap.items.filter { it.status != DownloadStatus.COMPLETED }
    }
    val completedItems = remember(snap.items, searchQuery, selectedCategory) {
        snap.items.filter { item ->
            item.status == DownloadStatus.COMPLETED &&
                (selectedCategory == null || item.category == selectedCategory) &&
                (searchQuery.isBlank() || item.filename.contains(searchQuery.trim(), ignoreCase = true))
        }
    }
    val downloadingCount = remember(snap.items) {
        snap.items.count { it.status == DownloadStatus.DOWNLOADING }
    }
    val queuedCount = remember(snap.items) {
        snap.items.count { it.status == DownloadStatus.QUEUED }
    }
    val totalSpeed = remember(snap.items) {
        snap.items.filter { it.status == DownloadStatus.DOWNLOADING }.sumOf { it.speedBps }
    }

    val cardBg = Color(0xFF1A202C)
    val softText = Color(0xFFDCE1E8)
    val mutedText = Color(0xFF7D8796)
    val accent = Color(0xFF6B9EFF)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        // Header row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(
                    "FORGE Downloads",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = softText
                )
                Text(
                    if (downloadingCount > 0) "$downloadingCount active • ${formatSpeed(totalSpeed)}"
                    else if (queuedCount > 0) "$queuedCount queued • idle"
                    else "${snap.completedCount} completed • ${formatBytesShort(snap.totalDownloadedEverBytes)} total",
                    style = MaterialTheme.typography.bodySmall,
                    color = mutedText
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (downloadingCount > 0 || queuedCount > 0) {
                    IconButton(onClick = { ForgeDownloadService.pauseAll(ctx) }) {
                        Icon(Icons.Filled.Pause, contentDescription = "Pause all", tint = softText)
                    }
                } else if (activeItems.any { it.status == DownloadStatus.PAUSED || it.status == DownloadStatus.FAILED }) {
                    IconButton(onClick = { ForgeDownloadService.resumeAll(ctx) }) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = "Resume all", tint = accent)
                    }
                }
                FilledTonalIconButton(onClick = {
                    urlError = null
                    showAddDialog = true
                }) {
                    Icon(Icons.Filled.Add, contentDescription = "Add URL")
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // Live summary strip
        Surface(
            color = cardBg,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                SummaryStat("Speed", formatSpeed(totalSpeed), accent)
                SummaryStat("Active", "$downloadingCount", softText)
                SummaryStat("Queue", "$queuedCount", softText)
                SummaryStat("Total", formatBytesShort(snap.totalDownloadedEverBytes), mutedText)
            }
        }

        Spacer(Modifier.height(10.dp))

        // 3 tabs
        TabRow(
            selectedTabIndex = selectedTab,
            containerColor = Color.Transparent,
            contentColor = accent
        ) {
            Tab(
                selected = selectedTab == 0,
                onClick = { selectedTab = 0 },
                text = { Text("Active (${activeItems.size})") }
            )
            Tab(
                selected = selectedTab == 1,
                onClick = { selectedTab = 1 },
                text = { Text("Files (${snap.items.count { it.status == DownloadStatus.COMPLETED }})") }
            )
            Tab(
                selected = selectedTab == 2,
                onClick = { selectedTab = 2 },
                text = { Text("Settings") }
            )
        }

        Spacer(Modifier.height(10.dp))

        when (selectedTab) {
            0 -> {
                if (activeItems.isEmpty()) {
                    EmptyDownloadsState(
                        title = "Queue is clear",
                        subtitle = "Tap + to add a direct link, share a URL from Brave/Chrome to FORGE, or ask the Agent: 'download https://...'",
                        actionLabel = "Add URL",
                        onAction = {
                            urlError = null
                            showAddDialog = true
                        }
                    )
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(activeItems, key = { it.id }) { item ->
                            ActiveDownloadCard(
                                item = item,
                                cardBg = cardBg,
                                softText = softText,
                                mutedText = mutedText,
                                accent = accent,
                                onPause = { ForgeDownloadService.pauseItem(ctx, item.id) },
                                onResume = { ForgeDownloadService.resumeItem(ctx, item.id) },
                                onRemove = { pendingDelete = item }
                            )
                        }
                    }
                }
            }

            1 -> {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Search downloaded files...") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterChip(
                        selected = selectedCategory == null,
                        onClick = { selectedCategory = null },
                        label = { Text("All") }
                    )
                    DownloadCategory.entries.forEach { cat ->
                        FilterChip(
                            selected = selectedCategory == cat,
                            onClick = { selectedCategory = if (selectedCategory == cat) null else cat },
                            label = { Text(cat.label) }
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                if (completedItems.isEmpty()) {
                    EmptyDownloadsState(
                        title = "No files found",
                        subtitle = if (searchQuery.isNotBlank() || selectedCategory != null)
                            "Try clearing your search or category filter."
                        else
                            "Completed downloads appear here with quick Open, Share, and Delete controls.",
                        actionLabel = if (searchQuery.isNotBlank() || selectedCategory != null) "Clear Filters" else "Add URL",
                        onAction = {
                            if (searchQuery.isNotBlank() || selectedCategory != null) {
                                searchQuery = ""
                                selectedCategory = null
                            } else {
                                urlError = null
                                showAddDialog = true
                            }
                        }
                    )
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(completedItems, key = { it.id }) { item ->
                            CompletedDownloadCard(
                                item = item,
                                cardBg = cardBg,
                                softText = softText,
                                mutedText = mutedText,
                                onOpen = { openDownloadedFile(ctx, item) },
                                onShare = { shareDownloadedFile(ctx, item) },
                                onDelete = { pendingDelete = item }
                            )
                        }
                    }
                }
            }

            2 -> {
                DownloadSettingsTab(
                    settings = snap.settings,
                    cardBg = cardBg,
                    softText = softText,
                    mutedText = mutedText,
                    onUpdate = { ForgeDownloadStore.updateSettings(ctx, it); ForgeDownloadWatcher.syncWithSettings(ctx) }
                )
            }
        }
    }

    if (showAddDialog) {
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("Add Download URL") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = {
                            urlInput = it
                            urlError = null
                        },
                        label = { Text("Direct HTTP/HTTPS URL") },
                        singleLine = true,
                        isError = urlError != null,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = { nameInput = it },
                        label = { Text("Custom filename (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    urlError?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val trimmed = urlInput.trim()
                    if (!isValidDownloadUrl(trimmed)) {
                        urlError = "Enter a valid http:// or https:// URL"
                        return@Button
                    }
                    ForgeDownloadService.enqueueUrl(
                        ctx,
                        trimmed,
                        customName = nameInput.trim().ifBlank { null },
                        autoStart = true
                    )
                    urlInput = ""
                    nameInput = ""
                    showAddDialog = false
                    selectedTab = 0
                }) {
                    Text("Download")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddDialog = false }) { Text("Cancel") }
            }
        )
    }

    pendingDelete?.let { item ->
        val isDone = item.status == DownloadStatus.COMPLETED
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(if (isDone) "Remove File?" else "Cancel Download?") },
            text = {
                Text(
                    if (isDone) "Remove '${item.filename}' from list only, or also delete it from storage?"
                    else "Stop and remove '${item.filename}' from the queue?"
                )
            },
            confirmButton = {
                Button(onClick = {
                    ForgeDownloadService.deleteItem(ctx, item.id, deleteFile = true)
                    pendingDelete = null
                }) {
                    Text(if (isDone) "Delete File" else "Remove")
                }
            },
            dismissButton = {
                Row {
                    if (isDone) {
                        TextButton(onClick = {
                            ForgeDownloadService.deleteItem(ctx, item.id, deleteFile = false)
                            pendingDelete = null
                        }) { Text("List Only") }
                    }
                    TextButton(onClick = { pendingDelete = null }) { Text("Cancel") }
                }
            }
        )
    }
}

@Composable
private fun SummaryStat(label: String, value: String, valueColor: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = valueColor)
        Text(label, style = MaterialTheme.typography.labelSmall, color = Color(0xFF7D8796))
    }
}

@Composable
private fun EmptyDownloadsState(
    title: String,
    subtitle: String,
    actionLabel: String,
    onAction: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 48.dp, start = 16.dp, end = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            Icons.Filled.Download,
            contentDescription = null,
            tint = Color(0xFF7D8796),
            modifier = Modifier.size(36.dp)
        )
        Text(title, style = MaterialTheme.typography.titleMedium, color = Color(0xFFDCE1E8))
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Color(0xFF7D8796))
        Spacer(Modifier.height(4.dp))
        OutlinedButton(onClick = onAction) { Text(actionLabel) }
    }
}

@Composable
private fun ActiveDownloadCard(
    item: DownloadItem,
    cardBg: Color,
    softText: Color,
    mutedText: Color,
    accent: Color,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onRemove: () -> Unit
) {
    val progress = if (item.totalBytes > 0L) {
        (item.downloadedBytes.toFloat() / item.totalBytes.toFloat()).coerceIn(0f, 1f)
    } else null
    val pct = progress?.let { (it * 100f).toInt() }

    Surface(
        color = cardBg,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        item.filename,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = softText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        buildString {
                            append(item.status.label)
                            if (item.connectionsUsed > 1 && item.status == DownloadStatus.DOWNLOADING) {
                                append(" • ${item.connectionsUsed}x parallel")
                            }
                            if (pct != null) append(" • $pct%")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (item.status == DownloadStatus.FAILED) Color(0xFFE07A7A) else mutedText
                    )
                }
                Row {
                    if (item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.QUEUED) {
                        IconButton(onClick = onPause) {
                            Icon(Icons.Filled.Pause, contentDescription = "Pause", tint = softText)
                        }
                    } else {
                        IconButton(onClick = onResume) {
                            Icon(
                                if (item.status == DownloadStatus.FAILED) Icons.Filled.Refresh else Icons.Filled.PlayArrow,
                                contentDescription = "Resume",
                                tint = accent
                            )
                        }
                    }
                    IconButton(onClick = onRemove) {
                        Icon(Icons.Filled.Close, contentDescription = "Remove", tint = mutedText)
                    }
                }
            }

            if (progress != null) {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = accent,
                    trackColor = Color(0xFF2B3445)
                )
            } else if (item.status == DownloadStatus.DOWNLOADING) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = accent,
                    trackColor = Color(0xFF2B3445)
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    "${formatBytesShort(item.downloadedBytes)} / ${if (item.totalBytes > 0L) formatBytesShort(item.totalBytes) else "?"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = mutedText
                )
                Text(
                    if (item.status == DownloadStatus.DOWNLOADING) {
                        "${formatSpeed(item.speedBps)} • ETA ${formatEta(item.etaSeconds)}"
                    } else {
                        item.category.label
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (item.status == DownloadStatus.DOWNLOADING) accent else mutedText
                )
            }

            item.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
                Text(
                    err,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFE07A7A),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun CompletedDownloadCard(
    item: DownloadItem,
    cardBg: Color,
    softText: Color,
    mutedText: Color,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        color = cardBg,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    item.filename,
                    style = MaterialTheme.typography.bodyMedium,
                    color = softText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    buildString {
                        append(item.category.label)
                        append(" • ")
                        append(formatBytesShort(if (item.totalBytes > 0L) item.totalBytes else item.downloadedBytes))
                        if (item.peakSpeedBps > 0L) {
                            append(" • peak ${formatSpeed(item.peakSpeedBps)}")
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = mutedText
                )
            }
            IconButton(onClick = onOpen) {
                Icon(Icons.Filled.FolderOpen, contentDescription = "Open", tint = softText)
            }
            IconButton(onClick = onShare) {
                Icon(Icons.Filled.Share, contentDescription = "Share", tint = softText)
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Filled.Delete, contentDescription = "Delete", tint = mutedText)
            }
        }
    }
}

@Composable
private fun DownloadSettingsTab(
    settings: DownloadSettings,
    cardBg: Color,
    softText: Color,
    mutedText: Color,
    onUpdate: (DownloadSettings) -> Unit
) {
    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        item {
            Surface(color = cardBg, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Auto-start shared links", style = MaterialTheme.typography.bodyMedium, color = softText)
                            Text("Start downloading immediately when you share a URL to FORGE", style = MaterialTheme.typography.labelSmall, color = mutedText)
                        }
                        Switch(
                            checked = settings.autoStartShared,
                            onCheckedChange = { onUpdate(settings.copy(autoStartShared = it)) }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Wi-Fi only", style = MaterialTheme.typography.bodyMedium, color = softText)
                            Text("Pause new transfers on mobile data", style = MaterialTheme.typography.labelSmall, color = mutedText)
                        }
                        Switch(
                            checked = settings.wifiOnly,
                            onCheckedChange = { onUpdate(settings.copy(wifiOnly = it)) }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Watch Downloads/ folder", style = MaterialTheme.typography.bodyMedium, color = softText)
                            Text("Auto-add browser-downloaded MP3s to FORGE Music (0% polling)", style = MaterialTheme.typography.labelSmall, color = mutedText)
                        }
                        Switch(
                            checked = settings.watchDownloadsFolder,
                            onCheckedChange = { onUpdate(settings.copy(watchDownloadsFolder = it)) }
                        )
                    }
                }
            }
        }

        item {
            Surface(color = cardBg, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Connections per file: ${settings.connectionsPerFile}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = softText
                    )
                    Text(
                        "Default 4 balances speed and battery on mobile. Auto-falls back to 1 if a server rejects Range requests.",
                        style = MaterialTheme.typography.labelSmall,
                        color = mutedText
                    )
                    Slider(
                        value = settings.connectionsPerFile.toFloat(),
                        onValueChange = { onUpdate(settings.copy(connectionsPerFile = it.toInt())) },
                        valueRange = 1f..8f,
                        steps = 6
                    )

                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Simultaneous files: ${settings.maxConcurrentFiles}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = softText
                    )
                    Slider(
                        value = settings.maxConcurrentFiles.toFloat(),
                        onValueChange = { onUpdate(settings.copy(maxConcurrentFiles = it.toInt())) },
                        valueRange = 1f..4f,
                        steps = 2
                    )
                }
            }
        }

        item {
            var apiText by remember(settings.converterApiUrl) { mutableStateOf(settings.converterApiUrl) }
            Surface(color = cardBg, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Audio Converter API (Optional)", style = MaterialTheme.typography.bodyMedium, color = softText)
                    Text(
                        "Direct video links convert to .m4a natively on your phone. For YouTube/social links, paste a Cobalt-compatible endpoint URL here.",
                        style = MaterialTheme.typography.labelSmall,
                        color = mutedText
                    )
                    OutlinedTextField(
                        value = apiText,
                        onValueChange = {
                            apiText = it
                            onUpdate(settings.copy(converterApiUrl = it.trim()))
                        },
                        placeholder = { Text("https://your-cobalt-instance.example") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        item {
            Surface(color = cardBg, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Engine & Android Limits", style = MaterialTheme.typography.titleSmall, color = softText)
                    Text(
                        "• Zero extra dependencies: built-in HttpURLConnection with full TLS.\n" +
                            "• Stops completely when idle (0% background battery drain).\n" +
                            "• Android does not allow silent browser-wide interception. Share any link from Brave/Chrome to FORGE, paste it here, or ask the Agent.\n" +
                            "• Downloads that require login cookies or JavaScript challenges must be downloaded inside your browser.",
                        style = MaterialTheme.typography.bodySmall,
                        color = mutedText
                    )
                }
            }
        }
    }
}

private fun mimeForFile(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase(Locale.getDefault())
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
}

private fun safeUriForFile(ctx: Context, f: File): Uri {
    return runCatching {
        FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)
    }.getOrElse { Uri.fromFile(f) }
}

private fun openDownloadedFile(ctx: Context, item: DownloadItem) {
    if (item.localPath.isBlank()) return
    val f = File(item.localPath)
    if (!f.exists()) return
    runCatching {
        val uri = safeUriForFile(ctx, f)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeForFile(item.filename))
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(Intent.createChooser(intent, "Open ${item.filename}"))
    }
}

private fun shareDownloadedFile(ctx: Context, item: DownloadItem) {
    if (item.localPath.isBlank()) return
    val f = File(item.localPath)
    if (!f.exists()) return
    runCatching {
        val uri = safeUriForFile(ctx, f)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeForFile(item.filename)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(Intent.createChooser(intent, "Share ${item.filename}"))
    }
}
