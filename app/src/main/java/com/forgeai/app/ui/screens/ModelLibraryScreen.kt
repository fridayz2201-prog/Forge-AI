package com.forgeai.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.forgeai.app.core.ForgeUiState
import com.forgeai.app.core.ModelItem
import com.forgeai.app.core.formatBytes
import com.forgeai.app.ui.components.StatusBadge

@Composable
fun ModelLibraryScreen(
    state: ForgeUiState,
    onFilterChange: (String?, String?, String?) -> Unit,
    onSelectModel: (ModelItem) -> Unit,
    onImportClick: () -> Unit,
    onDownloadClick: () -> Unit
) {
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

        if (state.models.isEmpty()) {
            Spacer(Modifier.height(16.dp))
            Text(
                "No models installed yet. Use Import Local (SAF) or Download HTTPS to add a 0.5B–3B GGUF model.",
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
                        }
                    }
                }
            }
        }
    }
}
