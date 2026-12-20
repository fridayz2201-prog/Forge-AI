package com.forgeai.app.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.forgeai.app.core.ForgeUiState

@Composable
fun ImportModelScreen(
    state: ForgeUiState,
    onImportUri: (Uri) -> Unit,
    onBack: () -> Unit
) {
    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onImportUri(uri)
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Import Local Model", style = MaterialTheme.typography.headlineSmall)

        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Supported Formats", style = MaterialTheme.typography.titleSmall)
                Text(
                    "• GGUF (v1/v2/v3) — Detected & Inference Supported (llama.cpp CPU)\n" +
                        "• Safetensors / ONNX / PyTorch / TFLite — Detected only (inference unsupported)\n\n" +
                        "Files are copied via Android Storage Access Framework (SAF). Your original file is never moved or deleted.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Poco X3 NFC 8GB Recommendations", style = MaterialTheme.typography.titleSmall)
                Text(
                    "• Optimal: 0.5B–1.5B GGUF (Q4_K_M / Q3_K_M)\n" +
                        "• Good: 2B–3B GGUF (Q3_K_M / Q4_K_S)\n" +
                        "• Experimental: 4B GGUF (Q2_K–Q3_K_M)\n" +
                        "• Warning: 7B+ models may trigger Android OOM kills.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        if (state.isImporting) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(state.importStatusText, style = MaterialTheme.typography.bodySmall)
        }

        Button(
            onClick = { filePicker.launch(arrayOf("*/*")) },
            enabled = !state.isImporting,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Choose Model File (SAF)")
        }

        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
            Text("Back")
        }
    }
}
