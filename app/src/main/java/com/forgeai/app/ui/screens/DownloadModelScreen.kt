package com.forgeai.app.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.forgeai.app.core.ForgeUiState
import com.forgeai.app.core.formatBytes
import com.forgeai.app.ui.components.StatusBadge

@Composable
fun DownloadModelScreen(
    state: ForgeUiState,
    onStartDownload: (String, String, String) -> Unit,
    onPause: () -> Unit,
    onCancel: () -> Unit,
    onBack: () -> Unit
) {
    var url by remember { mutableStateOf("") }
    var fileName by remember { mutableStateOf("") }
    var expectedSha by remember { mutableStateOf("") }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Download Model (HTTPS)", style = MaterialTheme.typography.headlineSmall)

        Text(
            "Supports public HTTPS URLs and Hugging Face links (blob links auto-convert to resolve). " +
                "Only HTTPS with certificate verification is allowed. Files are never executed.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        OutlinedTextField(
            value = url,
            onValueChange = { url = it },
            label = { Text("HTTPS Model URL") },
            placeholder = { Text("https://huggingface.co/.../model-q4_k_m.gguf") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = fileName,
            onValueChange = { fileName = it },
            label = { Text("Save filename (optional)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = expectedSha,
            onValueChange = { expectedSha = it },
            label = { Text("Expected SHA-256 (optional)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        if (state.isDownloading) {
            state.downloadProgressFraction?.let {
                LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth())
            } ?: LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(state.downloadStatusText, style = MaterialTheme.typography.bodySmall)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onPause, modifier = Modifier.weight(1f)) { Text("Pause") }
                OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f)) { Text("Cancel") }
            }
        } else {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { onStartDownload(url, fileName, expectedSha) },
                    enabled = url.startsWith("https://"),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Download")
                }
                OutlinedButton(onClick = onBack, modifier = Modifier.weight(1f)) { Text("Back") }
            }
        }

        Spacer(Modifier.height(6.dp))
        Text("Download History", style = MaterialTheme.typography.titleSmall)

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(state.downloads, key = { it.id }) { d ->
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(d.fileName, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                            StatusBadge(d.status)
                        }
                        Text(
                            "${formatBytes(d.bytesDownloaded)}${d.totalBytes?.let { " / ${formatBytes(it)}" } ?: ""}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        d.errorMessage?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}
