package com.forgeai.app.download

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight zero-dependency persistence for FORGE Download Engine.
 * Uses SharedPreferences + built-in org.json (no Room/KSP bloat, survives app restarts).
 */
object ForgeDownloadStore {

    private const val PREFS = "forge_download_prefs"
    private const val KEY_ITEMS = "items_json"
    private const val KEY_SETTINGS = "settings_json"
    private const val KEY_TOTAL_EVER = "total_downloaded_ever"
    private const val KEY_COMPLETED_EVER = "completed_count_ever"
    private const val KEY_FAILED_EVER = "failed_count_ever"

    private val _snapshot = MutableStateFlow(DownloadSnapshot())
    val snapshot: StateFlow<DownloadSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var loaded = false

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun ensureLoaded(ctx: Context) {
        if (loaded) return
        loaded = true
        val p = prefs(ctx)
        val items = parseItems(p.getString(KEY_ITEMS, null)).map { item ->
            // After process kill/restart, any item that was DOWNLOADING becomes PAUSED safely
            if (item.status == DownloadStatus.DOWNLOADING) {
                item.copy(status = DownloadStatus.PAUSED, speedBps = 0L, etaSeconds = -1L)
            } else item
        }
        val settings = parseSettings(p.getString(KEY_SETTINGS, null))
        _snapshot.value = DownloadSnapshot(
            items = items,
            settings = settings,
            totalDownloadedEverBytes = p.getLong(KEY_TOTAL_EVER, 0L),
            completedCount = p.getInt(KEY_COMPLETED_EVER, 0),
            failedCount = p.getInt(KEY_FAILED_EVER, 0)
        )
    }

    fun getItems(ctx: Context): List<DownloadItem> {
        ensureLoaded(ctx)
        return _snapshot.value.items
    }

    fun getSettings(ctx: Context): DownloadSettings {
        ensureLoaded(ctx)
        return _snapshot.value.settings
    }

    fun updateSettings(ctx: Context, settings: DownloadSettings) {
        ensureLoaded(ctx)
        val clamped = settings.copy(
            maxConcurrentFiles = settings.maxConcurrentFiles.coerceIn(1, 4),
            connectionsPerFile = settings.connectionsPerFile.coerceIn(1, 8)
        )
        _snapshot.value = _snapshot.value.copy(settings = clamped)
        val o = JSONObject()
            .put("autoStartShared", clamped.autoStartShared)
            .put("maxConcurrentFiles", clamped.maxConcurrentFiles)
            .put("connectionsPerFile", clamped.connectionsPerFile)
            .put("wifiOnly", clamped.wifiOnly)
            .put("watchDownloadsFolder", clamped.watchDownloadsFolder)
            .put("converterApiUrl", clamped.converterApiUrl.trim())
        prefs(ctx).edit().putString(KEY_SETTINGS, o.toString()).apply()
    }

    fun upsertItem(ctx: Context, item: DownloadItem, persist: Boolean = true) {
        ensureLoaded(ctx)
        val cur = _snapshot.value
        val next = cur.items.toMutableList()
        val idx = next.indexOfFirst { it.id == item.id }
        if (idx >= 0) next[idx] = item else next.add(0, item)
        _snapshot.value = cur.copy(items = next)
        if (persist) persistItems(ctx, next)
    }

    fun removeItem(ctx: Context, id: String) {
        ensureLoaded(ctx)
        val cur = _snapshot.value
        val next = cur.items.filterNot { it.id == id }
        _snapshot.value = cur.copy(items = next)
        persistItems(ctx, next)
    }

    fun recordCompleted(ctx: Context, bytes: Long) {
        ensureLoaded(ctx)
        val cur = _snapshot.value
        val nextTotal = cur.totalDownloadedEverBytes + bytes.coerceAtLeast(0L)
        val nextDone = cur.completedCount + 1
        _snapshot.value = cur.copy(totalDownloadedEverBytes = nextTotal, completedCount = nextDone)
        prefs(ctx).edit()
            .putLong(KEY_TOTAL_EVER, nextTotal)
            .putInt(KEY_COMPLETED_EVER, nextDone)
            .apply()
    }

    fun recordFailed(ctx: Context) {
        ensureLoaded(ctx)
        val cur = _snapshot.value
        val nextFail = cur.failedCount + 1
        _snapshot.value = cur.copy(failedCount = nextFail)
        prefs(ctx).edit().putInt(KEY_FAILED_EVER, nextFail).apply()
    }

    fun flush(ctx: Context) {
        ensureLoaded(ctx)
        persistItems(ctx, _snapshot.value.items)
    }

