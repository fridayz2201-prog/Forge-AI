package com.forgeai.app.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.forgeai.app.core.ForgeUiState
import com.forgeai.app.core.formatBytes
import com.forgeai.app.ui.components.ConfirmActionDialog
import com.forgeai.app.ui.components.StatusBadge

@Composable
fun ModelDetailsScreen(
    state: ForgeUiState,
    onLoad: (String) -> Unit,
    onUnload: () -> Unit,
    onRename: (String, String) -> Unit,
    onDelete: (String) -> Unit,
    onGoToChat: () -> Unit
) {
    val model = state.selectedModel
    if (model == null) {
        Box(modifier = Modifier.fillMaxSize().padding(16.dp)) {
            Text("No model selected.")
        }
        return
    }

    val compat = state.selectedCompatibility
    var showDeleteDialog by remember { mutableStateOf(false) }
    var renameText by remember(model.id) { mutableStateOf(model.name) }
    var showRenameDialog by remember { mutableStateOf(false) }

    if (showDeleteDialog) {
        ConfirmActionDialog(
            title = "Delete Model?",
            message = "Permanently delete '${model.name}' (${formatBytes(model.fileSizeBytes)}) from managed storage?",
            confirmLabel = "Delete",
            onConfirm = {
                showDeleteDialog = false
                onDelete(model.id)
            },
            onDismiss = { showDeleteDialog = false }
        )
    }

    if (showRenameDialog) {
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            title = { Text("Rename Model") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(onClick = {
                    onRename(model.id, renameText)
                    showRenameDialog = false
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = false }) { Text("Cancel") }
            }
        )
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(model.name, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            StatusBadge(model.runtimeStatus)
        }

        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Format: ${model.format}${model.ggufVersion?.let { " v$it" } ?: ""}")
                Text("Size: ${formatBytes(model.fileSizeBytes)}")
                Text("Quantization: ${model.quantization}")
                Text("Architecture: ${model.architecture ?: "Unknown"}")
                Text("Source: ${model.importSource}", style = MaterialTheme.typography.bodySmall)
                Text("SHA-256: ${model.sha256.take(16)}...", style = MaterialTheme.typography.bodySmall)
            }
        }

        if (compat != null) {
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Compatibility Check", style = MaterialTheme.typography.titleSmall)
                        StatusBadge(compat.level)
                    }
                    Text("Estimated RAM: ${compat.estimatedRamMb} MB vs ${compat.availableBudgetMb} MB safe budget")
                    Text(compat.reason, style = MaterialTheme.typography.bodySmall)
                    Text(
                        compat.recommendation,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        val isLoaded = state.dashboard.loadedModelId == model.id
        if (isLoaded) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onGoToChat, modifier = Modifier.weight(1f)) { Text("Open Chat") }
                OutlinedButton(onClick = onUnload, modifier = Modifier.weight(1f)) { Text("Unload") }
            }
        } else {
            Button(
                onClick = { onLoad(model.id) },
                enabled = model.format.equals("GGUF", ignoreCase = true),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (model.format.equals("GGUF", ignoreCase = true)) "Load Model Offline" else "Inference Not Supported for ${model.format}")
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { showRenameDialog = true }, modifier = Modifier.weight(1f)) { Text("Rename") }
            OutlinedButton(
                onClick = { showDeleteDialog = true },
                modifier = Modifier.weight(1f)
            ) {
                Text("Delete", color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
