package com.forgeai.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.forgeai.app.core.ForgeModelScanner
import com.forgeai.app.core.ForgeSwarm
import com.forgeai.app.core.ForgeUiState
import com.forgeai.app.core.ModelItem
import com.forgeai.app.core.ScannedModel
import com.forgeai.app.core.SwarmRole
import com.forgeai.app.core.formatBytes
import com.forgeai.app.ui.components.StatusBadge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun ModelLibraryScreen(
    state: ForgeUiState,
    onFilterChange: (String?, String?, String?) -> Unit,
    onSelectModel: (ModelItem) -> Unit,
    onImportClick: () -> Unit,
    onDownloadClick: () -> Unit,
    onImportFile: (File) -> Unit = {}
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var showScanDialog by remember { mutableStateOf(false) }
    var isScanning by remember { mutableStateOf(false) }
    var scannedFolders by remember { mutableIntStateOf(0) }
    var scannedCount by remember { mutableIntStateOf(0) }
    var scannedModels by remember { mutableStateOf<List<ScannedModel>>(emptyList()) }
    var importedKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var hasAllFiles by remember { mutableStateOf(ForgeModelScanner.hasAllFilesAccess()) }
    var swarmAssignments by remember { mutableStateOf(ForgeSwarm.getAllAssignments(ctx)) }

    fun runScanNow() {
        isScanning = true
        scannedFolders = 0
        scannedCount = 0
        scannedModels = emptyList()
        scope.launch {
            val found = withContext(Dispatchers.IO) {
                ForgeModelScanner.scanDevice(ctx) { folders, count ->
                    scannedFolders = folders
                    scannedCount = count
                }
            }
            scannedModels = found
            isScanning = false
        }
    }

    fun startScan() {
        hasAllFiles = ForgeModelScanner.hasAllFilesAccess()
        showScanDialog = true
        if (hasAllFiles) {
            runScanNow()
        } else {
            isScanning = false
            scannedFolders = 0
            scannedCount = 0
            scannedModels = emptyList()
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Model Library", style = MaterialTheme.typography.headlineSmall)

        OutlinedTextField(
            value = state.searchQuery,
            onValueChange = { onFilterChange(it, null, null) },
            label = { Text("Search name, quant, or architecture") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("All", "GGUF", "Safetensors", "ONNX").forEach { fmt ->
                FilterChip(
                    selected = state.formatFilter == fmt,
                    onClick = { onFilterChange(null, fmt, null) },
                    label = { Text(fmt) }
                )
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onImportClick, modifier = Modifier.weight(1f)) { Text("Import Local") }
            OutlinedButton(onClick = onDownloadClick, modifier = Modifier.weight(1f)) { Text("Download HTTPS") }
        }

        FilledTonalButton(
            onClick = { startScan() },
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.isImporting
        ) {
            Icon(Icons.Filled.Radar, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Scan Device for AI Models")
        }

        if (swarmAssignments.isNotEmpty()) {
            val summary = remember(swarmAssignments, state.models) {
                val names = state.models.associateBy({ it.id }, { it.name })
                SwarmRole.entries.mapNotNull { r ->
                    val mid = swarmAssignments[r] ?: return@mapNotNull null
                    val mName = names[mid]?.take(14) ?: return@mapNotNull null
                    "${r.shortLabel}: $mName"
                }.joinToString(" • ")
            }
            if (summary.isNotEmpty()) {
                Text(
                    "Swarm Team — $summary",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (state.isImporting && state.importStatusText.isNotEmpty()) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(state.importStatusText, style = MaterialTheme.typography.bodySmall)
        }

        if (state.models.isEmpty()) {
            Spacer(Modifier.height(16.dp))
            Text(
                "No models installed yet. Tap Scan Device to find local GGUF/AI models anywhere on your phone, or use Import Local / Download HTTPS.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.models, key = { it.id }) { m ->
                    ElevatedCard(
                        modifier = Modifier.fillMaxWidth().clickable { onSelectModel(m) }
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(m.name, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                                StatusBadge(m.compatibilityStatus)
                            }
                            Text(
                                "${m.format} • ${m.quantization} • ${formatBytes(m.fileSizeBytes)} • Est. ${m.estimatedRamMb} MB RAM",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                StatusBadge(m.runtimeStatus)
                                m.architecture?.let {
                                    Text(it, style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "Role:",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                SwarmRole.entries.forEach { role ->
                                    val isAssigned = swarmAssignments[role] == m.id
                                    val accent = Color(role.accentColorHex)
                                    val bg = if (isAssigned) Color(role.bgColorHex) else Color.Transparent
                                    Surface(
                                        color = bg,
                                        shape = RoundedCornerShape(10.dp),
                                        border = BorderStroke(
                                            1.dp,
                                            if (isAssigned) accent.copy(alpha = 0.7f)
                                            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                        ),
                                        onClick = {
                                            ForgeSwarm.setRoleAssigned(ctx, m.id, role, !isAssigned)
                                            swarmAssignments = ForgeSwarm.getAllAssignments(ctx)
                                        }
                                    ) {
                                        Text(
                                            role.shortLabel,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = if (isAssigned) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (isAssigned) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showScanDialog) {
        val installedSignatures = remember(state.models) {
            state.models.map { "${it.name.lowercase()}|${it.fileSizeBytes}" }.toSet()
        }
        val unimported = scannedModels.filter { item ->
            val key = item.file.absolutePath
            val sig = "${item.name.lowercase()}|${item.sizeBytes}"
            key !in importedKeys && sig !in installedSignatures
        }

        AlertDialog(
            onDismissRequest = { if (!isScanning) showScanDialog = false },
            title = {
                Text(if (isScanning) "Scanning Device..." else "Local AI Models Found (${scannedModels.size})")
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (!hasAllFiles) {
                        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    "Grant All Files Access so Forge can scan every folder on your phone and SD card.",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                TextButton(
                                    onClick = { ForgeModelScanner.openAllFilesAccessSettings(ctx) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                ) {
                                    Text("Grant All Files Access")
                                }
                            }
                        }
                    }

                    if (isScanning) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(
                            "Scanned $scannedFolders folders • Found $scannedCount model(s)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else if (!hasAllFiles && scannedFolders == 0) {
                        Text(
                            "Android hides .gguf and other AI model files until All Files Access is turned on. Tap Grant All Files Access above, turn it ON, come back, and tap Rescan.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else if (scannedModels.isEmpty()) {
                        Text(
                            "No local AI model files (.gguf, .safetensors, .onnx, .tflite, .pt, .pth, or large ggml .bin) were found in $scannedFolders scanned folders.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier.heightIn(max = 360.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(scannedModels, key = { it.file.absolutePath }) { item ->
                                val key = item.file.absolutePath
                                val sig = "${item.name.lowercase()}|${item.sizeBytes}"
                                val alreadyInstalled = key in importedKeys || sig in installedSignatures
                                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                item.name,
                                                style = MaterialTheme.typography.titleSmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                "${item.format} • ${formatBytes(item.sizeBytes)}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                            Text(
                                                item.displayFolder,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        if (alreadyInstalled) {
                                            Icon(
                                                Icons.Filled.CheckCircle,
                                                contentDescription = "Installed",
                                                tint = MaterialTheme.colorScheme.secondary,
                                                modifier = Modifier.size(22.dp)
                                            )
                                        } else {
                                            FilledTonalButton(
                                                onClick = {
                                                    importedKeys = importedKeys + key
                                                    onImportFile(item.file)
                                                },
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                            ) {
                                                Text("Import", style = MaterialTheme.typography.labelMedium)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                if (!isScanning && unimported.size > 1) {
                    TextButton(onClick = {
                        val keys = unimported.map { it.file.absolutePath }.toSet()
                        importedKeys = importedKeys + keys
                        unimported.forEach { onImportFile(it.file) }
                    }) {
                        Text("Import All (${unimported.size})")
                    }
                } else if (!isScanning) {
                    TextButton(onClick = {
                        hasAllFiles = ForgeModelScanner.hasAllFilesAccess()
                        runScanNow()
                    }) { Text("Rescan") }
                }
            },
            dismissButton = {
                TextButton(onClick = { showScanDialog = false }) { Text("Close") }
            }
        )
    }
}
