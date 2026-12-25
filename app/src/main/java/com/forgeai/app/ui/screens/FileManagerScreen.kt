package com.forgeai.app.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.webkit.MimeTypeMap
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.CheckBoxOutlineBlank
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Deselect
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.forgeai.app.download.formatBytesShort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

private enum class FileSortMode(val label: String) {
    NAME("Name"),
    SIZE("Size ↓"),
    DATE("Newest"),
    TYPE("Type")
}

private data class FolderWeight(
    val bytes: Long,
    val items: Int
)

private data class FileClipboard(
    val files: List<File>,
    val isCut: Boolean
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FileManagerScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    val rootDir = remember { Environment.getExternalStorageDirectory() }
    val hasAllFiles = remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager()
            else true
        )
    }

    var currentDir by remember {
        mutableStateOf(if (rootDir.exists() && rootDir.canRead()) rootDir else ctx.filesDir)
    }
    var reloadTick by remember { mutableIntStateOf(0) }
    var searchQuery by remember { mutableStateOf("") }
    var sortMode by remember { mutableStateOf(FileSortMode.SIZE) }
    var sortMenuOpen by remember { mutableStateOf(false) }

    var folderWeights by remember { mutableStateOf<Map<String, FolderWeight>>(emptyMap()) }
    var scanningSizes by remember { mutableStateOf(false) }
    var selectedPaths by remember { mutableStateOf<Set<String>>(emptySet()) }
    var clipboard by remember { mutableStateOf<FileClipboard?>(null) }
    var statusMsg by remember { mutableStateOf<String?>(null) }

    var showNewFolder by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<File?>(null) }
    var deleteTargets by remember { mutableStateOf<List<File>>(emptyList()) }
    var propsTarget by remember { mutableStateOf<File?>(null) }
    var busyLabel by remember { mutableStateOf<String?>(null) }

    val cardBg = Color(0xFF1A202C)
    val softText = Color(0xFFDCE1E8)
    val mutedText = Color(0xFF7D8796)
    val accent = Color(0xFFA78BFA)

    val entries by produceState(initialValue = emptyList<File>(), currentDir, reloadTick, searchQuery, sortMode, folderWeights) {
        value = withContext(Dispatchers.IO) {
            val list = currentDir.listFiles()?.toList().orEmpty()
                .filter { f -> searchQuery.isBlank() || f.name.contains(searchQuery.trim(), ignoreCase = true) }
            when (sortMode) {
                FileSortMode.NAME -> list.sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase(Locale.getDefault()) })
                FileSortMode.SIZE -> list.sortedWith(
                    compareByDescending<File> { it.isDirectory }
                        .thenByDescending { f -> if (f.isDirectory) folderWeights[f.absolutePath]?.bytes ?: -1L else f.length() }
                )
                FileSortMode.DATE -> list.sortedWith(compareByDescending<File> { it.isDirectory }.thenByDescending { it.lastModified() })
                FileSortMode.TYPE -> list.sortedWith(
                    compareByDescending<File> { it.isDirectory }
                        .thenBy { it.extension.lowercase(Locale.getDefault()) }
                        .thenBy { it.name.lowercase(Locale.getDefault()) }
                )
            }
        }
    }

    // Async folder weight scanner (reads every folder size without blocking UI)
    LaunchedEffect(currentDir, reloadTick) {
        scanningSizes = true
        val dirs = withContext(Dispatchers.IO) {
            currentDir.listFiles()?.filter { it.isDirectory }.orEmpty()
        }
        val next = mutableMapOf<String, FolderWeight>()
        next.putAll(folderWeights)
        withContext(Dispatchers.IO) {
            for (d in dirs) {
                val w = computeFolderWeight(d)
                next[d.absolutePath] = w
            }
        }
        folderWeights = next.toMap()
        scanningSizes = false
    }

    val currentWeightBytes = remember(entries, folderWeights) {
        entries.sumOf { f -> if (f.isDirectory) folderWeights[f.absolutePath]?.bytes ?: 0L else f.length() }
    }

    val selectionMode = selectedPaths.isNotEmpty()

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Header bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                if (currentDir.parentFile != null && currentDir.absolutePath != rootDir.absolutePath) {
                    IconButton(onClick = {
                        selectedPaths = emptySet()
                        currentDir = currentDir.parentFile ?: rootDir
                    }) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "Up", tint = softText)
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        if (selectionMode) "${selectedPaths.size} selected" else currentDir.name.ifBlank { "Storage" },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = softText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        buildString {
                            append(currentDir.absolutePath)
                            append(" • ")
                            append(formatBytesShort(currentWeightBytes))
                            if (scanningSizes) append(" (scanning...)")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = mutedText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Row {
                if (entries.isNotEmpty()) {
                    val allSelected = entries.all { it.absolutePath in selectedPaths }
                    IconButton(onClick = {
                        selectedPaths = if (allSelected) emptySet() else entries.map { it.absolutePath }.toSet()
                    }) {
                        Icon(
                            if (allSelected) Icons.Filled.Deselect else Icons.Filled.SelectAll,
                            contentDescription = if (allSelected) "Deselect all" else "Select all",
                            tint = if (allSelected) accent else softText
                        )
                    }
                }
                if (selectionMode) {
                    IconButton(onClick = { selectedPaths = emptySet() }) {
                        Icon(Icons.Filled.Close, contentDescription = "Clear selection", tint = softText)
                    }
                } else {
                    Box {
                        IconButton(onClick = { sortMenuOpen = true }) {
                            Icon(Icons.Filled.Sort, contentDescription = "Sort", tint = softText)
                        }
                        DropdownMenu(expanded = sortMenuOpen, onDismissRequest = { sortMenuOpen = false }) {
                            FileSortMode.entries.forEach { m ->
                                DropdownMenuItem(
                                    text = { Text(if (m == sortMode) "✓ ${m.label}" else m.label) },
                                    onClick = { sortMode = m; sortMenuOpen = false }
                                )
                            }
                        }
                    }
                    IconButton(onClick = { showNewFolder = true }) {
                        Icon(Icons.Filled.CreateNewFolder, contentDescription = "New folder", tint = softText)
                    }
                    IconButton(onClick = { reloadTick++ }) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Refresh", tint = accent)
                    }
                }
            }
        }

        // Android 11+ All Files Access banner if missing
        if (!hasAllFiles.value && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Surface(color = Color(0xFF282036), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        "Grant All Files Access to read every folder weight & manage files.",
                        style = MaterialTheme.typography.bodySmall,
                        color = softText,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = {
                        runCatching {
                            val i = Intent(
                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:${ctx.packageName}")
                            )
                            ctx.startActivity(i)
                        }
                    }) { Text("Grant") }
                }
            }
        }

        // Quick folder chips
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(
                "Internal" to rootDir,
                "Download" to File(rootDir, "Download"),
                "Music" to File(rootDir, "Music"),
                "DCIM" to File(rootDir, "DCIM"),
                "Documents" to File(rootDir, "Documents")
            ).forEach { (label, dir) ->
                FilterChip(
                    selected = currentDir.absolutePath == dir.absolutePath,
                    onClick = {
                        if (dir.exists()) {
                            selectedPaths = emptySet()
                            currentDir = dir
                        }
                    },
                    label = { Text(label) }
                )
            }
        }

        // Search input
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("Search this folder...") },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        )

        // Multi-select or Clipboard action bar
        if (selectionMode || clipboard != null) {
            Surface(color = Color(0xFF232A38), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (selectionMode) {
                        val selFiles = entries.filter { it.absolutePath in selectedPaths }
                        IconButton(onClick = {
                            clipboard = FileClipboard(selFiles, isCut = false)
                            selectedPaths = emptySet()
                            statusMsg = "Copied ${selFiles.size} item(s). Open destination & tap Paste."
                        }) { Icon(Icons.Filled.ContentCopy, contentDescription = "Copy", tint = softText) }
                        IconButton(onClick = {
                            clipboard = FileClipboard(selFiles, isCut = true)
                            selectedPaths = emptySet()
                            statusMsg = "Cut ${selFiles.size} item(s). Open destination & tap Paste."
                        }) { Icon(Icons.Filled.ContentCut, contentDescription = "Move", tint = softText) }
                        IconButton(onClick = {
                            scope.launch {
                                busyLabel = "Compressing to ZIP..."
                                val zipFile = withContext(Dispatchers.IO) {
                                    compressToZip(selFiles, currentDir)
                                }
                                busyLabel = null
                                selectedPaths = emptySet()
                                reloadTick++
                                statusMsg = if (zipFile != null) "Created ${zipFile.name}" else "ZIP creation failed"
                            }
                        }) { Icon(Icons.Filled.Archive, contentDescription = "Zip", tint = accent) }
                        IconButton(onClick = { deleteTargets = selFiles }) {
                            Icon(Icons.Filled.Delete, contentDescription = "Delete", tint = Color(0xFFE07A7A))
                        }
                    } else if (clipboard != null) {
                        val cb = clipboard!!
                        Text(
                            "${if (cb.isCut) "Move" else "Copy"} ${cb.files.size} item(s) here",
                            style = MaterialTheme.typography.bodySmall,
                            color = softText,
                            modifier = Modifier.weight(1f).padding(start = 8.dp)
                        )
                        TextButton(onClick = {
                            scope.launch {
                                busyLabel = if (cb.isCut) "Moving..." else "Copying..."
                                val okCount = withContext(Dispatchers.IO) {
                                    pasteFiles(cb.files, currentDir, cb.isCut)
                                }
                                busyLabel = null
                                clipboard = null
                                reloadTick++
                                statusMsg = "Done ($okCount item(s))."
                            }
                        }) {
                            Icon(Icons.Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Paste")
                        }
                        IconButton(onClick = { clipboard = null }) {
                            Icon(Icons.Filled.Close, contentDescription = "Cancel", tint = mutedText)
                        }
                    }
                }
            }
        }

        busyLabel?.let { lbl ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(horizontal = 4.dp)
            ) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(lbl, style = MaterialTheme.typography.bodySmall, color = accent)
            }
        }
        statusMsg?.let { msg ->
            Surface(color = Color(0xFF1F2735), shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(msg, style = MaterialTheme.typography.bodySmall, color = softText, modifier = Modifier.weight(1f))
                    TextButton(onClick = { statusMsg = null }) { Text("OK") }
                }
            }
        }

        // File & Folder List
        if (entries.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Folder is empty", style = MaterialTheme.typography.bodyMedium, color = mutedText)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(entries, key = { it.absolutePath }) { file ->
                    val isSelected = file.absolutePath in selectedPaths
                    val weight = if (file.isDirectory) folderWeights[file.absolutePath] else null
                    val isZip = !file.isDirectory && file.extension.equals("zip", ignoreCase = true)
                    var menuOpen by remember { mutableStateOf(false) }

                    Surface(
                        color = if (isSelected) Color(0xFF28243A) else cardBg,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .combinedClickable(
                                onClick = {
                                    if (selectionMode) {
                                        selectedPaths = if (isSelected) selectedPaths - file.absolutePath else selectedPaths + file.absolutePath
                                    } else if (file.isDirectory) {
                                        searchQuery = ""
                                        currentDir = file
                                    } else {
                                        openFileSafe(ctx, file)
                                    }
                                },
                                onLongClick = {
                                    selectedPaths = if (isSelected) selectedPaths - file.absolutePath else selectedPaths + file.absolutePath
                                }
                            )
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (selectionMode) {
                                Icon(
                                    if (isSelected) Icons.Filled.CheckBox else Icons.Filled.CheckBoxOutlineBlank,
                                    contentDescription = null,
                                    tint = if (isSelected) accent else mutedText,
                                    modifier = Modifier.size(22.dp)
                                )
                            } else {
                                Icon(
                                    imageVector = fileIconFor(file),
                                    contentDescription = null,
                                    tint = if (file.isDirectory) Color(0xFFE3B36B) else if (isZip) accent else Color(0xFF7CA7F8),
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    file.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (file.isDirectory) FontWeight.Medium else FontWeight.Normal,
                                    color = softText,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    if (file.isDirectory) {
                                        if (weight != null) "${formatBytesShort(weight.bytes)} • ${weight.items} items"
                                        else "Calculating size..."
                                    } else {
                                        "${formatBytesShort(file.length())} • ${file.extension.uppercase(Locale.getDefault()).ifBlank { "FILE" }}"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = mutedText
                                )
                            }
                            Box {
                                IconButton(onClick = { menuOpen = true }) {
                                    Icon(Icons.Filled.MoreVert, contentDescription = "More", tint = mutedText)
                                }
                                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                    if (isZip) {
                                        DropdownMenuItem(
                                            text = { Text("Extract Here") },
                                            leadingIcon = { Icon(Icons.Filled.Unarchive, null) },
                                            onClick = {
                                                menuOpen = false
                                                scope.launch {
                                                    busyLabel = "Extracting ${file.name}..."
                                                    val outCount = withContext(Dispatchers.IO) {
                                                        extractZip(file, File(currentDir, file.nameWithoutExtension))
                                                    }
                                                    busyLabel = null
                                                    reloadTick++
                                                    statusMsg = "Extracted $outCount file(s) to ${file.nameWithoutExtension}/"
                                                }
                                            }
                                        )
                                    }
                                    DropdownMenuItem(
                                        text = { Text("Compress to ZIP") },
                                        leadingIcon = { Icon(Icons.Filled.Archive, null) },
                                        onClick = {
                                            menuOpen = false
                                            scope.launch {
                                                busyLabel = "Compressing..."
                                                val z = withContext(Dispatchers.IO) { compressToZip(listOf(file), currentDir) }
                                                busyLabel = null
                                                reloadTick++
                                                statusMsg = if (z != null) "Created ${z.name}" else "ZIP failed"
                                            }
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Rename") },
                                        leadingIcon = { Icon(Icons.Filled.DriveFileRenameOutline, null) },
                                        onClick = { menuOpen = false; renameTarget = file }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Copy") },
                                        leadingIcon = { Icon(Icons.Filled.ContentCopy, null) },
                                        onClick = {
                                            menuOpen = false
                                            clipboard = FileClipboard(listOf(file), isCut = false)
                                            statusMsg = "Copied '${file.name}'. Navigate & tap Paste."
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Move") },
                                        leadingIcon = { Icon(Icons.Filled.ContentCut, null) },
                                        onClick = {
                                            menuOpen = false
                                            clipboard = FileClipboard(listOf(file), isCut = true)
                                            statusMsg = "Cut '${file.name}'. Navigate & tap Paste."
                                        }
                                    )
                                    if (!file.isDirectory) {
                                        DropdownMenuItem(
                                            text = { Text("Share") },
                                            leadingIcon = { Icon(Icons.Filled.Share, null) },
                                            onClick = { menuOpen = false; shareFileSafe(ctx, file) }
                                        )
                                    }
                                    DropdownMenuItem(
                                        text = { Text("Properties") },
                                        leadingIcon = { Icon(Icons.Filled.Info, null) },
                                        onClick = { menuOpen = false; propsTarget = file }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Delete", color = Color(0xFFE07A7A)) },
                                        leadingIcon = { Icon(Icons.Filled.Delete, null, tint = Color(0xFFE07A7A)) },
                                        onClick = { menuOpen = false; deleteTargets = listOf(file) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // New folder dialog
    if (showNewFolder) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showNewFolder = false },
            title = { Text("New Folder") },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Folder name") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    val clean = name.trim()
                    if (clean.isNotEmpty()) {
                        val f = File(currentDir, clean)
                        statusMsg = if (f.mkdirs()) "Created '$clean'" else "Could not create folder"
                        reloadTick++
                    }
                    showNewFolder = false
                }) { Text("Create") }
            },
            dismissButton = { TextButton(onClick = { showNewFolder = false }) { Text("Cancel") } }
        )
    }

    // Rename dialog
    renameTarget?.let { target ->
        var newName by remember(target) { mutableStateOf(target.name) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Rename") },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    val clean = newName.trim()
                    if (clean.isNotEmpty() && clean != target.name) {
                        val ok = target.renameTo(File(target.parentFile, clean))
                        statusMsg = if (ok) "Renamed to '$clean'" else "Rename failed"
                        reloadTick++
                    }
                    renameTarget = null
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("Cancel") } }
        )
    }

    // Delete confirm dialog
    if (deleteTargets.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { deleteTargets = emptyList() },
            title = { Text("Delete ${deleteTargets.size} item(s)?") },
            text = { Text("This permanently deletes the selected files or folders from storage.") },
            confirmButton = {
                Button(onClick = {
                    val list = deleteTargets
                    deleteTargets = emptyList()
                    selectedPaths = emptySet()
                    scope.launch {
                        busyLabel = "Deleting..."
                        val removed = withContext(Dispatchers.IO) {
                            list.count { if (it.isDirectory) it.deleteRecursively() else it.delete() }
                        }
                        busyLabel = null
                        reloadTick++
                        statusMsg = "Deleted $removed item(s)."
                    }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleteTargets = emptyList() }) { Text("Cancel") } }
        )
    }

    // Properties dialog
    propsTarget?.let { target ->
        val weight = if (target.isDirectory) folderWeights[target.absolutePath] else null
        val modStr = remember(target) {
            SimpleDateFormat("MMM d, yyyy HH:mm", Locale.getDefault()).format(Date(target.lastModified()))
        }
        AlertDialog(
            onDismissRequest = { propsTarget = null },
            title = { Text(target.name) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Path: ${target.absolutePath}", style = MaterialTheme.typography.bodySmall)
                    Text(
                        if (target.isDirectory) "Size: ${weight?.let { formatBytesShort(it.bytes) } ?: "Calculating..."} (${weight?.items ?: 0} items)"
                        else "Size: ${formatBytesShort(target.length())} (${target.length()} bytes)",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text("Modified: $modStr", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { propsTarget = null }) { Text("Close") } }
        )
    }
}

