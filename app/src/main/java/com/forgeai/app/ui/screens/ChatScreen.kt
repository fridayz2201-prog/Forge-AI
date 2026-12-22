package com.forgeai.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.forgeai.app.core.ForgeUiState
import com.forgeai.app.ui.components.ConfirmActionDialog

private data class ParsedReply(
    val thinking: String?,
    val answer: String,
    val isStillThinking: Boolean = false
)


private val MD_INLINE_REGEX = Regex("(\\*\\*(.+?)\\*\\*|(?<!\\*)\\*([^\\*\\n]+?)\\*(?!\\*)|`([^`\\n]+)`)")

private fun formatMarkdown(raw: String): AnnotatedString {
    val lines = raw.split("\n")
    return buildAnnotatedString {
        lines.forEachIndexed { idx, origLine ->
            var line = origLine
            var isHeading = false
            val trimmed = line.trimStart()
            if (trimmed.startsWith("### ") || trimmed.startsWith("## ") || trimmed.startsWith("# ")) {
                line = trimmed.substringAfter(" ")
                isHeading = true
            } else if (trimmed.startsWith("* ") || trimmed.startsWith("- ")) {
                val indent = line.substring(0, line.length - trimmed.length)
                line = indent + "• " + trimmed.substring(2)
            }

            if (isHeading) {
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    appendInlineMarkdown(line)
                }
            } else {
                appendInlineMarkdown(line)
            }
            if (idx < lines.lastIndex) append("\n")
        }
    }
}

private fun AnnotatedString.Builder.appendInlineMarkdown(line: String) {
    var cursor = 0
    for (m in MD_INLINE_REGEX.findAll(line)) {
        if (m.range.first > cursor) {
            append(line.substring(cursor, m.range.first))
        }
        when {
            m.groupValues[2].isNotEmpty() -> {
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    append(m.groupValues[2])
                }
            }
            m.groupValues[3].isNotEmpty() -> {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append(m.groupValues[3])
                }
            }
            m.groupValues[4].isNotEmpty() -> {
                withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) {
                    append(m.groupValues[4])
                }
            }
        }
        cursor = m.range.last + 1
    }
    if (cursor < line.length) {
        append(line.substring(cursor))
    }
}

