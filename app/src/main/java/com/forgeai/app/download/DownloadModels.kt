package com.forgeai.app.download

import java.util.Locale
import java.util.UUID

enum class DownloadStatus(val label: String) {
    QUEUED("Queued"),
    DOWNLOADING("Downloading"),
    PAUSED("Paused"),
    COMPLETED("Completed"),
    FAILED("Failed"),
    CANCELLED("Cancelled")
}

enum class DownloadCategory(val label: String) {
    APPLICATIONS("Apps"),
    VIDEOS("Videos"),
    MUSIC("Music"),
    IMAGES("Images"),
    DOCUMENTS("Docs"),
    ARCHIVES("Archives"),
    OTHER("Other");

    companion object {
        fun fromFilename(name: String): DownloadCategory {
            val ext = name.substringAfterLast('.', "").lowercase(Locale.getDefault())
            return when (ext) {
                "apk", "xapk", "apks", "aab" -> APPLICATIONS
                "mp4", "mkv", "webm", "avi", "mov", "3gp" -> VIDEOS
                "mp3", "m4a", "flac", "wav", "ogg", "aac", "opus" -> MUSIC
                "jpg", "jpeg", "png", "webp", "gif", "bmp", "svg" -> IMAGES
                "pdf", "doc", "docx", "txt", "md", "xls", "xlsx", "ppt", "pptx", "csv" -> DOCUMENTS
                "zip", "rar", "7z", "tar", "gz", "bz2", "xz" -> ARCHIVES
                else -> OTHER
            }
        }
    }
}

data class DownloadSettings(
    val autoStartShared: Boolean = true,
    val maxConcurrentFiles: Int = 2,
    val connectionsPerFile: Int = 4,
    val wifiOnly: Boolean = false,
    val watchDownloadsFolder: Boolean = true,
    val converterApiUrl: String = ""
)

data class DownloadSegment(
    val index: Int,
    val startByte: Long,
    val endByte: Long,
    val downloadedBytes: Long = 0L,
    val done: Boolean = false
)

data class DownloadItem(
    val id: String = UUID.randomUUID().toString(),
    val url: String,
    val filename: String,
    val localPath: String = "",
    val category: DownloadCategory = DownloadCategory.fromFilename(filename),
    val totalBytes: Long = -1L,
    val downloadedBytes: Long = 0L,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val speedBps: Long = 0L,
    val avgSpeedBps: Long = 0L,
    val peakSpeedBps: Long = 0L,
    val etaSeconds: Long = -1L,
    val connectionsUsed: Int = 1,
    val supportsRange: Boolean = false,
    val etag: String? = null,
    val lastModified: String? = null,
    val errorMessage: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val completedAt: Long = 0L,
    val segments: List<DownloadSegment> = emptyList(),
    val extractAudioAfter: Boolean = false
)

data class DownloadSnapshot(
    val items: List<DownloadItem> = emptyList(),
    val settings: DownloadSettings = DownloadSettings(),
    val totalDownloadedEverBytes: Long = 0L,
    val completedCount: Int = 0,
    val failedCount: Int = 0
)

fun sanitizeFilename(raw: String): String {
    val base = raw
        .substringBefore('?')
        .substringBefore('#')
        .substringAfterLast('/')
        .replace("\\", "_")
        .replace("..", "_")
        .replace(Regex("""[<>:"/\\|?*\x00-\x1F]"""), "_")
        .trim()
        .trim('.')
    if (base.isEmpty()) return "download_${System.currentTimeMillis()}"
    return base.take(140)
}

fun isValidDownloadUrl(raw: String): Boolean {
    val t = raw.trim()
    return t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true)
}

fun extractFirstUrl(text: String?): String? {
    if (text.isNullOrBlank()) return null
    val match = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE).find(text)
    return match?.value?.trimEnd('.', ',', ';', ')', ']')
}

fun formatBytesShort(bytes: Long): String {
    if (bytes < 0L) return "Unknown"
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.getDefault(), "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.getDefault(), "%.1f MB", mb)
    val gb = mb / 1024.0
    return String.format(Locale.getDefault(), "%.2f GB", gb)
}

fun formatSpeed(bps: Long): String {
    if (bps <= 0L) return "0 B/s"
    return "${formatBytesShort(bps)}/s"
}

fun formatEta(sec: Long): String {
    if (sec < 0L) return "--"
    if (sec < 60L) return "${sec}s"
    val m = sec / 60L
    val s = sec % 60L
    if (m < 60L) return "${m}m ${s}s"
    val h = m / 60L
    return "${h}h ${m % 60L}m"
}
