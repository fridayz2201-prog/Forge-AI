package com.forgeai.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.forgeai.app.core.ForgeUiState
import com.forgeai.app.core.formatBytes
import com.forgeai.app.ui.components.ConfirmActionDialog

@Composable
fun StorageManagerScreen(
    state: ForgeUiState,
    onCleanupTemp: () -> Unit,
    onDeleteModel: (String) -> Unit,
    onExportMetadata: ((String) -> Unit) -> Unit
) {
    val ctx = LocalContext.current
    val st = state.dashboard.storage
    var deleteCandidateId by remember { mutableStateOf<String?>(null) }

    if (deleteCandidateId != null) {
        ConfirmActionDialog(
            title = "Remove Model?",
            message = "Delete this model file permanently from managed storage?",
            confirmLabel = "Delete",
            onConfirm = {
                onDeleteModel(deleteCandidateId!!)
                deleteCandidateId = null
            },
            onDismiss = { deleteCandidateId = null }
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item { Text("Storage Manager", style = MaterialTheme.typography.headlineSmall) }

        item {
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Models Used: ${formatBytes(st.totalModelsBytes)} (${st.modelCount} files)")
                    Text("Incomplete .part Files: ${formatBytes(st.tempPartBytes)}")
                    Text("Disk Free: ${st.freeDiskMb / 1024} GB / ${st.totalDiskMb / 1024} GB")
                    Text("Managed Dir: ${st.modelDir}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onCleanupTemp, modifier = Modifier.weight(1f)) {
                    Text("Clean .part Files")
                }
                OutlinedButton(
                    onClick = {
                        onExportMetadata { json ->
                            val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cb.setPrimaryClip(ClipData.newPlainText("FORGE AI Metadata", json))
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("Copy Metadata") }
            }
        }

        item {
            Text("Duplicate Groups (${st.duplicateGroups.size})", style = MaterialTheme.typography.titleSmall)
        }

        if (st.duplicateGroups.isEmpty()) {
            item {
                Text(
                    "No duplicate model hashes detected.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            items(st.duplicateGroups) { g ->
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("Wasted: ${formatBytes(g.wastedBytes)}", style = MaterialTheme.typography.titleSmall)
                        Text(g.modelNames.joinToString(", "), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        item { Text("Installed Model Files", style = MaterialTheme.typography.titleSmall) }

        items(state.models, key = { it.id }) { m ->
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(m.name, style = MaterialTheme.typography.bodyMedium)
                        Text(formatBytes(m.fileSizeBytes), style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { deleteCandidateId = m.id }) {
                        Text("Remove", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}
