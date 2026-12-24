package com.forgeai.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.forgeai.app.core.ForgeUiState
import com.forgeai.app.ui.components.ConfirmActionDialog

// Calm, low-saturation dark-mode palette (easy on eyes, close to soft off-white)
private val ChatTextPrimary = Color(0xFFDCE1E8)
private val ChatTextSecondary = Color(0xFFA0AAB8)
private val ChatTextAction = Color(0xFFC8D0DC)
private val ChatTextMuted = Color(0xFF7D8796)
private val UserBubbleColor = Color(0xFF222A3A)
private val InputBgColor = Color(0xFF141B28)
private val InputBorderIdle = Color(0xFF2E384B)
private val InputBorderFocus = Color(0xFF56637A)
private val SendCircleActive = Color(0xFFD6DCE6)
private val SendCircleInactive = Color(0xFF242D3E)
private val SendIconDark = Color(0xFF0E141F)

private data class ParsedReply(
    val thinking: String?,
    val answer: String,
    val isStillThinking: Boolean = false
)

private val MD_INLINE_REGEX = Regex("(\\*\\*(.+?)\\*\\*|(?<!\\*)\\*([^\\*\\n]+?)\\*(?!\\*)|`([^`\\n]+)`)")
private val SENTENCE_SPLIT_REGEX = Regex("(?<=[.!?])\\s+")

/**
 * Splits text into clean, readable paragraphs.
 * - Preserves explicit blank-line paragraphs (\n\n).
 * - If a single block is a dense wall of text (e.g. >320 chars & 4+ sentences with no breaks),
 *   groups every 2-3 sentences into separate paragraphs on the client side (zero LLM overhead).
 */
