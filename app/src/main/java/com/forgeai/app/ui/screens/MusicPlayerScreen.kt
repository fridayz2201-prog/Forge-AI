package com.forgeai.app.ui.screens

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.forgeai.app.music.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class MusicTab(val label: String) {
    SONGS("Songs"),
    PLAYLISTS("Playlists"),
    BROWSE("Browse"),
    FILTERED("Filtered")
}

private enum class BrowseGroup(val label: String) {
    ARTISTS("Artists"),
    ALBUMS("Albums"),
    FOLDERS("Folders")
}

@Composable
fun MiniPlayerBar(
    playback: PlaybackState,
    onOpenPlayer: () -> Unit,
    modifier: Modifier = Modifier
) {
    val track = playback.currentTrack ?: return
    val ctx = LocalContext.current
    DisposableEffect(track.id) {
        ForgeMusicService.setUiVisible(true)
        onDispose { ForgeMusicService.setUiVisible(false) }
    }
    val progress = if (playback.durationMs > 0L) {
        (playback.positionMs.toFloat() / playback.durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable { onOpenPlayer() },
        color = Color(0xFF172033),
        tonalElevation = 6.dp
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            Brush.linearGradient(listOf(Color(0xFF2563EB), Color(0xFF10B981)))
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.MusicNote,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = track.title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = track.artist,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = { ForgeMusicService.instance?.togglePlayPause() ?: ForgeMusicService.playQueue(ctx, listOf(track), 0) }) {
                    Icon(
                        imageVector = if (playback.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (playback.isPlaying) "Pause" else "Play"
                    )
                }
                IconButton(onClick = { ForgeMusicService.instance?.next() }) {
                    Icon(Icons.Filled.SkipNext, contentDescription = "Next")
                }
            }
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp),
                color = MaterialTheme.colorScheme.primary,
                trackColor = Color.White.copy(alpha = 0.1f)
            )
        }
    }
}