private fun fileIconFor(f: File) = when {
    f.isDirectory -> Icons.Filled.Folder
    f.extension.lowercase(Locale.getDefault()) in setOf("zip", "rar", "7z", "tar", "gz") -> Icons.Filled.FolderZip
    f.extension.lowercase(Locale.getDefault()) in setOf("mp3", "m4a", "flac", "wav", "ogg", "aac", "opus") -> Icons.Filled.MusicNote
    f.extension.lowercase(Locale.getDefault()) in setOf("mp4", "mkv", "webm", "mov", "avi", "3gp") -> Icons.Filled.VideoFile
    f.extension.lowercase(Locale.getDefault()) in setOf("jpg", "jpeg", "png", "webp", "gif", "bmp") -> Icons.Filled.Image
    else -> Icons.Filled.Description
}

private fun computeFolderWeight(dir: File): FolderWeight {
    var total = 0L
    var count = 0
    val stack = ArrayDeque<File>()
    stack.add(dir)
    var visited = 0
    while (stack.isNotEmpty() && visited < 25_000) {
        val cur = stack.removeLast()
        visited++
        val kids = cur.listFiles() ?: continue
        for (k in kids) {
            count++
            if (k.isDirectory) {
                stack.add(k)
            } else {
                total += k.length()
            }
        }
    }
    return FolderWeight(bytes = total, items = count)
}

