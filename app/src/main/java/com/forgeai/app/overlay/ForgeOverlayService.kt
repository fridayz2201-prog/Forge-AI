package com.forgeai.app.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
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
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.forgeai.app.MainActivity
import com.forgeai.app.core.ForgeNative
import com.forgeai.app.core.TokenCallback
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

class ForgeOverlayService : Service() {

    companion object {
        const val ACTION_START_BUBBLE = "com.forgeai.app.overlay.START_BUBBLE"
        const val ACTION_WAKE_HUD = "com.forgeai.app.overlay.WAKE_HUD"
        const val ACTION_STOP = "com.forgeai.app.overlay.STOP"

        private const val CHANNEL_ID = "forge_hud_channel"
        private const val NOTIF_ID = 7320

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

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, ForgeOverlayService::class.java))
        }
    }

    private lateinit var windowManager: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var bubbleView: View? = null
    private var hudView: View? = null
    private var hudStatusText: TextView? = null
    private var hudBodyText: TextView? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var speechRecognizer: SpeechRecognizer? = null
    private var isGenerating = false
    private var overlayConvId: String? = null
    private val idleUnloadDelayMs = 5 * 60 * 1000L // 5 min idle -> unload GGUF to keep background RAM light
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
        val base = "Be concise and helpful. Reply in 1-2 short sentences."
        val prefs = getSharedPreferences("forge_local_memory", Context.MODE_PRIVATE)
        val rawJson = prefs.getString("facts_json", "[]") ?: "[]"
        val arr = runCatching { org.json.JSONArray(rawJson) }.getOrDefault(org.json.JSONArray())
        val facts = buildList {
            for (i in 0 until arr.length()) {
                val f = arr.optString(i).trim()
                if (f.isNotEmpty()) add(f)
            }
        }
        return if (facts.isEmpty()) base
        else base + "\n\nRemember about the user:\n" + facts.joinToString("\n") { "- $it" }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        startForeground(NOTIF_ID, buildNotification())
        tts = TextToSpeech(this) { status ->
            ttsReady = (status == TextToSpeech.SUCCESS)
            if (ttsReady) {
                tts?.language = Locale.US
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
            .setContentText("Tap here or the floating F bubble to speak.")
            .setContentIntent(wakePi)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_view, "Open App", openPi
                ).build()
            )
            .build()
    }

    private fun showBubble() {
        removeHud()
        if (bubbleView != null) return

        val bubble = TextView(this).apply {
            text = "F"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E62563EB"))
                setStroke(dp(2), Color.parseColor("#AA93C5FD"))
            }
            elevation = dp(6).toFloat()
        }

        val params = WindowManager.LayoutParams(
            dp(52),
            dp(52),
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(12)
            y = dp(220)
        }

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        bubble.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (touchX - event.rawX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) moved = true
                    params.x = startX + dx
                    params.y = startY + dy
                    windowManager.updateViewLayout(bubble, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) showHudAndGreet()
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

    private fun showHudAndGreet() {
        mainHandler.removeCallbacks(idleUnloadRunnable)
        removeBubble()
        if (hudView == null) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(14))
                background = GradientDrawable().apply {
                    cornerRadius = dp(20).toFloat()
                    setColor(Color.parseColor("#EB0F172A"))
                    setStroke(dp(1), Color.parseColor("#6660A5FA"))
                }
                elevation = dp(12).toFloat()
            }

            // Header with FORGE title and X dismiss button
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val title = TextView(this).apply {
                text = "FORGE"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#93C5FD"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val closeBtn = TextView(this).apply {
                text = "✕"
                textSize = 18f
                setTextColor(Color.parseColor("#CBD5E1"))
                setPadding(dp(10), dp(2), dp(4), dp(2))
                setOnClickListener { dismissHudToBubble() }
            }
            header.addView(title)
            header.addView(closeBtn)

            val status = TextView(this).apply {
                text = "Ready"
                textSize = 11f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, dp(2), 0, dp(6))
            }

            val body = TextView(this).apply {
                text = "Yes sir?"
                textSize = 17f
                setTextColor(Color.WHITE)
                maxLines = 10
                isVerticalScrollBarEnabled = true
                movementMethod = ScrollingMovementMethod()
                setPadding(0, dp(2), 0, dp(10))
            }

            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            val listenBtn = Button(this).apply {
                text = "Listen"
                isAllCaps = false
                setOnClickListener { startListening() }
            }
            actions.addView(listenBtn)

            card.addView(header)
            card.addView(status)
            card.addView(body)
            card.addView(actions)

            val width = (resources.displayMetrics.widthPixels * 0.86).toInt()
            val params = WindowManager.LayoutParams(
                width,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.CENTER
            }

            windowManager.addView(card, params)
            hudView = card
            hudStatusText = status
            hudBodyText = body
        }

        updateHud("Listening shortly...", "Yes sir?")
        speak("Yes sir?")
        mainHandler.postDelayed({ startListening() }, 650)
    }

    private fun dismissHudToBubble() {
        stopListening()
        if (isGenerating && ForgeNative.isLoaded) {
            ForgeNative.nativeStopGeneration()
        }
        removeHud()
        showBubble()
    }

    private fun removeHud() {
        hudView?.let {
            runCatching { windowManager.removeView(it) }
            hudView = null
            hudStatusText = null
            hudBodyText = null
        }
    }

    private fun updateHud(status: String, body: String) {
        mainHandler.post {
            hudStatusText?.text = status
            hudBodyText?.text = body
        }
    }

    private fun speak(text: String) {
        if (ttsReady && text.isNotBlank()) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "forge_hud_tts")
        }
    }

    private fun startListening() {
        stopListening()
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            updateHud("Error", "Speech recognition not available on this device.")
            return
        }

        val sr = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                updateHud("Listening...", "Yes sir?")
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                updateHud("Processing...", "...")
            }
            override fun onError(error: Int) {
                updateHud("Tap Listen to retry", "Didn't catch that.")
            }
            override fun onResults(results: Bundle?) {
                val spoken = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                if (spoken.isNullOrEmpty()) {
                    updateHud("Tap Listen to retry", "Didn't catch that.")
                    return
                }
                handleSpokenCommand(spoken)
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                if (!partial.isNullOrBlank()) {
                    updateHud("Listening...", partial)
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
        }
        sr.startListening(intent)
    }

    private fun stopListening() {
        speechRecognizer?.let {
            runCatching { it.stopListening() }
            runCatching { it.destroy() }
            speechRecognizer = null
        }
    }

    private fun handleSpokenCommand(spoken: String) {
        // 1. Instant offline phone command (19 commands)
        var promptForLlm = spoken
        var statusLabel = "Thinking..."
        when (val cmd = ForgeCommandRouter.tryExecute(this, spoken)) {
            is CommandResult.Handled -> {
                updateHud("Done • tap Listen for more", cmd.message)
                if (cmd.speak) speak(cmd.message.take(220))
                return
            }
            is CommandResult.PromptRewrite -> {
                promptForLlm = cmd.promptForLlm
                statusLabel = cmd.statusLabel
            }
            is CommandResult.None -> Unit
        }

        // 2. Otherwise answer using the local Qwen LLM in the background
        if (!ForgeNative.isLoaded) {
            updateHud("Error", "Native AI core not loaded.")
            return
        }

        isGenerating = true
        updateHud(statusLabel, "You: $spoken")

        serviceScope.launch {
            // Auto-reload last used model if not currently loaded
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

            val acc = StringBuilder()
            val raw = ForgeNative.nativeGenerateChat(
                convId,
                promptForLlm,
                object : TokenCallback {
                    override fun onToken(token: String) {
                        acc.append(token)
                        val clean = stripThink(acc.toString())
                        if (clean.isNotEmpty()) {
                            updateHud("FORGE", clean)
                        }
                    }
                }
            )
            isGenerating = false
            mainHandler.removeCallbacks(idleUnloadRunnable)
            mainHandler.postDelayed(idleUnloadRunnable, idleUnloadDelayMs)
            val ok = runCatching { JSONObject(raw).optBoolean("ok") }.getOrDefault(false)
            if (ok) {
                val finalAnswer = stripThink(acc.toString()).ifEmpty { "Done." }
                updateHud("Done • tap Listen for more", finalAnswer)
                speak(finalAnswer.take(220))
            } else {
                val err = runCatching { JSONObject(raw).optString("error") }.getOrDefault("Error")
                updateHud("Error", err)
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
        serviceScope.cancel()
        super.onDestroy()
    }
}
