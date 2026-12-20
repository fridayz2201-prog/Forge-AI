package com.forgeai.app.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.forgeai.app.core.ForgeUiState

@Composable
fun BenchmarkScreen(
    state: ForgeUiState,
    onRunBenchmark: (Int) -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Model Benchmark", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Measures real wall-clock load time, time-to-first-token (TTFT), tokens/sec, and approximate RSS memory. No synthetic results are generated.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Button(
            onClick = { onRunBenchmark(64) },
            enabled = !state.isBenchmarking && state.dashboard.loadedModelId != null,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                when {
                    state.isBenchmarking -> "Running benchmark..."
                    state.dashboard.loadedModelId == null -> "Load a GGUF Model First"
                    else -> "Run 64-Token Benchmark"
                }
            )
        }

        if (state.isBenchmarking) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(state.benchmarks, key = { it.id }) { b ->
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(b.modelName, style = MaterialTheme.typography.titleSmall)
                        Text(
                            "%.2f tok/s • TTFT %d ms • Load %d ms".format(
                                b.tokensPerSecond, b.ttftMs, b.loadTimeMs
                            ),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            "${b.tokensGenerated} tokens in ${b.totalDurationMs} ms • RSS ~${b.approxRssMb} MB • ${b.threads}T / ctx ${b.contextLength}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}
