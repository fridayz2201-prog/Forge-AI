package com.forgeai.app.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.forgeai.app.core.ForgeUiState
import com.forgeai.app.core.formatBytes
import com.forgeai.app.download.DownloadStatus
import com.forgeai.app.download.ForgeDownloadStore
import com.forgeai.app.download.formatSpeed
import com.forgeai.app.ui.components.MetricCard
import com.forgeai.app.ui.components.StatusBadge
import com.forgeai.app.ui.navigation.ForgeRoute

@Composable
fun DashboardScreen(
    state: ForgeUiState,
    onRefresh: () -> Unit,
    onNavigate: (String) -> Unit,
    onUnload: () -> Unit
) {
    val d = state.dashboard
    val dlCtx = LocalContext.current
    LaunchedEffect(Unit) { ForgeDownloadStore.ensureLoaded(dlCtx) }
    val dlSnap by ForgeDownloadStore.snapshot.collectAsState()
    val dlActive = dlSnap.items.count { it.status == DownloadStatus.DOWNLOADING }
    val dlQueued = dlSnap.items.count { it.status == DownloadStatus.QUEUED }
    val dlSpeed = dlSnap.items.filter { it.status == DownloadStatus.DOWNLOADING }.sumOf { it.speedBps }
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text("FORGE AI", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "${d.hardware.deviceModel} • ${d.hardware.socHint}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = onRefresh) { Text("Refresh") }
            }
        }

        item {
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Runtime Status", style = MaterialTheme.typography.titleSmall)
                        StatusBadge(if (d.loadedModelName != null) "Loaded" else "Ready (Idle)")
                    }
                    Text(d.inferenceStatus, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Loaded Model: ${d.loadedModelName ?: "None"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (d.loadedModelId != null) {
                        OutlinedButton(onClick = onUnload) { Text("Unload Model & Free RAM") }
                    }
                }
            }
        }

        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricCard(
                    title = "Installed Models",
                    value = "${d.installedModelCount}",
                    subtitle = formatBytes(d.storage.totalModelsBytes),
                    modifier = Modifier.weight(1f)
                )
                MetricCard(
                    title = "Safe RAM Budget",
                    value = "${d.hardware.safeModelBudgetMb} MB",
                    subtitle = "${d.resources.availableRamMb}/${d.resources.totalRamMb} MB free",
                    modifier = Modifier.weight(1f)
                )
            }
        }

        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricCard(
                    title = "Storage Free",
                    value = "${d.resources.availableStorageMb / 1024} GB",
                    subtitle = "of ${d.resources.totalStorageMb / 1024} GB",
                    modifier = Modifier.weight(1f)
                )
                MetricCard(
                    title = "CPU / RSS",
                    value = d.resources.cpuUsagePercent?.let { "%.0f%%".format(it) } ?: "N/A",
                    subtitle = "App RSS: ${d.resources.processRssMb} MB",
                    modifier = Modifier.weight(1f)
                )
            }
        }

        if (d.resources.lowMemoryWarning) {
            item {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "Low system memory detected (<1 GB free). Enable Low-Memory Mode or close background apps.",
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onNavigate(ForgeRoute.ImportModel.route) }, modifier = Modifier.weight(1f)) {
                    Text("Import")
                }
                OutlinedButton(onClick = { onNavigate(ForgeRoute.DownloadModel.route) }, modifier = Modifier.weight(1f)) {
                    Text("Download")
                }
                OutlinedButton(onClick = { onNavigate(ForgeRoute.Storage.route) }, modifier = Modifier.weight(1f)) {
                    Text("Storage")
                }
            }
        }

        item {
            ElevatedCard(
                onClick = { onNavigate(ForgeRoute.Downloads.route) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Download Manager", style = MaterialTheme.typography.titleSmall)
                        Text(
                            if (dlActive > 0) "$dlActive active • ${formatSpeed(dlSpeed)}"
                            else if (dlQueued > 0) "$dlQueued queued • Tap to view"
                            else "${dlSnap.completedCount} completed • Share any URL to FORGE",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = { onNavigate(ForgeRoute.Downloads.route) }) {
                        Text("Open")
                    }
                }
            }
        }

        item {
            Text("Recent Activity", style = MaterialTheme.typography.titleSmall)
        }

        if (d.recentActivity.isEmpty()) {
            item {
                Text(
                    "No activity yet. Import a GGUF model to start chatting offline.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            items(d.recentActivity) { act ->
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(act.message, style = MaterialTheme.typography.bodySmall)
                        Text(
                            "${act.category.uppercase()} • ${act.createdAt.take(19).replace('T', ' ')}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}
