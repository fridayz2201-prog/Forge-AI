package com.forgeai.app.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.StatFs
import com.forgeai.app.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight, high-performance Android Download Engine.
 * - Uses built-in HttpURLConnection (full TLS validation, 0 KB extra dependencies).
 * - Multi-connection HTTP Range parallel downloading (default 4, configurable 1-8).
 * - Automatic fallback to single-connection when servers reject Range or parallel sockets.
 * - Safe ETag / Last-Modified resume validation (never corrupts partial files).
 * - Runs only while downloads are active; stops itself cleanly when idle (0% idle drain).
 */
class ForgeDownloadService : Service() {

    companion object {
        const val CHANNEL_ID = "forge_download_channel"
        const val NOTIFICATION_ID = 4301

        const val ACTION_START_QUEUE = "com.forgeai.app.dl.START_QUEUE"
        const val ACTION_PAUSE_ALL = "com.forgeai.app.dl.PAUSE_ALL"
        const val ACTION_RESUME_ALL = "com.forgeai.app.dl.RESUME_ALL"
        const val ACTION_STOP_IDLE = "com.forgeai.app.dl.STOP_IDLE"

        private const val MIN_PARALLEL_BYTES = 512L * 1024L // 512 KB
        private const val BUFFER_BYTES = 64 * 1024          // 64 KB
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 25_000
        private const val MAX_RETRIES = 3

        val openDownloadsTick = MutableStateFlow(0L)

        @Volatile
        var instance: ForgeDownloadService? = null
            private set

        fun enqueueUrl(ctx: Context, rawUrl: String, customName: String? = null, autoStart: Boolean = true, extractAudioAfter: Boolean = false): DownloadItem? {
            val url = rawUrl.trim()
            if (!isValidDownloadUrl(url)) return null
            val appCtx = ctx.applicationContext
            ForgeDownloadStore.ensureLoaded(appCtx)

            // Duplicate URL guard
            val existing = ForgeDownloadStore.getItems(appCtx).firstOrNull {
                it.url == url && it.status in listOf(
                    DownloadStatus.QUEUED,
                    DownloadStatus.DOWNLOADING,
                    DownloadStatus.PAUSED
                )
            }
            if (existing != null) {
                if (autoStart && existing.status == DownloadStatus.PAUSED) {
                    resumeItem(appCtx, existing.id)
                }
                return existing
            }

            val guessedName = sanitizeFilename(customName?.takeIf { it.isNotBlank() } ?: url.substringAfterLast('/'))
            val item = DownloadItem(
                url = url,
                filename = guessedName,
                category = DownloadCategory.fromFilename(guessedName),
                status = if (autoStart) DownloadStatus.QUEUED else DownloadStatus.PAUSED,
                extractAudioAfter = extractAudioAfter
            )
            ForgeDownloadStore.upsertItem(appCtx, item)
            if (autoStart) {
                triggerQueue(appCtx)
            }
            return item
        }

        fun handleSharedUrl(ctx: Context, rawText: String?) {
            val url = extractFirstUrl(rawText) ?: return
            val settings = ForgeDownloadStore.getSettings(ctx)
            enqueueUrl(ctx, url, autoStart = settings.autoStartShared)
            openDownloadsTick.value = System.currentTimeMillis()
        }

        fun pauseItem(ctx: Context, id: String) {
            val appCtx = ctx.applicationContext
            val item = ForgeDownloadStore.getItems(appCtx).firstOrNull { it.id == id } ?: return
            instance?.cancelJob(id)
            if (item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.QUEUED) {
                ForgeDownloadStore.upsertItem(
                    appCtx,
                    item.copy(status = DownloadStatus.PAUSED, speedBps = 0L, etaSeconds = -1L)
                )
            }
        }

        fun resumeItem(ctx: Context, id: String) {
            val appCtx = ctx.applicationContext
            val item = ForgeDownloadStore.getItems(appCtx).firstOrNull { it.id == id } ?: return
            if (item.status in listOf(DownloadStatus.PAUSED, DownloadStatus.FAILED, DownloadStatus.CANCELLED)) {
                ForgeDownloadStore.upsertItem(
                    appCtx,
                    item.copy(status = DownloadStatus.QUEUED, errorMessage = null, speedBps = 0L, etaSeconds = -1L)
                )
                triggerQueue(appCtx)
            }
        }

        fun deleteItem(ctx: Context, id: String, deleteFile: Boolean) {
            val appCtx = ctx.applicationContext
            val item = ForgeDownloadStore.getItems(appCtx).firstOrNull { it.id == id }
            instance?.cancelJob(id)
            if (item != null) {
                cleanTempDir(appCtx, item.id)
                if (deleteFile && item.localPath.isNotBlank()) {
                    runCatching { File(item.localPath).delete() }
                }
            }
            ForgeDownloadStore.removeItem(appCtx, id)
        }

        fun pauseAll(ctx: Context) {
            val appCtx = ctx.applicationContext
            ForgeDownloadStore.getItems(appCtx).forEach { item ->
                if (item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.QUEUED) {
                    instance?.cancelJob(item.id)
                    ForgeDownloadStore.upsertItem(
                        appCtx,
                        item.copy(status = DownloadStatus.PAUSED, speedBps = 0L, etaSeconds = -1L)
                    )
                }
            }
            instance?.updateOrStopService()
        }

        fun resumeAll(ctx: Context) {
            val appCtx = ctx.applicationContext
            var any = false
            ForgeDownloadStore.getItems(appCtx).forEach { item ->
                if (item.status == DownloadStatus.PAUSED || item.status == DownloadStatus.FAILED) {
                    ForgeDownloadStore.upsertItem(
                        appCtx,
                        item.copy(status = DownloadStatus.QUEUED, errorMessage = null)
                    )
                    any = true
                }
            }
            if (any) triggerQueue(appCtx)
        }

        fun triggerQueue(ctx: Context) {
            val appCtx = ctx.applicationContext
            val inst = instance
            if (inst != null) {
                inst.scheduleNext()
            } else {
                val i = Intent(appCtx, ForgeDownloadService::class.java).setAction(ACTION_START_QUEUE)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    runCatching { appCtx.startForegroundService(i) }
                } else {
                    runCatching { appCtx.startService(i) }
                }
            }
        }

