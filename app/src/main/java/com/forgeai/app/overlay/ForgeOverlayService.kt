package com.forgeai.app.overlay

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.Manifest
import android.content.pm.PackageManager
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.view.animation.OvershootInterpolator
import android.view.animation.AccelerateInterpolator
import android.graphics.Paint
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.text.method.ScrollingMovementMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.forgeai.app.MainActivity
import android.view.animation.DecelerateInterpolator
import com.forgeai.app.core.ForgeContextEye
import com.forgeai.app.core.ForgeMemoryVault
import com.forgeai.app.core.ForgeNative
import com.forgeai.app.core.TokenCallback
import com.forgeai.app.music.ForgeMusicLibrary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

class ForgeOverlayService : Service() {

    companion object {
        const val ACTION_START_BUBBLE = "com.forgeai.app.overlay.START_BUBBLE"
        const val ACTION_WAKE_HUD = "com.forgeai.app.overlay.WAKE_HUD"
        const val ACTION_STOP = "com.forgeai.app.overlay.STOP"
        const val DEFAULT_HUD_VOICE = "Ide-ide-x-ide-network"
        val ALLOWED_HUD_VOICES = listOf(
            "Ja-jp-x-htm-network",
            "En-us-x-tpx-network",
            "En-us-x-iom-local",
            "En-gb-x-gbb-lokal",
            "Ide-ide-x-ide-network"
        )

        fun resolveTtsVoice(tts: TextToSpeech, label: String): android.speech.tts.Voice? {
            val voices = runCatching { tts.voices }.getOrNull() ?: return null
            val target = label.trim().lowercase(Locale.US)
            val altLocal = target.replace("lokal", "local")
            val altId = target.replace("ide-ide-x-ide", "id-id-x-ide")
            return voices.firstOrNull { it.name.lowercase(Locale.US) == target }
                ?: voices.firstOrNull { it.name.lowercase(Locale.US) == altLocal }
                ?: voices.firstOrNull { it.name.lowercase(Locale.US) == altId }
                ?: voices.firstOrNull { it.name.lowercase(Locale.US).startsWith(altId.substringBefore("-network")) }
                ?: if (target.startsWith("ide-ide")) voices.firstOrNull { it.locale.language == "id" } else null
        }

        private const val CHANNEL_ID = "forge_hud_channel"
        private const val NOTIF_ID = 7320

        private const val DOUBLE_TAP_MS = 320L
        private const val HOLD_THRESHOLD_MS = 220L

        /** Shared handoff state when a long HUD reply hits the screen border and continues in Chat. */
        val handoffConvId = MutableStateFlow<String?>(null)
        val handoffLiveText = MutableStateFlow("")
        val handoffFinishedTick = MutableStateFlow(0L)

        fun startBubble(ctx: Context) {
            val i = Intent(ctx, ForgeOverlayService::class.java).apply { action = ACTION_START_BUBBLE }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }

        fun wakeHud(ctx: Context) {
            val i = Intent(ctx, ForgeOverlayService::class.java).apply { action = ACTION_WAKE_HUD }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }

        @Volatile
        var instance: ForgeOverlayService? = null
            private set

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, ForgeOverlayService::class.java))
        }
    }

    private lateinit var windowManager: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var bubbleView: View? = null
    private var hudView: View? = null
    private var hudTextStack: LinearLayout? = null
    private var hudStatusText: TextView? = null
    private var handedOffToChat = false
    private var maxHudBodyHeightPx = 0
    private var baseHudTopMarginPx = 0
    private var hudBodyText: EditText? = null
    private var orbGlowView: View? = null
    private var orbCoreView: View? = null
    private var hudOrbContainerView: View? = null
    private var isDismissingHud = false
    private var thinkingDotCount = 0
    private var thinkingDotsActive = false
    private val thinkingDotsRunnable = object : Runnable {
        override fun run() {
            if (!thinkingDotsActive || handedOffToChat) return
            thinkingDotCount = (thinkingDotCount + 1).coerceAtMost(600)
            val dots = (1..thinkingDotCount).joinToString(" ") { "." }
            hudStatusText?.text = ""
            hudBodyText?.setText(dots)
            mainHandler.postDelayed(this, 380L)
        }
    }
    private enum class OrbState { IDLE, LISTENING, PROCESSING, GENERATING, ERROR }

    private var orbPulseAnimator: ObjectAnimator? = null
    private var currentOrbState: OrbState = OrbState.IDLE
    private var lastRenderedBody: String = ""
    private var lastRenderedStatus: String = ""
    private val memoryVault by lazy { ForgeMemoryVault(applicationContext) }

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var voiceEnabled = true
    private var hudVoiceToggleView: TextView? = null
    private var hudParams: WindowManager.LayoutParams? = null
    private var hudKeyboardBtn: TextView? = null
    private var isKeyboardOpen = false
    private var spokenUpTo = 0
    private var lastSpeakFlushMs = 0L
    private var speechRecognizer: SpeechRecognizer? = null
    private var isListening = false
    private var isPushToTalkActive = false
    private var isContinuousMode = false
    private var isGenerating = false
    private var overlayConvId: String? = null
    private var lastUserQuery: String = "" 
    private var lastOrbTapUpMs = 0L
    private var lastBubbleY = -1
    private var holdStartRunnable: Runnable? = null

    private val idleUnloadDelayMs = 5 * 60 * 1000L
    private val idleUnloadRunnable = Runnable {
        if (!isGenerating && ForgeNative.isLoaded) {
            serviceScope.launch {
                ForgeNative.nativeUnloadModel()
            }
        }
    }

    /** Optional hook for plugging in an offline wake-word engine (e.g. openWakeWord / Sherpa-ONNX). */
    interface WakeWordListener {
        fun start(onWake: () -> Unit)
        fun stop()
    }

    private fun buildHudSystemPrompt(): String {
        val base = "Speak like a warm, helpful friend. Reply in 1 short, natural sentence (max 15-20 words). Plain text only — no markdown, no asterisks, no bullet lists."
        val summary = runCatching { memoryVault.buildCoreSystemSummary() }.getOrDefault("")
        return if (summary.isEmpty()) base
        else "$base\n\nRemember about the user:\n$summary"
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun isDriverMode(): Boolean = ForgeMusicLibrary.loadDriverModePref(this)

    private fun currentBubbleSizePx(): Int = if (isDriverMode()) dp(112) else dp(56)

    fun refreshDriverModeScale() {
        mainHandler.post {
            when {
                bubbleView != null -> {
                    removeBubble()
                    showBubble()
                }
                hudView != null -> {
                    val savedStatus = hudStatusText?.text?.toString().orEmpty()
                    val savedBody = hudBodyText?.text?.toString().orEmpty()
                    removeHud()
                    showHudAndGreet()
                    updateHud(savedStatus, savedBody)
                }
            }
        }
    }

    fun applySavedVoice() {
        val t = tts ?: return
        val prefs = getSharedPreferences("forge_overlay_prefs", Context.MODE_PRIVATE)
        val rawSaved = prefs.getString("voice_name", DEFAULT_HUD_VOICE).orEmpty()
        val selected = if (ALLOWED_HUD_VOICES.any { it.equals(rawSaved, ignoreCase = true) }) rawSaved else DEFAULT_HUD_VOICE
        val rate = prefs.getFloat("voice_rate", 1.0f).coerceIn(0.6f, 2.0f)
        val pitch = prefs.getFloat("voice_pitch", 1.0f).coerceIn(0.6f, 1.6f)
        runCatching { t.setSpeechRate(rate) }
        runCatching { t.setPitch(pitch) }
        val match = resolveTtsVoice(t, selected)
        if (match != null) {
            runCatching { t.voice = match }
        } else if (selected.lowercase(Locale.US).startsWith("ide-ide")) {
            runCatching { t.language = Locale("id", "ID") }
        } else if (selected.lowercase(Locale.US).startsWith("ja-jp")) {
            runCatching { t.language = Locale.JAPAN }
        } else if (selected.lowercase(Locale.US).startsWith("en-gb")) {
            runCatching { t.language = Locale.UK }
        } else {
            runCatching { t.language = Locale.US }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        voiceEnabled = getSharedPreferences("forge_overlay_prefs", Context.MODE_PRIVATE)
            .getBoolean("voice_enabled", true)
        startForeground(NOTIF_ID, buildNotification())
        tts = TextToSpeech(this) { status ->
            ttsReady = (status == TextToSpeech.SUCCESS)
            if (ttsReady) {
                applySavedVoice()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_WAKE_HUD -> showHudAndGreet()
            else -> showBubble()
        }
        return START_STICKY
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun overlayType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "FORGE Floating HUD",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
        val wakeIntent = Intent(this, ForgeOverlayService::class.java).apply { action = ACTION_WAKE_HUD }
        val wakePi = PendingIntent.getService(
            this, 1, wakeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openAppIntent = Intent(this, MainActivity::class.java)
        val openPi = PendingIntent.getActivity(
            this, 2, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("FORGE HUD Ready")
            .setContentText("Tap the edge bubble to talk.")
            .setContentIntent(wakePi)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_view, "Open App", openPi
                ).build()
            )
            .build()
    }

    /**
     * Hidden state: a light-blue 20%-opacity circle with NO letter,
     * tucked halfway off the right screen edge so only half is visible.
     */
    private fun showBubble() {
        removeHud()
        if (bubbleView != null) return

        val size = currentBubbleSizePx()
        val bubble = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#3381D4FA")) // light blue, 20% opacity
                setStroke(dp(1), Color.parseColor("#33B3E5FC"))
            }
        }

        val params = WindowManager.LayoutParams(
            size,
            size,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = -(size / 2) // Hide half the circle off the right edge
            y = if (lastBubbleY >= 0) lastBubbleY else {
                val saved = getSharedPreferences("forge_overlay_prefs", Context.MODE_PRIVATE)
                    .getInt("bubble_y", dp(240))
                lastBubbleY = saved
                saved
            }
        }

        var startY = 0
        var touchY = 0f
        var moved = false

        bubble.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startY = params.y
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dy) > dp(6)) {
                        moved = true
                        val maxY = (resources.displayMetrics.heightPixels - dp(120)).coerceAtLeast(dp(120))
                        params.y = (startY + dy).coerceIn(dp(64), maxY)
                        lastBubbleY = params.y
                        runCatching { windowManager.updateViewLayout(bubble, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        getSharedPreferences("forge_overlay_prefs", Context.MODE_PRIVATE)
                            .edit().putInt("bubble_y", params.y).apply()
                    } else {
                        showHudAndGreet()
                    }
                    true
                }
                else -> false
            }
        }

        windowManager.addView(bubble, params)
        bubbleView = bubble
    }

    private fun removeBubble() {
        bubbleView?.let {
            runCatching { windowManager.removeView(it) }
            bubbleView = null
        }
    }

    private fun startThinkingDots() {
        mainHandler.post {
            thinkingDotCount = 0
            thinkingDotsActive = true
            mainHandler.removeCallbacks(thinkingDotsRunnable)
            mainHandler.post(thinkingDotsRunnable)
        }
    }

    private fun stopThinkingDots() {
        thinkingDotsActive = false
        mainHandler.removeCallbacks(thinkingDotsRunnable)
    }

    private fun showBurstRingAt(anchorY: Int) {
        val ringSize = dp(160)
        val ringView = object : View(this) {
            var frac = 0f
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = Color.parseColor("#B3E5FC")
            }
            override fun onDraw(canvas: Canvas) {
                val cx = width / 2f
                val cy = height / 2f
                val r = dp(14) + frac * (dp(64))
                paint.strokeWidth = (dp(6) * (1f - frac)).coerceAtLeast(1f)
                paint.alpha = ((1f - frac) * 210f).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, cy, r, paint)
            }
        }
        val params = WindowManager.LayoutParams(
            ringSize,
            ringSize,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = -(ringSize / 2)
            y = anchorY - (ringSize / 2) + (currentBubbleSizePx() / 2)
        }
        runCatching { windowManager.addView(ringView, params) }
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 280L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                ringView.frac = anim.animatedValue as Float
                ringView.invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    runCatching { windowManager.removeView(ringView) }
                }
            })
            start()
        }
    }

    private fun playBubbleBurstAndOpen(bubble: View) {
        val anchorY = if (lastBubbleY >= 0) lastBubbleY else dp(240)
        showBurstRingAt(anchorY)
        bubble.animate()
            .scaleX(1.55f)
            .scaleY(1.55f)
            .alpha(0f)
            .setDuration(140L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                showHudAndGreet()
            }
            .start()
    }

    private fun wobbleBubbleIn() {
        val b = bubbleView ?: return
        b.scaleX = 0.55f
        b.scaleY = 1.35f
        b.alpha = 0.4f
        b.animate()
            .scaleX(1.18f)
            .scaleY(0.86f)
            .alpha(1f)
            .setDuration(130L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                b.animate()
                    .scaleX(0.94f)
                    .scaleY(1.06f)
                    .setDuration(110L)
                    .withEndAction {
                        b.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(120L)
                            .setInterpolator(OvershootInterpolator(1.2f))
                            .start()
                    }
                    .start()
            }
            .start()
    }

    /**
     * Expanded state:
     * - Plain floating text (no card bubble, no header, no X button)
     * - Tap anywhere outside the glowing white orb to dismiss back into the half-circle
     * - Glowing white orb in lower-middle: Hold = Push-to-Talk, Double-tap = Continuous listen
     */
    private fun showHudAndGreet() {
        mainHandler.removeCallbacks(idleUnloadRunnable)
        removeBubble()

        if (hudView == null) {
            val root = FrameLayout(this).apply {
                setBackgroundColor(Color.TRANSPARENT)
                isClickable = true
                setOnClickListener { dismissHudToBubble() }
            }

            // Floating text block — NO background card, NO "FORGE" header, NO X button
            val textStack = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(28), 0, dp(28), 0)
            }

            val status = TextView(this).apply {
                text = ""
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#CCF1F5F9"))
                setShadowLayer(8f, 0f, 2f, Color.parseColor("#CC000000"))
                setPadding(0, 0, 0, dp(8))
            }

            val body = EditText(this).apply {
                setText("")
                hint = "Type command or message..."
                setHintTextColor(Color.parseColor("#88CBD5E1"))
                textSize = 18f
                gravity = Gravity.CENTER_HORIZONTAL
                setTextColor(Color.WHITE)
                setShadowLayer(12f, 0f, 2f, Color.parseColor("#E6000000"))
                background = null
                setPadding(0, 0, 0, 0)
                setSingleLine(false)
                setHorizontallyScrolling(false)
                maxLines = 40
                setRawInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
                imeOptions = EditorInfo.IME_ACTION_SEND
                isVerticalScrollBarEnabled = false
                isCursorVisible = false
                setTextIsSelectable(true)
                setOnEditorActionListener { _, actionId, _ ->
                    if (actionId == EditorInfo.IME_ACTION_SEND) {
                        submitTypedHudText()
                        true
                    } else false
                }
                setOnTouchListener { _, event ->
                    if (event.action == MotionEvent.ACTION_DOWN) {
                        val rootV = hudView
                        val p = hudParams
                        if (rootV != null && p != null && (p.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0) {
                            p.flags = p.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
                            runCatching { windowManager.updateViewLayout(rootV, p) }
                        }
                    }
                    false
                }
            }

            textStack.addView(status)
            textStack.addView(body)

            val screenH = resources.displayMetrics.heightPixels
            val anchorY = if (lastBubbleY >= 0) lastBubbleY else {
                getSharedPreferences("forge_overlay_prefs", Context.MODE_PRIVATE)
                    .getInt("bubble_y", dp(240))
            }
            val topBorder = dp(86)
            val bottomBorder = dp(188)
            val safeTop = anchorY.coerceIn(topBorder, (screenH - bottomBorder - dp(120)).coerceAtLeast(topBorder))
            baseHudTopMarginPx = safeTop
            maxHudBodyHeightPx = (screenH - topBorder - bottomBorder - dp(36)).coerceAtLeast(dp(180))
            val textParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = safeTop
                bottomMargin = bottomBorder
            }
            root.addView(textStack, textParams)
            hudTextStack = textStack

            // Glowing white floating mic orb in lower-middle screen (2x bigger in Driver Mode)
            val driverOn = isDriverMode()
            val orbContainerSize = if (driverOn) dp(256) else dp(128)
            val orbContainer = FrameLayout(this).apply {
                isClickable = true
            }

            val glow = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    gradientType = GradientDrawable.RADIAL_GRADIENT
                    gradientRadius = (orbContainerSize / 2).toFloat()
                    colors = intArrayOf(
                        Color.parseColor("#B3FFFFFF"),
                        Color.parseColor("#44FFFFFF"),
                        Color.parseColor("#00FFFFFF")
                    )
                }
                alpha = 0.75f
            }
            val glowParams = FrameLayout.LayoutParams(
                orbContainerSize, orbContainerSize, Gravity.CENTER
            )

            val coreSize = if (driverOn) dp(116) else dp(58)
            val core = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#F5FFFFFF"))
                }
                elevation = dp(10).toFloat()
            }
            val coreParams = FrameLayout.LayoutParams(
                coreSize, coreSize, Gravity.CENTER
            )

            orbContainer.addView(glow, glowParams)
            orbContainer.addView(core, coreParams)

            // Hold = Push-to-Talk | Double-tap = Continuous hands-free listen
            orbContainer.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        val now = System.currentTimeMillis()
                        if (now - lastOrbTapUpMs <= DOUBLE_TAP_MS) {
                            // Double-tap -> continuous listening until finished speaking
                            cancelPendingHold()
                            lastOrbTapUpMs = 0L
                            isContinuousMode = true
                            isPushToTalkActive = false
                            startListening(continuous = true)
                        } else {
                            // Schedule Push-to-Talk if user keeps holding past threshold
                            cancelPendingHold()
                            val r = Runnable {
                                isPushToTalkActive = true
                                isContinuousMode = false
                                startListening(continuous = false)
                            }
                            holdStartRunnable = r
                            mainHandler.postDelayed(r, HOLD_THRESHOLD_MS)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val wasHoldPending = holdStartRunnable != null
                        cancelPendingHold()
                        if (isPushToTalkActive) {
                            // Released Push-to-Talk -> finalize speech immediately
                            isPushToTalkActive = false
                            finishListeningForResult()
                        } else if (wasHoldPending) {
                            // Short tap
                            if (isListening && isContinuousMode) {
                                isContinuousMode = false
                                stopListening()
                                updateHud("", hudBodyText?.text?.toString().orEmpty())
                            } else {
                                lastOrbTapUpMs = System.currentTimeMillis()
                            }
                        }
                        true
                    }
                    else -> false
                }
            }

            val orbBottomMargin = if (driverOn) dp(16) else dp(52)
            val orbParams = FrameLayout.LayoutParams(
                orbContainerSize,
                orbContainerSize,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = orbBottomMargin
            }
            root.addView(orbContainer, orbParams)

            // Smooth transparent square keyboard button beside the white voice circle (70% of core size)
            val kbSize = (coreSize * 0.70f).toInt()
            val kbBtn = TextView(this).apply {
                text = "⌨"
                textSize = 18f
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#E6FFFFFF"))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor("#33FFFFFF"))
                    setStroke(dp(1), Color.parseColor("#55FFFFFF"))
                }
                setOnClickListener { toggleHudKeyboard() }
            }
            val kbParams = FrameLayout.LayoutParams(
                kbSize,
                kbSize,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                leftMargin = (coreSize / 2) + (kbSize / 2) + dp(20)
                bottomMargin = orbBottomMargin + (orbContainerSize - kbSize) / 2
            }
            root.addView(kbBtn, kbParams)
            hudKeyboardBtn = kbBtn

            // Minimal floating Voice On/Off switch in top-right corner
            val voiceToggle = TextView(this).apply {
                text = if (voiceEnabled) "Voice: ON" else "Voice: OFF"
                textSize = 12f
                setTextColor(
                    if (voiceEnabled) Color.parseColor("#E6FFFFFF")
                    else Color.parseColor("#99CBD5E1")
                )
                setShadowLayer(8f, 0f, 2f, Color.parseColor("#CC000000"))
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(
                        if (voiceEnabled) Color.parseColor("#4481D4FA")
                        else Color.parseColor("#331E293B")
                    )
                    setStroke(dp(1), Color.parseColor("#44FFFFFF"))
                }
                setOnClickListener {
                    voiceEnabled = !voiceEnabled
                    getSharedPreferences("forge_overlay_prefs", Context.MODE_PRIVATE)
                        .edit().putBoolean("voice_enabled", voiceEnabled).apply()
                    if (!voiceEnabled) runCatching { tts?.stop() }
                    updateVoiceToggleVisual()
                }
            }
            val toggleParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(46)
                marginEnd = dp(18)
            }
            root.addView(voiceToggle, toggleParams)
            hudVoiceToggleView = voiceToggle

            // Minimal floating Copy button next to Voice toggle
            val copyPill = TextView(this).apply {
                text = "Copy"
                textSize = 12f
                setTextColor(Color.parseColor("#E6FFFFFF"))
                setShadowLayer(8f, 0f, 2f, Color.parseColor("#CC000000"))
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(Color.parseColor("#331E293B"))
                    setStroke(dp(1), Color.parseColor("#44FFFFFF"))
                }
                setOnClickListener {
                    val txt = hudBodyText?.text?.toString()?.trim().orEmpty()
                    if (txt.isNotEmpty()) {
                        val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cb.setPrimaryClip(ClipData.newPlainText("FORGE", txt))
                        val prev = hudStatusText?.text?.toString().orEmpty()
                        hudStatusText?.text = "Copied!"
                        mainHandler.postDelayed({
                            if (hudStatusText?.text?.toString() == "Copied!") {
                                hudStatusText?.text = prev
                            }
                        }, 1200L)
                    }
                }
            }
            val copyParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(46)
                marginEnd = dp(112)
            }
            root.addView(copyPill, copyParams)

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }

            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            windowManager.addView(root, params)
            hudParams = params
            hudView = root
            hudStatusText = status
            hudBodyText = body
            orbGlowView = glow
            orbCoreView = core
            hudOrbContainerView = orbContainer

            // Animations removed: instant HUD appearance
            textStack.alpha = 1f
            orbContainer.alpha = 1f
        }

        updateHud("", "Yes sir?")
        setOrbListeningVisual(false)
        speak("Yes sir?")
    }

    private fun cancelPendingHold() {
        holdStartRunnable?.let { mainHandler.removeCallbacks(it) }
        holdStartRunnable = null
    }

    private fun animationsEnabled(): Boolean {
        return runCatching {
            Settings.Global.getFloat(
                contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            ) > 0f
        }.getOrDefault(true)
    }

    private fun setOrbState(state: OrbState) {
        mainHandler.post {
            val glow = orbGlowView ?: return@post
            if (currentOrbState == state && orbPulseAnimator != null) return@post
            currentOrbState = state
            orbPulseAnimator?.cancel()
            orbPulseAnimator = null

            if (!animationsEnabled()) {
                glow.scaleX = 1f
                glow.scaleY = 1f
                glow.alpha = when (state) {
                    OrbState.LISTENING -> 1f
                    OrbState.GENERATING, OrbState.PROCESSING -> 0.9f
                    OrbState.ERROR -> 0.55f
                    OrbState.IDLE -> 0.72f
                }
                return@post
            }

            when (state) {
                OrbState.IDLE -> {
                    val al = PropertyValuesHolder.ofFloat(View.ALPHA, 0.62f, 0.80f)
                    orbPulseAnimator = ObjectAnimator.ofPropertyValuesHolder(glow, al).apply {
                        duration = 2600L
                        repeatMode = ValueAnimator.REVERSE
                        repeatCount = ValueAnimator.INFINITE
                        start()
                    }
                }
                OrbState.LISTENING -> {
                    val sx = PropertyValuesHolder.ofFloat(View.SCALE_X, 0.94f, 1.24f)
                    val sy = PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.94f, 1.24f)
                    val al = PropertyValuesHolder.ofFloat(View.ALPHA, 0.72f, 1f)
                    orbPulseAnimator = ObjectAnimator.ofPropertyValuesHolder(glow, sx, sy, al).apply {
                        duration = 650L
                        repeatMode = ValueAnimator.REVERSE
                        repeatCount = ValueAnimator.INFINITE
                        start()
                    }
                }
                OrbState.PROCESSING -> {
                    val al = PropertyValuesHolder.ofFloat(View.ALPHA, 0.45f, 0.95f)
                    orbPulseAnimator = ObjectAnimator.ofPropertyValuesHolder(glow, al).apply {
                        duration = 420L
                        repeatMode = ValueAnimator.REVERSE
                        repeatCount = ValueAnimator.INFINITE
                        start()
                    }
                }
                OrbState.GENERATING -> {
                    val sx = PropertyValuesHolder.ofFloat(View.SCALE_X, 0.97f, 1.08f)
                    val sy = PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.97f, 1.08f)
                    val al = PropertyValuesHolder.ofFloat(View.ALPHA, 0.75f, 0.96f)
                    orbPulseAnimator = ObjectAnimator.ofPropertyValuesHolder(glow, sx, sy, al).apply {
                        duration = 900L
                        repeatMode = ValueAnimator.REVERSE
                        repeatCount = ValueAnimator.INFINITE
                        start()
                    }
                }
                OrbState.ERROR -> {
                    glow.alpha = 0.45f
                    glow.alpha = 0.75f
                }
            }
        }
    }

    private fun setOrbListeningVisual(active: Boolean) {
        setOrbState(if (active) OrbState.LISTENING else OrbState.IDLE)
    }

    private fun dismissHudToBubble() {
        if (isDismissingHud) return
        isDismissingHud = true
        stopThinkingDots()
        cancelPendingHold()
        stopListening()
        runCatching { tts?.stop() }
        if (isGenerating && ForgeNative.isLoaded) {
            ForgeNative.nativeStopGeneration()
        }
        removeHud()
        showBubble()
        isDismissingHud = false
    }

    private fun toggleHudKeyboard() {
        if (isKeyboardOpen) {
            hideHudKeyboard()
        } else {
            stopListening()
            runCatching { tts?.stop() }
            val root = hudView ?: return
            val p = hudParams ?: return
            val et = hudBodyText ?: return
            isKeyboardOpen = true
            p.flags = p.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            runCatching { windowManager.updateViewLayout(root, p) }
            hudStatusText?.text = "Type and tap Send"
            et.setText("")
            et.isCursorVisible = true
            et.requestFocus()
            mainHandler.postDelayed({
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(et, InputMethodManager.SHOW_IMPLICIT)
            }, 80L)
        }
    }

    private fun hideHudKeyboard() {
        isKeyboardOpen = false
        val et = hudBodyText
        if (et != null) {
            et.isCursorVisible = false
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(et.windowToken, 0)
        }
        val root = hudView ?: return
        val p = hudParams ?: return
        p.flags = p.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        runCatching { windowManager.updateViewLayout(root, p) }
    }

    private fun submitTypedHudText() {
        val text = hudBodyText?.text?.toString()?.trim().orEmpty()
        hideHudKeyboard()
        if (text.isNotEmpty()) {
            handleSpokenCommand(text)
        } else {
            updateHud("", "Yes sir?")
        }
    }

    private fun removeHud() {
        cancelPendingHold()
        orbPulseAnimator?.cancel()
        orbPulseAnimator = null
        hudView?.let {
            runCatching { windowManager.removeView(it) }
            hudView = null
            hudTextStack = null
            hudStatusText = null
            hudBodyText = null
            orbGlowView = null
            orbCoreView = null
            hudOrbContainerView = null
            hudVoiceToggleView = null
            hudParams = null
            hudKeyboardBtn = null
            lastRenderedBody = ""
            lastRenderedStatus = ""
            currentOrbState = OrbState.IDLE
            isKeyboardOpen = false
        }
    }

    private fun formatHudDisplayText(raw: String): String {
        if (!raw.contains('*') && !raw.contains('`') && !raw.contains('#')) return raw
        return raw.lines().joinToString("\n") { line ->
            val t = line.trimStart()
            when {
                t.startsWith("### ") -> t.removePrefix("### ")
                t.startsWith("## ") -> t.removePrefix("## ")
                t.startsWith("# ") -> t.removePrefix("# ")
                t.startsWith("* ") -> "• " + t.removePrefix("* ")
                else -> line
            }.replace("**", "").replace("`", "").replace("*", "")
        }
    }

    private fun updateHud(status: String, body: String) {
        mainHandler.post {
            if (handedOffToChat) return@post
            if (status != lastRenderedStatus) {
                lastRenderedStatus = status
                hudStatusText?.text = status
            }
            val et = hudBodyText ?: return@post
            val display = formatHudDisplayText(body)
            if (display != lastRenderedBody) {
                val wasEmpty = lastRenderedBody.isEmpty() || lastRenderedBody == "Yes sir?"
                lastRenderedBody = display
                et.setText(display)
                // Gentle fade-in only when a new response starts (zero per-token animation cost)
                if (wasEmpty && display.isNotEmpty() && animationsEnabled()) {
                    et.alpha = 0.72f
                    et.alpha = 1f
                }
            }

            // Keep text inside safe screen borders (top 86dp .. bottom 188dp above orb)
            // Use 8dp hysteresis to avoid layout thrashing on every streamed line
            val stack = hudTextStack
            val lp = stack?.layoutParams as? FrameLayout.LayoutParams
            val layout = et.layout
            if (stack != null && lp != null && layout != null) {
                val screenH = resources.displayMetrics.heightPixels
                val topBorder = dp(86)
                val bottomBorder = dp(188)
                val neededH = layout.height + dp(32)
                val availableBelowBase = screenH - baseHudTopMarginPx - bottomBorder
                val targetTop = if (neededH > availableBelowBase) {
                    (screenH - bottomBorder - neededH).coerceAtLeast(topBorder)
                } else {
                    baseHudTopMarginPx
                }
                if (abs(lp.topMargin - targetTop) >= dp(8)) {
                    lp.topMargin = targetTop
                    stack.layoutParams = lp
                }

                // If reply hits the full safe screen border during generation -> open Forge Chat & finish writing there
                if (isGenerating && maxHudBodyHeightPx > 0 && layout.height > maxHudBodyHeightPx) {
                    handoffToForgeChat(display)
                }
            }
        }
    }

    private fun handoffToForgeChat(currentText: String) {
        if (handedOffToChat) return
        handedOffToChat = true
        val cid = overlayConvId
        handoffLiveText.value = currentText
        handoffConvId.value = cid
        removeHud()
        showBubble()
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        runCatching { startActivity(intent) }
    }

    private fun updateVoiceToggleVisual() {
        mainHandler.post {
            val tv = hudVoiceToggleView ?: return@post
            tv.text = if (voiceEnabled) "Voice: ON" else "Voice: OFF"
            tv.setTextColor(
                if (voiceEnabled) Color.parseColor("#E6FFFFFF")
                else Color.parseColor("#99CBD5E1")
            )
            tv.background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(
                    if (voiceEnabled) Color.parseColor("#4481D4FA")
                    else Color.parseColor("#331E293B")
                )
                setStroke(dp(1), Color.parseColor("#44FFFFFF"))
            }
        }
    }

    private fun speak(text: String) {
        if (voiceEnabled && ttsReady && text.isNotBlank()) {
            tts?.speak(cleanForSpeech(text), TextToSpeech.QUEUE_FLUSH, null, "forge_hud_tts")
        }
    }

    private fun speakQueued(text: String, flushFirst: Boolean) {
        if (!voiceEnabled || !ttsReady) return
        val clean = cleanForSpeech(text)
        if (clean.isBlank()) return
        val mode = if (flushFirst) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        tts?.speak(clean, mode, null, "forge_hud_${System.nanoTime()}")
    }

    private fun cleanForSpeech(raw: String): String {
        return raw
            .replace("**", "")
            .replace("*", "")
            .replace("`", "")
            .replace("#", "")
            .replace("\n", " ")
            .trim()
    }

    private fun maybeFlushStreamingSpeech(fullCleanText: String, isFinal: Boolean) {
        if (!voiceEnabled || !ttsReady) return
        if (fullCleanText.length <= spokenUpTo) return
        val pending = fullCleanText.substring(spokenUpTo)
        val now = System.currentTimeMillis()

        val flushEnd = if (isFinal) {
            pending.length
        } else {
            // Speak on clause/sentence punctuation immediately, or after ~4 words / 450ms
            val punctIdx = pending.indexOfLast { it == '.' || it == '!' || it == '?' || it == ',' || it == ';' || it == '\n' }
            if (punctIdx >= 0 && pending.substring(0, punctIdx + 1).trim().isNotEmpty()) {
                punctIdx + 1
            } else {
                val words = pending.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                val lastSpace = pending.lastIndexOf(' ')
                if (lastSpace > 0 && words.size >= 4 && (now - lastSpeakFlushMs >= 450L || lastSpeakFlushMs == 0L)) {
                    lastSpace + 1
                } else {
                    -1
                }
            }
        }

        if (flushEnd > 0) {
            val chunk = pending.substring(0, flushEnd).trim()
            val isFirstChunk = (spokenUpTo == 0)
            spokenUpTo += flushEnd
            lastSpeakFlushMs = now
            if (chunk.isNotEmpty()) {
                speakQueued(chunk, flushFirst = isFirstChunk)
            }
        }
    }

    private fun speechErrorText(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "Mic audio error — try again"
        SpeechRecognizer.ERROR_CLIENT -> "Speech client busy — try again"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Allow Microphone permission for FORGE AI"
        SpeechRecognizer.ERROR_NETWORK -> "No network for voice recognition"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Voice network timeout"
        SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch any words — speak closer"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Voice service busy — wait a moment"
        SpeechRecognizer.ERROR_SERVER -> "Voice server error"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard — try again"
        else -> "Voice error ($code)"
    }

    private fun startListening(continuous: Boolean) {
        // Stop TTS immediately so the speaker doesn't block the microphone
        runCatching { tts?.stop() }
        stopListening()

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            updateHud("Permission needed", "Allow Microphone permission in Android App Settings.")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            updateHud("Error", "Speech recognition unavailable on this device.")
            return
        }

        mainHandler.post {
            val sr = runCatching { SpeechRecognizer.createSpeechRecognizer(this) }.getOrNull()
            if (sr == null) {
                updateHud("Error", "Could not start SpeechRecognizer.")
                return@post
            }
            speechRecognizer = sr
            isListening = true
            isContinuousMode = continuous
            isPushToTalkActive = !continuous
            setOrbListeningVisual(true)
            updateHud(
                if (continuous) "Listening (hands-free)..." else "Listening (release to send)...",
                ""
            )

            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    setOrbListeningVisual(true)
                    updateHud(
                        if (isContinuousMode) "Speak now (hands-free)..." else "Speak now...",
                        ""
                    )
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    setOrbListeningVisual(false)
                    updateHud("Processing...", hudBodyText?.text?.toString().orEmpty())
                }
                override fun onError(error: Int) {
                    isListening = false
                    isContinuousMode = false
                    isPushToTalkActive = false
                    setOrbListeningVisual(false)
                    updateHud("", speechErrorText(error))
                }
            override fun onResults(results: Bundle?) {
                isListening = false
                isContinuousMode = false
                isPushToTalkActive = false
                setOrbListeningVisual(false)
                val spoken = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                if (spoken.isNullOrEmpty()) {
                    updateHud("", "Didn't catch that.")
                    return
                }
                handleSpokenCommand(spoken)
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                if (!partial.isNullOrBlank()) {
                    updateHud(
                        if (isContinuousMode) "Listening (hands-free)..." else "Listening...",
                        partial
                    )
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                val activeVoice = getSharedPreferences("forge_overlay_prefs", Context.MODE_PRIVATE)
                    .getString("voice_name", DEFAULT_HUD_VOICE).orEmpty().lowercase(Locale.US)
                val sttTag = when {
                    activeVoice.startsWith("ide-ide") -> "id-ID"
                    activeVoice.startsWith("ja-jp") -> "ja-JP"
                    activeVoice.startsWith("en-gb") -> "en-GB"
                    activeVoice.startsWith("en-us") -> "en-US"
                    else -> Locale.getDefault().toLanguageTag()
                }
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, sttTag)
                if (continuous) {
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
                }
            }
            runCatching { sr.startListening(intent) }.onFailure {
                isListening = false
                setOrbListeningVisual(false)
                updateHud("Error", "Could not open mic: ${it.message ?: "unknown"}")
            }
        }
    }

    /** Stops recording cleanly so Android delivers onResults for Push-to-Talk. */
    private fun finishListeningForResult() {
        isListening = false
        setOrbListeningVisual(false)
        updateHud("Processing...", hudBodyText?.text?.toString().orEmpty())
        val sr = speechRecognizer ?: return
        mainHandler.postDelayed({
            runCatching { sr.stopListening() }
        }, 250L)
    }

    private fun stopListening() {
        isListening = false
        isContinuousMode = false
        isPushToTalkActive = false
        setOrbListeningVisual(false)
        speechRecognizer?.let {
            runCatching { it.cancel() }
            runCatching { it.destroy() }
            speechRecognizer = null
        }
    }

    private fun handleSpokenCommand(spoken: String) {
        var promptForLlm = "(Warm, natural, human reply in 1 short sentence, max 15-18 words, plain text.) $spoken"
        var statusLabel = "Thinking..."
        when (val cmd = ForgeCommandRouter.tryExecute(this, spoken, lastUserQuery)) {
            is CommandResult.Handled -> {
                updateHud("", cmd.message)
                if (cmd.speak) speak(cmd.message.take(220))
                if (cmd.dismissHud) {
                    mainHandler.postDelayed({ dismissHudToBubble() }, 450L)
                }
                return
            }
            is CommandResult.PromptRewrite -> {
                promptForLlm = cmd.promptForLlm
                statusLabel = cmd.statusLabel
            }
            is CommandResult.None -> Unit
        }

        lastUserQuery = spoken.trim()
        if (!ForgeNative.isLoaded) {
            updateHud("Error", "Native AI core not loaded.")
            return
        }

        isGenerating = true
        setOrbState(OrbState.PROCESSING)
        startThinkingDots()

        serviceScope.launch {
            val dashRaw = ForgeNative.nativeGetDashboard()
            val loadedId = runCatching {
                JSONObject(dashRaw).optJSONObject("data")?.optString("loaded_model_id")
            }.getOrNull()
            if (loadedId.isNullOrBlank() || loadedId == "null") {
                val prefs = getSharedPreferences("forge_local_memory", Context.MODE_PRIVATE)
                val lastId = prefs.getString("last_model_id", null)
                if (lastId.isNullOrBlank()) {
                    isGenerating = false
                    updateHud("No model", "Open FORGE AI and load a model first.")
                    return@launch
                }
                val reload = ForgeNative.nativeLoadModel(lastId, true)
                val ok = runCatching { JSONObject(reload).optBoolean("ok") }.getOrDefault(false)
                if (!ok) {
                    isGenerating = false
                    updateHud("Load failed", "Open FORGE AI and load a model first.")
                    return@launch
                }
            }

            if (overlayConvId == null) {
                val created = ForgeNative.nativeCreateConversation(
                    "FORGE HUD",
                    buildHudSystemPrompt()
                )
                overlayConvId = runCatching {
                    JSONObject(created).optJSONObject("data")?.optString("id")
                }.getOrNull()
            }
            val convId = overlayConvId ?: run {
                isGenerating = false
                updateHud("Error", "Could not create overlay chat.")
                return@launch
            }

            // Zero-polling 20-signal ambient context line (~1-5 ms on demand) + memory recall
            val ctxLine = runCatching {
                ForgeContextEye.buildCompactLine(this@ForgeOverlayService, userQuery = spoken)
            }.getOrDefault("")
            val recalled = runCatching { memoryVault.recallRelevant(spoken) }.getOrDefault(emptyList())
            val memPrefix = if (recalled.isNotEmpty()) {
                "${ForgeMemoryVault.MEM_TAG_START} ${recalled.joinToString("; ")}${ForgeMemoryVault.MEM_TAG_END} "
            } else {
                ""
            }
            val finalPrompt = if (ctxLine.isNotEmpty()) {
                "$ctxLine $memPrefix$promptForLlm"
            } else {
                "$memPrefix$promptForLlm"
            }

            val acc = StringBuilder(256)
            var lastHudPushMs = 0L
            handedOffToChat = false
            spokenUpTo = 0
            lastSpeakFlushMs = 0L
            runCatching { tts?.stop() }
            setOrbState(OrbState.GENERATING)
            val raw = ForgeNative.nativeGenerateChat(
                convId,
                finalPrompt,
                object : TokenCallback {
                    override fun onToken(token: String) {
                        acc.append(token)
                        val now = System.currentTimeMillis()
                        if (now - lastHudPushMs >= 50L || lastHudPushMs == 0L) {
                            lastHudPushMs = now
                            // Avoid allocating/scanning full buffer while still inside an unclosed <think> block
                            val thinkStart = acc.indexOf("<think>")
                            if (thinkStart >= 0 && acc.indexOf("</think>", thinkStart + 7) < 0) return
                            val clean = stripThink(acc.toString())
                            if (clean.isNotEmpty()) {
                                if (thinkingDotsActive) stopThinkingDots()
                                if (handedOffToChat) {
                                    handoffLiveText.value = clean
                                } else {
                                    updateHud("", clean)
                                }
                                maybeFlushStreamingSpeech(clean, isFinal = false)
                            }
                        }
                    }
                }
            )
            isGenerating = false
            stopThinkingDots()
            mainHandler.removeCallbacks(idleUnloadRunnable)
            mainHandler.postDelayed(idleUnloadRunnable, idleUnloadDelayMs)
            val ok = runCatching { JSONObject(raw).optBoolean("ok") }.getOrDefault(false)
            if (ok) {
                val finalAnswer = stripThink(acc.toString()).ifEmpty { "Done." }
                if (handedOffToChat) {
                    handoffLiveText.value = ""
                    handoffFinishedTick.value = System.currentTimeMillis()
                    handedOffToChat = false
                } else {
                    setOrbState(OrbState.IDLE)
                    updateHud("", finalAnswer)
                }
                maybeFlushStreamingSpeech(finalAnswer, isFinal = true)
                runCatching { memoryVault.autoCapture(spoken) }
            } else {
                val err = runCatching { JSONObject(raw).optString("error") }.getOrDefault("Something went wrong.")
                if (handedOffToChat) {
                    handoffLiveText.value = ""
                    handoffFinishedTick.value = System.currentTimeMillis()
                    handedOffToChat = false
                } else {
                    setOrbState(OrbState.ERROR)
                    updateHud("Couldn't answer", err)
                }
            }
        }
    }

    private fun stripThink(raw: String): String {
        val start = raw.indexOf("<think>")
        if (start == -1) return raw.trim()
        val end = raw.indexOf("</think>", start + 7)
        if (end == -1) return raw.substring(0, start).trim()
        return (raw.substring(0, start) + raw.substring(end + 8)).trim()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(idleUnloadRunnable)
        stopListening()
        removeHud()
        removeBubble()
        tts?.stop()
        tts?.shutdown()
        if (instance === this) instance = null
        serviceScope.cancel()
        super.onDestroy()
    }
}
