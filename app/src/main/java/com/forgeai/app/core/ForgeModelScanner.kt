package com.forgeai.app.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import java.io.File
import java.util.ArrayDeque

data class ScannedModel(
    val file: File,
    val name: String,
    val format: String,
    val sizeBytes: Long,
    val displayFolder: String
)

object ForgeModelScanner {

    private val DIRECT_EXTENSIONS = mapOf(
        "gguf" to "GGUF",
        "safetensors" to "Safetensors",
        "onnx" to "ONNX",
        "tflite" to "TFLite",
        "pt" to "PyTorch",
        "pth" to "PyTorch"
    )

    private val BIN_KEYWORDS = listOf(
        "ggml", "llama", "qwen", "model", "phi", "gemma",
        "mistral", "deepseek", "whisper", "llm", "gpt", "falcon"
    )

    fun hasAllFilesAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    fun openAllFilesAccessSettings(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:${ctx.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val ok = runCatching { ctx.startActivity(intent) }.isSuccess
            if (!ok) {
                runCatching {
                    ctx.startActivity(
                        Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                }
            }
        }
    }

    private fun discoverStorageRoots(ctx: Context): List<File> {
        val roots = LinkedHashMap<String, File>()
        runCatching {
            val primary = Environment.getExternalStorageDirectory()
            if (primary != null && primary.exists() && primary.isDirectory) {
                roots[primary.canonicalPath] = primary
            }
        }
        runCatching {
            ctx.getExternalFilesDirs(null)?.forEach { dir ->
                if (dir != null) {
                    val path = dir.absolutePath
                    val idx = path.indexOf("/Android/")
                    if (idx > 0) {
                        val root = File(path.substring(0, idx))
                        if (root.exists() && root.isDirectory) {
                            roots[root.canonicalPath] = root
                        }
                    }
                }
            }
        }
        runCatching {
            File("/storage").listFiles()?.forEach { f ->
                if (f.isDirectory && f.canRead() &&
                    f.name != "self" && f.name != "emulated"
                ) {
                    roots[f.canonicalPath] = f
                }
            }
        }
        return roots.values.toList()
    }

    fun scanDevice(
        ctx: Context,
        onProgress: (foldersScanned: Int, modelsFound: Int) -> Unit = { _, _ -> }
    ): List<ScannedModel> {
        val roots = discoverStorageRoots(ctx)
        val visitedDirs = HashSet<String>()
        val results = LinkedHashMap<String, ScannedModel>()
        val queue = ArrayDeque<File>()

        val internalModelsPath = runCatching {
            File(ctx.filesDir, "models").canonicalPath
        }.getOrNull()

        roots.forEach { queue.add(it) }

        var foldersScanned = 0
        var lastNotifyMs = 0L

        while (queue.isNotEmpty()) {
            val dir = queue.removeFirst()
            val canon = runCatching { dir.canonicalPath }.getOrNull() ?: continue
            if (!visitedDirs.add(canon)) continue
            if (canon == internalModelsPath) continue
            if (canon.startsWith("/proc") || canon.startsWith("/sys") || canon.startsWith("/dev")) continue

            foldersScanned++
            val children = runCatching { dir.listFiles() }.getOrNull()
            if (children != null) {
                for (child in children) {
                    if (child.isDirectory) {
                        queue.addLast(child)
                    } else if (child.isFile) {
                        val match = classifyModelFile(child, roots)
                        if (match != null) {
                            val key = runCatching { child.canonicalPath }.getOrDefault(child.absolutePath)
                            results[key] = match
                        }
                    }
                }
            }

            val now = System.currentTimeMillis()
            if (now - lastNotifyMs >= 120L) {
                lastNotifyMs = now
                onProgress(foldersScanned, results.size)
            }
        }

        onProgress(foldersScanned, results.size)
        return results.values.sortedWith(
            compareBy<ScannedModel> { if (it.format == "GGUF") 0 else 1 }
                .thenByDescending { it.sizeBytes }
        )
    }

    private fun hasGgufMagic(file: File): Boolean {
        return runCatching {
            file.inputStream().use { input ->
                val header = ByteArray(4)
                val read = input.read(header)
                read == 4 &&
                    header[0] == 'G'.code.toByte() &&
                    header[1] == 'G'.code.toByte() &&
                    header[2] == 'U'.code.toByte() &&
                    header[3] == 'F'.code.toByte()
            }
        }.getOrDefault(false)
    }

    private fun classifyModelFile(file: File, roots: List<File>): ScannedModel? {
        val name = file.name
        val dot = name.lastIndexOf('.')
        val ext = if (dot > 0 && dot < name.length - 1) name.substring(dot + 1).lowercase() else ""
        val size = file.length()
        if (size <= 0L) return null

        val format: String = when {
            ext == "gguf" -> "GGUF"
            DIRECT_EXTENSIONS.containsKey(ext) && size >= 512_000L -> DIRECT_EXTENSIONS[ext]
            ext == "bin" && size >= 50_000_000L -> {
                val lower = name.lowercase()
                if (BIN_KEYWORDS.any { lower.contains(it) }) "GGML/BIN" else null
            }
            size >= 50_000_000L && hasGgufMagic(file) -> "GGUF"
            else -> null
        } ?: return null

        val parentPath = file.parentFile?.absolutePath ?: ""
        var displayFolder = parentPath
        for (r in roots) {
            val rp = r.absolutePath
            if (parentPath.startsWith(rp)) {
                val rel = parentPath.removePrefix(rp).trimStart('/')
                displayFolder = if (rel.isEmpty()) "Internal Storage" else rel
                break
            }
        }

        return ScannedModel(
            file = file,
            name = name,
            format = format,
            sizeBytes = size,
            displayFolder = displayFolder
        )
    }
}
