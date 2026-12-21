package com.forgeai.app.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.forgeai.app.core.AppSettings
import com.forgeai.app.core.ForgeUiState
import com.forgeai.app.overlay.ForgeOverlayService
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
    val ctx = LocalContext.current
    var draft by remember(state.settings) { mutableStateOf(state.settings) }
    var memoryInput by remember { mutableStateOf("") }
    var showClearConfirm by remember { mutableStateOf(false) }

    var hasMic by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var hasOverlay by remember { mutableStateOf(Settings.canDrawOverlays(ctx)) }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        hasMic = results[Manifest.permission.RECORD_AUDIO] ?: hasMic
        hasOverlay = Settings.canDrawOverlays(ctx)
    }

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

        // Floating HUD Assistant (Jarvis / Skydive Overlay)
        item {
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Floating HUD Assistant (Jarvis Mode)", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Floats a 'Yes sir?' popup over any app with an X close button, voice commands " +
                            "(notes, open apps, timers, flashlight), and offline Qwen answers. " +
                            "Also add the 'FORGE' tile to your Quick Settings shade.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "Overlay: ${if (hasOverlay) "Granted" else "Needed"}  •  Mic: ${if (hasMic) "Granted" else "Needed"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (!hasOverlay || !hasMic) {
                        OutlinedButton(
                            onClick = {
                                if (!hasOverlay) {
                                    val i = Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:${ctx.packageName}")
                                    )
                                    ctx.startActivity(i)
                                }
                                val perms = buildList {
                                    add(Manifest.permission.RECORD_AUDIO)
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        add(Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                }
                                permLauncher.launch(perms.toTypedArray())
                                hasOverlay = Settings.canDrawOverlays(ctx)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Grant Overlay & Mic Permissions")
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                hasOverlay = Settings.canDrawOverlays(ctx)
                                if (hasOverlay) {
                                    ForgeOverlayService.wakeHud(ctx)
                                } else {
                                    val i = Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:${ctx.packageName}")
                                    )
                                    ctx.startActivity(i)
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("Start HUD") }
                        OutlinedButton(
                            onClick = { ForgeOverlayService.stop(ctx) },
                            modifier = Modifier.weight(1f)
                        ) { Text("Stop HUD") }
                    }
                }
            }
        }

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
                listOf(512, 1024, 2048, 4096).forEach { ctxLen ->
                    FilterChip(
                        selected = draft.contextLength == ctxLen,
                        onClick = { draft = draft.copy(contextLength = ctxLen) },
                        label = { Text("$ctxLen") }
                    )
                }
            }
        }
        item {
            Text("Max Reply Length (tokens): ${draft.maxGenTokens}")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(192, 512, 1024, 4096, 16384).forEach { maxTok ->
                    FilterChip(
                        selected = draft.maxGenTokens == maxTok,
                        onClick = { draft = draft.copy(maxGenTokens = maxTok) },
                        label = { Text(if (maxTok == 16384) "16K" else "$maxTok") }
                    )
                }
            }
        }

        item {
            Text("Max Reply Length (tokens): ${draft.maxGenTokens}")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(192, 512, 1024, 4096, 16384).forEach { maxTok ->
                    FilterChip(
                        selected = draft.maxGenTokens == maxTok,
                        onClick = { draft = draft.copy(maxGenTokens = maxTok) },
                        label = { Text(if (maxTok == 16384) "16K" else "$maxTok") }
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

        // Local Offline Memory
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
