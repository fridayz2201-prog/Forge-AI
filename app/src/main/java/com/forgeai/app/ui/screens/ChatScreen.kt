package com.forgeai.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.forgeai.app.core.ForgeUiState
import com.forgeai.app.ui.components.ConfirmActionDialog

@Composable
fun ChatScreen(
    state: ForgeUiState,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onClearAll: () -> Unit,
    onExport: ((String) -> Unit) -> Unit
) {
    val ctx = LocalContext.current
    var input by remember { mutableStateOf("") }
    var showClearDialog by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    // Auto-scroll to latest message or streaming token
    LaunchedEffect(state.messages.size, state.streamingBuffer.length, state.isGenerating) {
        val total = state.messages.size + if (state.isGenerating) 1 else 0
        if (total > 0) {
            listState.animateScrollToItem(total - 1)
        }
    }

    if (showClearDialog) {
        ConfirmActionDialog(
            title = "Clear Chat History?",
            message = "This will stop active generation and delete all saved local conversations from SQLite.",
            confirmLabel = "Clear",
            onConfirm = {
                showClearDialog = false
                onClearAll()
            },
            onDismiss = { showClearDialog = false }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .padding(12.dp)
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Offline AI Chat", style = MaterialTheme.typography.titleLarge)
                Text(
                    state.dashboard.loadedModelName?.let { "Model: $it" } ?: "No model loaded",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row {
                TextButton(onClick = {
                    onExport { md ->
                        val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cb.setPrimaryClip(ClipData.newPlainText("FORGE AI Chat", md))
                    }
                }) { Text("Export") }
                TextButton(onClick = { showClearDialog = true }) { Text("Clear") }
            }
        }

        Spacer(Modifier.height(8.dp))

        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(state.messages, key = { it.id }) { msg ->
                val isUser = msg.role == "user"
                Surface(
                    color = if (isUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(
                                if (isUser) "You" else "Assistant",
                                style = MaterialTheme.typography.labelSmall
                            )
                            TextButton(
                                onClick = {
                                    val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cb.setPrimaryClip(ClipData.newPlainText("Message", msg.content))
                                },
                                contentPadding = PaddingValues(0.dp)
                            ) { Text("Copy", style = MaterialTheme.typography.labelSmall) }
                        }
                        Text(msg.content, style = MaterialTheme.typography.bodyMedium)
                        if (msg.tokensGenerated != null && msg.durationMs != null) {
                            Text(
                                "${msg.tokensGenerated} tokens • ${msg.durationMs} ms",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            if (state.isGenerating) {
                item {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text("Assistant (generating...)", style = MaterialTheme.typography.labelSmall)
                            Text(
                                state.streamingBuffer.ifEmpty { "..." },
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                placeholder = { Text("Message local model...") },
                modifier = Modifier.weight(1f),
                maxLines = 4
            )
            if (state.isGenerating) {
                Button(onClick = onStop) { Text("Stop") }
            } else {
                Button(
                    onClick = {
                        onSend(input)
                        input = ""
                    },
                    enabled = input.isNotBlank() && state.dashboard.loadedModelId != null
                ) { Text("Send") }
            }
        }
    }
}
