package com.forgeai.app.music

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Ultra-lightweight offline music scanner & library store.
 * Uses Android's indexed MediaStore SQLite DB (no recursive disk crawling, minimal RAM).
 *
 * Song classification rules:
 * - Duration < 30 seconds  -> SFX_SHORT (not a song)
 * - Duration > 10 minutes  -> LONG_AUDIO (not a song)
 * - Size < 4 KB            -> skipped (corrupt/empty stub)
 * - Non-music folder/title (ringtones, alarms, notifications, voice notes,
 *   call recordings, sfx, backsound, bgm, etc.) -> NON_MUSIC_FOLDER (not a song)
 * - Supports Scoped Storage (RELATIVE_PATH + DISPLAY_NAME on Android 10+) and DATA.
 * - Manual overrides let the user move any track between Songs & Filtered.
 */
object ForgeMusicLibrary {

    const val MIN_SONG_DURATION_MS = 30_000L   // 30 seconds
    const val MAX_SONG_DURATION_MS = 600_000L  // 10 minutes
    private const val MIN_FILE_SIZE_BYTES = 4096L

    private const val PREFS = "forge_music_prefs"
    private const val KEY_LIKED = "liked_ids"
    private const val KEY_RECENT = "recent_ids"
    private const val KEY_PLAY_COUNTS = "play_counts"
    private const val KEY_PLAYLISTS = "playlists_json"
    private const val KEY_FORCE_INCLUDE = "force_include_ids"
    private const val KEY_FORCE_EXCLUDE = "force_exclude_ids"
    private const val KEY_PREF_SHUFFLE = "pref_shuffle"
    private const val KEY_PREF_REPEAT = "pref_repeat"
    private const val KEY_PREF_SPEED = "pref_speed"
    private const val KEY_DRIVER_MODE = "pref_driver_mode"
    private const val KEY_DRIVER_VOL = "pref_driver_vol_pct"

    private val LRC_TAG_REGEX = Regex("""\[(\d{1,2}):(\d{2})(?:\.(\d{1,3}))?]""")

    private val NON_MUSIC_PATH_KEYWORDS = listOf(
        "/ringtones", "/notifications", "/alarms",
        "/recordings", "/sound_recorder", "/voicerecorder",
        "/voice_recorder", "/voice notes", "/call", "/calls",
        "/callrecording", "/whatsapp audio", "/whatsapp voice",
        "/telegram audio", "/telegram voice", "/sfx",
        "/sound effect", "/sound_effect", "/soundeffects",
        "/backsound", "/bgm", "/ui_sounds", "/miui/sound_recorder",
        "ringtones/", "notifications/", "alarms/", "recordings/",
        "sound_recorder/", "whatsapp audio/", "whatsapp voice/",
        "telegram audio/", "backsound/", "sfx/"
    )

    private val NON_MUSIC_TITLE_KEYWORDS = listOf(
        "sound effect", "sfx", "ringtone", "notification",
        "alarm tone", "backsound", "bgm", "voice note",
        "call recording", "record_"
    )

    private val MUSIC_FRIENDLY_PATHS = listOf(
        "/music", "/songs", "/audio", "/download", "/downloads", "/mp3",
        "music/", "songs/", "audio/", "download/", "downloads/"
    )

    private val _state = MutableStateFlow(MusicLibrarySnapshot())
    val state: StateFlow<MusicLibrarySnapshot> = _state.asStateFlow()

