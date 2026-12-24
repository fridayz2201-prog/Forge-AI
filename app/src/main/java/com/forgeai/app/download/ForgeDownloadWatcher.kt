package com.forgeai.app.download

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.FileObserver
import com.forgeai.app.music.ForgeMusicLibrary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/**
 * Event-driven zero-polling watcher on the public Download/ folder.
 * Uses Android's kernel inotify FileObserver (0% CPU/battery when idle).
 * When a browser-downloaded MP3/audio file finishes saving, it indexes it into
 * MediaStore and refreshes FORGE Music automatically.
 */
object ForgeDownloadWatcher {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val AUDIO_EXTS = setOf("mp3", "m4a", "flac", "wav", "ogg", "aac", "opus")

    @Volatile
    private var observer: FileObserver? = null

    @Volatile
    private var running = false

    fun syncWithSettings(ctx: Context) {
        val enabled = ForgeDownloadStore.getSettings(ctx).watchDownloadsFolder
        if (enabled) start(ctx) else stop()
    }

    @Synchronized
    fun start(ctx: Context) {
        if (running) return
        val appCtx = ctx.applicationContext
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dir.exists() || !dir.canRead()) return

        val mask = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO
        val obs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            object : FileObserver(dir, mask) {
                override fun onEvent(event: Int, path: String?) {
                    handleFileEvent(appCtx, dir, path)
                }
            }
        } else {
            @Suppress("DEPRECATION")
            object : FileObserver(dir.absolutePath, mask) {
                override fun onEvent(event: Int, path: String?) {
                    handleFileEvent(appCtx, dir, path)
                }
            }
        }
        runCatching {
            obs.startWatching()
            observer = obs
            running = true
        }
    }

    @Synchronized
    fun stop() {
        runCatching { observer?.stopWatching() }
        observer = null
        running = false
    }

    private fun handleFileEvent(ctx: Context, dir: File, path: String?) {
        if (path.isNullOrBlank()) return
        val lower = path.lowercase(Locale.getDefault())
        if (lower.endsWith(".crdownload") || lower.endsWith(".part") || lower.endsWith(".tmp")) return
        val ext = lower.substringAfterLast('.', "")
        if (ext !in AUDIO_EXTS) return

        val file = File(dir, path)
        if (!file.exists() || file.length() < 8_192L) return

        MediaScannerConnection.scanFile(ctx, arrayOf(file.absolutePath), null) { _, _ ->
            if (ForgeMusicLibrary.hasAudioPermission(ctx)) {
                scope.launch { ForgeMusicLibrary.scan(ctx) }
            }
        }
    }
}
