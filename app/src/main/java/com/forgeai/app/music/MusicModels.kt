package com.forgeai.app.music

enum class AudioKind(val label: String) {
    SONG("Song"),
    SFX_SHORT("SFX / < 30s"),
    LONG_AUDIO("Long Audio / > 10m"),
    NON_MUSIC_FOLDER("Backsound / Non-Music")
}

enum class RepeatMode {
    OFF, ALL, ONE;

    fun next(): RepeatMode = when (this) {
        OFF -> ALL
        ALL -> ONE
        ONE -> OFF
    }
}

enum class SortOrder(val label: String) {
    TITLE("Title"),
    ARTIST("Artist"),
    ALBUM("Album"),
    DURATION("Duration"),
    DATE_ADDED("Newest")
}

data class Track(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val albumId: Long,
    val durationMs: Long,
    val uriString: String,
    val folderName: String,
    val folderPath: String,
    val dateAdded: Long,
    val sizeBytes: Long,
    val kind: AudioKind
)

data class Playlist(
    val id: String,
    val name: String,
    val trackIds: List<Long>,
    val createdAt: Long = System.currentTimeMillis()
)

data class LyricLine(
    val timeMs: Long,
    val text: String
)

data class MusicLibrarySnapshot(
    val songs: List<Track> = emptyList(),
    val excludedTracks: List<Track> = emptyList(),
    val excludedShortCount: Int = 0,
    val excludedLongCount: Int = 0,
    val excludedNonMusicCount: Int = 0,
    val likedIds: Set<Long> = emptySet(),
    val recentIds: List<Long> = emptyList(),
    val playCounts: Map<Long, Int> = emptyMap(),
    val playlists: List<Playlist> = emptyList(),
    val isScanning: Boolean = false,
    val hasPermission: Boolean = false
)

data class PlaybackState(
    val currentTrack: Track? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val shuffle: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val speed: Float = 1.0f,
    val queue: List<Track> = emptyList(),
    val queueIndex: Int = -1,
    val sleepTimerEndMs: Long = 0L,
    val sleepEndOfTrack: Boolean = false,
    val errorMessage: String? = null,
    val driverModeEnabled: Boolean = false,
    val driverTargetVolumePct: Int = 30
)

fun formatDuration(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return if (min >= 60L) {
        val h = min / 60L
        val m = min % 60L
        String.format("%d:%02d:%02d", h, m, sec)
    } else {
        String.format("%d:%02d", min, sec)
    }
}
