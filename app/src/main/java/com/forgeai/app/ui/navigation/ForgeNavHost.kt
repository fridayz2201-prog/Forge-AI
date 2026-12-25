package com.forgeai.app.ui.navigation

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.forgeai.app.core.ForgeViewModel
import com.forgeai.app.download.ForgeAudioExtractor
import com.forgeai.app.download.ForgeDownloadService
import com.forgeai.app.download.extractFirstUrl
import com.forgeai.app.download.ForgeDownloadWatcher
import com.forgeai.app.music.ForgeMusicLibrary
import com.forgeai.app.music.ForgeMusicService
import com.forgeai.app.overlay.ForgeOverlayService
import com.forgeai.app.ui.components.BannerMessage
import com.forgeai.app.ui.components.ConfirmActionDialog
import com.forgeai.app.ui.screens.*

sealed class ForgeRoute(val route: String, val label: String) {
    data object Dashboard : ForgeRoute("dashboard", "Home")
    data object Library : ForgeRoute("library", "Models")
    data object ImportModel : ForgeRoute("import", "Import")
    data object DownloadModel : ForgeRoute("download", "Download")
    data object ModelDetails : ForgeRoute("details", "Details")
    data object Chat : ForgeRoute("chat", "Chat")
    data object Music : ForgeRoute("music", "Music")
    data object Downloads : ForgeRoute("downloads", "Downloads")
    data object Features : ForgeRoute("features", "Features")
    data object TimeCalendar : ForgeRoute("time_calendar", "Time")
    data object Files : ForgeRoute("files", "Files")
    data object Benchmark : ForgeRoute("benchmark", "Bench")
    data object Storage : ForgeRoute("storage", "Storage")
    data object Settings : ForgeRoute("settings", "Settings")
}