private fun pasteFiles(sources: List<File>, destDir: File, isCut: Boolean): Int {
    var ok = 0
    for (src in sources) {
        val target = uniqueFile(destDir, src.name)
        val success = runCatching {
            if (isCut && src.renameTo(target)) true
            else if (src.isDirectory) {
                src.copyRecursively(target, overwrite = false)
                if (isCut) src.deleteRecursively()
                true
            } else {
                src.copyTo(target, overwrite = false)
                if (isCut) src.delete()
                true
            }
        }.getOrDefault(false)
        if (success) ok++
    }
    return ok
}

private fun uniqueFile(dir: File, name: String): File {
    var f = File(dir, name)
    if (!f.exists()) return f
    val dot = name.lastIndexOf('.')
    val base = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    var n = 1
    while (f.exists() && n < 999) {
        f = File(dir, "$base ($n)$ext")
        n++
    }
    return f
}

private fun compressToZip(sources: List<File>, destDir: File): File? {
    if (sources.isEmpty()) return null
    val baseName = if (sources.size == 1) sources[0].nameWithoutExtension.ifBlank { "archive" } else "archive_${System.currentTimeMillis()}"
    val outZip = uniqueFile(destDir, "$baseName.zip")
    return try {
        ZipOutputStream(BufferedOutputStream(FileOutputStream(outZip))).use { zos ->
            val buf = ByteArray(64 * 1024)
            for (src in sources) {
                addFileToZip(zos, src, src.name, buf)
            }
        }
        outZip
    } catch (_: Throwable) {
        runCatching { outZip.delete() }
        null
    }
}

