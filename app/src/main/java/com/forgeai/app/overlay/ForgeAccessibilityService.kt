package com.forgeai.app.overlay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Bundle
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Accessibility Service for user-requested voice actions:
 * screenshot, go home, recents, lock screen, auto-playing first YouTube result in Brave,
 * and scheduled vertical auto-scroll (1-10 min) for Reels / TikTok.
 */
class ForgeAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: ForgeAccessibilityService? = null
            private set
    }

    private val handler = Handler(Looper.getMainLooper())
    private var autoScrollRunnable: Runnable? = null
    private var autoScrollIntervalMinutes: Int = 0
    private var pendingYtRunnable: Runnable? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Only inspected on-demand when the user explicitly triggers a command.
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        stopAutoScroll()
        cancelPendingYouTubeClick()
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun takeScreenshotAction(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        } else {
            false
        }
    }

    fun goHomeAction(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun recentsAction(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    fun lockScreenAction(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        } else {
            false
        }
    }

    /**
     * Schedules clicking the first video result after Brave loads m.youtube.com/results.
     * Retries up to 5 times while the page finishes loading.
     */
    fun scheduleClickFirstYouTubeVideo(initialDelayMs: Long = 2400L) {
        cancelPendingYouTubeClick()
        var attemptsLeft = 5
        val r = object : Runnable {
            override fun run() {
                if (tryClickFirstYouTubeVideo()) {
                    pendingYtRunnable = null
                    return
                }
                attemptsLeft -= 1
                if (attemptsLeft > 0) {
                    handler.postDelayed(this, 900L)
                } else {
                    pendingYtRunnable = null
                }
            }
        }
        pendingYtRunnable = r
        handler.postDelayed(r, initialDelayMs)
    }

    private fun cancelPendingYouTubeClick() {
        pendingYtRunnable?.let { handler.removeCallbacks(it) }
        pendingYtRunnable = null
    }

    private fun tryClickFirstYouTubeVideo(): Boolean {
        val root = rootInActiveWindow ?: return false
        val screenH = resources.displayMetrics.heightPixels
        val screenW = resources.displayMetrics.widthPixels
        val minTop = (screenH * 0.16f).toInt()
        val maxBottom = (screenH * 0.85f).toInt()

        val skipLabels = setOf(
            "home", "shorts", "subscriptions", "library", "you",
            "search", "filters", "sign in", "menu", "more",
            "cancel", "clear", "open app", "use app", "brave"
        )

        var bestNode: AccessibilityNodeInfo? = null
        var bestRect: Rect? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)

        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }

            val rect = Rect()
            node.getBoundsInScreen(rect)
            val widthOk = rect.width() >= (screenW * 0.40f).toInt()
            val heightOk = rect.height() >= 70 && rect.height() <= (screenH * 0.50f).toInt()
            val posOk = rect.top >= minTop && rect.top <= maxBottom
            if (!widthOk || !heightOk || !posOk) continue

            val label = (node.text?.toString() ?: node.contentDescription?.toString() ?: "").trim()
            val lower = label.lowercase()
            if (lower in skipLabels) continue

            val isClickable = node.isClickable
            val hasTitleLikeText = label.length >= 12
            val isVideoCandidate = (isClickable && hasTitleLikeText) ||
                (isClickable && rect.width() >= (screenW * 0.70f).toInt() && rect.height() >= 140)

            if (isVideoCandidate) {
                if (bestRect == null || rect.top < bestRect.top) {
                    bestNode = node
                    bestRect = rect
                }
            }
        }

        if (bestNode != null && bestRect != null) {
            val clicked = bestNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (clicked) return true
            return tapAt(bestRect.centerX().toFloat(), bestRect.centerY().toFloat())
        }

        // Fallback: tap the upper-middle first video thumbnail region if the page is loaded in WebView
        if (root.packageName?.toString()?.contains("brave", ignoreCase = true) == true) {
            return tapAt(screenW * 0.50f, screenH * 0.34f)
        }
        return false
    }

    private fun tapAt(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 80L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    /**
     * Starts vertical auto-scrolling every [minutes] minutes (1..10) for Reels / TikTok.
     */
    fun startAutoScroll(minutes: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        stopAutoScroll()
        val clamped = minutes.coerceIn(1, 10)
        autoScrollIntervalMinutes = clamped
        val intervalMs = clamped * 60_000L

        val r = object : Runnable {
            override fun run() {
                swipeUpNextReel()
                handler.postDelayed(this, intervalMs)
            }
        }
        autoScrollRunnable = r
        // Wait the chosen interval before first scroll so the current video plays completely
        handler.postDelayed(r, intervalMs)
        return true
    }

    fun stopAutoScroll(): Boolean {
        val wasRunning = autoScrollRunnable != null
        autoScrollRunnable?.let { handler.removeCallbacks(it) }
        autoScrollRunnable = null
        autoScrollIntervalMinutes = 0
        return wasRunning
    }

    /**
     * Automates Mi Music:
     * - shuffle=true  ("play any music"): taps "My music" tab, then taps "Shuffle playback"
     * - shuffle=false ("play music"): taps the play triangle icon on the bottom mini-player
     */
    fun scheduleMiMusicAction(shuffle: Boolean, initialDelayMs: Long = 1800L) {
        if (shuffle) {
            var tabAttempts = 5
            val tapTab = object : Runnable {
                override fun run() {
                    if (clickNodeByLabels(listOf("my music", "musik saya", "my library"))) {
                        // Now wait for the tab to load and tap Shuffle playback
                        var shufAttempts = 5
                        val tapShuffle = object : Runnable {
                            override fun run() {
                                if (clickNodeByLabels(listOf("shuffle playback", "shuffle all", "shuffle", "acak"))) {
                                    return
                                }
                                shufAttempts -= 1
                                if (shufAttempts > 0) handler.postDelayed(this, 800L)
                            }
                        }
                        handler.postDelayed(tapShuffle, 1100L)
                        return
                    }
                    tabAttempts -= 1
                    if (tabAttempts > 0) handler.postDelayed(this, 800L)
                }
            }
            handler.postDelayed(tapTab, initialDelayMs)
        } else {
            var attempts = 5
            val tapPlay = object : Runnable {
                override fun run() {
                    if (clickBottomPlayTriangle()) return
                    attempts -= 1
                    if (attempts > 0) {
                        handler.postDelayed(this, 800L)
                    } else {
                        // Fallback: tap bottom mini-player play triangle spot on Mi Music
                        val w = resources.displayMetrics.widthPixels.toFloat()
                        val h = resources.displayMetrics.heightPixels.toFloat()
                        tapAt(w * 0.80f, h * 0.86f)
                    }
                }
            }
            handler.postDelayed(tapPlay, initialDelayMs)
        }
    }

    private fun clickNodeByLabels(labels: List<String>): Boolean {
        val root = rootInActiveWindow ?: return false
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
            val text = (node.text?.toString() ?: "").trim().lowercase()
            val desc = (node.contentDescription?.toString() ?: "").trim().lowercase()
            val matched = labels.any { lbl ->
                text == lbl || desc == lbl || text.contains(lbl) || desc.contains(lbl)
            }
            if (matched) {
                var target: AccessibilityNodeInfo? = node
                while (target != null && !target.isClickable) {
                    target = target.parent
                }
                if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0) {
                    return tapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
                }
            }
        }
        return false
    }

    private fun clickBottomPlayTriangle(): Boolean {
        val root = rootInActiveWindow ?: return false
        val screenH = resources.displayMetrics.heightPixels
        val minTop = (screenH * 0.72f).toInt()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.top < minTop) continue
            val desc = (node.contentDescription?.toString() ?: "").trim().lowercase()
            val id = (node.viewIdResourceName ?: "").lowercase()
            val isPlay = desc == "play" || desc == "putar" || desc.contains("play button") ||
                id.contains("btn_play") || id.contains("play_pause") || id.contains("mini_play")
            if (isPlay && node.isClickable) {
                if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                return tapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
            }
        }
        return false
    }

    /**
     * Automates asking ChatGPT in Temporary Chat:
     * 1. Taps the Temporary Chat toggle in the top-right (if not already in Temporary Chat)
     * 2. Injects [query] into the bottom message EditText using ACTION_SET_TEXT
     * 3. Taps the Send button
     */
    fun scheduleAskChatGptTemporaryChat(query: String, initialDelayMs: Long = 2000L) {
        var attempts = 5
        val step1TempChat = object : Runnable {
            override fun run() {
                val alreadyTemp = hasNodeText(listOf("temporary chat", "won't appear in history", "obrolan sementara"))
                if (!alreadyTemp) {
                    val tapped = clickNodeByLabels(listOf("temporary chat", "temporary", "obrolan sementara"))
                        || tapTopRightTempChatIcon()
                    if (!tapped && attempts > 1) {
                        attempts -= 1
                        handler.postDelayed(this, 700L)
                        return
                    }
                }
                // Step 2: wait briefly for Temporary Chat screen, then type query
                var typeAttempts = 5
                val step2Type = object : Runnable {
                    override fun run() {
                        val editRect = typeIntoBottomEditText(query)
                        if (editRect != null) {
                            // Step 3: wait briefly for Send button to enable, then tap it
                            handler.postDelayed({
                                if (!clickNodeByLabels(listOf("send message", "send prompt", "send", "kirim"))) {
                                    tapRightOfComposer(editRect)
                                }
                            }, 500L)
                            return
                        }
                        typeAttempts -= 1
                        if (typeAttempts > 0) handler.postDelayed(this, 700L)
                    }
                }
                handler.postDelayed(step2Type, 900L)
            }
        }
        handler.postDelayed(step1TempChat, initialDelayMs)
    }

    private fun hasNodeText(phrases: List<String>): Boolean {
        val root = rootInActiveWindow ?: return false
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
            val text = (node.text?.toString() ?: "").trim().lowercase()
            if (text.isNotEmpty() && phrases.any { text.contains(it) }) return true
        }
        return false
    }

    private fun tapTopRightTempChatIcon(): Boolean {
        val root = rootInActiveWindow ?: return false
        val w = resources.displayMetrics.widthPixels
        val h = resources.displayMetrics.heightPixels
        val maxBottom = (h * 0.16f).toInt()
        val minLeft = (w * 0.72f).toInt()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (node.isClickable && rect.top >= 0 && rect.bottom <= maxBottom && rect.left >= minLeft && rect.width() >= 48) {
                if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                return tapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
            }
        }
        return false
    }

    private fun typeIntoBottomEditText(text: String): Rect? {
        val root = rootInActiveWindow ?: return null
        val h = resources.displayMetrics.heightPixels
        val minTop = (h * 0.35f).toInt()
        var best: AccessibilityNodeInfo? = null
        var bestRect: Rect? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
            val cls = node.className?.toString() ?: ""
            if (cls.contains("EditText", ignoreCase = true) || node.isEditable) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.top >= minTop && (bestRect == null || rect.bottom > bestRect.bottom)) {
                    best = node
                    bestRect = rect
                }
            }
        }
        val target = best ?: return null
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        return bestRect
    }

    private fun tapRightOfComposer(editRect: Rect): Boolean {
        val w = resources.displayMetrics.widthPixels
        val tapX = (w * 0.90f)
        val tapY = editRect.centerY().toFloat()
        return tapAt(tapX, tapY)
    }

    private fun swipeUpNextReel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val w = resources.displayMetrics.widthPixels.toFloat()
        val h = resources.displayMetrics.heightPixels.toFloat()
        val x = w * 0.50f
        val startY = h * 0.78f
        val endY = h * 0.22f
        val path = Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 380L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }
}