        private fun tempDirFor(ctx: Context, id: String): File {
            val dir = File(ctx.filesDir, "forge_dl_tmp/$id")
            if (!dir.exists()) dir.mkdirs()
            return dir
        }

        private fun cleanTempDir(ctx: Context, id: String) {
            runCatching { File(ctx.filesDir, "forge_dl_tmp/$id").deleteRecursively() }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val stateMutex = Mutex()
    private var lastNotifMs = 0L

    override fun onCreate() {
        super.onCreate()
        instance = this
        ForgeDownloadStore.ensureLoaded(applicationContext)
        createNotificationChannel()
        startForegroundCompat(buildNotification("Preparing download queue..."))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE_ALL -> pauseAll(applicationContext)
            ACTION_RESUME_ALL -> resumeAll(applicationContext)
            ACTION_STOP_IDLE -> updateOrStopService()
            else -> scheduleNext()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        activeJobs.clear()
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun cancelJob(id: String) {
        activeJobs.remove(id)?.cancel()
    }

    private fun scheduleNext() {
        val settings = ForgeDownloadStore.getSettings(applicationContext)
        if (settings.wifiOnly && !isOnWifi()) {
            val queued = ForgeDownloadStore.getItems(applicationContext)
                .filter { it.status == DownloadStatus.QUEUED }
            queued.forEach {
                ForgeDownloadStore.upsertItem(
                    applicationContext,
                    it.copy(status = DownloadStatus.PAUSED, errorMessage = "Waiting for Wi-Fi")
                )
            }
            updateOrStopService()
            return
        }

        val maxFiles = settings.maxConcurrentFiles.coerceIn(1, 4)
        val availableSlots = (maxFiles - activeJobs.size).coerceAtLeast(0)
        if (availableSlots <= 0) return

        val toStart = ForgeDownloadStore.getItems(applicationContext)
            .filter { it.status == DownloadStatus.QUEUED && !activeJobs.containsKey(it.id) }
            .sortedBy { it.createdAt }
            .take(availableSlots)

        for (item in toStart) {
            val job = scope.launch {
                try {
                    runDownload(item.id)
                } finally {
                    activeJobs.remove(item.id)
                    ForgeDownloadStore.flush(applicationContext)
                    scheduleNext()
                    updateOrStopService()
                }
            }
            activeJobs[item.id] = job
        }
        updateOrStopService()
    }

    private suspend fun runDownload(id: String) {
        var item = ForgeDownloadStore.getItems(applicationContext).firstOrNull { it.id == id } ?: return
        ForgeDownloadStore.upsertItem(
            applicationContext,
            item.copy(status = DownloadStatus.DOWNLOADING, errorMessage = null, speedBps = 0L),
            persist = true
        )
        postNotificationThrottled(force = true)

        val settings = ForgeDownloadStore.getSettings(applicationContext)
        val probe = try {
            probeRemote(item.url)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            markFailed(id, t.message ?: "Failed to connect to server.")
            return
        }

        // Resolve filename safely (prefer Content-Disposition over URL tail)
        val targetName = if (!probe.suggestedFilename.isNullOrBlank()) {
            sanitizeFilename(probe.suggestedFilename)
        } else {
            sanitizeFilename(item.filename)
        }

        // Validate ETag / Last-Modified before resuming partial data
        val validatorChanged = (item.etag != null && probe.etag != null && item.etag != probe.etag) ||
            (item.lastModified != null && probe.lastModified != null && item.lastModified != probe.lastModified)
        if (validatorChanged) {
            cleanTempDir(applicationContext, id)
            item = item.copy(downloadedBytes = 0L, segments = emptyList())
        }

        // Storage space check
        if (probe.contentLength > 0L) {
            val outDir = resolveOutputDir()
            val freeBytes = runCatching {
                val sf = StatFs(outDir.absolutePath)
                sf.availableBytes
            }.getOrDefault(Long.MAX_VALUE)
            val needed = (probe.contentLength - item.downloadedBytes).coerceAtLeast(0L) + 2L * 1024L * 1024L
            if (freeBytes < needed) {
                markFailed(id, "Not enough storage space (${formatBytesShort(freeBytes)} free).")
                return
            }
        }

        val desiredConns = if (probe.supportsRange && probe.contentLength >= MIN_PARALLEL_BYTES) {
            settings.connectionsPerFile.coerceIn(1, 8)
        } else 1

        item = item.copy(
            filename = targetName,
            category = DownloadCategory.fromFilename(targetName),
            totalBytes = probe.contentLength,
            supportsRange = probe.supportsRange,
            etag = probe.etag ?: item.etag,
            lastModified = probe.lastModified ?: item.lastModified,
            connectionsUsed = desiredConns
        )
        ForgeDownloadStore.upsertItem(applicationContext, item, persist = true)

        val tempDir = tempDirFor(applicationContext, id)

        try {
            if (desiredConns > 1 && probe.contentLength > 0L) {
                val ok = downloadSegmented(item, probe.contentLength, desiredConns, tempDir)
                if (!ok) {
                    // Fallback automatically to single connection if server rejected parallel ranges
                    cleanTempDir(applicationContext, id)
                    item = item.copy(connectionsUsed = 1, supportsRange = false, downloadedBytes = 0L, segments = emptyList())
                    ForgeDownloadStore.upsertItem(applicationContext, item, persist = true)
                    downloadSingleConnection(item, tempDir)
                }
            } else {
                downloadSingleConnection(item, tempDir)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            markFailed(id, t.message ?: "Download interrupted.")
        }
    }

    private suspend fun downloadSegmented(
        initial: DownloadItem,
        totalBytes: Long,
        connCount: Int,
        tempDir: File
    ): Boolean = coroutineScope {
        val segments = if (initial.segments.size == connCount &&
            initial.segments.lastOrNull()?.endByte == totalBytes - 1L
        ) {
            initial.segments.toMutableList()
        } else {
            val partSize = totalBytes / connCount
            MutableList(connCount) { idx ->
                val start = idx * partSize
                val end = if (idx == connCount - 1) totalBytes - 1L else (start + partSize - 1L)
                val partFile = File(tempDir, "part_$idx.tmp")
                val existingLen = if (partFile.exists()) partFile.length().coerceAtMost(end - start + 1L) else 0L
                DownloadSegment(
                    index = idx,
                    startByte = start,
                    endByte = end,
                    downloadedBytes = existingLen,
                    done = existingLen >= (end - start + 1L)
                )
            }
        }

        val totalDownloaded = AtomicLong(segments.sumOf { it.downloadedBytes })
        val fallbackTriggered = AtomicBoolean(false)
        val startMs = System.currentTimeMillis()
        var lastTickMs = startMs
        var lastTickBytes = totalDownloaded.get()
        var peakSpeed = initial.peakSpeedBps
        var rollingSpeed = 0.0

        val progressJob = launch {
            while (isActive) {
                delay(450L)
                val now = System.currentTimeMillis()
                val curBytes = totalDownloaded.get()
                val dtSec = ((now - lastTickMs) / 1000.0).coerceAtLeast(0.05)
                val inst = (curBytes - lastTickBytes) / dtSec
                rollingSpeed = if (rollingSpeed == 0.0) inst else (rollingSpeed * 0.6 + inst * 0.4)
                val speed = rollingSpeed.toLong().coerceAtLeast(0L)
                if (speed > peakSpeed) peakSpeed = speed
                val elapsedSec = ((now - startMs) / 1000.0).coerceAtLeast(0.1)
                val avg = (curBytes / elapsedSec).toLong()
                val rem = (totalBytes - curBytes).coerceAtLeast(0L)
                val eta = if (speed > 0L) rem / speed else -1L

                lastTickMs = now
                lastTickBytes = curBytes

                stateMutex.withLock {
                    val latest = ForgeDownloadStore.getItems(applicationContext).firstOrNull { it.id == initial.id }
                    if (latest != null && latest.status == DownloadStatus.DOWNLOADING) {
                        ForgeDownloadStore.upsertItem(
                            applicationContext,
                            latest.copy(
                                downloadedBytes = curBytes,
                                speedBps = speed,
                                avgSpeedBps = avg,
                                peakSpeedBps = peakSpeed,
                                etaSeconds = eta,
                                segments = segments.toList()
                            ),
                            persist = false
                        )
                    }
                }
                postNotificationThrottled()
            }
        }

        try {
            val results = segments.map { seg ->
                async(Dispatchers.IO) {
                    if (seg.done) return@async true
                    val partFile = File(tempDir, "part_${seg.index}.tmp")
                    val expectedLen = seg.endByte - seg.startByte + 1L
                    var localDone = if (partFile.exists()) partFile.length().coerceAtMost(expectedLen) else 0L
                    if (localDone >= expectedLen) {
                        segments[seg.index] = seg.copy(downloadedBytes = expectedLen, done = true)
                        return@async true
                    }

                    var attempt = 0
                    while (attempt < MAX_RETRIES && isActive) {
                        attempt++
                        val rangeStart = seg.startByte + localDone
                        var conn: HttpURLConnection? = null
                        try {
                            conn = openConnection(initial.url)
                            conn.setRequestProperty("Range", "bytes=$rangeStart-${seg.endByte}")
                            val code = conn.responseCode
                            if (code == 403 || code == 429 || code == 503 || code == 200) {
                                // Server rejected parallel range — fall back cleanly to 1 connection
                                fallbackTriggered.set(true)
                                return@async false
                            }
                            if (code != HttpURLConnection.HTTP_PARTIAL) {
                                throw RuntimeException("HTTP $code")
                            }
                            RandomAccessFile(partFile, "rw").use { raf ->
                                raf.seek(localDone)
                                BufferedInputStream(conn.inputStream, BUFFER_BYTES).use { input ->
                                    val buf = ByteArray(BUFFER_BYTES)
                                    while (isActive) {
                                        val read = input.read(buf)
                                        if (read == -1) break
                                        raf.write(buf, 0, read)
                                        localDone += read
                                        totalDownloaded.addAndGet(read.toLong())
                                    }
                                }
                            }
                            if (localDone >= expectedLen) {
                                segments[seg.index] = seg.copy(downloadedBytes = expectedLen, done = true)
                                return@async true
                            }
                        } catch (ce: CancellationException) {
                            segments[seg.index] = seg.copy(downloadedBytes = localDone, done = false)
                            throw ce
                        } catch (_: Throwable) {
                            segments[seg.index] = seg.copy(downloadedBytes = localDone, done = false)
                            if (attempt < MAX_RETRIES) delay(600L * attempt)
                        } finally {
                            conn?.disconnect()
                        }
                    }
                    false
                }
            }.awaitAll()

            if (fallbackTriggered.get()) return@coroutineScope false
            if (results.any { !it }) {
                throw RuntimeException("Some download segments failed. Tap Retry to resume.")
            }

            // Assemble segments sequentially (zero full-file RAM usage)
            val destFile = uniqueOutputFile(resolveOutputDir(), initial.filename)
            FileOutputStream(destFile).use { out ->
                val buf = ByteArray(BUFFER_BYTES)
                for (i in 0 until connCount) {
                    val partFile = File(tempDir, "part_$i.tmp")
                    FileInputStream(partFile).use { inp ->
                        while (true) {
                            val r = inp.read(buf)
                            if (r == -1) break
                            out.write(buf, 0, r)
                        }
                    }
                }
            }
            cleanTempDir(applicationContext, initial.id)
            markCompleted(initial.id, destFile, totalBytes, peakSpeed)
            true
        } finally {
            progressJob.cancel()
        }
    }

    private suspend fun downloadSingleConnection(initial: DownloadItem, tempDir: File) = coroutineScope {
        val tempFile = File(tempDir, "single.tmp")
        var downloaded = if (initial.supportsRange && tempFile.exists()) tempFile.length() else 0L
        var conn: HttpURLConnection? = null
        val startMs = System.currentTimeMillis()
        var lastTickMs = startMs
        var lastTickBytes = downloaded
        var peakSpeed = initial.peakSpeedBps
        var rollingSpeed = 0.0

        try {
            conn = openConnection(initial.url)
            if (downloaded > 0L && initial.supportsRange) {
                conn.setRequestProperty("Range", "bytes=$downloaded-")
            }
            val code = conn.responseCode
            val append = (code == HttpURLConnection.HTTP_PARTIAL && downloaded > 0L)
            if (!append) downloaded = 0L
            if (code !in 200..299) {
                throw RuntimeException("Server returned HTTP $code")
            }

            val total = if (initial.totalBytes > 0L) initial.totalBytes else {
                val cl = conn.contentLengthLong
                if (cl > 0L) cl + downloaded else -1L
            }

            FileOutputStream(tempFile, append).use { out ->
                BufferedInputStream(conn.inputStream, BUFFER_BYTES).use { input ->
                    val buf = ByteArray(BUFFER_BYTES)
                    while (isActive) {
                        val read = input.read(buf)
                        if (read == -1) break
                        out.write(buf, 0, read)
                        downloaded += read

                        val now = System.currentTimeMillis()
                        if (now - lastTickMs >= 450L) {
                            val dtSec = ((now - lastTickMs) / 1000.0).coerceAtLeast(0.05)
                            val inst = (downloaded - lastTickBytes) / dtSec
                            rollingSpeed = if (rollingSpeed == 0.0) inst else (rollingSpeed * 0.6 + inst * 0.4)
                            val speed = rollingSpeed.toLong().coerceAtLeast(0L)
                            if (speed > peakSpeed) peakSpeed = speed
                            val elapsedSec = ((now - startMs) / 1000.0).coerceAtLeast(0.1)
                            val avg = (downloaded / elapsedSec).toLong()
                            val eta = if (total > 0L && speed > 0L) (total - downloaded).coerceAtLeast(0L) / speed else -1L

                            lastTickMs = now
                            lastTickBytes = downloaded

                            val latest = ForgeDownloadStore.getItems(applicationContext).firstOrNull { it.id == initial.id }
                            if (latest != null && latest.status == DownloadStatus.DOWNLOADING) {
                                ForgeDownloadStore.upsertItem(
                                    applicationContext,
                                    latest.copy(
                                        totalBytes = total,
                                        downloadedBytes = downloaded,
                                        speedBps = speed,
                                        avgSpeedBps = avg,
                                        peakSpeedBps = peakSpeed,
                                        etaSeconds = eta
                                    ),
                                    persist = false
                                )
                            }
                            postNotificationThrottled()
                        }
                    }
                }
            }

            val destFile = uniqueOutputFile(resolveOutputDir(), initial.filename)
            tempFile.copyTo(destFile, overwrite = true)
            cleanTempDir(applicationContext, initial.id)
            markCompleted(initial.id, destFile, downloaded, peakSpeed)
        } finally {
            conn?.disconnect()
        }
    }

    private fun markCompleted(id: String, destFile: File, finalBytes: Long, peakSpeed: Long) {
        val latest = ForgeDownloadStore.getItems(applicationContext).firstOrNull { it.id == id } ?: return
        ForgeDownloadStore.upsertItem(
            applicationContext,
            latest.copy(
                filename = destFile.name,
                localPath = destFile.absolutePath,
                category = DownloadCategory.fromFilename(destFile.name),
                totalBytes = finalBytes,
                downloadedBytes = finalBytes,
                status = DownloadStatus.COMPLETED,
                speedBps = 0L,
                peakSpeedBps = peakSpeed,
                etaSeconds = 0L,
                errorMessage = null,
                completedAt = System.currentTimeMillis(),
                segments = emptyList()
            ),
            persist = true
        )
        ForgeDownloadStore.recordCompleted(applicationContext, finalBytes)
        if (latest.extractAudioAfter) {
            val extracted = ForgeAudioExtractor.extractAudioTrack(applicationContext, finalFile)
            if (extracted != null) {
                val cur = ForgeDownloadStore.getItems(applicationContext).firstOrNull { it.id == id }
                if (cur != null) {
                    ForgeDownloadStore.upsertItem(
                        applicationContext,
                        cur.copy(
                            filename = extracted.name,
                            localPath = extracted.absolutePath,
                            category = DownloadCategory.MUSIC,
                            totalBytes = extracted.length(),
                            downloadedBytes = extracted.length(),
                            extractAudioAfter = false
                        ),
                        persist = true
                    )
                }
            }
        }
        postNotificationThrottled(force = true)
    }

    private fun markFailed(id: String, message: String) {
        val latest = ForgeDownloadStore.getItems(applicationContext).firstOrNull { it.id == id } ?: return
        ForgeDownloadStore.upsertItem(
            applicationContext,
            latest.copy(
                status = DownloadStatus.FAILED,
                speedBps = 0L,
                etaSeconds = -1L,
                errorMessage = message
            ),
            persist = true
        )
        ForgeDownloadStore.recordFailed(applicationContext)
        postNotificationThrottled(force = true)
    }

    private data class RemoteProbe(
        val contentLength: Long,
        val supportsRange: Boolean,
        val etag: String?,
        val lastModified: String?,
        val suggestedFilename: String?
    )

    private fun probeRemote(urlStr: String): RemoteProbe {
        var conn: HttpURLConnection? = null
        try {
            conn = openConnection(urlStr)
            conn.requestMethod = "HEAD"
            val code = conn.responseCode
            if (code in 200..299) {
                val cl = conn.contentLengthLong
                val acceptRanges = conn.getHeaderField("Accept-Ranges")?.lowercase() ?: ""
                val supports = acceptRanges.contains("bytes") && cl > 0L
                return RemoteProbe(
                    contentLength = cl,
                    supportsRange = supports,
                    etag = conn.getHeaderField("ETag"),
                    lastModified = conn.getHeaderField("Last-Modified"),
                    suggestedFilename = parseContentDispositionFilename(conn.getHeaderField("Content-Disposition"))
                )
            }
        } catch (_: Throwable) {
            // Fallback to Range: bytes=0-0 GET probe
        } finally {
            conn?.disconnect()
        }

        var gConn: HttpURLConnection? = null
        return try {
            gConn = openConnection(urlStr)
            gConn.requestMethod = "GET"
            gConn.setRequestProperty("Range", "bytes=0-0")
            val code = gConn.responseCode
            if (code == HttpURLConnection.HTTP_PARTIAL) {
                val cr = gConn.getHeaderField("Content-Range") ?: ""
                val total = cr.substringAfterLast('/', "").toLongOrNull() ?: -1L
                RemoteProbe(
                    contentLength = total,
                    supportsRange = total > 0L,
                    etag = gConn.getHeaderField("ETag"),
                    lastModified = gConn.getHeaderField("Last-Modified"),
                    suggestedFilename = parseContentDispositionFilename(gConn.getHeaderField("Content-Disposition"))
                )
            } else {
                RemoteProbe(
                    contentLength = gConn.contentLengthLong,
                    supportsRange = false,
                    etag = gConn.getHeaderField("ETag"),
                    lastModified = gConn.getHeaderField("Last-Modified"),
                    suggestedFilename = parseContentDispositionFilename(gConn.getHeaderField("Content-Disposition"))
                )
            }
        } finally {
            gConn?.disconnect()
        }
    }

    private fun openConnection(urlStr: String): HttpURLConnection {
        var current = urlStr
        var redirects = 0
        while (redirects < 6) {
            val url = URL(current)
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "FORGE-Download/1.0 Android")
            }
            val code = conn.responseCode
            if (code in 300..399 && code != 304) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw RuntimeException("Broken redirect.")
                current = URL(url, loc).toString()
                redirects++
                continue
            }
            return conn
        }
        throw RuntimeException("Too many redirects.")
    }

