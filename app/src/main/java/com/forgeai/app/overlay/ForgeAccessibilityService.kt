package com.forgeai.app.overlay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.os.Build
import android.os.Handler
import android.os.Bundle
import android.os.Looper
import android.widget.Toast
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
    fun scheduleClickFirstYouTubeVideo(initialDelayMs: Long = 3200L) {
        cancelPendingYouTubeClick()
        var step = 0
        val r = object : Runnable {
            override fun run() {
                val root = rootInActiveWindow
                val pkg = root?.packageName?.toString().orEmpty()
                val onBrave = pkg.contains("brave", ignoreCase = true)
                val stillOnResults = hasNodeText(listOf("results?search_query=", "search_query="))

                if (step >= 1 && onBrave && !stillOnResults) {
                    // Left search results -> video is opening!
                    pendingYtRunnable = null
                    return
                }

                if (onBrave || step >= 1) {
                    val w = resources.displayMetrics.widthPixels.toFloat()
                    val h = resources.displayMetrics.heightPixels.toFloat()
                    // Step 0: tap thumbnail center (28%). Step 1: tap title link (43%). Step 2: retry thumbnail (30%).
                    val tapY = when (step) {
                        0 -> h * 0.28f
                        1 -> h * 0.43f
                        else -> h * 0.30f
                    }
                    val ok = tapAt(w * 0.50f, tapY)
                    if (step == 0) {
                        Toast.makeText(
                            this@ForgeAccessibilityService,
                            if (ok) "FORGE: tapping video..." else "FORGE: gesture blocked by MIUI",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }

                step += 1
                if (step < 3) {
                    handler.postDelayed(this, 1500L)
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

    private fun tapAt(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x + 1f, y + 1f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 90L)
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


    /**
     * Automates asking ChatGPT in Temporary Chat:
     * 1. Taps the Temporary Chat toggle in the top-right (if not already in Temporary Chat)
     * 2. Injects [query] into the bottom message EditText using ACTION_SET_TEXT
     * 3. Taps the Send button
     */
    fun scheduleAskChatGptTemporaryChat(query: String, initialDelayMs: Long = 2200L) {
        val w = resources.displayMetrics.widthPixels.toFloat()
        val h = resources.displayMetrics.heightPixels.toFloat()

        // Step 1: tap Temporary Chat icon in top-right (node match first, guaranteed coordinate fallback)
        handler.postDelayed({
            val alreadyTemp = hasNodeText(listOf("temporary chat", "won't appear in history", "obrolan sementara"))
            if (!alreadyTemp) {
                val tapped = clickNodeByLabels(listOf("temporary chat", "temporary", "obrolan sementara"))
                    || tapTopRightTempChatIcon()
                    || tapAt(w * 0.90f, h * 0.072f)
                Toast.makeText(
                    this@ForgeAccessibilityService,
                    if (tapped) "FORGE: opening Temporary Chat..." else "FORGE: gesture blocked by MIUI",
                    Toast.LENGTH_SHORT
                ).show()
            }

            // Step 2: wait for Temporary Chat UI, then focus & inject query into composer
            var typeAttempts = 5
            val step2Type = object : Runnable {
                override fun run() {
                    val editRect = typeIntoBottomEditText(query)
                    if (editRect != null) {
                        // Step 3: wait for Send arrow to appear, then tap it
                        handler.postDelayed({
                            if (!clickNodeByLabels(listOf("send message", "send prompt", "send", "kirim"))) {
                                tapRightOfComposer(editRect)
                            }
                        }, 600L)
                        return
                    }
                    typeAttempts -= 1
                    if (typeAttempts > 0) handler.postDelayed(this, 700L)
                }
            }
            handler.postDelayed(step2Type, 1000L)
        }, initialDelayMs)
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

    private var activePointerView: View? = null

    /**
     * Upgrade #1: Fast live text UI tree reader (~5 ms, zero video/RAM cost).
     * Returns compact summary of visible labeled/clickable elements on screen.
     */
    fun readScreenSummary(maxItems: Int = 24): String {
        val root = rootInActiveWindow ?: return "Screen unreadable (no active window)."
        val pkg = root.packageName?.toString() ?: "unknown"
        val items = ArrayList<String>(maxItems)
        val seen = HashSet<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty() && items.size < maxItems) {
            val node = queue.removeFirst()
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
            val rawLabel = (node.text?.toString() ?: node.contentDescription?.toString() ?: "").trim()
            if (rawLabel.length < 2) continue
            val clean = rawLabel.replace("\n", " ").take(42)
            val key = clean.lowercase()
            if (!seen.add(key)) continue
            val role = when {
                node.isEditable -> "[input]"
                node.isClickable -> "[btn]"
                else -> "[txt]"
            }
            items.add("$role $clean")
        }
        return if (items.isEmpty()) {
            "Active app: $pkg (no readable text elements found)."
        } else {
            "App: $pkg\n" + items.joinToString("\n")
        }
    }

    /**
     * Upgrade #4: Lightweight fingerprint for post-action screen verification.
     */
    fun getScreenFingerprint(): Pair<String, Int> {
        val root = rootInActiveWindow ?: return Pair("", 0)
        val pkg = root.packageName?.toString() ?: ""
        var h = 17
        var count = 0
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty() && count < 40) {
            val node = queue.removeFirst()
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
            val t = node.text?.toString() ?: node.contentDescription?.toString() ?: continue
            if (t.isNotEmpty()) {
                h = 31 * h + t.hashCode()
                count++
            }
        }
        return Pair(pkg, h)
    }

    /**
     * Finds the best visible UI element matching [label] (exact match preferred over contains).
     */
    fun findElementByLabel(label: String): Pair<AccessibilityNodeInfo, Rect>? {
        val root = rootInActiveWindow ?: return null
        val q = label.trim().lowercase()
        if (q.isEmpty()) return null
        val screenH = resources.displayMetrics.heightPixels
        val screenW = resources.displayMetrics.widthPixels

        var exact: Pair<AccessibilityNodeInfo, Rect>? = null
        var partial: Pair<AccessibilityNodeInfo, Rect>? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)

        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
            val txt = (node.text?.toString() ?: "").trim().lowercase()
            val desc = (node.contentDescription?.toString() ?: "").trim().lowercase()
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) continue
            if (rect.bottom < 0 || rect.top > screenH || rect.right < 0 || rect.left > screenW) continue

            if (txt == q || desc == q) {
                exact = Pair(node, rect)
                if (node.isClickable) return exact
            } else if (partial == null && (txt.contains(q) || desc.contains(q))) {
                partial = Pair(node, rect)
            }
        }
        return exact ?: partial
    }

    /**
     * Upgrade #2: Draws a crisp glowing highlight ring over [rect] for ~1.6s,
     * then automatically removes itself (zero lingering RAM/battery).
     */
    fun showPointerRing(rect: Rect, durationMs: Long = 1600L) {
        handler.post {
            removePointerRing()
            val wm = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return@post
            val pad = (10 * resources.displayMetrics.density).toInt()
            val ringW = (rect.width() + pad * 2).coerceAtLeast((44 * resources.displayMetrics.density).toInt())
            val ringH = (rect.height() + pad * 2).coerceAtLeast((44 * resources.displayMetrics.density).toInt())
            val strokePx = (3 * resources.displayMetrics.density).toInt().coerceAtLeast(2)
            val cornerPx = (ringH.coerceAtMost(ringW) / 2f).coerceAtMost(28 * resources.displayMetrics.density)

            val bg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = cornerPx
                setColor(Color.argb(38, 96, 165, 250))
                setStroke(strokePx, Color.argb(235, 96, 165, 250))
            }
            val view = View(this).apply { background = bg }
            val lp = WindowManager.LayoutParams(
                ringW,
                ringH,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (rect.centerX() - ringW / 2).coerceAtLeast(0)
                y = (rect.centerY() - ringH / 2).coerceAtLeast(0)
            }
            runCatching {
                wm.addView(view, lp)
                activePointerView = view
                handler.postDelayed({ removePointerRing() }, durationMs)
            }
        }
    }

    private fun removePointerRing() {
        val v = activePointerView ?: return
        activePointerView = null
        val wm = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return
        runCatching { wm.removeView(v) }
    }

    /**
     * Points at a visible UI element matching [label] without clicking it.
     */
    fun pointAtElement(label: String): Boolean {
        val found = findElementByLabel(label) ?: return false
        showPointerRing(found.second, durationMs = 2200L)
        return true
    }

    /**
     * Highlights then clicks a visible UI element matching [label].
     */
    fun clickElementByLabel(label: String): Boolean {
        val found = findElementByLabel(label) ?: return false
        val node = found.first
        val rect = found.second
        showPointerRing(rect, durationMs = 950L)
        var cur: AccessibilityNodeInfo? = node
        var hops = 0
        while (cur != null && hops < 4) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            cur = cur.parent
            hops++
        }
        return tapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
    }
}