    fun hasAudioPermission(ctx: Context): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED
    }

    fun audioPermissionName(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
    }

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun loadShufflePref(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_PREF_SHUFFLE, false)
    fun saveShufflePref(ctx: Context, shuffle: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_PREF_SHUFFLE, shuffle).apply()
    }

    fun loadRepeatPref(ctx: Context): RepeatMode {
        val raw = prefs(ctx).getString(KEY_PREF_REPEAT, RepeatMode.OFF.name)
        return runCatching { RepeatMode.valueOf(raw ?: RepeatMode.OFF.name) }.getOrDefault(RepeatMode.OFF)
    }
    fun saveRepeatPref(ctx: Context, mode: RepeatMode) {
        prefs(ctx).edit().putString(KEY_PREF_REPEAT, mode.name).apply()
    }

    fun loadSpeedPref(ctx: Context): Float = prefs(ctx).getFloat(KEY_PREF_SPEED, 1.0f).coerceIn(0.5f, 2.0f)
    fun saveSpeedPref(ctx: Context, speed: Float) {
        prefs(ctx).edit().putFloat(KEY_PREF_SPEED, speed.coerceIn(0.5f, 2.0f)).apply()
    }

    fun loadDriverModePref(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_DRIVER_MODE, false)
    fun saveDriverModePref(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_DRIVER_MODE, enabled).apply()
    }

    fun loadDriverVolumePref(ctx: Context): Int = prefs(ctx).getInt(KEY_DRIVER_VOL, 30).coerceIn(5, 100)
    fun saveDriverVolumePref(ctx: Context, pct: Int) {
        prefs(ctx).edit().putInt(KEY_DRIVER_VOL, pct.coerceIn(5, 100)).apply()
    }

    suspend fun scan(ctx: Context): MusicLibrarySnapshot = withContext(Dispatchers.IO) {
        val appCtx = ctx.applicationContext
        if (!hasAudioPermission(appCtx)) {
            val snap = _state.value.copy(hasPermission = false, isScanning = false)
            _state.value = snap
            return@withContext snap
        }

        _state.value = _state.value.copy(isScanning = true, hasPermission = true)

        val p = prefs(appCtx)
        val liked = loadLongSet(p.getString(KEY_LIKED, null))
        val recent = loadLongList(p.getString(KEY_RECENT, null))
        val counts = loadPlayCounts(p.getString(KEY_PLAY_COUNTS, null))
        val playlists = loadPlaylists(p.getString(KEY_PLAYLISTS, null))
        val forceInclude = loadLongSet(p.getString(KEY_FORCE_INCLUDE, null))
        val forceExclude = loadLongSet(p.getString(KEY_FORCE_EXCLUDE, null))

        val songs = ArrayList<Track>(128)
        val excluded = ArrayList<Track>(32)
        var shortCount = 0
        var longCount = 0
        var nonMusicCount = 0

        val projList = mutableListOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DATA,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.IS_MUSIC,
            MediaStore.Audio.Media.IS_RINGTONE,
            MediaStore.Audio.Media.IS_ALARM,
            MediaStore.Audio.Media.IS_NOTIFICATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projList.add(MediaStore.Audio.Media.RELATIVE_PATH)
            projList.add(MediaStore.Audio.Media.DISPLAY_NAME)
        }

        val uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val sort = "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC"

        runCatching {
            appCtx.contentResolver.query(uri, projList.toTypedArray(), null, null, sort)?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val albumIdCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
                val durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val dataCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val isMusicCol = cursor.getColumnIndex(MediaStore.Audio.Media.IS_MUSIC)
                val isRingCol = cursor.getColumnIndex(MediaStore.Audio.Media.IS_RINGTONE)
                val isAlarmCol = cursor.getColumnIndex(MediaStore.Audio.Media.IS_ALARM)
                val isNotifCol = cursor.getColumnIndex(MediaStore.Audio.Media.IS_NOTIFICATION)
                val relPathCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)
                } else -1
                val displayNameCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
                } else -1

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val durationMs = cursor.getLong(durCol)
                    if (durationMs <= 0L) continue

                    val sizeBytes = cursor.getLong(sizeCol)
                    if (sizeBytes in 1 until MIN_FILE_SIZE_BYTES) continue

                    val rawTitle = cursor.getString(titleCol)?.trim().orEmpty()
                    val rawArtist = cursor.getString(artistCol)?.trim().orEmpty()
                    val rawAlbum = cursor.getString(albumCol)?.trim().orEmpty()
                    val albumId = cursor.getLong(albumIdCol)
                    val filePath = if (dataCol >= 0) cursor.getString(dataCol)?.trim().orEmpty() else ""
                    val relPath = if (relPathCol >= 0) cursor.getString(relPathCol)?.trim().orEmpty() else ""
                    val displayName = if (displayNameCol >= 0) cursor.getString(displayNameCol)?.trim().orEmpty() else ""
                    val dateAdded = cursor.getLong(dateCol)

                    val isMusicFlag = if (isMusicCol >= 0) cursor.getInt(isMusicCol) != 0 else true
                    val isRing = if (isRingCol >= 0) cursor.getInt(isRingCol) != 0 else false
                    val isAlarm = if (isAlarmCol >= 0) cursor.getInt(isAlarmCol) != 0 else false
                    val isNotif = if (isNotifCol >= 0) cursor.getInt(isNotifCol) != 0 else false

                    val folderPath = when {
                        filePath.contains("/") -> filePath.substringBeforeLast('/')
                        relPath.isNotEmpty() -> relPath.trimEnd('/')
                        else -> ""
                    }
                    val folderName = folderPath.substringAfterLast('/').ifBlank { "Storage" }
                    val cleanTitle = rawTitle.ifBlank {
                        val fallbackName = displayName.ifBlank { filePath.substringAfterLast('/') }
                        fallbackName.substringBeforeLast('.').ifBlank { "Unknown Track" }
                    }
                    val cleanArtist = if (rawArtist.isBlank() || rawArtist == "<unknown>") "Unknown Artist" else rawArtist
                    val cleanAlbum = if (rawAlbum.isBlank() || rawAlbum == "<unknown>") folderName else rawAlbum

                    val inspectPath = if (filePath.isNotEmpty()) "$filePath $relPath" else relPath
                    val baseKind = classifyAudio(
                        durationMs = durationMs,
                        title = cleanTitle,
                        path = inspectPath,
                        isMusicFlag = isMusicFlag,
                        isSystemTone = isRing || isAlarm || isNotif
                    )

                    val finalKind = when {
                        id in forceInclude -> AudioKind.SONG
                        id in forceExclude -> AudioKind.NON_MUSIC_FOLDER
                        else -> baseKind
                    }

                    val contentUri = ContentUris.withAppendedId(uri, id).toString()
                    val track = Track(
                        id = id,
                        title = cleanTitle,
                        artist = cleanArtist,
                        album = cleanAlbum,
                        albumId = albumId,
                        durationMs = durationMs,
                        uriString = contentUri,
                        folderName = folderName,
                        folderPath = folderPath,
                        dateAdded = dateAdded,
                        sizeBytes = sizeBytes,
                        kind = finalKind
                    )

                    when (finalKind) {
                        AudioKind.SONG -> songs.add(track)
                        AudioKind.SFX_SHORT -> {
                            shortCount++
                            excluded.add(track)
                        }
                        AudioKind.LONG_AUDIO -> {
                            longCount++
                            excluded.add(track)
                        }
                        AudioKind.NON_MUSIC_FOLDER -> {
                            nonMusicCount++
                            excluded.add(track)
                        }
                    }
                }
            }
        }

        val snapshot = MusicLibrarySnapshot(
            songs = songs,
            excludedTracks = excluded,
            excludedShortCount = shortCount,
            excludedLongCount = longCount,
            excludedNonMusicCount = nonMusicCount,
            likedIds = liked,
            recentIds = recent,
            playCounts = counts,
            playlists = playlists,
            isScanning = false,
            hasPermission = true
        )
        _state.value = snapshot
        snapshot
    }

    private fun classifyAudio(
        durationMs: Long,
        title: String,
        path: String,
        isMusicFlag: Boolean,
        isSystemTone: Boolean
    ): AudioKind {
        // Hard duration rules requested by user:
        // Below 30 seconds -> NOT a song (SFX/clip)
        if (durationMs < MIN_SONG_DURATION_MS) return AudioKind.SFX_SHORT
        // Above 10 minutes -> NOT a song (backsound mix/podcast/recording)
        if (durationMs > MAX_SONG_DURATION_MS) return AudioKind.LONG_AUDIO

        val lowerPath = path.lowercase(Locale.getDefault())
        val lowerTitle = title.lowercase(Locale.getDefault())

        if (isSystemTone) return AudioKind.NON_MUSIC_FOLDER
        if (NON_MUSIC_PATH_KEYWORDS.any { lowerPath.contains(it) }) return AudioKind.NON_MUSIC_FOLDER
        if (NON_MUSIC_TITLE_KEYWORDS.any { lowerTitle.contains(it) }) return AudioKind.NON_MUSIC_FOLDER
        if (!isMusicFlag && MUSIC_FRIENDLY_PATHS.none { lowerPath.contains(it) }) {
            return AudioKind.NON_MUSIC_FOLDER
        }
        return AudioKind.SONG
    }

    fun toggleLike(ctx: Context, trackId: Long) {
        val cur = _state.value
        val next = cur.likedIds.toMutableSet()
        if (!next.add(trackId)) next.remove(trackId)
        prefs(ctx).edit().putString(KEY_LIKED, saveLongCollection(next)).apply()
        _state.value = cur.copy(likedIds = next)
    }

    fun recordPlayed(ctx: Context, trackId: Long) {
        val cur = _state.value
        val nextRecent = (listOf(trackId) + cur.recentIds.filter { it != trackId }).take(30)
        val nextCounts = cur.playCounts.toMutableMap()
        nextCounts[trackId] = (nextCounts[trackId] ?: 0) + 1
        prefs(ctx).edit()
            .putString(KEY_RECENT, saveLongCollection(nextRecent))
            .putString(KEY_PLAY_COUNTS, savePlayCounts(nextCounts))
            .apply()
        _state.value = cur.copy(recentIds = nextRecent, playCounts = nextCounts)
    }

    /**
     * Permanently deletes a song file from storage (MediaStore + direct File fallback)
     * and removes it from FORGE Music's in-memory library & playlists.
     */
    fun deleteTrackFile(ctx: Context, track: Track): Boolean {
        val appCtx = ctx.applicationContext
        var deleted = false
        runCatching {
            val rows = appCtx.contentResolver.delete(Uri.parse(track.uriString), null, null)
            if (rows > 0) deleted = true
        }
        if (!deleted && track.folderPath.isNotBlank()) {
            val dir = java.io.File(track.folderPath)
            val candidates = dir.listFiles()?.filter { f ->
                f.isFile && f.nameWithoutExtension.equals(track.title, ignoreCase = true)
            }.orEmpty()
            for (c in candidates) {
                if (runCatching { c.delete() }.getOrDefault(false)) {
                    deleted = true
                    android.media.MediaScannerConnection.scanFile(appCtx, arrayOf(c.absolutePath), null, null)
                }
            }
        }
        if (deleted) {
            val cur = _state.value
            val nextLiked = cur.likedIds - track.id
            val nextRecent = cur.recentIds.filterNot { it == track.id }
            val nextCounts = cur.playCounts - track.id
            val nextPlaylists = cur.playlists.map { pl ->
                if (track.id in pl.trackIds) pl.copy(trackIds = pl.trackIds.filterNot { it == track.id }) else pl
            }
            _state.value = cur.copy(
                songs = cur.songs.filterNot { it.id == track.id },
                likedIds = nextLiked,
                recentIds = nextRecent,
                playCounts = nextCounts,
                playlists = nextPlaylists
            )
            savePlaylists(appCtx, nextPlaylists)
        }
        return deleted
    }

    fun setTrackIncluded(ctx: Context, trackId: Long, include: Boolean) {
        val p = prefs(ctx)
        val inc = loadLongSet(p.getString(KEY_FORCE_INCLUDE, null)).toMutableSet()
        val exc = loadLongSet(p.getString(KEY_FORCE_EXCLUDE, null)).toMutableSet()
        if (include) {
            inc.add(trackId)
            exc.remove(trackId)
        } else {
            exc.add(trackId)
            inc.remove(trackId)
        }
        p.edit()
            .putString(KEY_FORCE_INCLUDE, saveLongCollection(inc))
            .putString(KEY_FORCE_EXCLUDE, saveLongCollection(exc))
            .apply()
    }

    fun createPlaylist(ctx: Context, name: String): Playlist {
        val clean = name.trim().ifBlank { "My Playlist" }
        val pl = Playlist(id = UUID.randomUUID().toString(), name = clean, trackIds = emptyList())
        val next = _state.value.playlists + pl
        savePlaylists(ctx, next)
        _state.value = _state.value.copy(playlists = next)
        return pl
    }

    fun deletePlaylist(ctx: Context, playlistId: String) {
        val next = _state.value.playlists.filterNot { it.id == playlistId }
        savePlaylists(ctx, next)
        _state.value = _state.value.copy(playlists = next)
    }

    fun addTrackToPlaylist(ctx: Context, playlistId: String, trackId: Long) {
        val next = _state.value.playlists.map { pl ->
            if (pl.id == playlistId && trackId !in pl.trackIds) {
                pl.copy(trackIds = pl.trackIds + trackId)
            } else pl
        }
        savePlaylists(ctx, next)
        _state.value = _state.value.copy(playlists = next)
    }

    fun removeTrackFromPlaylist(ctx: Context, playlistId: String, trackId: Long) {
        val next = _state.value.playlists.map { pl ->
            if (pl.id == playlistId) {
                pl.copy(trackIds = pl.trackIds.filterNot { it == trackId })
            } else pl
        }
        savePlaylists(ctx, next)
        _state.value = _state.value.copy(playlists = next)
    }

    fun findLocalSongByQuery(query: String): Track? {
        val q = query.trim().lowercase(Locale.getDefault())
        if (q.isEmpty()) return null
        val songs = _state.value.songs
        return songs.firstOrNull { it.title.lowercase(Locale.getDefault()) == q }
            ?: songs.firstOrNull { it.title.lowercase(Locale.getDefault()).contains(q) }
            ?: songs.firstOrNull {
                val combined = "${it.artist} ${it.title}".lowercase(Locale.getDefault())
                combined.contains(q)
            }
    }

    /**
     * Lazy tiny thumbnail loader (zero global Bitmap cache bloat).
     */
    fun loadTinyArtwork(ctx: Context, track: Track, sizePx: Int = 256): Bitmap? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ctx.contentResolver.loadThumbnail(Uri.parse(track.uriString), Size(sizePx, sizePx), null)
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Lightweight offline `.lrc` lyrics loader (reads sibling .lrc if present).
     */
    fun loadLocalLyrics(track: Track): List<LyricLine> {
        return try {
            val base = track.folderPath
            if (base.isBlank()) return emptyList()
            val dir = File(base)
            if (!dir.exists() || !dir.isDirectory) return emptyList()
            val lowerTitle = track.title.lowercase(Locale.getDefault())
            val lrcFile = dir.listFiles()?.firstOrNull { f ->
                f.isFile && f.name.endsWith(".lrc", ignoreCase = true) &&
                    f.nameWithoutExtension.lowercase(Locale.getDefault()).contains(lowerTitle)
            } ?: return emptyList()
            parseLrc(lrcFile.readText())
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun parseLrc(raw: String): List<LyricLine> {
        val out = ArrayList<LyricLine>(48)
        for (line in raw.lines()) {
            val matches = LRC_TAG_REGEX.findAll(line).toList()
            if (matches.isEmpty()) continue
            val text = line.replace(LRC_TAG_REGEX, "").trim()
            if (text.isEmpty()) continue
            for (m in matches) {
                val min = m.groupValues[1].toLongOrNull() ?: 0L
                val sec = m.groupValues[2].toLongOrNull() ?: 0L
                val fracRaw = m.groupValues[3]
                val ms = when (fracRaw.length) {
                    1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
                    2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
                    3 -> fracRaw.toLongOrNull() ?: 0L
                    else -> 0L
                }
                out.add(LyricLine(min * 60_000L + sec * 1000L + ms, text))
            }
        }
        return out.sortedBy { it.timeMs }
    }

    private fun saveLongCollection(values: Collection<Long>): String {
        val arr = JSONArray()
        values.forEach { arr.put(it) }
        return arr.toString()
    }

    private fun loadLongSet(raw: String?): Set<Long> {
        if (raw.isNullOrBlank()) return emptySet()
        return runCatching {
            val arr = JSONArray(raw)
            buildSet {
                for (i in 0 until arr.length()) add(arr.getLong(i))
            }
        }.getOrDefault(emptySet())
    }

    private fun loadLongList(raw: String?): List<Long> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) add(arr.getLong(i))
            }
        }.getOrDefault(emptyList())
    }

    private fun savePlayCounts(counts: Map<Long, Int>): String {
        val obj = JSONObject()
        counts.forEach { (k, v) -> obj.put(k.toString(), v) }
        return obj.toString()
    }

    private fun loadPlayCounts(raw: String?): Map<Long, Int> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            buildMap {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val id = k.toLongOrNull() ?: continue
                    put(id, obj.optInt(k, 0))
                }
            }
        }.getOrDefault(emptyMap())
    }

    private fun savePlaylists(ctx: Context, playlists: List<Playlist>) {
        val arr = JSONArray()
        for (pl in playlists) {
            val obj = JSONObject()
            obj.put("id", pl.id)
            obj.put("name", pl.name)
            obj.put("createdAt", pl.createdAt)
            val ids = JSONArray()
            pl.trackIds.forEach { ids.put(it) }
            obj.put("trackIds", ids)
            arr.put(obj)
        }
        prefs(ctx).edit().putString(KEY_PLAYLISTS, arr.toString()).apply()
    }

    private fun loadPlaylists(raw: String?): List<Playlist> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val idsArr = o.optJSONArray("trackIds") ?: JSONArray()
                    val ids = buildList {
                        for (j in 0 until idsArr.length()) add(idsArr.getLong(j))
                    }
                    add(
                        Playlist(
                            id = o.optString("id", UUID.randomUUID().toString()),
                            name = o.optString("name", "Playlist"),
                            trackIds = ids,
                            createdAt = o.optLong("createdAt", 0L)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }
}