@Composable
fun MusicPlayerScreen(aiModelLoaded: Boolean = false, onUnloadAi: () -> Unit = {}) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val library by ForgeMusicLibrary.state.collectAsState()
    val playback by ForgeMusicService.playback.collectAsState()

    var selectedTab by remember { mutableStateOf(MusicTab.SONGS) }
    var searchQuery by remember { mutableStateOf("") }
    var sortOrder by remember { mutableStateOf(SortOrder.TITLE) }
    var sortMenuOpen by remember { mutableStateOf(false) }
    var showFullPlayer by remember { mutableStateOf(false) }
    var showCreatePlaylist by remember { mutableStateOf(false) }
    var playlistTargetTrack by remember { mutableStateOf<Track?>(null) }
    var deleteTargetTrack by remember { mutableStateOf<Track?>(null) }
    var openPlaylistId by remember { mutableStateOf<String?>(null) }
    var openSmartList by remember { mutableStateOf<String?>(null) }
    var browseGroup by remember { mutableStateOf(BrowseGroup.ARTISTS) }
    var openBrowseKey by remember { mutableStateOf<String?>(null) }

    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            scope.launch { ForgeMusicLibrary.scan(ctx) }
        }
    }

    DisposableEffect(Unit) {
        ForgeMusicService.setUiVisible(true)
        onDispose { ForgeMusicService.setUiVisible(false) }
    }

    LaunchedEffect(Unit) {
        ForgeMusicService.loadDriverStateIntoFlow(ctx)
        if (ForgeMusicLibrary.hasAudioPermission(ctx) && library.songs.isEmpty() && !library.isScanning) {
            ForgeMusicLibrary.scan(ctx)
        } else if (!ForgeMusicLibrary.hasAudioPermission(ctx)) {
            ForgeMusicLibrary.scan(ctx)
        }
    }

    if (showFullPlayer && playback.currentTrack != null) {
        FullPlayerOverlay(
            playback = playback,
            isLiked = playback.currentTrack!!.id in library.likedIds,
            onToggleLike = { ForgeMusicLibrary.toggleLike(ctx, playback.currentTrack!!.id) },
            onAddToPlaylist = { playlistTargetTrack = playback.currentTrack },
            onClose = { showFullPlayer = false }
        )
    } else {
        Column(modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "FORGE Music",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "${library.songs.size} songs • 30s–10m smart filter • offline",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
                if (aiModelLoaded) {
                    TextButton(
                        onClick = onUnloadAi,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text(
                            "Free AI RAM",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
                IconButton(
                    onClick = { scope.launch { ForgeMusicLibrary.scan(ctx) } },
                    enabled = !library.isScanning
                ) {
                    Icon(Icons.Filled.Refresh, contentDescription = "Rescan songs")
                }
            }

            // Compact Driver Mode control (restores target volume 1s after delivery app notif spikes)
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp),
                shape = RoundedCornerShape(12.dp),
                color = if (playback.driverModeEnabled) Color(0xFF142A24) else MaterialTheme.colorScheme.surface
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Filled.TwoWheeler,
                            contentDescription = null,
                            tint = if (playback.driverModeEnabled) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (playback.driverModeEnabled) {
                                    "Driver Mode ON • Lock ${playback.driverTargetVolumePct}%"
                                } else {
                                    "Driver Mode"
                                },
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "Resets volume 1s after delivery app notif spikes",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                            )
                        }
                        Switch(
                            checked = playback.driverModeEnabled,
                            onCheckedChange = { ForgeMusicService.setDriverMode(ctx, it) }
                        )
                    }
                    if (playback.driverModeEnabled) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.VolumeDown,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                                modifier = Modifier.size(18.dp)
                            )
                            Slider(
                                value = playback.driverTargetVolumePct.toFloat(),
                                onValueChange = {
                                    ForgeMusicService.setDriverTargetVolume(ctx, it.toInt())
                                },
                                valueRange = 5f..100f,
                                modifier = Modifier.weight(1f).padding(horizontal = 6.dp)
                            )
                            Text(
                                text = "${playback.driverTargetVolumePct}%",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                    }
                }
            }

            if (!library.hasPermission) {
                PermissionCard(
                    onGrant = { permLauncher.launch(ForgeMusicLibrary.audioPermissionName()) }
                )
                return@Column
            }

            // Tabs
            ScrollableTabRow(
                selectedTabIndex = selectedTab.ordinal,
                edgePadding = 0.dp,
                containerColor = Color.Transparent,
                divider = {}
            ) {
                MusicTab.entries.forEach { tab ->
                    val label = if (tab == MusicTab.FILTERED && library.excludedTracks.isNotEmpty()) {
                        "${tab.label} (${library.excludedTracks.size})"
                    } else tab.label
                    Tab(
                        selected = selectedTab == tab,
                        onClick = {
                            selectedTab = tab
                            openPlaylistId = null
                            openSmartList = null
                            openBrowseKey = null
                        },
                        text = { Text(label, maxLines = 1) }
                    )
                }
            }

            Spacer(Modifier.height(6.dp))

            Box(modifier = Modifier.weight(1f)) {
                when {
                    library.isScanning -> {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator()
                                Spacer(Modifier.height(8.dp))
                                Text("Scanning local music...", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }

                    selectedTab == MusicTab.SONGS -> {
                        val filteredSongs = remember(library.songs, searchQuery, sortOrder) {
                            val base = if (searchQuery.isBlank()) library.songs else {
                                val q = searchQuery.trim().lowercase()
                                library.songs.filter {
                                    it.title.lowercase().contains(q) ||
                                        it.artist.lowercase().contains(q) ||
                                        it.album.lowercase().contains(q) ||
                                        it.folderName.lowercase().contains(q)
                                }
                            }
                            when (sortOrder) {
                                SortOrder.TITLE -> base.sortedBy { it.title.lowercase() }
                                SortOrder.ARTIST -> base.sortedBy { it.artist.lowercase() }
                                SortOrder.ALBUM -> base.sortedBy { it.album.lowercase() }
                                SortOrder.DURATION -> base.sortedByDescending { it.durationMs }
                                SortOrder.DATE_ADDED -> base.sortedByDescending { it.dateAdded }
                            }
                        }

                        Column(Modifier.fillMaxSize()) {
                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                modifier = Modifier.fillMaxWidth(),
                                placeholder = { Text("Search songs, artists, folders...") },
                                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                                trailingIcon = {
                                    if (searchQuery.isNotEmpty()) {
                                        IconButton(onClick = { searchQuery = "" }) {
                                            Icon(Icons.Filled.Clear, contentDescription = "Clear")
                                        }
                                    }
                                },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp)
                            )

                            Spacer(Modifier.height(8.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = {
                                        if (filteredSongs.isNotEmpty()) {
                                            ForgeMusicService.playQueue(
                                                ctx,
                                                filteredSongs,
                                                (0 until filteredSongs.size).random(),
                                                shuffle = true
                                            )
                                            showFullPlayer = true
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(24.dp)
                                ) {
                                    Icon(Icons.Filled.Shuffle, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Shuffle Play")
                                }

                                Box {
                                    OutlinedButton(
                                        onClick = { sortMenuOpen = true },
                                        shape = RoundedCornerShape(24.dp)
                                    ) {
                                        Icon(Icons.Filled.Sort, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text(sortOrder.label)
                                    }
                                    DropdownMenu(
                                        expanded = sortMenuOpen,
                                        onDismissRequest = { sortMenuOpen = false }
                                    ) {
                                        SortOrder.entries.forEach { opt ->
                                            DropdownMenuItem(
                                                text = { Text(opt.label) },
                                                onClick = {
                                                    sortOrder = opt
                                                    sortMenuOpen = false
                                                }
                                            )
                                        }
                                    }
                                }
                            }

                            Spacer(Modifier.height(6.dp))

                            if (filteredSongs.isEmpty()) {
                                EmptyMusicHint(
                                    title = "No songs found",
                                    subtitle = if (library.excludedTracks.isNotEmpty()) {
                                        "Check the Filtered tab — ${library.excludedTracks.size} short/long/non-music files were skipped."
                                    } else {
                                        "Add MP3/FLAC/M4A files (30s–10m) to your phone storage, then tap refresh."
                                    }
                                )
                            } else {
                                LazyColumn(
                                    modifier = Modifier.fillMaxSize(),
                                    contentPadding = PaddingValues(bottom = 12.dp)
                                ) {
                                    itemsIndexed(filteredSongs, key = { _, t -> t.id }) { idx, track ->
                                        TrackRow(
                                            track = track,
                                            isActive = playback.currentTrack?.id == track.id,
                                            isPlaying = playback.isPlaying && playback.currentTrack?.id == track.id,
                                            isLiked = track.id in library.likedIds,
                                            onClick = {
                                                ForgeMusicService.playQueue(ctx, filteredSongs, idx, shuffle = false)
                                            },
                                            onToggleLike = { ForgeMusicLibrary.toggleLike(ctx, track.id) },
                                            onPlayNext = { ForgeMusicService.instance?.playNextInQueue(track) ?: ForgeMusicService.playQueue(ctx, listOf(track), 0) },
                                            onAddToQueue = { ForgeMusicService.instance?.addToQueue(track) ?: ForgeMusicService.playQueue(ctx, listOf(track), 0) },
                                            onAddToPlaylist = { playlistTargetTrack = track },
                                            onMarkNonSong = {
                                                ForgeMusicLibrary.setTrackIncluded(ctx, track.id, include = false)
                                                scope.launch { ForgeMusicLibrary.scan(ctx) }
                                            },
                                            onDeleteSong = { deleteTargetTrack = track }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    selectedTab == MusicTab.PLAYLISTS -> {
                        val activePl = library.playlists.firstOrNull { it.id == openPlaylistId }
                        val songMap = remember(library.songs) { library.songs.associateBy { it.id } }

                        when {
                            openSmartList != null -> {
                                val tracks = when (openSmartList) {
                                    "LIKED" -> library.songs.filter { it.id in library.likedIds }
                                    "RECENT" -> library.recentIds.mapNotNull { songMap[it] }
                                    "TOP" -> library.songs.sortedByDescending { library.playCounts[it.id] ?: 0 }
                                        .filter { (library.playCounts[it.id] ?: 0) > 0 }
                                    else -> emptyList()
                                }
                                val title = when (openSmartList) {
                                    "LIKED" -> "Liked Songs"
                                    "RECENT" -> "Recently Played"
                                    else -> "Most Played"
                                }
                                TrackCollectionView(
                                    title = title,
                                    tracks = tracks,
                                    likedIds = library.likedIds,
                                    playback = playback,
                                    onBack = { openSmartList = null },
                                    onPlay = { idx, sh -> ForgeMusicService.playQueue(ctx, tracks, idx, sh) },
                                    onToggleLike = { ForgeMusicLibrary.toggleLike(ctx, it) },
                                    onAddToPlaylist = { playlistTargetTrack = it }
                                )
                            }
                            activePl != null -> {
                                val tracks = activePl.trackIds.mapNotNull { songMap[it] }
                                TrackCollectionView(
                                    title = activePl.name,
                                    tracks = tracks,
                                    likedIds = library.likedIds,
                                    playback = playback,
                                    onBack = { openPlaylistId = null },
                                    onPlay = { idx, sh -> ForgeMusicService.playQueue(ctx, tracks, idx, sh) },
                                    onToggleLike = { ForgeMusicLibrary.toggleLike(ctx, it) },
                                    onAddToPlaylist = { playlistTargetTrack = it },
                                    onRemoveFromList = { tid -> ForgeMusicLibrary.removeTrackFromPlaylist(ctx, activePl.id, tid) }
                                )
                            }
                            else -> {
                                LazyColumn(
                                    modifier = Modifier.fillMaxSize(),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                    contentPadding = PaddingValues(bottom = 12.dp)
                                ) {
                                    item {
                                        Button(
                                            onClick = { showCreatePlaylist = true },
                                            modifier = Modifier.fillMaxWidth(),
                                            shape = RoundedCornerShape(12.dp)
                                        ) {
                                            Icon(Icons.Filled.Add, contentDescription = null)
                                            Spacer(Modifier.width(6.dp))
                                            Text("New Playlist")
                                        }
                                    }
                                    item {
                                        PlaylistCard(
                                            title = "Liked Songs",
                                            subtitle = "${library.likedIds.size} songs",
                                            icon = Icons.Filled.Favorite,
                                            accent = Color(0xFFEC4899),
                                            onClick = { openSmartList = "LIKED" }
                                        )
                                    }
                                    item {
                                        PlaylistCard(
                                            title = "Recently Played",
                                            subtitle = "${library.recentIds.size} songs",
                                            icon = Icons.Filled.History,
                                            accent = Color(0xFF60A5FA),
                                            onClick = { openSmartList = "RECENT" }
                                        )
                                    }
                                    item {
                                        val topCount = library.playCounts.count { it.value > 0 }
                                        PlaylistCard(
                                            title = "Most Played",
                                            subtitle = "$topCount songs",
                                            icon = Icons.Filled.TrendingUp,
                                            accent = Color(0xFF34D399),
                                            onClick = { openSmartList = "TOP" }
                                        )
                                    }
                                    items(library.playlists, key = { it.id }) { pl ->
                                        PlaylistCard(
                                            title = pl.name,
                                            subtitle = "${pl.trackIds.size} songs",
                                            icon = Icons.Filled.QueueMusic,
                                            accent = Color(0xFFA78BFA),
                                            onClick = { openPlaylistId = pl.id },
                                            onDelete = { ForgeMusicLibrary.deletePlaylist(ctx, pl.id) }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    selectedTab == MusicTab.BROWSE -> {
                        val grouped = remember(library.songs, browseGroup) {
                            when (browseGroup) {
                                BrowseGroup.ARTISTS -> library.songs.groupBy { it.artist }
                                BrowseGroup.ALBUMS -> library.songs.groupBy { it.album }
                                BrowseGroup.FOLDERS -> library.songs.groupBy { it.folderName }
                            }.toSortedMap(String.CASE_INSENSITIVE_ORDER)
                        }
                        if (openBrowseKey != null && grouped.containsKey(openBrowseKey)) {
                            val tracks = grouped[openBrowseKey].orEmpty()
                            TrackCollectionView(
                                title = openBrowseKey!!,
                                tracks = tracks,
                                likedIds = library.likedIds,
                                playback = playback,
                                onBack = { openBrowseKey = null },
                                onPlay = { idx, sh -> ForgeMusicService.playQueue(ctx, tracks, idx, sh) },
                                onToggleLike = { ForgeMusicLibrary.toggleLike(ctx, it) },
                                onAddToPlaylist = { playlistTargetTrack = it }
                            )
                        } else {
                            Column(Modifier.fillMaxSize()) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    BrowseGroup.entries.forEach { bg ->
                                        FilterChip(
                                            selected = browseGroup == bg,
                                            onClick = { browseGroup = bg },
                                            label = { Text(bg.label) }
                                        )
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
                                LazyColumn(
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                    contentPadding = PaddingValues(bottom = 12.dp)
                                ) {
                                    items(grouped.entries.toList(), key = { it.key }) { (name, list) ->
                                        Surface(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(12.dp))
                                                .clickable { openBrowseKey = name },
                                            color = MaterialTheme.colorScheme.surface
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(12.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Icon(
                                                    when (browseGroup) {
                                                        BrowseGroup.ARTISTS -> Icons.Filled.Person
                                                        BrowseGroup.ALBUMS -> Icons.Filled.Album
                                                        BrowseGroup.FOLDERS -> Icons.Filled.Folder
                                                    },
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary
                                                )
                                                Spacer(Modifier.width(12.dp))
                                                Column(Modifier.weight(1f)) {
                                                    Text(name, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                    Text("${list.size} songs", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
                                                }
                                                Icon(Icons.Filled.ChevronRight, contentDescription = null)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    selectedTab == MusicTab.FILTERED -> {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(bottom = 12.dp)
                        ) {
                            item {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surface
                                ) {
                                    Column(Modifier.padding(12.dp)) {
                                        Text("Smart Filter Summary", fontWeight = FontWeight.SemiBold)
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            "Excluded: ${library.excludedShortCount} short SFX (<30s) • " +
                                                "${library.excludedLongCount} long audio (>10m) • " +
                                                "${library.excludedNonMusicCount} backsound/non-music",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
                                        )
                                    }
                                }
                            }
                            if (library.excludedTracks.isEmpty()) {
                                item {
                                    EmptyMusicHint("Clean library", "No short SFX, long mixes, or non-music audio were skipped.")
                                }
                            } else {
                                items(library.excludedTracks, key = { it.id }) { t ->
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = MaterialTheme.colorScheme.surface
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(Modifier.weight(1f)) {
                                                Text(t.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                                                Text(
                                                    "${t.kind.label} • ${formatDuration(t.durationMs)} • ${t.folderName}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            TextButton(
                                                onClick = {
                                                    ForgeMusicLibrary.setTrackIncluded(ctx, t.id, include = true)
                                                    scope.launch { ForgeMusicLibrary.scan(ctx) }
                                                }
                                            ) {
                                                Text("Add")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (playback.currentTrack != null) {
                MiniPlayerBar(
                    playback = playback,
                    onOpenPlayer = { showFullPlayer = true }
                )
            }
        }
    }

    if (showCreatePlaylist) {
        CreatePlaylistDialog(
            onDismiss = { showCreatePlaylist = false },
            onCreate = { name ->
                ForgeMusicLibrary.createPlaylist(ctx, name)
                showCreatePlaylist = false
            }
        )
    }

    playlistTargetTrack?.let { target ->
        AddToPlaylistDialog(
            track = target,
            playlists = library.playlists,
            onDismiss = { playlistTargetTrack = null },
            onPick = { plId ->
                ForgeMusicLibrary.addTrackToPlaylist(ctx, plId, target.id)
                playlistTargetTrack = null
            },
            onCreateNew = {
                playlistTargetTrack = null
                showCreatePlaylist = true
            }
        )
    }
}

@Composable
private fun FullPlayerOverlay(
    playback: PlaybackState,
    isLiked: Boolean,
    onToggleLike: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onClose: () -> Unit
) {
    val ctx = LocalContext.current
    val track = playback.currentTrack ?: return
    var showQueue by remember { mutableStateOf(false) }
    var showLyrics by remember { mutableStateOf(false) }
    var showSleepMenu by remember { mutableStateOf(false) }
    var showSpeedMenu by remember { mutableStateOf(false) }
    var dragPos by remember { mutableStateOf<Float?>(null) }

    val driverMode = playback.driverModeEnabled
    var artwork by remember(track.id) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(track.id, driverMode) {
        if (driverMode) {
            artwork = null
        } else {
            artwork = withContext(Dispatchers.IO) {
                ForgeMusicLibrary.loadTinyArtwork(ctx, track, 320)
            }
        }
    }

    var lyrics by remember(track.id, showLyrics) { mutableStateOf<List<LyricLine>>(emptyList()) }
    LaunchedEffect(track.id, showLyrics) {
        if (showLyrics) {
            lyrics = withContext(Dispatchers.IO) {
                ForgeMusicLibrary.loadLocalLyrics(track)
            }
        }
    }

    val dur = playback.durationMs.coerceAtLeast(1L)
    val sliderVal = dragPos ?: (playback.positionMs.toFloat() / dur.toFloat()).coerceIn(0f, 1f)

    if (driverMode && !showQueue && !showLyrics) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(Color(0xFF0E1B31), Color(0xFF070A10))))
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // Compact top bar with huge touch targets
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    onClick = onClose,
                    modifier = Modifier.size(72.dp),
                    shape = RoundedCornerShape(16.dp),
                    color = Color.White.copy(alpha = 0.10f)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Filled.KeyboardArrowDown,
                            contentDescription = "Collapse",
                            modifier = Modifier.size(48.dp)
                        )
                    }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        "DRIVER MODE",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.5.sp,
                        color = Color(0xFF7CA7F8)
                    )
                    Text(
                        "Vol lock ${playback.driverTargetVolumePct}%",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                    )
                }
                Surface(
                    onClick = { showQueue = true; showLyrics = false },
                    modifier = Modifier.size(72.dp),
                    shape = RoundedCornerShape(16.dp),
                    color = Color.White.copy(alpha = 0.10f)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Filled.QueueMusic,
                            contentDescription = "Queue",
                            modifier = Modifier.size(42.dp)
                        )
                    }
                }
            }

            // No album art — 2x bigger song title fills available space cleanly
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 6.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = track.title,
                    fontSize = 44.sp,
                    lineHeight = 48.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color.White,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = track.artist,
                    fontSize = 18.sp,
                    color = Color.White.copy(alpha = 0.72f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
                playback.errorMessage?.let { err ->
                    Spacer(Modifier.height(2.dp))
                    Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 1)
                }
            }

            // Compact seek slider
            Slider(
                value = sliderVal,
                onValueChange = { dragPos = it },
                onValueChangeFinished = {
                    val target = ((dragPos ?: 0f) * dur).toLong()
                    ForgeMusicService.instance?.seekTo(target)
                    dragPos = null
                },
                modifier = Modifier.fillMaxWidth()
            )
            Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(formatDuration((sliderVal * dur).toLong()), style = MaterialTheme.typography.labelMedium)
                Text(formatDuration(dur), style = MaterialTheme.typography.labelMedium)
            }

            // 3x bigger compacted transport buttons: Prev | Next
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Surface(
                    onClick = { ForgeMusicService.instance?.previous() },
                    modifier = Modifier.weight(1f).height(136.dp),
                    shape = RoundedCornerShape(22.dp),
                    color = Color(0xFF1E293B)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Filled.SkipPrevious,
                            contentDescription = "Previous",
                            modifier = Modifier.size(76.dp),
                            tint = Color.White
                        )
                    }
                }
                Surface(
                    onClick = { ForgeMusicService.instance?.next() },
                    modifier = Modifier.weight(1f).height(136.dp),
                    shape = RoundedCornerShape(22.dp),
                    color = Color(0xFF1E293B)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Filled.SkipNext,
                            contentDescription = "Next",
                            modifier = Modifier.size(76.dp),
                            tint = Color.White
                        )
                    }
                }
            }

            // Huge Play / Pause button
            Surface(
                onClick = { ForgeMusicService.instance?.togglePlayPause() },
                modifier = Modifier.fillMaxWidth().height(152.dp),
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.primary
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (playback.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (playback.isPlaying) "Pause" else "Play",
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(96.dp)
                    )
                }
            }

            // Compacted secondary big buttons: Like | Shuffle | Repeat | Save
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Surface(
                    onClick = onToggleLike,
                    modifier = Modifier.weight(1f).height(84.dp),
                    shape = RoundedCornerShape(18.dp),
                    color = if (isLiked) Color(0xFF3F162A) else Color(0xFF1A2233)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            if (isLiked) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                            contentDescription = "Like",
                            tint = if (isLiked) Color(0xFFEC4899) else Color.White,
                            modifier = Modifier.size(42.dp)
                        )
                    }
                }
                Surface(
                    onClick = { ForgeMusicService.instance?.toggleShuffle() },
                    modifier = Modifier.weight(1f).height(84.dp),
                    shape = RoundedCornerShape(18.dp),
                    color = if (playback.shuffle) Color(0xFF14352E) else Color(0xFF1A2233)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Filled.Shuffle,
                            contentDescription = "Shuffle",
                            tint = if (playback.shuffle) MaterialTheme.colorScheme.secondary else Color.White,
                            modifier = Modifier.size(42.dp)
                        )
                    }
                }
                Surface(
                    onClick = { ForgeMusicService.instance?.cycleRepeatMode() },
                    modifier = Modifier.weight(1f).height(84.dp),
                    shape = RoundedCornerShape(18.dp),
                    color = if (playback.repeatMode != RepeatMode.OFF) Color(0xFF14352E) else Color(0xFF1A2233)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            if (playback.repeatMode == RepeatMode.ONE) Icons.Filled.RepeatOne else Icons.Filled.Repeat,
                            contentDescription = "Repeat",
                            tint = if (playback.repeatMode != RepeatMode.OFF) MaterialTheme.colorScheme.secondary else Color.White,
                            modifier = Modifier.size(42.dp)
                        )
                    }
                }
                Surface(
                    onClick = onAddToPlaylist,
                    modifier = Modifier.weight(1f).height(84.dp),
                    shape = RoundedCornerShape(18.dp),
                    color = Color(0xFF1A2233)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Filled.PlaylistAdd,
                            contentDescription = "Save",
                            tint = Color.White,
                            modifier = Modifier.size(42.dp)
                        )
                    }
                }
            }
        }
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(listOf(Color(0xFF172542), Color(0xFF0B0F17)))
            )
            .padding(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onClose) {
                Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "Collapse", modifier = Modifier.size(30.dp))
            }
            Column(modifier = Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("NOW PLAYING", style = MaterialTheme.typography.labelSmall, letterSpacing = 1.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
                Text(track.folderName, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = { showQueue = !showQueue; if (showQueue) showLyrics = false }) {
                Icon(Icons.Filled.QueueMusic, contentDescription = "Queue", tint = if (showQueue) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
            }
        }

        Spacer(Modifier.height(12.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentAlignment = Alignment.Center
        ) {
            when {
                showQueue -> {
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Up Next (${playback.queue.size})", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                if (playback.queue.size > 1) {
                                    TextButton(onClick = { ForgeMusicService.instance?.clearQueueExceptCurrent() }) {
                                        Text("Clear")
                                    }
                                }
                            }
                        }
                        itemsIndexed(playback.queue) { idx, qTrack ->
                            val isCur = idx == playback.queueIndex
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (isCur) Color.White.copy(alpha = 0.08f) else Color.Transparent)
                                    .clickable { ForgeMusicService.instance?.playQueueIndex(idx) }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        qTrack.title,
                                        color = if (isCur) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                        fontWeight = if (isCur) FontWeight.Bold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        "${qTrack.artist} • ${formatDuration(qTrack.durationMs)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                                        maxLines = 1
                                    )
                                }
                                IconButton(onClick = { ForgeMusicService.instance?.removeFromQueue(idx) }) {
                                    Icon(Icons.Filled.Close, contentDescription = "Remove", modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
                showLyrics -> {
                    if (lyrics.isEmpty()) {
                        EmptyMusicHint("No local .lrc lyrics", "Place a matching .lrc file next to this song for offline synced lyrics.")
                    } else {
                        val activeIdx = lyrics.indexOfLast { it.timeMs <= playback.positionMs }.coerceAtLeast(0)
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            itemsIndexed(lyrics) { idx, line ->
                                Text(
                                    text = line.text,
                                    color = if (idx == activeIdx) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                                    fontWeight = if (idx == activeIdx) FontWeight.Bold else FontWeight.Normal,
                                    style = MaterialTheme.typography.bodyLarge
                                )
                            }
                        }
                    }
                }
                else -> {
                    Box(
                        modifier = Modifier
                            .size(250.dp)
                            .clip(RoundedCornerShape(24.dp))
                            .background(
                                Brush.linearGradient(listOf(Color(0xFF1D4ED8), Color(0xFF0F766E)))
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        val bmp = artwork
                        if (bmp != null) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = track.title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Filled.MusicNote,
                                contentDescription = null,
                                tint = Color.White.copy(alpha = 0.9f),
                                modifier = Modifier.size(96.dp)
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(track.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(track.artist, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = onToggleLike) {
                Icon(
                    imageVector = if (isLiked) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                    contentDescription = "Like",
                    tint = if (isLiked) Color(0xFFEC4899) else MaterialTheme.colorScheme.onSurface
                )
            }
        }

        playback.errorMessage?.let { err ->
            Spacer(Modifier.height(4.dp))
            Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }

        Spacer(Modifier.height(8.dp))

        Slider(
            value = sliderVal,
            onValueChange = { dragPos = it },
            onValueChangeFinished = {
                val target = ((dragPos ?: 0f) * dur).toLong()
                ForgeMusicService.instance?.seekTo(target)
                dragPos = null
            }
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(formatDuration((sliderVal * dur).toLong()), style = MaterialTheme.typography.labelSmall)
            Text(formatDuration(dur), style = MaterialTheme.typography.labelSmall)
        }

        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { ForgeMusicService.instance?.toggleShuffle() }) {
                Icon(
                    Icons.Filled.Shuffle,
                    contentDescription = "Shuffle",
                    tint = if (playback.shuffle) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                )
            }
            IconButton(onClick = { ForgeMusicService.instance?.previous() }) {
                Icon(Icons.Filled.SkipPrevious, contentDescription = "Previous", modifier = Modifier.size(36.dp))
            }
            Surface(
                modifier = Modifier
                    .size(66.dp)
                    .clip(CircleShape)
                    .clickable { ForgeMusicService.instance?.togglePlayPause() },
                color = MaterialTheme.colorScheme.primary
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (playback.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (playback.isPlaying) "Pause" else "Play",
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(36.dp)
                    )
                }
            }
            IconButton(onClick = { ForgeMusicService.instance?.next() }) {
                Icon(Icons.Filled.SkipNext, contentDescription = "Next", modifier = Modifier.size(36.dp))
            }
            IconButton(onClick = { ForgeMusicService.instance?.cycleRepeatMode() }) {
                Icon(
                    imageVector = if (playback.repeatMode == RepeatMode.ONE) Icons.Filled.RepeatOne else Icons.Filled.Repeat,
                    contentDescription = "Repeat",
                    tint = if (playback.repeatMode != RepeatMode.OFF) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onAddToPlaylist) {
                Icon(Icons.Filled.PlaylistAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("Save", style = MaterialTheme.typography.labelMedium)
            }
            Box {
                TextButton(onClick = { showSpeedMenu = true }) {
                    Text("${playback.speed}x", style = MaterialTheme.typography.labelMedium)
                }
                DropdownMenu(expanded = showSpeedMenu, onDismissRequest = { showSpeedMenu = false }) {
                    listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { sp ->
                        DropdownMenuItem(
                            text = { Text("${sp}x") },
                            onClick = {
                                ForgeMusicService.instance?.setSpeed(sp)
                                showSpeedMenu = false
                            }
                        )
                    }
                }
            }
            Box {
                val sleepLabel = when {
                    playback.sleepEndOfTrack -> "End"
                    playback.sleepTimerEndMs > 0L -> {
                        val rem = ((playback.sleepTimerEndMs - System.currentTimeMillis()) / 60_000L).coerceAtLeast(1L)
                        "${rem}m"
                    }
                    else -> "Sleep"
                }
                TextButton(onClick = { showSleepMenu = true }) {
                    Icon(Icons.Filled.Bedtime, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(sleepLabel, style = MaterialTheme.typography.labelMedium)
                }
                DropdownMenu(expanded = showSleepMenu, onDismissRequest = { showSleepMenu = false }) {
                    listOf(15, 30, 60).forEach { mins ->
                        DropdownMenuItem(
                            text = { Text("$mins minutes") },
                            onClick = {
                                ForgeMusicService.instance?.setSleepTimerMinutes(mins)
                                showSleepMenu = false
                            }
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("End of track") },
                        onClick = {
                            ForgeMusicService.instance?.setSleepEndOfTrack()
                            showSleepMenu = false
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Off") },
                        onClick = {
                            ForgeMusicService.instance?.clearSleepTimer()
                            showSleepMenu = false
                        }
                    )
                }
            }
            TextButton(onClick = { showLyrics = !showLyrics; if (showLyrics) showQueue = false }) {
                Icon(
                    Icons.Filled.Lyrics,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = if (showLyrics) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.width(4.dp))
                Text("Lyrics", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun TrackRow(
    track: Track,
    isActive: Boolean,
    isPlaying: Boolean,
    isLiked: Boolean,
    onClick: () -> Unit,
    onToggleLike: () -> Unit,
    onPlayNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onMarkNonSong: (() -> Unit)? = null,
    onRemoveFromList: (() -> Unit)? = null,
    onDeleteSong: (() -> Unit)? = null
) {
    var menuOpen by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (isActive) Color(0xFF1A2942) else Color.Transparent)
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (isActive) MaterialTheme.colorScheme.primary.copy(alpha = 0.25f) else MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (isPlaying) Icons.Filled.GraphicEq else Icons.Filled.MusicNote,
                contentDescription = null,
                tint = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                modifier = Modifier.size(22.dp)
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title,
                fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium,
                color = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "${track.artist} • ${formatDuration(track.durationMs)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        IconButton(onClick = onToggleLike, modifier = Modifier.size(36.dp)) {
            Icon(
                imageVector = if (isLiked) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                contentDescription = "Like",
                tint = if (isLiked) Color(0xFFEC4899) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                modifier = Modifier.size(18.dp)
            )
        }
        Box {
            IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Filled.MoreVert, contentDescription = "Options", modifier = Modifier.size(20.dp))
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(text = { Text("Play Next") }, onClick = { menuOpen = false; onPlayNext() })
                DropdownMenuItem(text = { Text("Add to Queue") }, onClick = { menuOpen = false; onAddToQueue() })
                DropdownMenuItem(text = { Text("Add to Playlist") }, onClick = { menuOpen = false; onAddToPlaylist() })
                if (onRemoveFromList != null) {
                    DropdownMenuItem(text = { Text("Remove from Playlist") }, onClick = { menuOpen = false; onRemoveFromList() })
                }
                if (onMarkNonSong != null) {
                    DropdownMenuItem(text = { Text("Hide (Not a Song)") }, onClick = { menuOpen = false; onMarkNonSong() })
                }
                if (onDeleteSong != null) {
                    DropdownMenuItem(
                        text = { Text("Delete File", color = Color(0xFFE07A7A)) },
                        onClick = { menuOpen = false; onDeleteSong() }
                    )
                }
            }
        }
    }
}

@Composable
private fun TrackCollectionView(
    title: String,
    tracks: List<Track>,
    likedIds: Set<Long>,
    playback: PlaybackState,
    onBack: () -> Unit,
    onPlay: (Int, Boolean) -> Unit,
    onToggleLike: (Long) -> Unit,
    onAddToPlaylist: (Track) -> Unit,
    onRemoveFromList: ((Long) -> Unit)? = null
) {
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, contentDescription = "Back") }
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (tracks.isNotEmpty()) {
                IconButton(onClick = { onPlay((0 until tracks.size).random(), true) }) {
                    Icon(Icons.Filled.Shuffle, contentDescription = "Shuffle")
                }
            }
        }
        if (tracks.isEmpty()) {
            EmptyMusicHint("Empty", "No songs in this list yet.")
        } else {
            LazyColumn(contentPadding = PaddingValues(bottom = 12.dp)) {
                itemsIndexed(tracks, key = { _, t -> t.id }) { idx, track ->
                    TrackRow(
                        track = track,
                        isActive = playback.currentTrack?.id == track.id,
                        isPlaying = playback.isPlaying && playback.currentTrack?.id == track.id,
                        isLiked = track.id in likedIds,
                        onClick = { onPlay(idx, false) },
                        onToggleLike = { onToggleLike(track.id) },
                        onPlayNext = { ForgeMusicService.instance?.playNextInQueue(track) },
                        onAddToQueue = { ForgeMusicService.instance?.addToQueue(track) },
                        onAddToPlaylist = { onAddToPlaylist(track) },
                        onRemoveFromList = onRemoveFromList?.let { fn -> { fn(track.id) } }
                    )
                }
            }
        }
    }
}