@Composable
fun ForgeNavHost(viewModel: ForgeViewModel) {
    val navController = rememberNavController()
    val state by viewModel.uiState.collectAsState()
    val backStack by navController.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route
    val handoffConv by ForgeOverlayService.handoffConvId.collectAsState()
    val handoffLive by ForgeOverlayService.handoffLiveText.collectAsState()
    val handoffTick by ForgeOverlayService.handoffFinishedTick.collectAsState()
    val musicPlayback by ForgeMusicService.playback.collectAsState()
    val dlOpenTick by ForgeDownloadService.openDownloadsTick.collectAsState()
    val appCtx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var clipboardYtUrl by remember { mutableStateOf<String?>(null) }
    var dismissedYtUrl by remember { mutableStateOf<String?>(null) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                runCatching {
                    val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val raw = cm.primaryClip?.getItemAt(0)?.text?.toString()
                    val url = extractFirstUrl(raw)
                    val isYt = url != null && (
                        url.contains("youtube.com/", ignoreCase = true) ||
                        url.contains("youtu.be/", ignoreCase = true)
                    )
                    if (isYt && url != dismissedYtUrl) {
                        clipboardYtUrl = url
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(Unit) {
        if (ForgeMusicLibrary.hasAudioPermission(appCtx) && ForgeMusicLibrary.state.value.songs.isEmpty()) {
            ForgeMusicLibrary.scan(appCtx)
        }
        ForgeDownloadWatcher.syncWithSettings(appCtx)
    }

    LaunchedEffect(handoffLive) {
        if (handoffLive.isNotEmpty()) {
            viewModel.updateLiveHandoffBuffer(handoffLive)
        }
    }

    LaunchedEffect(handoffConv) {
        val cid = handoffConv
        if (!cid.isNullOrBlank()) {
            viewModel.switchConversation(cid)
            navController.navigate(ForgeRoute.Chat.route) {
                popUpTo(ForgeRoute.Dashboard.route) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
            ForgeOverlayService.handoffConvId.value = null
        }
    }
    LaunchedEffect(dlOpenTick) {
        if (dlOpenTick > 0L) {
            navController.navigate(ForgeRoute.Downloads.route) {
                popUpTo(ForgeRoute.Dashboard.route) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }
    }
    LaunchedEffect(handoffTick) {
        if (handoffTick > 0L) {
            viewModel.finishLiveHandoff()
            state.activeConversationId?.let { viewModel.switchConversation(it) }
        }
    }

    val bottomItems = listOf(
        Triple(ForgeRoute.Dashboard, Icons.Filled.Home, "Home"),
        Triple(ForgeRoute.Library, Icons.Filled.FolderCopy, "Models"),
        Triple(ForgeRoute.Chat, Icons.Filled.Chat, "Chat"),
        Triple(ForgeRoute.Features, Icons.Filled.Apps, "Features"),
        Triple(ForgeRoute.Settings, Icons.Filled.Settings, "Settings")
    )

    // Global elevated-risk model load confirmation dialog
    if (state.pendingConfirmModelId != null && state.pendingConfirmReason != null) {
        ConfirmActionDialog(
            title = "Elevated Memory Risk",
            message = state.pendingConfirmReason + "\n\nProceed with loading anyway?",
            confirmLabel = "Load Anyway",
            onConfirm = { viewModel.loadModel(state.pendingConfirmModelId!!, confirmedRisk = true) },
            onDismiss = { viewModel.dismissRiskDialog() }
        )
    }

    Scaffold(
        bottomBar = {
            Column {
                if (musicPlayback.currentTrack != null && currentRoute != ForgeRoute.Music.route) {
                    MiniPlayerBar(
                        playback = musicPlayback,
                        onOpenPlayer = {
                            navController.navigate(ForgeRoute.Music.route) {
                                popUpTo(ForgeRoute.Dashboard.route) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        }
                    )
                }
                NavigationBar {
                bottomItems.forEach { (dest, icon, label) ->
                    NavigationBarItem(
                        selected = currentRoute == dest.route,
                        onClick = {
                            navController.navigate(dest.route) {
                                popUpTo(ForgeRoute.Dashboard.route) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = { Icon(icon, contentDescription = label) },
                        label = { Text(label) }
                    )
                    }
                }
            }
        }
    ) { padding ->
        Column(modifier = Modifier.padding(padding)) {
            state.bannerMessage?.let { msg ->
                BannerMessage(msg, state.bannerIsError, onDismiss = { viewModel.clearBanner() })
            }
            clipboardYtUrl?.let { ytUrl ->
                Surface(
                    color = Color(0xFF1F2735),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "YouTube link detected",
                                style = MaterialTheme.typography.labelLarge,
                                color = Color(0xFFDCE1E8)
                            )
                            Text(
                                ytUrl,
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF7D8796),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        FilledTonalButton(onClick = {
                            dismissedYtUrl = ytUrl
                            clipboardYtUrl = null
                            ForgeAudioExtractor.startAudioDownload(appCtx, ytUrl)
                            navController.navigate(ForgeRoute.Downloads.route) {
                                popUpTo(ForgeRoute.Dashboard.route) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        }) {
                            Text("MP3")
                        }
                        TextButton(onClick = {
                            dismissedYtUrl = ytUrl
                            clipboardYtUrl = null
                        }) {
                            Text("Dismiss")
                        }
                    }
                }
            }

            NavHost(
                navController = navController,
                startDestination = ForgeRoute.Dashboard.route
            ) {
                composable(ForgeRoute.Dashboard.route) {
                    DashboardScreen(
                        state = state,
                        onRefresh = { viewModel.refreshDashboard() },
                        onNavigate = { route -> navController.navigate(route) },
                        onUnload = { viewModel.unloadModel() }
                    )
                }
                composable(ForgeRoute.Library.route) {
                    ModelLibraryScreen(
                        state = state,
                        onFilterChange = { q, f, s -> viewModel.updateLibraryFilters(q, f, s) },
                        onSelectModel = { model ->
                            viewModel.selectModel(model)
                            navController.navigate(ForgeRoute.ModelDetails.route)
                        },
                        onImportClick = { navController.navigate(ForgeRoute.ImportModel.route) },
                        onDownloadClick = { navController.navigate(ForgeRoute.DownloadModel.route) },
                        onImportFile = { file -> viewModel.importFromFile(file) }
                    )
                }
                composable(ForgeRoute.ImportModel.route) {
                    ImportModelScreen(
                        state = state,
                        onImportUri = { uri -> viewModel.importFromUri(uri) },
                        onBack = { navController.popBackStack() }
                    )
                }
                composable(ForgeRoute.DownloadModel.route) {
                    DownloadModelScreen(
                        state = state,
                        onStartDownload = { url, name, sha -> viewModel.startDownload(url, name, sha) },
                        onPause = { viewModel.pauseDownload() },
                        onCancel = { viewModel.cancelDownload() },
                        onBack = { navController.popBackStack() }
                    )
                }
                composable(ForgeRoute.ModelDetails.route) {
                    ModelDetailsScreen(
                        state = state,
                        onLoad = { id -> viewModel.loadModel(id, confirmedRisk = false) },
                        onUnload = { viewModel.unloadModel() },
                        onRename = { id, newName -> viewModel.renameModel(id, newName) },
                        onDelete = { id ->
                            viewModel.deleteModel(id)
                            navController.popBackStack()
                        },
                        onGoToChat = { navController.navigate(ForgeRoute.Chat.route) }
                    )
                }
                composable(ForgeRoute.Features.route) {
                    FeaturesScreen(
                        onNavigate = { route -> navController.navigate(route) },
                        onUnloadAi = { viewModel.unloadModel() }
                    )
                }
                composable(ForgeRoute.TimeCalendar.route) {
                    TimeCalendarScreen()
                }
                composable(ForgeRoute.Files.route) {
                    FileManagerScreen()
                }
                composable(ForgeRoute.Downloads.route) {
                    DownloadsScreen()
                }
                composable(ForgeRoute.Music.route) {
                    MusicPlayerScreen(
                        aiModelLoaded = state.dashboard.loadedModelId != null,
                        onUnloadAi = { viewModel.unloadModel() }
                    )
                }
                composable(ForgeRoute.Chat.route) {
                    ChatScreen(
                        state = state,
                        onSend = { viewModel.sendChatMessage(it) },
                        onStop = { viewModel.stopGeneration() },
                        onNewChat = { viewModel.newConversation() },
                        onSwitchChat = { viewModel.switchConversation(it) },
                        onClearAll = { viewModel.clearAllConversations() },
                        onExport = { viewModel.exportConversation(it) },
                        onConfirmAgentTool = { viewModel.confirmPendingAgentTool() },
                        onCancelAgentTool = { viewModel.cancelPendingAgentTool() }
                    )
                }
                composable(ForgeRoute.Benchmark.route) {
                    BenchmarkScreen(
                        state = state,
                        onRunBenchmark = { viewModel.runBenchmark(it) }
                    )
                }
                composable(ForgeRoute.Storage.route) {
                    StorageManagerScreen(
                        state = state,
                        onCleanupTemp = { viewModel.cleanupTempFiles() },
                        onDeleteModel = { viewModel.deleteModel(it) },
                        onExportMetadata = { viewModel.exportMetadata(it) }
                    )
                }
                composable(ForgeRoute.Settings.route) {
                    SettingsScreen(
                        state = state,
                        onSave = { viewModel.saveSettings(it) },
                        onAddMemory = { viewModel.addLocalMemory(it) },
                        onRemoveMemory = { viewModel.removeLocalMemory(it) },
                        onClearHistory = { viewModel.clearAllConversations() },
                        onOpenStorage = { navController.navigate(ForgeRoute.Storage.route) }
                    )
                }
            }
        }
    }
}