    private fun parseContentDispositionFilename(header: String?): String? {
        if (header.isNullOrBlank()) return null
        Regex("""filename\*=(?:UTF-8'')?([^;]+)""", RegexOption.IGNORE_CASE).find(header)?.let { m ->
            return runCatching { URLDecoder.decode(m.groupValues[1].trim().trim('"'), "UTF-8") }.getOrNull()
        }
        Regex("""filename="?([^";]+)"?""", RegexOption.IGNORE_CASE).find(header)?.let { m ->
            return m.groupValues[1].trim().trim('"')
        }
        return null
    }

    private fun resolveOutputDir(): File {
        val publicDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "FORGE"
        )
        if (publicDir.exists() || publicDir.mkdirs()) {
            if (publicDir.canWrite()) return publicDir
        }
        val appDir = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir, "FORGE")
        if (!appDir.exists()) appDir.mkdirs()
        return appDir
    }

    private fun uniqueOutputFile(dir: File, filename: String): File {
        val safe = sanitizeFilename(filename)
        var candidate = File(dir, safe)
        if (!candidate.exists()) return candidate
        val dot = safe.lastIndexOf('.')
        val stem = if (dot > 0) safe.substring(0, dot) else safe
        val ext = if (dot > 0) safe.substring(dot) else ""
        var n = 1
        while (candidate.exists() && n < 500) {
            candidate = File(dir, "$stem ($n)$ext")
            n++
        }
        return candidate
    }

    private fun isOnWifi(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "FORGE Downloads",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active parallel file download progress"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
    }

    private fun postNotificationThrottled(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotifMs < 900L) return
        lastNotifMs = now
        val active = ForgeDownloadStore.snapshot.value.items.filter { it.status == DownloadStatus.DOWNLOADING }
        val text = if (active.isEmpty()) {
            "Download queue idle"
        } else {
            val speed = active.sumOf { it.speedBps }
            val first = active.first()
            val pct = if (first.totalBytes > 0L) ((first.downloadedBytes * 100L) / first.totalBytes).toInt() else 0
            if (active.size == 1) {
                "${first.filename} • $pct% • ${formatSpeed(speed)}"
            } else {
                "${active.size} active downloads • ${formatSpeed(speed)}"
            }
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun updateOrStopService() {
        val items = ForgeDownloadStore.getItems(applicationContext)
        val hasWork = items.any { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED }
        if (!hasWork && activeJobs.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else {
            postNotificationThrottled(force = true)
        }
    }

    private fun actionPi(action: String, code: Int): PendingIntent {
        val i = Intent(this, ForgeDownloadService::class.java).setAction(action)
        return PendingIntent.getService(this, code, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return b
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("FORGE Download Engine")
            .setContentText(text)
            .setContentIntent(openPi)
            .setOngoing(activeJobs.isNotEmpty())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_pause, "Pause All", actionPi(ACTION_PAUSE_ALL, 1)).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_play, "Resume All", actionPi(ACTION_RESUME_ALL, 2)).build())
            .build()
    }

    private fun startForegroundCompat(notif: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
    }
}
