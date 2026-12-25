package com.forgeai.app.music

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.media.session.MediaSession
import android.media.session.PlaybackState as AndroidPlaybackState
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import com.forgeai.app.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicInteger

/**
 * Ultra-light offline background music service powered by native Android MediaPlayer.
 * Hardware-decoded in the OS mediaserver process (~1-2 MB app heap, near-zero CPU).
 *
 * Battery optimizations:
 * - Position ticker ONLY runs while playing AND a player UI is visible AND screen is on.
 * - Sleep timer uses a single one-shot delayed callback (zero polling).
 * - Consecutive-error circuit breaker prevents infinite loops on corrupted files.
 * - Completely independent from the local Qwen LLM engine.
 */
class ForgeMusicService : Service() {

    companion object {
        const val CHANNEL_ID = "forge_music_channel"
        const val NOTIFICATION_ID = 4201
        private const val MAX_CONSECUTIVE_ERRORS = 3

        const val ACTION_PLAY_PAUSE = "com.forgeai.app.music.PLAY_PAUSE"
        const val ACTION_NEXT = "com.forgeai.app.music.NEXT"
        const val ACTION_PREV = "com.forgeai.app.music.PREV"
        const val ACTION_STOP = "com.forgeai.app.music.STOP"

        @Volatile
        var instance: ForgeMusicService? = null
            private set

        private val _playback = MutableStateFlow(PlaybackState())
        val playback: StateFlow<PlaybackState> = _playback.asStateFlow()

        private val uiVisibleCount = AtomicInteger(0)

        fun loadDriverStateIntoFlow(ctx: Context) {
            val enabled = ForgeMusicLibrary.loadDriverModePref(ctx)
            val pct = ForgeMusicLibrary.loadDriverVolumePref(ctx)
            _playback.value = _playback.value.copy(
                driverModeEnabled = enabled,
                driverTargetVolumePct = pct
            )
        }

        fun setDriverMode(ctx: Context, enabled: Boolean) {
            val appCtx = ctx.applicationContext
            ForgeMusicLibrary.saveDriverModePref(appCtx, enabled)
            val pct = ForgeMusicLibrary.loadDriverVolumePref(appCtx)
            _playback.value = _playback.value.copy(driverModeEnabled = enabled, driverTargetVolumePct = pct)
            val inst = instance
            if (inst != null) {
                inst.applyDriverModeObserver(enabled)
                if (enabled) inst.applyTargetVolumeNow(pct)
            } else if (enabled) {
                val i = Intent(appCtx, ForgeMusicService::class.java)
                runCatching { appCtx.startService(i) }
            }
            com.forgeai.app.overlay.ForgeOverlayService.instance?.refreshDriverModeScale()
        }

        fun setDriverTargetVolume(ctx: Context, pct: Int) {
            val safe = pct.coerceIn(5, 100)
            val appCtx = ctx.applicationContext
            ForgeMusicLibrary.saveDriverVolumePref(appCtx, safe)
            _playback.value = _playback.value.copy(driverTargetVolumePct = safe)
            val inst = instance
            if (inst != null && _playback.value.driverModeEnabled) {
                inst.applyTargetVolumeNow(safe)
            } else if (_playback.value.driverModeEnabled) {
                val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val targetIdx = ((max * safe) / 100f).toInt().coerceIn(0, max)
                runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, targetIdx, 0) }
            }
        }

        fun setUiVisible(visible: Boolean) {
            val count = if (visible) {
                uiVisibleCount.incrementAndGet()
            } else {
                uiVisibleCount.decrementAndGet().coerceAtLeast(0).also {
                    uiVisibleCount.set(it)
                }
            }
            instance?.onUiVisibilityChanged(count > 0)
        }

        fun playQueue(ctx: Context, tracks: List<Track>, startIndex: Int = 0, shuffle: Boolean = false) {
            if (tracks.isEmpty()) return
            val inst = instance
            if (inst != null) {
                inst.setQueueAndPlay(tracks, startIndex, shuffle)
            } else {
                pendingQueue = tracks
                pendingStartIndex = startIndex
                pendingShuffle = shuffle
                val i = Intent(ctx.applicationContext, ForgeMusicService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    runCatching { ctx.applicationContext.startForegroundService(i) }
                } else {
                    runCatching { ctx.applicationContext.startService(i) }
                }
            }
        }

        @Volatile private var pendingQueue: List<Track>? = null
        @Volatile private var pendingStartIndex: Int = 0
        @Volatile private var pendingShuffle: Boolean = false
    }

    private var player: MediaPlayer? = null
    private var audioManager: AudioManager? = null
    private var powerManager: PowerManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private var mediaSession: MediaSession? = null
    private var noisyReceiverRegistered = false
    private var pausedByFocusLoss = false
    private var needsAudioRebuild = false
    private var consecutiveErrors = 0
    private val handler = Handler(Looper.getMainLooper())
    private var driverObserverRegistered = false
    @Volatile private var isRestoringVolume = false

    private val driverRestoreRunnable = Runnable {
        val cur = _playback.value
        if (!cur.driverModeEnabled) return@Runnable
        val am = audioManager ?: return@Runnable
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return@Runnable
        val targetIdx = ((max * cur.driverTargetVolumePct) / 100f).toInt().coerceIn(0, max)
        val nowIdx = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (nowIdx > targetIdx) {
            isRestoringVolume = true
            runCatching {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, targetIdx, 0)
            }
            handler.postDelayed({ isRestoringVolume = false }, 250L)
        }
    }

    private val driverVolumeObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            super.onChange(selfChange)
            if (isRestoringVolume || !_playback.value.driverModeEnabled) return
            scheduleDriverVolumeCheck()
        }
    }
    private var originalQueue: List<Track> = emptyList()


    private val sleepRunnable = Runnable {
        clearSleepTimer()
        pause()
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            val mp = player
            val cur = _playback.value
            val interactive = powerManager?.isInteractive != false
            if (mp != null && cur.isPlaying && uiVisibleCount.get() > 0 && interactive) {
                val pos = runCatching { mp.currentPosition.toLong() }.getOrDefault(cur.positionMs)
                _playback.value = cur.copy(positionMs = pos)
                handler.postDelayed(this, 1000L)
            }
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                pause()
            }
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                pausedByFocusLoss = false
                needsAudioRebuild = true
                pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                needsAudioRebuild = true
                if (_playback.value.isPlaying) {
                    pausedByFocusLoss = true
                    pause()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                runCatching { player?.setVolume(0.25f, 0.25f) }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                runCatching { player?.setVolume(1f, 1f) }
                if (pausedByFocusLoss) {
                    pausedByFocusLoss = false
                    resume()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        createNotificationChannel()
        initMediaSession()
        registerNoisyReceiver()

        // Restore persisted playback preferences
        val driverOn = ForgeMusicLibrary.loadDriverModePref(applicationContext)
        val driverVol = ForgeMusicLibrary.loadDriverVolumePref(applicationContext)
        _playback.value = _playback.value.copy(
            shuffle = ForgeMusicLibrary.loadShufflePref(applicationContext),
            repeatMode = ForgeMusicLibrary.loadRepeatPref(applicationContext),
            speed = ForgeMusicLibrary.loadSpeedPref(applicationContext),
            driverModeEnabled = driverOn,
            driverTargetVolumePct = driverVol
        )
        applyDriverModeObserver(driverOn)

        // Immediately enter foreground on cold start so Android 12+ never throws FGS timeout
        val pQueue = pendingQueue
        if (pQueue != null) {
            val idx = pendingStartIndex
            val sh = pendingShuffle
            pendingQueue = null
            startForegroundCompat(buildNotification())
            setQueueAndPlay(pQueue, idx, sh)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY_PAUSE -> togglePlayPause()
            ACTION_NEXT -> next()
            ACTION_PREV -> previous()
            ACTION_STOP -> stopAndDismiss()
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep music alive if actively playing; clean up if paused.
        if (!_playback.value.isPlaying) {
            stopAndDismiss()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler.removeCallbacks(tickRunnable)
        handler.removeCallbacks(sleepRunnable)
        handler.removeCallbacks(driverRestoreRunnable)
        applyDriverModeObserver(false)
        releasePlayer()
        abandonAudioFocus()
        unregisterNoisyReceiver()
        runCatching { mediaSession?.release() }
        mediaSession = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun onDriverNotificationDetected() {
        if (!_playback.value.driverModeEnabled) return
        scheduleDriverVolumeCheck()
    }

    private fun scheduleDriverVolumeCheck() {
        handler.removeCallbacks(driverRestoreRunnable)
        // Restore target volume exactly 1 second after notification / volume spike
        handler.postDelayed(driverRestoreRunnable, 1000L)
    }

    private fun applyTargetVolumeNow(pct: Int) {
        val am = audioManager ?: return
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val targetIdx = ((max * pct.coerceIn(5, 100)) / 100f).toInt().coerceIn(0, max)
        isRestoringVolume = true
        runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, targetIdx, 0) }
        handler.postDelayed({ isRestoringVolume = false }, 250L)
    }

    private fun applyDriverModeObserver(enable: Boolean) {
        if (enable && !driverObserverRegistered) {
            runCatching {
                contentResolver.registerContentObserver(
                    Settings.System.CONTENT_URI,
                    true,
                    driverVolumeObserver
                )
                driverObserverRegistered = true
            }
        } else if (!enable && driverObserverRegistered) {
            handler.removeCallbacks(driverRestoreRunnable)
            runCatching { contentResolver.unregisterContentObserver(driverVolumeObserver) }
            driverObserverRegistered = false
        }
    }

    private fun onUiVisibilityChanged(anyVisible: Boolean) {
        if (anyVisible && _playback.value.isPlaying) {
            // Sync position immediately and resume lightweight UI ticker
            val mp = player
            if (mp != null) {
                val pos = runCatching { mp.currentPosition.toLong() }.getOrDefault(_playback.value.positionMs)
                _playback.value = _playback.value.copy(positionMs = pos)
            }
            startTicker()
        } else {
            handler.removeCallbacks(tickRunnable)
        }
    }

    fun setQueueAndPlay(tracks: List<Track>, startIndex: Int = 0, shuffle: Boolean = _playback.value.shuffle) {
        if (tracks.isEmpty()) return
        consecutiveErrors = 0
        originalQueue = tracks
        val safeIdx = startIndex.coerceIn(0, tracks.lastIndex)
        val target = tracks[safeIdx]
        val finalQueue = if (shuffle && tracks.size > 1) {
            val rest = tracks.filterIndexed { i, _ -> i != safeIdx }.shuffled()
            listOf(target) + rest
        } else {
            tracks
        }
        val finalIdx = if (shuffle) 0 else safeIdx
        ForgeMusicLibrary.saveShufflePref(applicationContext, shuffle)
        _playback.value = _playback.value.copy(
            queue = finalQueue,
            queueIndex = finalIdx,
            shuffle = shuffle,
            sleepEndOfTrack = false,
            errorMessage = null
        )
        playTrackInternal(target)
    }

    fun playNextInQueue(track: Track) {
        val cur = _playback.value
        if (cur.queue.isEmpty() || cur.queueIndex < 0) {
            setQueueAndPlay(listOf(track), 0, false)
            return
        }
        val nextList = cur.queue.toMutableList()
        val insertPos = (cur.queueIndex + 1).coerceAtMost(nextList.size)
        nextList.add(insertPos, track)
        _playback.value = cur.copy(queue = nextList)
    }

    fun addToQueue(track: Track) {
        val cur = _playback.value
        if (cur.queue.isEmpty() || cur.queueIndex < 0) {
            setQueueAndPlay(listOf(track), 0, false)
            return
        }
        _playback.value = cur.copy(queue = cur.queue + track)
    }

    fun playQueueIndex(index: Int) {
        val cur = _playback.value
        if (index !in cur.queue.indices) return
        consecutiveErrors = 0
        _playback.value = cur.copy(queueIndex = index, sleepEndOfTrack = false, errorMessage = null)
        playTrackInternal(cur.queue[index])
    }

    fun removeFromQueue(index: Int) {
        val cur = _playback.value
        if (index !in cur.queue.indices) return
        val nextList = cur.queue.toMutableList()
        nextList.removeAt(index)
        if (nextList.isEmpty()) {
            stopAndDismiss()
            return
        }
        val newIdx = when {
            index < cur.queueIndex -> cur.queueIndex - 1
            index == cur.queueIndex -> index.coerceAtMost(nextList.lastIndex)
            else -> cur.queueIndex
        }
        _playback.value = cur.copy(queue = nextList, queueIndex = newIdx)
        if (index == cur.queueIndex) {
            playTrackInternal(nextList[newIdx])
        }
    }

    fun clearQueueExceptCurrent() {
        val cur = _playback.value
        val active = cur.currentTrack ?: return
        _playback.value = cur.copy(queue = listOf(active), queueIndex = 0)
    }

    fun togglePlayPause() {
        if (_playback.value.isPlaying) pause() else resume()
    }

    fun pause() {
        handler.removeCallbacks(tickRunnable)
        val mp = player
        val pos = if (mp != null) runCatching { mp.currentPosition.toLong() }.getOrDefault(_playback.value.positionMs) else _playback.value.positionMs
        runCatching { if (mp?.isPlaying == true) mp.pause() }
        _playback.value = _playback.value.copy(isPlaying = false, positionMs = pos)
        updateMediaSessionState(false, pos)
        updateNotification()
        if (audioManager?.mode != AudioManager.MODE_NORMAL) {
            needsAudioRebuild = true
        }
        stopForeground(STOP_FOREGROUND_DETACH)
    }

    fun resume() {
        val cur = _playback.value
        val track = cur.currentTrack
        val mp = player
        val inNonNormalMode = audioManager?.mode != AudioManager.MODE_NORMAL
        if (mp == null || needsAudioRebuild || inNonNormalMode) {
            if (track != null) {
                val savedPos = if (mp != null) {
                    runCatching { mp.currentPosition.toLong() }.getOrDefault(cur.positionMs)
                } else {
                    cur.positionMs
                }
                needsAudioRebuild = false
                // Rebuild fresh MediaPlayer & AudioTrack so MIUI/Android 12 never plays silently after a call
                playTrackInternal(track, startPosMs = savedPos)
            }
            return
        }
        if (!requestAudioFocus()) return
        runCatching {
            mp.setVolume(1f, 1f)
            mp.start()
            applySpeed(cur.speed)
        }
        val pos = runCatching { mp.currentPosition.toLong() }.getOrDefault(cur.positionMs)
        _playback.value = cur.copy(isPlaying = true, positionMs = pos, errorMessage = null)
        updateMediaSessionState(true, pos)
        startForegroundCompat(buildNotification())
        startTicker()
    }

    fun seekTo(positionMs: Long) {
        val mp = player ?: return
        val clamped = positionMs.coerceIn(0L, _playback.value.durationMs.coerceAtLeast(0L))
        runCatching { mp.seekTo(clamped.toInt()) }
        _playback.value = _playback.value.copy(positionMs = clamped)
        updateMediaSessionState(_playback.value.isPlaying, clamped)
    }

    fun next(fromCompletion: Boolean = false) {
        val cur = _playback.value
        if (cur.queue.isEmpty()) return

        if (fromCompletion && cur.sleepEndOfTrack) {
            clearSleepTimer()
            pause()
            seekTo(0L)
            return
        }
        if (fromCompletion && cur.repeatMode == RepeatMode.ONE) {
            seekTo(0L)
            resume()
            return
        }

        val nextIdx = cur.queueIndex + 1
        if (nextIdx < cur.queue.size) {
            _playback.value = cur.copy(queueIndex = nextIdx)
            playTrackInternal(cur.queue[nextIdx])
        } else if (cur.repeatMode == RepeatMode.ALL) {
            _playback.value = cur.copy(queueIndex = 0)
            playTrackInternal(cur.queue[0])
        } else if (fromCompletion) {
            pause()
            seekTo(0L)
        }
    }

    fun previous() {
        val cur = _playback.value
        if (cur.queue.isEmpty()) return
        val livePos = player?.let { runCatching { it.currentPosition.toLong() }.getOrNull() } ?: cur.positionMs
        if (livePos > 3000L) {
            seekTo(0L)
            return
        }
        val prevIdx = if (cur.queueIndex > 0) cur.queueIndex - 1 else cur.queue.lastIndex
        _playback.value = cur.copy(queueIndex = prevIdx)
        playTrackInternal(cur.queue[prevIdx])
    }

    fun toggleShuffle() {
        val cur = _playback.value
        val nextShuffle = !cur.shuffle
        ForgeMusicLibrary.saveShufflePref(applicationContext, nextShuffle)
        val active = cur.currentTrack
        val newQueue = if (active == null || cur.queue.size <= 1) {
            cur.queue
        } else if (nextShuffle) {
            val rest = cur.queue.filter { it.id != active.id }.shuffled()
            listOf(active) + rest
        } else {
            if (originalQueue.isNotEmpty()) originalQueue else cur.queue
        }
        val newIdx = if (active == null) -1 else newQueue.indexOfFirst { it.id == active.id }.coerceAtLeast(0)
        _playback.value = cur.copy(shuffle = nextShuffle, queue = newQueue, queueIndex = newIdx)
    }

    fun cycleRepeatMode() {
        val nextMode = _playback.value.repeatMode.next()
        ForgeMusicLibrary.saveRepeatPref(applicationContext, nextMode)
        _playback.value = _playback.value.copy(repeatMode = nextMode)
    }

    fun setSpeed(speed: Float) {
        val safe = speed.coerceIn(0.5f, 2.0f)
        ForgeMusicLibrary.saveSpeedPref(applicationContext, safe)
        _playback.value = _playback.value.copy(speed = safe)
        applySpeed(safe)
    }

    fun setSleepTimerMinutes(minutes: Int) {
        handler.removeCallbacks(sleepRunnable)
        if (minutes <= 0) {
            clearSleepTimer()
            return
        }
        val delayMs = minutes * 60_000L
        _playback.value = _playback.value.copy(
            sleepTimerEndMs = System.currentTimeMillis() + delayMs,
            sleepEndOfTrack = false
        )
        // Single one-shot delayed callback (works even with screen off, zero polling!)
        handler.postDelayed(sleepRunnable, delayMs)
    }

    fun setSleepEndOfTrack() {
        handler.removeCallbacks(sleepRunnable)
        _playback.value = _playback.value.copy(
            sleepTimerEndMs = 0L,
            sleepEndOfTrack = true
        )
    }

    fun clearSleepTimer() {
        handler.removeCallbacks(sleepRunnable)
        _playback.value = _playback.value.copy(
            sleepTimerEndMs = 0L,
            sleepEndOfTrack = false
        )
    }

    fun stopAndDismiss() {
        handler.removeCallbacks(tickRunnable)
        handler.removeCallbacks(sleepRunnable)
        releasePlayer()
        abandonAudioFocus()
        _playback.value = _playback.value.copy(
            isPlaying = false,
            positionMs = 0L,
            sleepTimerEndMs = 0L,
            sleepEndOfTrack = false,
            errorMessage = null
        )
        updateMediaSessionState(false, 0L)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun playTrackInternal(track: Track, startPosMs: Long = 0L) {
        handler.removeCallbacks(tickRunnable)
        if (!requestAudioFocus()) return

        releasePlayer()
        val mp = MediaPlayer()
        player = mp
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build()
            )
            mp.setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
            mp.setScreenOnWhilePlaying(false)
            mp.setDataSource(applicationContext, Uri.parse(track.uriString))
            mp.setOnPreparedListener { ready ->
                consecutiveErrors = 0
                val dur = ready.duration.toLong().coerceAtLeast(track.durationMs)
                val targetPos = startPosMs.coerceIn(0L, dur)
                runCatching {
                    ready.setVolume(1f, 1f)
                    if (targetPos > 0L) ready.seekTo(targetPos.toInt())
                }
                ready.start()
                applySpeed(_playback.value.speed)
                _playback.value = _playback.value.copy(
                    currentTrack = track,
                    isPlaying = true,
                    positionMs = targetPos,
                    durationMs = dur,
                    errorMessage = null
                )
                if (startPosMs == 0L) {
                    ForgeMusicLibrary.recordPlayed(applicationContext, track.id)
                }
                updateMediaSessionMetadata(track, dur)
                updateMediaSessionState(true, targetPos)
                startForegroundCompat(buildNotification())
                startTicker()
            }
            mp.setOnCompletionListener {
                next(fromCompletion = true)
            }
            mp.setOnErrorListener { _, _, _ ->
                consecutiveErrors++
                if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                    releasePlayer()
                    _playback.value = _playback.value.copy(
                        isPlaying = false,
                        errorMessage = "Skipped unreadable audio files. Tap another song."
                    )
                    updateNotification()
                    stopForeground(STOP_FOREGROUND_DETACH)
                } else {
                    next(fromCompletion = false)
                }
                true
            }
            _playback.value = _playback.value.copy(
                currentTrack = track,
                isPlaying = false,
                positionMs = 0L,
                durationMs = track.durationMs,
                errorMessage = null
            )
            mp.prepareAsync()
        } catch (_: Exception) {
            releasePlayer()
            _playback.value = _playback.value.copy(
                isPlaying = false,
                errorMessage = "Could not play \"${track.title}\"."
            )
        }
    }

    private fun applySpeed(speed: Float) {
        val mp = player ?: return
        runCatching {
            if (mp.isPlaying) {
                mp.playbackParams = PlaybackParams().setSpeed(speed.coerceIn(0.5f, 2.0f))
            }
        }
    }

    private fun releasePlayer() {
        player?.let { mp ->
            runCatching {
                if (mp.isPlaying) mp.stop()
                mp.reset()
                mp.release()
            }
        }
        player = null
    }

    private fun startTicker() {
        handler.removeCallbacks(tickRunnable)
        val interactive = powerManager?.isInteractive != false
        if (uiVisibleCount.get() > 0 && _playback.value.isPlaying && interactive) {
            handler.postDelayed(tickRunnable, 1000L)
        }
    }

    private fun requestAudioFocus(): Boolean {
        val am = audioManager ?: return true
        val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setOnAudioFocusChangeListener(focusListener)
            .setAcceptsDelayedFocusGain(true)
            .build()
            .also { focusRequest = it }
        return am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonAudioFocus() {
        focusRequest?.let { req ->
            runCatching { audioManager?.abandonAudioFocusRequest(req) }
        }
    }

    private fun registerNoisyReceiver() {
        if (noisyReceiverRegistered) return
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(noisyReceiver, filter)
            }
            noisyReceiverRegistered = true
        }
    }

    private fun unregisterNoisyReceiver() {
        if (!noisyReceiverRegistered) return
        runCatching { unregisterReceiver(noisyReceiver) }
        noisyReceiverRegistered = false
    }

    private fun initMediaSession() {
        mediaSession = MediaSession(this, "ForgeMusicSession").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = resume()
                override fun onPause() = pause()
                override fun onSkipToNext() = next()
                override fun onSkipToPrevious() = previous()
                override fun onSeekTo(pos: Long) = seekTo(pos)
                override fun onStop() = stopAndDismiss()
            })
            isActive = true
        }
    }

    private fun updateMediaSessionMetadata(track: Track, durationMs: Long) {
        mediaSession?.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, track.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, track.artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, track.album)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
                .build()
        )
    }

    private fun updateMediaSessionState(playing: Boolean, positionMs: Long) {
        val actions = AndroidPlaybackState.ACTION_PLAY or
            AndroidPlaybackState.ACTION_PAUSE or
            AndroidPlaybackState.ACTION_PLAY_PAUSE or
            AndroidPlaybackState.ACTION_SKIP_TO_NEXT or
            AndroidPlaybackState.ACTION_SKIP_TO_PREVIOUS or
            AndroidPlaybackState.ACTION_SEEK_TO or
            AndroidPlaybackState.ACTION_STOP
        val state = AndroidPlaybackState.Builder()
            .setActions(actions)
            .setState(
                if (playing) AndroidPlaybackState.STATE_PLAYING else AndroidPlaybackState.STATE_PAUSED,
                positionMs,
                if (playing) _playback.value.speed else 0f,
                SystemClock.elapsedRealtime()
            )
            .build()
        mediaSession?.setPlaybackState(state)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "FORGE Music Playback",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Lightweight offline music playback controls"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(ch)
        }
    }

    private fun actionPendingIntent(action: String, requestCode: Int): PendingIntent {
        val i = Intent(this, ForgeMusicService::class.java).setAction(action)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getService(this, requestCode, i, flags)
    }

    private fun buildNotification(): Notification {
        val cur = _playback.value
        val track = cur.currentTrack
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val playPauseIcon = if (cur.isPlaying) {
            android.R.drawable.ic_media_pause
        } else {
            android.R.drawable.ic_media_play
        }
        val playPauseLabel = if (cur.isPlaying) "Pause" else "Play"

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        builder
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(track?.title ?: "FORGE Music")
            .setContentText(track?.artist ?: "Offline Player")
            .setContentIntent(contentPi)
            .setOngoing(cur.isPlaying)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_media_previous,
                    "Previous",
                    actionPendingIntent(ACTION_PREV, 1)
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    playPauseIcon,
                    playPauseLabel,
                    actionPendingIntent(ACTION_PLAY_PAUSE, 2)
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_media_next,
                    "Next",
                    actionPendingIntent(ACTION_NEXT, 3)
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "Close",
                    actionPendingIntent(ACTION_STOP, 4)
                ).build()
            )

        val style = Notification.MediaStyle()
            .setShowActionsInCompactView(0, 1, 2)
        mediaSession?.sessionToken?.let { style.setMediaSession(it) }
        builder.style = style

        return builder.build()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIFICATION_ID, buildNotification())
    }
}