private fun addFileToZip(zos: ZipOutputStream, file: File, entryName: String, buf: ByteArray) {
    if (file.isDirectory) {
        val children = file.listFiles() ?: return
        if (children.isEmpty()) {
            zos.putNextEntry(ZipEntry("$entryName/"))
            zos.closeEntry()
        } else {
            for (c in children) addFileToZip(zos, c, "$entryName/${c.name}", buf)
        }
    } else {
        zos.putNextEntry(ZipEntry(entryName))
        BufferedInputStream(FileInputStream(file), buf.size).use { bis ->
            var n: Int
            while (bis.read(buf).also { n = it } > 0) {
                zos.write(buf, 0, n)
            }
        }
        zos.closeEntry()
    }
}

private fun extractZip(zipFile: File, destDir: File): Int {
    if (!destDir.exists()) destDir.mkdirs()
    val canonicalDest = destDir.canonicalPath
    var count = 0
    val buf = ByteArray(64 * 1024)
    ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
        var entry = zis.nextEntry
        while (entry != null) {
            val outFile = File(destDir, entry.name)
            // Zip-slip path traversal guard
            if (!outFile.canonicalPath.startsWith(canonicalDest)) {
                zis.closeEntry()
                entry = zis.nextEntry
                continue
            }
            if (entry.isDirectory) {
                outFile.mkdirs()
            } else {
                outFile.parentFile?.mkdirs()
                BufferedOutputStream(FileOutputStream(outFile)).use { bos ->
                    var n: Int
                    while (zis.read(buf).also { n = it } > 0) {
                        bos.write(buf, 0, n)
                    }
                }
                count++
            }
            zis.closeEntry()
            entry = zis.nextEntry
        }
    }
    return count
}

private fun safeUri(ctx: Context, file: File): Uri {
    return runCatching {
        FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
    }.getOrElse { Uri.fromFile(file) }
}

private fun openFileSafe(ctx: Context, file: File) {
    runCatching {
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase(Locale.getDefault())) ?: "*/*"
        val i = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(safeUri(ctx, file), mime)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(Intent.createChooser(i, "Open ${file.name}"))
    }
}

private fun shareFileSafe(ctx: Context, file: File) {
    runCatching {
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase(Locale.getDefault())) ?: "*/*"
        val i = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, safeUri(ctx, file))
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(Intent.createChooser(i, "Share ${file.name}"))
    }
}