private fun parseThinkBlock(raw: String): ParsedReply {
    val startTag = "<think>"
    val endTag = "</think>"
    val startIdx = raw.indexOf(startTag)
    if (startIdx == -1) return ParsedReply(thinking = null, answer = raw)

    val endIdx = raw.indexOf(endTag, startIdx + startTag.length)
    if (endIdx == -1) {
        val inProgressThought = raw.substring(startIdx + startTag.length).trim()
        val before = raw.substring(0, startIdx).trim()
        return ParsedReply(
            thinking = inProgressThought.ifEmpty { null },
            answer = before,
            isStillThinking = true
        )
    }

    val thought = raw.substring(startIdx + startTag.length, endIdx).trim()
    val before = raw.substring(0, startIdx)
    val after = raw.substring(endIdx + endTag.length)
    val answer = (before + after).trim()
    return ParsedReply(
        thinking = thought.ifEmpty { null },
        answer = answer,
        isStillThinking = false
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    state: ForgeUiState,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onNewChat: () -> Unit,
    onSwitchChat: (String) -> Unit,
    onClearAll: () -> Unit,
    onExport: ((String) -> Unit) -> Unit
) {
    val ctx = LocalContext.current
    var input by remember { mutableStateOf("") }
    var showClearDialog by remember { mutableStateOf(false) }
    var showThreadsSheet by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    LaunchedEffect(state.messages.size, state.streamingBuffer.length / 48, state.isGenerating) {
        val total = state.messages.size + if (state.isGenerating) 1 else 0
        if (total > 0) {
            listState.scrollToItem(total - 1)
        }
    }

    if (showClearDialog) {
        ConfirmActionDialog(
            title = "Clear All Chats?",
            message = "This will stop active generation and delete all saved local conversations from SQLite.",
            confirmLabel = "Clear",
            onConfirm = {
                showClearDialog = false
                onClearAll()
            },
            onDismiss = { showClearDialog = false }
        )
    }

    if (showThreadsSheet) {
        ModalBottomSheet(onDismissRequest = { showThreadsSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Chat Threads", style = MaterialTheme.typography.titleMedium)
                    Button(
                        onClick = {
                            onNewChat()
                            showThreadsSheet = false
                        }
                    ) {
                        Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("New Chat")
                    }
                }

                if (state.conversations.isEmpty()) {
                    Text(
                        "No saved chats yet. Send a message or tap New Chat.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp)
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 320.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(state.conversations, key = { it.id }) { conv ->
                            val isActive = conv.id == state.activeConversationId
                            Surface(
                                color = if (isActive) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                                shape = MaterialTheme.shapes.medium,
                                onClick = {
                                    onSwitchChat(conv.id)
                                    showThreadsSheet = false
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    conv.title.ifBlank { "Untitled Chat" },
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(12.dp)
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .padding(12.dp)
    ) {
        // Header row with Thread picker & New Chat
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Offline AI Chat", style = MaterialTheme.typography.titleLarge)
                Text(
                    state.dashboard.loadedModelName?.let { "Model: $it" } ?: "No model loaded",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { showThreadsSheet = true }) {
                    Icon(Icons.Filled.Forum, contentDescription = "Chat threads")
                }
                IconButton(onClick = onNewChat) {
                    Icon(Icons.Filled.Add, contentDescription = "New chat")
                }
                TextButton(onClick = {
                    onExport { md ->
                        val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cb.setPrimaryClip(ClipData.newPlainText("FORGE AI Chat", md))
                    }
                }) { Text("Export") }
                TextButton(onClick = { showClearDialog = true }) { Text("Clear") }
            }
        }

        // Feature #6: Live Token Speed & RAM Bar
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
        ) {
            val rssMb = state.dashboard.resources.processRssMb
            val budgetMb = state.dashboard.hardware.safeModelBudgetMb
            val speedText = if (state.isGenerating && state.liveTokensPerSec > 0.0) {
                "%.1f tok/s • %d tok".format(state.liveTokensPerSec, state.liveGenTokens)
            } else if (state.isGenerating) {
                "Thinking..."
            } else {
                "Idle"
            }
            Text(
                "$speedText  •  RAM: $rssMb / $budgetMb MB  •  Ctx: ${state.settings.contextLength}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
            )
        }

        Spacer(Modifier.height(6.dp))

        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(state.messages, key = { it.id }) { msg ->
                val isUser = msg.role == "user"
                val parsed = if (!isUser) parseThinkBlock(msg.content) else null
                var showThought by remember(msg.id) { mutableStateOf(false) }

                Surface(
                    color = if (isUser) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                if (isUser) "You" else "Assistant",
                                style = MaterialTheme.typography.labelSmall
                            )
                            TextButton(
                                onClick = {
                                    val copyText = parsed?.answer?.ifEmpty { msg.content } ?: msg.content
                                    val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cb.setPrimaryClip(ClipData.newPlainText("Message", copyText))
                                },
                                contentPadding = PaddingValues(0.dp)
                            ) { Text("Copy", style = MaterialTheme.typography.labelSmall) }
                        }

                        // Feature #3: Collapsible <think> block
                        if (parsed?.thinking != null) {
                            AssistChip(
                                onClick = { showThought = !showThought },
                                label = {
                                    Text(
                                        if (showThought) "Hide thought" else "Thought • tap to expand",
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                }
                            )
                            if (showThought) {
                                SelectionContainer {
                                    Text(
                                        parsed.thinking,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(bottom = 6.dp)
                                    )
                                }
                            }
                        }

                        SelectionContainer {
                            if (isUser) {
                                Text(
                                    msg.content,
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            } else {
                                val displayText = parsed?.answer ?: msg.content
                                val formatted = remember(displayText) { formatMarkdown(displayText) }
                                Text(
                                    formatted,
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                        }

                        if (msg.tokensGenerated != null && msg.durationMs != null) {
                            val tps = if (msg.durationMs > 0) {
                                " • %.1f tok/s".format(msg.tokensGenerated / (msg.durationMs / 1000.0))
                            } else {
                                ""
                            }
                            Text(
                                "${msg.tokensGenerated} tokens • ${msg.durationMs} ms$tps",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            if (state.isGenerating) {
                item {
                    val live = parseThinkBlock(state.streamingBuffer)
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                if (live.isStillThinking) "Assistant (thinking...)" else "Assistant (generating...)",
                                style = MaterialTheme.typography.labelSmall
                            )
                            Text(
                                formatMarkdown(live.answer.ifEmpty { "..." }),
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