    fun statusSummary(ctx: Context): String {
        ensureLoaded(ctx)
        val items = _snapshot.value.items
        val active = items.count { it.status == DownloadStatus.DOWNLOADING }
        val queued = items.count { it.status == DownloadStatus.QUEUED }
        val paused = items.count { it.status == DownloadStatus.PAUSED }
        val done = items.count { it.status == DownloadStatus.COMPLETED }
        val totalSpeed = items.filter { it.status == DownloadStatus.DOWNLOADING }.sumOf { it.speedBps }
        return if (active == 0 && queued == 0 && paused == 0) {
            "No active downloads ($done completed)."
        } else {
            "Downloads: $active active (${formatSpeed(totalSpeed)}), $queued queued, $paused paused, $done completed."
        }
    }

    private fun persistItems(ctx: Context, items: List<DownloadItem>) {
        val arr = JSONArray()
        for (it in items.take(200)) {
            val o = JSONObject()
                .put("id", it.id)
                .put("url", it.url)
                .put("filename", it.filename)
                .put("localPath", it.localPath)
                .put("category", it.category.name)
                .put("totalBytes", it.totalBytes)
                .put("downloadedBytes", it.downloadedBytes)
                .put("status", it.status.name)
                .put("avgSpeedBps", it.avgSpeedBps)
                .put("peakSpeedBps", it.peakSpeedBps)
                .put("connectionsUsed", it.connectionsUsed)
                .put("supportsRange", it.supportsRange)
                .put("etag", it.etag ?: "")
                .put("lastModified", it.lastModified ?: "")
                .put("errorMessage", it.errorMessage ?: "")
                .put("createdAt", it.createdAt)
                .put("completedAt", it.completedAt)
                .put("extractAudioAfter", it.extractAudioAfter)
            val segArr = JSONArray()
            for (seg in it.segments) {
                segArr.put(
                    JSONObject()
                        .put("i", seg.index)
                        .put("s", seg.startByte)
                        .put("e", seg.endByte)
                        .put("d", seg.downloadedBytes)
                        .put("ok", seg.done)
                )
            }
            o.put("segments", segArr)
            arr.put(o)
        }
        prefs(ctx).edit().putString(KEY_ITEMS, arr.toString()).apply()
    }

    private fun parseSettings(raw: String?): DownloadSettings {
        if (raw.isNullOrBlank()) return DownloadSettings()
        return runCatching {
            val o = JSONObject(raw)
            DownloadSettings(
                autoStartShared = o.optBoolean("autoStartShared", true),
                maxConcurrentFiles = o.optInt("maxConcurrentFiles", 2).coerceIn(1, 4),
                connectionsPerFile = o.optInt("connectionsPerFile", 4).coerceIn(1, 8),
                wifiOnly = o.optBoolean("wifiOnly", false),
                watchDownloadsFolder = o.optBoolean("watchDownloadsFolder", true),
                converterApiUrl = o.optString("converterApiUrl", "").trim()
            )
        }.getOrDefault(DownloadSettings())
    }

    private fun parseItems(raw: String?): List<DownloadItem> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val segArr = o.optJSONArray("segments") ?: JSONArray()
                    val segs = buildList {
                        for (j in 0 until segArr.length()) {
                            val so = segArr.getJSONObject(j)
                            add(
                                DownloadSegment(
                                    index = so.optInt("i", j),
                                    startByte = so.optLong("s", 0L),
                                    endByte = so.optLong("e", 0L),
                                    downloadedBytes = so.optLong("d", 0L),
                                    done = so.optBoolean("ok", false)
                                )
                            )
                        }
                    }
                    val fn = o.optString("filename", "download")
                    val cat = runCatching {
                        DownloadCategory.valueOf(o.optString("category", DownloadCategory.fromFilename(fn).name))
                    }.getOrDefault(DownloadCategory.fromFilename(fn))
                    val st = runCatching {
                        DownloadStatus.valueOf(o.optString("status", DownloadStatus.PAUSED.name))
                    }.getOrDefault(DownloadStatus.PAUSED)
                    add(
                        DownloadItem(
                            id = o.optString("id"),
                            url = o.optString("url"),
                            filename = fn,
                            localPath = o.optString("localPath", ""),
                            category = cat,
                            totalBytes = o.optLong("totalBytes", -1L),
                            downloadedBytes = o.optLong("downloadedBytes", 0L),
                            status = st,
                            avgSpeedBps = o.optLong("avgSpeedBps", 0L),
                            peakSpeedBps = o.optLong("peakSpeedBps", 0L),
                            connectionsUsed = o.optInt("connectionsUsed", 1),
                            supportsRange = o.optBoolean("supportsRange", false),
                            etag = o.optString("etag", "").ifBlank { null },
                            lastModified = o.optString("lastModified", "").ifBlank { null },
                            errorMessage = o.optString("errorMessage", "").ifBlank { null },
                            createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                            completedAt = o.optLong("completedAt", 0L),
                            segments = segs,
                            extractAudioAfter = o.optBoolean("extractAudioAfter", false)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }
}