private fun splitIntoParagraphs(raw: String): List<String> {
    val normalized = raw.replace("\r\n", "\n").trim()
    if (normalized.isEmpty()) return emptyList()

    val rawBlocks = normalized.split(Regex("\\n\\s*\\n+"))
    val result = ArrayList<String>(rawBlocks.size + 2)
    for (block in rawBlocks) {
        val trimmed = block.trim()
        if (trimmed.isEmpty()) continue
        // Preserve multi-line lists / code / headings as-is
        val hasStructuredLines = trimmed.contains('\n') ||
            trimmed.startsWith("#") ||
            trimmed.startsWith("- ") ||
            trimmed.startsWith("* ") ||
            trimmed.startsWith("• ")
        if (hasStructuredLines || trimmed.length < 320) {
            result.add(trimmed)
        } else {
            val sentences = SENTENCE_SPLIT_REGEX.split(trimmed).map { it.trim() }.filter { it.isNotEmpty() }
            if (sentences.size < 4) {
                result.add(trimmed)
            } else {
                var i = 0
                while (i < sentences.size) {
                    val end = (i + 2).coerceAtMost(sentences.size)
                    // Avoid leaving a tiny 1-sentence orphan at the end
                    val chunkEnd = if (sentences.size - end == 1) sentences.size else end
                    result.add(sentences.subList(i, chunkEnd).joinToString(" "))
                    i = chunkEnd
                }
            }
        }
    }
    return result
}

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
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = ChatTextPrimary)) {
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
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = ChatTextPrimary)) {
                    append(m.groupValues[2])
                }
            }
            m.groupValues[3].isNotEmpty() -> {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append(m.groupValues[3])
                }
            }
            m.groupValues[4].isNotEmpty() -> {
                withStyle(SpanStyle(fontFamily = FontFamily.Monospace, color = ChatTextAction)) {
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
    onExport: ((String) -> Unit) -> Unit,
    onConfirmAgentTool: () -> Unit = {},
    onCancelAgentTool: () -> Unit = {}
) {
    val ctx = LocalContext.current
    var input by remember { mutableStateOf("") }
    var showClearDialog by remember { mutableStateOf(false) }
    var showThreadsSheet by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    LaunchedEffect(state.messages.size, state.streamingBuffer.length / 64, state.isGenerating) {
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
                    Text("Chat Threads", style = MaterialTheme.typography.titleMedium, color = ChatTextPrimary)
                    TextButton(
                        onClick = {
                            onNewChat()
                            showThreadsSheet = false
                        }
                    ) {
                        Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp), tint = ChatTextAction)
                        Spacer(Modifier.width(4.dp))
                        Text("New Chat", color = ChatTextAction)
                    }
                }

                if (state.conversations.isEmpty()) {
                    Text(
                        "No saved chats yet. Send a message or tap New Chat.",
                        style = MaterialTheme.typography.bodySmall,
                        color = ChatTextSecondary,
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
                                color = if (isActive) UserBubbleColor else InputBgColor,
                                shape = RoundedCornerShape(14.dp),
                                onClick = {
                                    onSwitchChat(conv.id)
                                    showThreadsSheet = false
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    conv.title.ifBlank { "Untitled Chat" },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (isActive) ChatTextPrimary else ChatTextSecondary,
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
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        // Header row with desaturated off-white controls
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "Offline AI Chat",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Medium,
                    color = ChatTextPrimary
                )
                Text(
                    state.dashboard.loadedModelName?.let { "Model: $it" } ?: "No model loaded",
                    style = MaterialTheme.typography.bodySmall,
                    color = ChatTextMuted
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { showThreadsSheet = true }) {
                    Icon(Icons.Filled.Forum, contentDescription = "Chat threads", tint = ChatTextAction, modifier = Modifier.size(20.dp))
                }
                IconButton(onClick = onNewChat) {
                    Icon(Icons.Filled.Add, contentDescription = "New chat", tint = ChatTextAction, modifier = Modifier.size(22.dp))
                }
                TextButton(
                    onClick = {
                        onExport { md ->
                            val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cb.setPrimaryClip(ClipData.newPlainText("FORGE AI Chat", md))
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) { Text("Export", color = ChatTextAction, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Normal) }
                TextButton(
                    onClick = { showClearDialog = true },
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) { Text("Clear", color = ChatTextAction, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Normal) }
            }
        }

        // Subtle token speed & RAM bar
        Surface(
            color = InputBgColor.copy(alpha = 0.7f),
            shape = RoundedCornerShape(10.dp),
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
                color = ChatTextMuted,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
            )
        }

        Spacer(Modifier.height(10.dp))

        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(18.dp),
            contentPadding = PaddingValues(vertical = 6.dp)
        ) {
            items(state.messages, key = { it.id }) { msg ->
                val isToolResult = msg.role == "user" && msg.content.startsWith("TOOL_RESULT")
                val isUser = msg.role == "user" && !isToolResult
                if (isToolResult) {
                    Text(
                        msg.content,
                        style = MaterialTheme.typography.labelSmall,
                        color = ChatTextMuted,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                } else if (isUser) {
                    // User message: right-aligned soft rounded bubble
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        Column(
                            horizontalAlignment = Alignment.End,
                            modifier = Modifier.widthIn(max = 300.dp)
                        ) {
                            Surface(
                                color = UserBubbleColor,
                                shape = RoundedCornerShape(
                                    topStart = 20.dp,
                                    topEnd = 20.dp,
                                    bottomStart = 20.dp,
                                    bottomEnd = 6.dp
                                )
                            ) {
                                SelectionContainer {
                                    Text(
                                        msg.content,
                                        color = ChatTextPrimary,
                                        fontSize = 15.sp,
                                        lineHeight = 22.sp,
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                                    )
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cb.setPrimaryClip(ClipData.newPlainText("Message", msg.content))
                                    }
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Icon(Icons.Filled.ContentCopy, contentDescription = "Copy", tint = ChatTextMuted, modifier = Modifier.size(12.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Copy", color = ChatTextAction.copy(alpha = 0.75f), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                } else {
                    // AI message: NO bubble — sits directly on the chat room background with clean paragraphing
                    val parsed = parseThinkBlock(msg.content)
                    var showThought by remember(msg.id) { mutableStateOf(false) }
                    val displayText = parsed.answer.ifEmpty { msg.content }
                    val paragraphs = remember(displayText) { splitIntoParagraphs(displayText) }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (parsed.thinking != null) {
                            Text(
                                if (showThought) "Hide thought" else "Thought • tap to expand",
                                style = MaterialTheme.typography.labelSmall,
                                color = ChatTextMuted,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(InputBgColor)
                                    .clickable { showThought = !showThought }
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                            if (showThought) {
                                SelectionContainer {
                                    Text(
                                        parsed.thinking,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = ChatTextSecondary,
                                        lineHeight = 20.sp,
                                        modifier = Modifier.padding(start = 4.dp, bottom = 2.dp)
                                    )
                                }
                            }
                        }

                        SelectionContainer {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                paragraphs.forEach { para ->
                                    val formatted = remember(para) { formatMarkdown(para) }
                                    Text(
                                        formatted,
                                        color = ChatTextPrimary,
                                        fontSize = 15.sp,
                                        lineHeight = 23.sp
                                    )
                                }
                            }
                        }

                        // Subtle footer: copy + stats in calm desaturated tone
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cb.setPrimaryClip(ClipData.newPlainText("Message", displayText))
                                    }
                                    .padding(horizontal = 4.dp, vertical = 2.dp)
                            ) {
                                Icon(Icons.Filled.ContentCopy, contentDescription = "Copy", tint = ChatTextAction.copy(alpha = 0.72f), modifier = Modifier.size(13.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Copy", color = ChatTextAction.copy(alpha = 0.78f), style = MaterialTheme.typography.labelSmall)
                            }
                            if (msg.tokensGenerated != null && msg.durationMs != null) {
                                val tps = if (msg.durationMs > 0) {
                                    " • %.1f tok/s".format(msg.tokensGenerated / (msg.durationMs / 1000.0))
                                } else ""
                                Text(
                                    "${msg.tokensGenerated} tokens • ${msg.durationMs} ms$tps",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ChatTextMuted
                                )
                            }
                        }
                    }
                }
            }

            if (state.isGenerating) {
                item {
                    val live = parseThinkBlock(state.streamingBuffer)
                    val liveParas = remember(live.answer) { splitIntoParagraphs(live.answer) }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            if (live.isStillThinking) "Thinking..." else "Generating...",
                            style = MaterialTheme.typography.labelSmall,
                            color = ChatTextMuted
                        )
                        if (liveParas.isEmpty()) {
                            Text("...", color = ChatTextSecondary, fontSize = 15.sp)
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                liveParas.forEach { para ->
                                    Text(
                                        formatMarkdown(para),
                                        color = ChatTextPrimary,
                                        fontSize = 15.sp,
                                        lineHeight = 23.sp
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

                state.pendingAgentToolLabel?.let { promptLabel ->
            Surface(
                color = UserBubbleColor,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        promptLabel,
                        color = ChatTextPrimary,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = onCancelAgentTool,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) { Text("Cancel", color = ChatTextMuted) }
                    TextButton(
                        onClick = onConfirmAgentTool,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                    ) { Text("Allow", color = SendCircleActive, fontWeight = FontWeight.SemiBold) }
                }
            }
        }

        // Smooth rounded input box + compact circular arrowhead send button
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                placeholder = {
                    Text("Message local model...", color = ChatTextMuted, fontSize = 15.sp)
                },
                modifier = Modifier.weight(1f),
                maxLines = 4,
                shape = RoundedCornerShape(24.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = InputBgColor,
                    unfocusedContainerColor = InputBgColor,
                    focusedBorderColor = InputBorderFocus,
                    unfocusedBorderColor = InputBorderIdle,
                    focusedTextColor = ChatTextPrimary,
                    unfocusedTextColor = ChatTextPrimary,
                    cursorColor = ChatTextAction
                )
            )

            val canSend = input.isNotBlank() && state.dashboard.loadedModelId != null
            if (state.isGenerating) {
                Box(
                    modifier = Modifier
                        .padding(bottom = 6.dp)
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(SendCircleActive)
                        .clickable { onStop() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.Stop,
                        contentDescription = "Stop",
                        tint = SendIconDark,
                        modifier = Modifier.size(20.dp)
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .padding(bottom = 6.dp)
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(if (canSend) SendCircleActive else SendCircleInactive)
                        .clickable(enabled = canSend) {
                            onSend(input)
                            input = ""
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.ArrowUpward,
                        contentDescription = "Send",
                        tint = if (canSend) SendIconDark else ChatTextMuted,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}
