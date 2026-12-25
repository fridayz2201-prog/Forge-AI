package com.forgeai.app.files

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.forgeai.app.download.formatBytesShort
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Zero-dependency, fast, safety-gated File Operations Engine for FORGE AI.
 * Powers all 20 Chat / Voice / Agent file commands with active selection chaining
 * and mandatory confirmation before any delete operation.
 */
object ForgeFileOps {

    private const val MAX_WALK_ENTRIES = 40_000
    private const val MAX_LIST_SHOWN = 15

    @Volatile
    private var selectedFiles: List<File> = emptyList()

    @Volatile
    private var pendingDeleteFiles: List<File> = emptyList()

    fun rootDir(): File = Environment.getExternalStorageDirectory()

    fun hasStorageAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            rootDir().canRead()
        }
    }

    private fun permissionHint(): String {
        return if (!hasStorageAccess()) {
            "\nNote: Grant All Files Access in Features -> Files to see every folder."
        } else ""
    }

    fun executeOp(ctx: Context, op: String, q: String = "", to: String = ""): String {
        val cleanOp = op.trim().lowercase(Locale.getDefault())
        val query = q.trim()
        val dest = to.trim()
        return try {
            when (cleanOp) {
                "search" -> searchContains(query)
                "starts" -> searchStartsWith(query)
                "ends" -> searchEndsWith(query)
                "largest" -> findLargestFiles()
                "largest_dirs" -> findLargestFolders()
                "empty_dirs" -> findEmptyFolders()
                "dupes" -> findDuplicateFiles()
                "old" -> findOldFiles(query.toIntOrNull() ?: 30)
                "size" -> folderSize(query)
                "list" -> listFolder(query)
                "info" -> fileInfo(query)
                "open" -> openFile(ctx, query)
                "select" -> selectByPattern(query)
                "clear_select" -> clearSelection()
                "move" -> if (query == "selected" || query.isEmpty()) moveSelected(dest) else moveSingle(query, dest)
                "copy" -> if (query == "selected" || query.isEmpty()) copySelected(dest) else copySingle(query, dest)
                "rename" -> renameSingle(query, dest)
                "mkdir" -> createFolder(query, dest)
                "zip" -> if (query == "selected" || query.isEmpty()) zipSelected() else zipSingle(query)
                "unzip" -> unzipSingle(query)
                "stage_delete" -> stageDelete(query)
                "confirm_delete" -> confirmPendingDelete()
                "cancel_delete" -> cancelPendingDelete()
                "delete" -> deleteNow(query)
                else -> "Unknown file operation '$cleanOp'."
            }
        } catch (t: Throwable) {
            "File error: ${t.message ?: t.javaClass.simpleName}"
        }
    }

    // ---- 1. Search contains ----
    fun searchContains(query: String): String {
        val q = query.trim()
        if (q.isEmpty()) return "Provide a filename to search for."
        val matches = walkFiles(includeDirs = true) { it.name.contains(q, ignoreCase = true) }
        if (matches.isEmpty()) return "No files matched '$q'.${permissionHint()}"
        return formatFileList("Found ${matches.size} match(es) for '$q':", matches)
    }

    // ---- 2. Search starts with ----
    fun searchStartsWith(prefix: String): String {
        val p = prefix.trim()
        if (p.isEmpty()) return "Provide a prefix (for example: .td)."
        val matches = walkFiles(includeDirs = true) { it.name.startsWith(p, ignoreCase = true) }
        if (matches.isEmpty()) return "No files start with '$p'.${permissionHint()}"
        selectedFiles = matches.filter { it.isFile || it.isDirectory }
        return formatFileList("Found ${matches.size} item(s) starting with '$p' (auto-selected):", matches)
    }

    // ---- 3. Search ends with ----
    fun searchEndsWith(suffix: String): String {
        val s = suffix.trim()
        if (s.isEmpty()) return "Provide an extension or ending (for example: .apk)."
        val matches = walkFiles(includeDirs = false) { it.name.endsWith(s, ignoreCase = true) }
        if (matches.isEmpty()) return "No files end with '$s'.${permissionHint()}"
        selectedFiles = matches
        return formatFileList("Found ${matches.size} file(s) ending with '$s' (auto-selected):", matches)
    }

    // ---- 4. Largest files ----
    fun findLargestFiles(limit: Int = MAX_LIST_SHOWN): String {
        val files = walkFiles(includeDirs = false) { it.isFile && it.length() > 0L }
            .sortedByDescending { it.length() }
            .take(limit)
        if (files.isEmpty()) return "No files found.${permissionHint()}"
        return formatFileList("Top ${files.size} largest files:", files)
    }

    // ---- 5. Largest folders ----
    fun findLargestFolders(limit: Int = 12): String {
        val root = rootDir()
        val topDirs = root.listFiles()?.filter { it.isDirectory }.orEmpty()
        if (topDirs.isEmpty()) return "No folders readable.${permissionHint()}"
        val ranked = topDirs.map { d -> Triple(d, calcFolderWeight(d), 0) }
            .sortedByDescending { it.second.first }
            .take(limit)
        return buildString {
            append("Largest folders in internal storage:\n")
            ranked.forEachIndexed { idx, (d, w, _) ->
                append("${idx + 1}. ${d.name}/ — ${formatBytesShort(w.first)} (${w.second} items)\n")
            }
        }.trimEnd()
    }

    // ---- 6. Empty folders ----
    fun findEmptyFolders(limit: Int = 20): String {
        val empties = walkFiles(includeDirs = true) { f ->
            f.isDirectory && (f.listFiles()?.isEmpty() == true)
        }.take(limit)
        if (empties.isEmpty()) return "No empty folders found.${permissionHint()}"
        selectedFiles = empties
        return formatFileList("Found ${empties.size} empty folder(s) (auto-selected):", empties)
    }

    private fun folderTotalBytes(dir: File): Long {
        var total = 0L
        val stack = java.util.ArrayDeque<File>()
        stack.add(dir)
        while (stack.isNotEmpty()) {
            val cur = stack.removeFirst()
            val children = runCatching { cur.listFiles() }.getOrNull() ?: continue
            for (c in children) {
                if (c.isFile) {
                    total += c.length()
                    if (total > 0L) return total
                } else if (c.isDirectory) {
                    stack.addLast(c)
                }
            }
        }
        return total
    }

    fun stageDeleteZeroByteFolders(limit: Int = 50): String {
        val zeros = walkFiles(includeDirs = true) { f ->
            f.isDirectory &&
                !f.absolutePath.contains("/Android/data") &&
                !f.absolutePath.contains("/Android/obb") &&
                folderTotalBytes(f) == 0L
        }.sortedByDescending { it.absolutePath.length }
            .take(limit)

        if (zeros.isEmpty()) {
            return "No 0-byte / empty folders found.${permissionHint()}"
        }
        pendingDeleteFiles = zeros
        selectedFiles = zeros
        val preview = zeros.take(10).joinToString("\n") { "• ${relPath(it)}" }
        val extra = if (zeros.size > 10) "\n...and ${zeros.size - 10} more." else ""
        return "Found ${zeros.size} folder(s) with 0 byte weight:\n$preview$extra\n\nReply 'confirm delete' to remove them or 'cancel delete' to keep them."
    }

    // ---- 7. Duplicate files (size + partial SHA-256) ----
    fun findDuplicateFiles(limit: Int = 10): String {
        val bySize = walkFiles(includeDirs = false) { it.isFile && it.length() >= 1024L }
            .groupBy { it.length() }
            .filter { it.value.size >= 2 }
        val dupGroups = mutableListOf<List<File>>()
        for ((_, group) in bySize) {
            val hashed = group.groupBy { quickHash64k(it) }.filter { it.value.size >= 2 }
            for ((_, dupes) in hashed) {
                dupGroups.add(dupes)
                if (dupGroups.size >= limit) break
            }
            if (dupGroups.size >= limit) break
        }
        if (dupGroups.isEmpty()) return "No duplicate files found.${permissionHint()}"
        return buildString {
            append("Found ${dupGroups.size} duplicate group(s):\n")
            dupGroups.forEachIndexed { idx, grp ->
                val sz = formatBytesShort(grp.first().length())
                append("${idx + 1}. $sz x${grp.size}: ${grp.joinToString(" | ") { relPath(it) }}\n")
            }
        }.trimEnd()
    }

    // ---- 8. Old files ----
    fun findOldFiles(days: Int = 30, limit: Int = 15): String {
        val safeDays = days.coerceIn(1, 3650)
        val cutoff = System.currentTimeMillis() - safeDays * 86_400_000L
        val old = walkFiles(includeDirs = false) { it.isFile && it.lastModified() in 1L..cutoff }
            .sortedByDescending { it.length() }
            .take(limit)
        if (old.isEmpty()) return "No files older than $safeDays days found.${permissionHint()}"
        selectedFiles = old
        return formatFileList("Found ${old.size} file(s) older than $safeDays days (auto-selected):", old)
    }

    // ---- 9. Folder size ----
    fun folderSize(nameOrPath: String): String {
        val target = resolveFolder(nameOrPath) ?: return "Folder '$nameOrPath' not found.${permissionHint()}"
        val (bytes, count) = calcFolderWeight(target)
        return "${target.name}/ (${relPath(target)})\nSize: ${formatBytesShort(bytes)} • $count items"
    }

    // ---- 10. List folder ----
    fun listFolder(nameOrPath: String): String {
        val target = if (nameOrPath.isBlank()) rootDir() else resolveFolder(nameOrPath)
            ?: return "Folder '$nameOrPath' not found.${permissionHint()}"
        val kids = target.listFiles()?.toList().orEmpty()
            .sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase(Locale.getDefault()) })
        if (kids.isEmpty()) return "Folder '${target.name}/' is empty."
        return formatFileList("Contents of ${relPath(target)} (${kids.size} items):", kids)
    }

    // ---- 11. File info ----
    fun fileInfo(nameOrPath: String): String {
        val f = resolveAny(nameOrPath) ?: return "File or folder '$nameOrPath' not found.${permissionHint()}"
        val mod = SimpleDateFormat("MMM d, yyyy HH:mm", Locale.getDefault()).format(Date(f.lastModified()))
        return if (f.isDirectory) {
            val (bytes, count) = calcFolderWeight(f)
            "Folder: ${f.name}\nPath: ${f.absolutePath}\nSize: ${formatBytesShort(bytes)} ($count items)\nModified: $mod"
        } else {
            "File: ${f.name}\nPath: ${f.absolutePath}\nSize: ${formatBytesShort(f.length())} (${f.length()} bytes)\nModified: $mod"
        }
    }

    // ---- 12. Open file ----
    fun openFile(ctx: Context, nameOrPath: String): String {
        val f = resolveAny(nameOrPath) ?: return "File '$nameOrPath' not found.${permissionHint()}"
        if (f.isDirectory) return "That's a folder: ${relPath(f)}. Use 'list files in ${f.name}' to browse it."
        val uri = runCatching {
            FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)
        }.getOrElse { Uri.fromFile(f) }
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase(Locale.getDefault())) ?: "*/*"
        val i = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runCatching {
            ctx.startActivity(Intent.createChooser(i, "Open ${f.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "Opening '${f.name}'."
        }.getOrElse { "Could not open '${f.name}': ${it.message}" }
    }

    // ---- 13. Selection ----
    fun selectByPattern(pattern: String): String {
        val p = pattern.trim()
        if (p.isEmpty()) return "Selected: ${selectedFiles.size} item(s)."
        val lower = p.lowercase(Locale.getDefault())
        val matches = when {
            lower.startsWith("starts:") -> {
                val pref = p.substringAfter(":").trim()
                walkFiles(includeDirs = true) { it.name.startsWith(pref, ignoreCase = true) }
            }
            lower.startsWith("ends:") -> {
                val suf = p.substringAfter(":").trim()
                walkFiles(includeDirs = false) { it.name.endsWith(suf, ignoreCase = true) }
            }
            p.startsWith(".") -> walkFiles(includeDirs = true) {
                it.name.startsWith(p, ignoreCase = true) || it.name.endsWith(p, ignoreCase = true)
            }
            else -> walkFiles(includeDirs = true) { it.name.contains(p, ignoreCase = true) }
        }
        selectedFiles = matches
        if (matches.isEmpty()) return "No files matched '$p'. Selection cleared."
        return formatFileList("Selected ${matches.size} item(s):", matches)
    }

    fun clearSelection(): String {
        selectedFiles = emptyList()
        return "Selection cleared."
    }

    // ---- 14. Move ----
    fun moveSingle(nameOrPath: String, destName: String): String {
        val src = resolveAny(nameOrPath) ?: return "Source '$nameOrPath' not found."
        val dest = resolveFolder(destName) ?: return "Destination folder '$destName' not found."
        val ok = transfer(src, dest, isCut = true)
        return if (ok) "Moved '${src.name}' to ${relPath(dest)}." else "Could not move '${src.name}'."
    }

    fun moveSelected(destName: String): String {
        if (selectedFiles.isEmpty()) return "No files selected. Run 'select files ...' or 'search ...' first."
        val dest = resolveFolder(destName) ?: return "Destination folder '$destName' not found."
        val count = selectedFiles.count { transfer(it, dest, isCut = true) }
        selectedFiles = emptyList()
        return "Moved $count item(s) to ${relPath(dest)}."
    }

    // ---- 15. Copy ----
    fun copySingle(nameOrPath: String, destName: String): String {
        val src = resolveAny(nameOrPath) ?: return "Source '$nameOrPath' not found."
        val dest = resolveFolder(destName) ?: return "Destination folder '$destName' not found."
        val ok = transfer(src, dest, isCut = false)
        return if (ok) "Copied '${src.name}' to ${relPath(dest)}." else "Could not copy '${src.name}'."
    }

    fun copySelected(destName: String): String {
        if (selectedFiles.isEmpty()) return "No files selected."
        val dest = resolveFolder(destName) ?: return "Destination folder '$destName' not found."
        val count = selectedFiles.count { transfer(it, dest, isCut = false) }
        return "Copied $count item(s) to ${relPath(dest)}."
    }

    // ---- 16. Rename ----
    fun renameSingle(oldName: String, newName: String): String {
        val src = resolveAny(oldName) ?: return "File or folder '$oldName' not found."
        val clean = newName.trim().replace("/", "_").replace("\\", "_")
        if (clean.isEmpty()) return "New name is empty."
        val dst = File(src.parentFile, clean)
        return if (src.renameTo(dst)) "Renamed '${src.name}' -> '$clean'." else "Rename failed."
    }

    // ---- 17. Create folder ----
    fun createFolder(name: String, parentName: String): String {
        val clean = name.trim().replace("/", "_").replace("\\", "_")
        if (clean.isEmpty()) return "Folder name is empty."
        val parent = if (parentName.isBlank()) rootDir() else resolveFolder(parentName)
            ?: return "Parent folder '$parentName' not found."
        val f = File(parent, clean)
        return if (f.exists() || f.mkdirs()) "Folder ready: ${relPath(f)}." else "Could not create folder."
    }

    // ---- 18. Zip ----
    fun zipSingle(nameOrPath: String): String {
        val src = resolveAny(nameOrPath) ?: return "File or folder '$nameOrPath' not found."
        val parent = src.parentFile ?: rootDir()
        val out = createZip(listOf(src), parent) ?: return "ZIP creation failed."
        return "Created archive: ${relPath(out)} (${formatBytesShort(out.length())})."
    }

    fun zipSelected(): String {
        if (selectedFiles.isEmpty()) return "No files selected to zip."
        val parent = selectedFiles.first().parentFile ?: rootDir()
        val out = createZip(selectedFiles, parent) ?: return "ZIP creation failed."
        return "Zipped ${selectedFiles.size} item(s) into ${relPath(out)} (${formatBytesShort(out.length())})."
    }

    // ---- 19. Unzip ----
    fun unzipSingle(nameOrPath: String): String {
        val src = resolveAny(nameOrPath) ?: return "Archive '$nameOrPath' not found."
        if (!src.isFile || !src.extension.equals("zip", ignoreCase = true)) {
            return "'${src.name}' is not a .zip archive."
        }
        val destDir = File(src.parentFile ?: rootDir(), src.nameWithoutExtension)
        val count = extractZipSafe(src, destDir)
        return "Extracted $count file(s) to ${relPath(destDir)}."
    }

    // ---- 20. Safe Delete (Stage -> Confirm / Cancel) ----
    fun stageDelete(targetSpec: String): String {
        val t = targetSpec.trim()
        val targets = when {
            t.equals("selected", ignoreCase = true) -> selectedFiles
            t.lowercase(Locale.getDefault()).startsWith("starts:") -> {
                val p = t.substringAfter(":").trim()
                walkFiles(includeDirs = true) { it.name.startsWith(p, ignoreCase = true) }
            }
            t.lowercase(Locale.getDefault()).startsWith("ends:") -> {
                val s = t.substringAfter(":").trim()
                walkFiles(includeDirs = false) { it.name.endsWith(s, ignoreCase = true) }
            }
            else -> listOfNotNull(resolveAny(t))
        }
        if (targets.isEmpty()) return "Nothing found to delete for '$t'.${permissionHint()}"
        val totalBytes = targets.sumOf { if (it.isDirectory) calcFolderWeight(it).first else it.length() }
        pendingDeleteFiles = targets
        return "SAFETY CHECK: Ready to permanently delete ${targets.size} item(s) (${formatBytesShort(totalBytes)}):\n" +
            targets.take(5).joinToString("\n") { "- ${relPath(it)}" } +
            (if (targets.size > 5) "\n...and ${targets.size - 5} more." else "") +
            "\n\nReply 'confirm delete' to proceed or 'cancel delete' to abort."
    }

    fun confirmPendingDelete(): String {
        val targets = pendingDeleteFiles
        if (targets.isEmpty()) return "No pending delete to confirm."
        pendingDeleteFiles = emptyList()
        var removed = 0
        var freed = 0L
        for (f in targets) {
            val sz = if (f.isDirectory) calcFolderWeight(f).first else f.length()
            val ok = runCatching { if (f.isDirectory) f.deleteRecursively() else f.delete() }.getOrDefault(false)
            if (ok) { removed++; freed += sz }
        }
        selectedFiles = emptyList()
        return "Deleted $removed item(s) (freed ${formatBytesShort(freed)})."
    }

    fun cancelPendingDelete(): String {
        pendingDeleteFiles = emptyList()
        return "Delete cancelled. Nothing was removed."
    }

    private fun deleteNow(targetSpec: String): String {
        val t = targetSpec.trim()
        val targets = if (t.equals("selected", ignoreCase = true)) selectedFiles else listOfNotNull(resolveAny(t))
        if (targets.isEmpty()) return "Nothing found to delete for '$t'."
        var removed = 0
        var freed = 0L
        for (f in targets) {
            val sz = if (f.isDirectory) calcFolderWeight(f).first else f.length()
            val ok = runCatching { if (f.isDirectory) f.deleteRecursively() else f.delete() }.getOrDefault(false)
            if (ok) { removed++; freed += sz }
        }
        if (t.equals("selected", ignoreCase = true)) selectedFiles = emptyList()
        return "Deleted $removed item(s) (freed ${formatBytesShort(freed)})."
    }

    // ---- Internal Helpers ----
    private fun walkFiles(includeDirs: Boolean, predicate: (File) -> Boolean): List<File> {
        val out = mutableListOf<File>()
        val stack = ArrayDeque<File>()
        stack.add(rootDir())
        var visited = 0
        while (stack.isNotEmpty() && visited < MAX_WALK_ENTRIES) {
            val cur = stack.removeLast()
            visited++
            val kids = cur.listFiles() ?: continue
            for (k in kids) {
                if (k.isDirectory) {
                    if (includeDirs && predicate(k)) out.add(k)
                    stack.add(k)
                } else {
                    if (predicate(k)) out.add(k)
                }
            }
        }
        return out
    }

    private fun resolveFolder(raw: String): File? {
        val q = raw.trim().trimEnd('/')
        if (q.isEmpty()) return rootDir()
        val root = rootDir()
        val lower = q.lowercase(Locale.getDefault())
        val shortcut = when (lower) {
            "internal", "root", "storage" -> root
            "download", "downloads" -> File(root, "Download")
            "music", "audio" -> File(root, "Music")
            "dcim", "camera" -> File(root, "DCIM")
            "pictures", "photos" -> File(root, "Pictures")
            "documents", "docs" -> File(root, "Documents")
            "movies", "video", "videos" -> File(root, "Movies")
            "forge" -> File(root, "Download/FORGE")
            else -> null
        }
        if (shortcut != null && shortcut.exists()) return shortcut
        val direct = File(q)
        if (direct.exists() && direct.isDirectory) return direct
        val fromRoot = File(root, q)
        if (fromRoot.exists() && fromRoot.isDirectory) return fromRoot
        return walkFiles(includeDirs = true) { it.isDirectory && it.name.equals(q, ignoreCase = true) }.firstOrNull()
    }

    private fun resolveAny(raw: String): File? {
        val q = raw.trim()
        if (q.isEmpty()) return null
        val direct = File(q)
        if (direct.exists()) return direct
        val fromRoot = File(rootDir(), q)
        if (fromRoot.exists()) return fromRoot
        return walkFiles(includeDirs = true) { it.name.equals(q, ignoreCase = true) }.firstOrNull()
            ?: walkFiles(includeDirs = true) { it.name.contains(q, ignoreCase = true) }.firstOrNull()
    }

    private fun calcFolderWeight(dir: File): Pair<Long, Int> {
        var total = 0L
        var count = 0
        val stack = ArrayDeque<File>()
        stack.add(dir)
        var visited = 0
        while (stack.isNotEmpty() && visited < 20_000) {
            val cur = stack.removeLast()
            visited++
            val kids = cur.listFiles() ?: continue
            for (k in kids) {
                count++
                if (k.isDirectory) stack.add(k) else total += k.length()
            }
        }
        return Pair(total, count)
    }

    private fun quickHash64k(file: File): String {
        return runCatching {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            FileInputStream(file).use { fis ->
                val n = fis.read(buf)
                if (n > 0) md.update(buf, 0, n)
            }
            md.update(file.length().toString().toByteArray())
            md.digest().joinToString("") { "%02x".format(it) }
        }.getOrDefault(file.length().toString())
    }

    private fun transfer(src: File, destDir: File, isCut: Boolean): Boolean {
        val target = uniqueFile(destDir, src.name)
        return runCatching {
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

    private fun createZip(sources: List<File>, destDir: File): File? {
        val base = if (sources.size == 1) sources[0].nameWithoutExtension.ifBlank { "archive" } else "forge_${System.currentTimeMillis()}"
        val out = uniqueFile(destDir, "$base.zip")
        return try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(out))).use { zos ->
                val buf = ByteArray(64 * 1024)
                for (s in sources) addToZip(zos, s, s.name, buf)
            }
            out
        } catch (_: Throwable) {
            runCatching { out.delete() }
            null
        }
    }

    private fun addToZip(zos: ZipOutputStream, file: File, entryName: String, buf: ByteArray) {
        if (file.isDirectory) {
            val kids = file.listFiles() ?: return
            if (kids.isEmpty()) {
                zos.putNextEntry(ZipEntry("$entryName/"))
                zos.closeEntry()
            } else {
                for (k in kids) addToZip(zos, k, "$entryName/${k.name}", buf)
            }
        } else {
            zos.putNextEntry(ZipEntry(entryName))
            BufferedInputStream(FileInputStream(file), buf.size).use { bis ->
                var n: Int
                while (bis.read(buf).also { n = it } > 0) zos.write(buf, 0, n)
            }
            zos.closeEntry()
        }
    }

    private fun extractZipSafe(zipFile: File, destDir: File): Int {
        if (!destDir.exists()) destDir.mkdirs()
        val canonical = destDir.canonicalPath
        var count = 0
        val buf = ByteArray(64 * 1024)
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                val out = File(destDir, e.name)
                if (!out.canonicalPath.startsWith(canonical)) {
                    zis.closeEntry(); e = zis.nextEntry; continue
                }
                if (e.isDirectory) out.mkdirs() else {
                    out.parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(out)).use { bos ->
                        var n: Int
                        while (zis.read(buf).also { n = it } > 0) bos.write(buf, 0, n)
                    }
                    count++
                }
                zis.closeEntry()
                e = zis.nextEntry
            }
        }
        return count
    }

    private fun relPath(f: File): String {
        val rootPath = rootDir().absolutePath
        return f.absolutePath.removePrefix(rootPath).trimStart('/').ifBlank { "/" }
    }

    private fun formatFileList(header: String, files: List<File>): String {
        return buildString {
            append(header).append('\n')
            files.take(MAX_LIST_SHOWN).forEachIndexed { idx, f ->
                val sz = if (f.isDirectory) "folder" else formatBytesShort(f.length())
                append("${idx + 1}. ${relPath(f)} ($sz)\n")
            }
            if (files.size > MAX_LIST_SHOWN) {
                append("...and ${files.size - MAX_LIST_SHOWN} more.")
            }
        }.trimEnd()
    }
}