@Composable
private fun PlaylistCard(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    accent: Color,
    onClick: () -> Unit,
    onDelete: (() -> Unit)? = null
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable { onClick() },
        color = MaterialTheme.colorScheme.surface
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(accent.copy(alpha = 0.2f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = accent)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
            }
            if (onDelete != null) {
                IconButton(onClick = onDelete) {
                    Icon(Icons.Filled.DeleteOutline, contentDescription = "Delete playlist")
                }
            } else {
                Icon(Icons.Filled.ChevronRight, contentDescription = null)
            }
        }
    }
}

@Composable
private fun PermissionCard(onGrant: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(top = 24.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(Icons.Filled.LibraryMusic, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(48.dp))
            Spacer(Modifier.height(12.dp))
            Text("Allow Audio Access", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            Text(
                "FORGE scans local audio using Android MediaStore (zero internet, minimal RAM) and skips short SFX (<30s), long mixes (>10m), and backsound.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
            )
            Spacer(Modifier.height(14.dp))
            Button(onClick = onGrant, shape = RoundedCornerShape(24.dp)) {
                Text("Grant Permission & Scan")
            }
        }
    }
}

@Composable
private fun EmptyMusicHint(title: String, subtitle: String) {
    Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Filled.MusicOff, contentDescription = null, tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f), modifier = Modifier.size(40.dp))
            Spacer(Modifier.height(8.dp))
            Text(title, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
        }
    }
}

@Composable
private fun CreatePlaylistDialog(onDismiss: () -> Unit, onCreate: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New Playlist") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                placeholder = { Text("Playlist name") },
                singleLine = true
            )
        },
        confirmButton = {
            TextButton(onClick = { onCreate(name) }, enabled = name.isNotBlank()) { Text("Create") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun AddToPlaylistDialog(
    track: Track,
    playlists: List<Playlist>,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
    onCreateNew: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add to Playlist") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(track.title, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f), maxLines = 1)
                Spacer(Modifier.height(4.dp))
                playlists.forEach { pl ->
                    TextButton(
                        onClick = { onPick(pl.id) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.QueueMusic, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(pl.name, modifier = Modifier.weight(1f))
                            Text("${pl.trackIds.size}", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                TextButton(onClick = onCreateNew) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Create New Playlist")
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}
