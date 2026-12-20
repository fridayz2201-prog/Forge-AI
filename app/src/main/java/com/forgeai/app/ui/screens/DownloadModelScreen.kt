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

private data class StoreModel(
    val name: String,
    val tier: String,
    val sizeLabel: String,
    val note: String,
    val fileName: String,
    val url: String,
    val sha256: String = ""
)

// Feature #7: Curated GGUF Model Store sized for Poco X3 NFC (8GB RAM)
private val STORE_MODELS = listOf(
    StoreModel(
        name = "Qwen2.5-0.5B-Instruct (Q4_K_M)",
        tier = "Fastest",
        sizeLabel = "491 MB",
        note = "Sub-second start & no <think> delay. Best for pure speed.",
        fileName = "qwen2.5-0.5b-instruct-q4_k_m.gguf",
        url = "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf"
    ),
    StoreModel(
        name = "Qwen3-0.6B (Q4_K_M)",
        tier = "Fastest",
        sizeLabel = "~400 MB",
        note = "Tiny modern Qwen3 with super fast CPU decoding.",
        fileName = "Qwen3-0.6B-Q4_K_M.gguf",
        url = "https://huggingface.co/unsloth/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q4_K_M.gguf"
    ),
    StoreModel(
        name = "Qwen3.5-2B (Q4_K_M)",
        tier = "Balanced",
        sizeLabel = "1.28 GB",
        note = "Best everyday quality & speed on 8GB RAM.",
        fileName = "Qwen3.5-2B-Q4_K_M.gguf",
        url = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/main/Qwen3.5-2B-Q4_K_M.gguf"
    ),
    StoreModel(
        name = "Qwen3.5-2B Uncensored (Q3_K_L)",
        tier = "Balanced",
        sizeLabel = "1.16 GB",
        note = "Lighter quant, fast replies, uncensored.",
        fileName = "qwen3.5_2b_uncensored.Q3_K_L.gguf",
        url = "https://huggingface.co/arzaan789/qwen3.5-2b-uncensored/resolve/main/qwen3.5_2b_uncensored.Q3_K_L.gguf"
    ),
    StoreModel(
        name = "Qwen3-4B (Q4_K_M)",
        tier = "Experimental",
        sizeLabel = "2.50 GB",
        note = "Smarter, tight RAM. Use Low-Memory Mode (Ctx 1024).",
        fileName = "Qwen3-4B-Q4_K_M.gguf",
        url = "https://huggingface.co/Qwen/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q4_K_M.gguf",
        sha256 = "7485fe6f11af29433bc51cab58009521f205840f5b4ae3a32fa7f92e8534fdf5"
    )
)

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

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text("Model Store & Downloads", style = MaterialTheme.typography.headlineSmall)
            Text(
                "One-tap GGUF downloads sized for Poco X3 NFC (8GB RAM), or paste any HTTPS Hugging Face link below.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (state.isDownloading) {
            item {
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        state.downloadProgressFraction?.let {
                            LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth())
                        } ?: LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(state.downloadStatusText, style = MaterialTheme.typography.bodySmall)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(onClick = onPause, modifier = Modifier.weight(1f)) { Text("Pause") }
                            OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f)) { Text("Cancel") }
                        }
                    }
                }
            }
        }

        item {
            Text("Quick Picks (Poco X3 NFC)", style = MaterialTheme.typography.titleSmall)
        }

        items(STORE_MODELS) { model ->
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(model.name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                        StatusBadge(model.tier)
                    }
                    Text(
                        "${model.sizeLabel} • ${model.note}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(4.dp))
                    Button(
                        onClick = { onStartDownload(model.url, model.fileName, model.sha256) },
                        enabled = !state.isDownloading,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Download ${model.sizeLabel}")
                    }
                }
            }
        }

        item {
            Spacer(Modifier.height(6.dp))
            Text("Custom HTTPS Link", style = MaterialTheme.typography.titleSmall)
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
            Spacer(Modifier.height(6.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { onStartDownload(url, fileName, expectedSha) },
                    enabled = !state.isDownloading && url.startsWith("https://"),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Download")
                }
                OutlinedButton(onClick = onBack, modifier = Modifier.weight(1f)) { Text("Back") }
            }
        }

        item {
            Spacer(Modifier.height(6.dp))
            Text("Download History", style = MaterialTheme.typography.titleSmall)
        }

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
