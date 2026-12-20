package com.forgeai.app.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.forgeai.app.core.AppSettings
import com.forgeai.app.core.ForgeUiState
import com.forgeai.app.ui.components.ConfirmActionDialog

@Composable
fun SettingsScreen(
    state: ForgeUiState,
    onSave: (AppSettings) -> Unit,
    onAddMemory: (String) -> Unit,
    onRemoveMemory: (Int) -> Unit,
    onClearHistory: () -> Unit,
    onOpenStorage: () -> Unit
) {
    var draft by remember(state.settings) { mutableStateOf(state.settings) }
    var memoryInput by remember { mutableStateOf("") }
    var showClearConfirm by remember { mutableStateOf(false) }

    if (showClearConfirm) {
        ConfirmActionDialog(
            title = "Clear All Chat History?",
            message = "Delete every local conversation permanently?",
            confirmLabel = "Clear",
            onConfirm = {
                showClearConfirm = false
                onClearHistory()
            },
            onDismiss = { showClearConfirm = false }
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item { Text("Settings", style = MaterialTheme.typography.headlineSmall) }

        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Dark Mode")
                Switch(checked = draft.darkMode, onCheckedChange = { draft = draft.copy(darkMode = it) })
            }
        }

        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Low-Memory Mode (Poco X3 Safe)")
                    Text(
                        "Caps context at 1024 and threads at 4",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = draft.lowMemoryMode,
                    onCheckedChange = { low ->
                        draft = draft.copy(
                            lowMemoryMode = low,
                            contextLength = if (low) draft.contextLength.coerceAtMost(1024) else draft.contextLength,
                            cpuThreads = if (low) draft.cpuThreads.coerceAtMost(4) else draft.cpuThreads
                        )
                    }
                )
            }
        }

        item {
            Text("CPU Threads: ${draft.cpuThreads}")
            Slider(
                value = draft.cpuThreads.toFloat(),
                onValueChange = { draft = draft.copy(cpuThreads = it.toInt()) },
                valueRange = 1f..8f,
                steps = 6
            )
        }

        item {
            Text("Context Length: ${draft.contextLength}")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(512, 1024, 2048, 4096).forEach { ctx ->
                    FilterChip(
                        selected = draft.contextLength == ctx,
                        onClick = { draft = draft.copy(contextLength = ctx) },
                        label = { Text("$ctx") }
                    )
                }
            }
        }

        item {
            Text("Temperature: %.2f".format(draft.temperature))
            Slider(
                value = draft.temperature,
                onValueChange = { draft = draft.copy(temperature = it) },
                valueRange = 0f..1.5f
            )
        }

        item {
            OutlinedTextField(
                value = draft.defaultSystemPrompt,
                onValueChange = { draft = draft.copy(defaultSystemPrompt = it) },
                label = { Text("Default System Prompt") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2
            )
        }

        // Feature #9: Local Offline Memory
        item {
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Local Offline Memory", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Short facts saved only on your phone and auto-added to new chats.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = memoryInput,
                            onValueChange = { memoryInput = it },
                            placeholder = { Text("e.g. Reply in casual English") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            onClick = {
                                onAddMemory(memoryInput)
                                memoryInput = ""
                            },
                            enabled = memoryInput.isNotBlank()
                        ) { Text("Add") }
                    }
                    state.localMemories.forEachIndexed { idx, fact ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(fact, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                IconButton(
                                    onClick = { onRemoveMemory(idx) },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(Icons.Filled.Close, contentDescription = "Remove", modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
            }
        }

        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Strict Offline Privacy Mode")
                    Text("No analytics, telemetry, or remote checks", style = MaterialTheme.typography.bodySmall)
                }
                Switch(
                    checked = draft.privacyDisableRemoteChecks,
                    onCheckedChange = { draft = draft.copy(privacyDisableRemoteChecks = it) }
                )
            }
        }

        item {
            Button(onClick = { onSave(draft) }, modifier = Modifier.fillMaxWidth()) {
                Text("Save Settings")
            }
        }

        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onOpenStorage, modifier = Modifier.weight(1f)) {
                    Text("Storage Manager")
                }
                OutlinedButton(onClick = { showClearConfirm = true }, modifier = Modifier.weight(1f)) {
                    Text("Clear Chats", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}
