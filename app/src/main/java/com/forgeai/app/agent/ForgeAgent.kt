package com.forgeai.app.agent

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.provider.AlarmClock
import android.provider.Browser
import android.view.KeyEvent
import com.forgeai.app.core.ForgeMemoryVault
import com.forgeai.app.core.ForgeShizukuBridge
import com.forgeai.app.download.ForgeAudioExtractor
import com.forgeai.app.files.ForgeFileOps
import com.forgeai.app.download.ForgeDownloadService
import com.forgeai.app.download.ForgeDownloadStore
import com.forgeai.app.music.ForgeMusicLibrary
import com.forgeai.app.music.ForgeMusicService
import com.forgeai.app.overlay.ForgeAccessibilityService
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AgentToolCall(
    val name: String,
    val args: JSONObject,
    val rawLine: String
)

data class AgentExecResult(
    val ok: Boolean,
    val summary: String,
    val toolName: String
)

/**
 * Compact, fast, zero-dependency Agent engine tuned for Qwen3.5-2B on mobile.
 * - Ultra-short tool menu (~120 tokens) cached once in the conversation system prompt.
 * - Strict JSON parsing with Android's built-in org.json (no extra libs).
 * - Early-stop detector halts generation as soon as a complete TOOL line arrives.
 * - Hard step cap (MAX_STEPS = 3) prevents runaway loops and battery drain.
 */
object ForgeAgent {

    const val MAX_STEPS = 3

    /**
     * Kept intentionally compact (~120 tokens) so Snapdragon 732G evaluates it once
     * into KV-cache and reuses it across turns with minimal TTFT cost.
     */
    const val AGENT_TOOL_PROMPT =
        "You are FORGE, a helpful offline Android assistant fluent in English and Bahasa Indonesia.\n" +
        "Always reply in the same language the user writes (Bahasa Indonesia for Indonesian, English for English).\n" +
        "For recipes, how-to guides, translations, questions, stories, writing, or chat: answer directly in plain text. NEVER output TOOL:.\n" +
        "ONLY when the user explicitly asks to control the phone, reply with one line:\n" +
        "TOOL: <name> <json>\n" +
        "Tools:\n" +
        "- play_music {\"query\":\"song\"}\n" +
        "- music_ctrl {\"action\":\"pause|resume|next|prev\"}\n" +
        "- set_alarm {\"hour\":H,\"minute\":M}\n" +
        "- set_timer {\"seconds\":N}\n" +
        "- volume {\"level\":N} or {\"delta\":\"up|down|mute|unmute\"}\n" +
        "- flashlight {\"on\":true|false}\n" +
        "- open_app {\"name\":\"app\"}\n" +
        "- search_web {\"query\":\"topic\"}\n" +
        "- phone_info {\"what\":\"battery|time|date\"}\n" +
        "- save_memory {\"fact\":\"fact\"}\n" +
        "- read_screen {}\n" +
        "- point_at {\"label\":\"button\"}\n" +
        "- tap_button {\"label\":\"button\"}\n" +
        "- device_setting {\"action\":\"wifi_on|wifi_off|data_on|data_off|bt_on|bt_off|airplane_on|airplane_off|gps_on|gps_off|battery_saver_on|battery_saver_off|sync_on|sync_off|dark_on|dark_off|nfc_on|nfc_off|dnd_on|dnd_off|autorotate_on|autorotate_off|refresh_rate|brightness|volume\",\"value\":\"\"}\n" +
        "- download_file {\"url\":\"https://...\",\"as_audio\":true|false}\n" +
        "- download_ctrl {\"action\":\"pause|resume|status\"}\n" +
        "- file_op {\"op\":\"search|starts|ends|largest|largest_dirs|empty_dirs|dupes|old|size|list|info|open|select|move|copy|rename|mkdir|zip|unzip|delete\",\"q\":\"...\",\"to\":\"...\"}"

    private val TOOL_LINE_REGEX = Regex("""(?im)^TOOL:\s*([a-z_]+)\s*(\{.*\})\s*$""")

    private val ACTION_HINT_KEYWORDS = listOf(
        "alarm", "wake", "timer", "countdown",
        "music", "song", "track", "playlist", "play ", "pause", "resume", "skip", "next song", "previous song",
        "volume", "loud", "quiet", "mute", "unmute", "louder", "quieter",
        "flashlight", "torch", "too dark", "turn on light", "turn off light",
        "open ", "launch ", "start app",
        "search ", "google ", "brave", "look up", "browse",
        "battery", "charge", "what time", "current time", "what date", "today's date",
        "remember ", "don't forget", "save note", "save fact", "my preference",
        "on screen", "my screen", "what's on", "tap ", "click ", "press ", "point at", "where is", "show me where",
        "download", "pause download", "resume download", "downloads",
        "file", "folder", "zip", "unzip", "delete", "move ", "copy ", "rename ", "duplicate", "empty folder", "largest", "select ",
        // Bahasa Indonesia command hints
        "baterai", "jam berapa", "tanggal berapa", "hari apa", "senter", "suara", "bisukan", "bunyikan",
        "musik", "lagu", "putar ", "mainkan ", "jeda", "lanjut", "berikutnya", "sebelumnya",
        "buka ", "cari ", "ingat ", "jangan lupa", "catatan", "layar", "ketuk ", "tekan ",
        "unduh", "berkas", "hapus ", "pindah ", "salin ", "ganti nama", "terbesar", "kosong",
        "wifi", "data", "bluetooth", "pesawat", "gps", "lokasi", "kecerahan", "mode gelap", "hemat baterai", "pengatur waktu"
    )

    /**
     * Fast zero-LLM safety gate: prevents a 2B model from hijacking normal chat
     * (like recipes, stories, coding, or Q&A) with accidental tool calls.
     */
    fun mightNeedTool(userText: String): Boolean {
        val lower = userText.trim().lowercase(Locale.getDefault())
        if (lower.isEmpty()) return false
        return ACTION_HINT_KEYWORDS.any { lower.contains(it) }
    }

    private val KNOWN_TOOLS = setOf(
        "play_music",
        "music_ctrl",
        "set_alarm",
        "set_timer",
        "volume",
        "flashlight",
        "open_app",
        "search_web",
        "phone_info",
        "save_memory",
        "read_screen",
        "point_at",
        "tap_button",
        "download_file",
        "download_ctrl",
        "file_op",
        "device_setting",
        "search_file",
        "find_file",
        "find_folder"
    )

    /**
     * Fast check used inside token streaming so we can stop Qwen immediately
     * once a complete TOOL: <name> {...} line has finished (saves 2-5s per step!).
     */
    fun hasCompleteToolLine(buffer: String): Boolean {
        if (!buffer.contains("TOOL:")) return false
        val idx = buffer.indexOf("TOOL:")
        val sub = buffer.substring(idx)
        val nl = sub.indexOf('\n')
        val line = if (nl >= 0) sub.substring(0, nl) else sub
        if (!line.contains('}')) return false
        return parseToolCall(line) != null
    }

    /**
     * Parses a strict TOOL: <name> <json> line from Qwen's output.
     */

    /**
     * Upgrade #3: Two-tier safety gate (like Skydive's pause-before-action safeguard).
     * Risky tools pause and ask the user Allow/Cancel before running.
     */
    fun isRisky(call: AgentToolCall): Boolean {
        return call.name == "tap_button" || call.name == "set_alarm" ||
            (call.name == "file_op" && call.args.optString("op", "").lowercase(Locale.getDefault()) in setOf("delete", "move"))
    }

    fun describeForConfirm(call: AgentToolCall): String {
        return when (call.name) {
            "tap_button" -> "Tap button '${call.args.optString("label", "")}' on screen?"
            "set_alarm" -> {
                val h = call.args.optInt("hour", 0)
                val m = call.args.optInt("minute", 0)
                String.format(Locale.getDefault(), "Set alarm for %02d:%02d?", h, m)
            }
            "file_op" -> "File ${call.args.optString("op", "")}: '${call.args.optString("q", "")}' ${call.args.optString("to", "").let { if (it.isNotBlank()) "-> '$it'" else "" }}?"
            else -> "Run ${call.name}?"
        }
    }

    fun parseToolCall(rawOutput: String): AgentToolCall? {
        if (!rawOutput.contains("TOOL:")) return null
        val match = TOOL_LINE_REGEX.find(rawOutput.trim()) ?: return null
        val name = match.groupValues[1].trim().lowercase(Locale.getDefault())
        if (name !in KNOWN_TOOLS) return null
        val jsonStr = match.groupValues[2].trim()
        val args = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return null
        return AgentToolCall(name = name, args = args, rawLine = match.value.trim())
    }

    /**
     * Executes a validated AgentToolCall against real Android services & Forge modules.
     */
    fun execute(ctx: Context, call: AgentToolCall, memoryVault: ForgeMemoryVault): AgentExecResult {
        return try {
            when (call.name) {
                "play_music" -> execPlayMusic(ctx, call.args.optString("query", ""))
                "music_ctrl" -> execMusicCtrl(ctx, call.args.optString("action", ""))
                "set_alarm" -> execSetAlarm(ctx, call.args)
                "set_timer" -> execSetTimer(ctx, call.args)
                "volume" -> execVolume(ctx, call.args)
                "flashlight" -> execFlashlight(ctx, call.args.optBoolean("on", true))
                "open_app" -> execOpenApp(ctx, call.args.optString("name", ""))
                "search_web" -> execSearchWeb(ctx, call.args.optString("query", ""))
                "phone_info" -> execPhoneInfo(ctx, call.args.optString("what", "battery"))
                "save_memory" -> execSaveMemory(memoryVault, call.args.optString("fact", ""))
                "read_screen" -> execReadScreen()
                "point_at" -> execPointAt(call.args.optString("label", ""))
                "tap_button" -> execTapButton(call.args.optString("label", ""))
                "download_file" -> execDownloadFile(ctx, call.args.optString("url", ""), call.args.optBoolean("as_audio", false))
                "download_ctrl" -> execDownloadCtrl(ctx, call.args.optString("action", "status"))
                "file_op" -> execFileOp(ctx, call.args)
                "device_setting" -> AgentExecResult(true, ForgeShizukuBridge.executeSetting(ctx, call.args.optString("action", "status"), call.args.optString("value", "")), "device_setting")
                "search_file", "find_file", "find_folder" -> {
                    val q = call.args.optString("q", call.args.optString("query", call.args.optString("name", "")))
                    val op = if (q.trim().startsWith(".")) "starts" else "search"
                    AgentExecResult(true, ForgeFileOps.executeOp(ctx, op, q, ""), call.name)
                }
                else -> AgentExecResult(false, "Unknown tool: ${call.name}", call.name)
            }
        } catch (t: Throwable) {
            AgentExecResult(false, "Tool error: ${t.message ?: t.javaClass.simpleName}", call.name)
        }
    }

    private fun execPlayMusic(ctx: Context, query: String): AgentExecResult {
        val songs = ForgeMusicLibrary.state.value.songs
        if (songs.isEmpty()) {
            return AgentExecResult(false, "No local songs scanned yet. Open the Music tab and grant permission.", "play_music")
        }
        val q = query.trim()
        if (q.isEmpty()) {
            val pick = (0 until songs.size).random()
            val track = songs[pick]
            ForgeMusicService.playQueue(ctx, songs, pick, shuffle = true)
            return AgentExecResult(true, "Shuffling offline music: playing ${track.title} by ${track.artist}.", "play_music")
        }
        val match = ForgeMusicLibrary.findLocalSongByQuery(q)
            ?: return AgentExecResult(false, "No local song matched \"$q\".", "play_music")
        val idx = songs.indexOfFirst { it.id == match.id }.coerceAtLeast(0)
        ForgeMusicService.playQueue(ctx, songs, idx, shuffle = false)
        return AgentExecResult(true, "Playing ${match.title} by ${match.artist} offline.", "play_music")
    }

    private fun execMusicCtrl(ctx: Context, action: String): AgentExecResult {
        val act = action.trim().lowercase(Locale.getDefault())
        val svc = ForgeMusicService.instance
        val hasTrack = ForgeMusicService.playback.value.currentTrack != null
        return when (act) {
            "pause", "stop" -> {
                if (svc != null && hasTrack) svc.pause() else sendMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PAUSE)
                AgentExecResult(true, "Music paused.", "music_ctrl")
            }
            "resume", "play" -> {
                if (svc != null && hasTrack) svc.resume() else sendMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PLAY)
                AgentExecResult(true, "Music resumed.", "music_ctrl")
            }
            "next", "skip" -> {
                if (svc != null && hasTrack) svc.next() else sendMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_NEXT)
                AgentExecResult(true, "Skipped to next track.", "music_ctrl")
            }
            "prev", "previous", "back" -> {
                if (svc != null && hasTrack) svc.previous() else sendMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                AgentExecResult(true, "Went to previous track.", "music_ctrl")
            }
            else -> AgentExecResult(false, "Unsupported music action: $act", "music_ctrl")
        }
    }

    private fun execSetAlarm(ctx: Context, args: JSONObject): AgentExecResult {
        val hour = args.optInt("hour", -1)
        val minute = args.optInt("minute", 0).coerceIn(0, 59)
        if (hour !in 0..23) {
            return AgentExecResult(false, "Invalid alarm hour: $hour", "set_alarm")
        }
        val i = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(i)
        val label = String.format(Locale.getDefault(), "%02d:%02d", hour, minute)
        return AgentExecResult(true, "Alarm set for $label.", "set_alarm")
    }

    private fun execSetTimer(ctx: Context, args: JSONObject): AgentExecResult {
        val seconds = args.optInt("seconds", 0).coerceIn(1, 86400)
        val i = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(i)
        return AgentExecResult(true, "Timer set for $seconds seconds.", "set_timer")
    }

    private fun execVolume(ctx: Context, args: JSONObject): AgentExecResult {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (args.has("level")) {
            val pct = args.optInt("level", 50).coerceIn(0, 100)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, (max * pct) / 100, AudioManager.FLAG_SHOW_UI)
            return AgentExecResult(true, "Volume set to $pct%.", "volume")
        }
        val delta = args.optString("delta", "").lowercase(Locale.getDefault())
        return when (delta) {
            "up" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                AgentExecResult(true, "Volume turned up.", "volume")
            }
            "down" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                AgentExecResult(true, "Volume turned down.", "volume")
            }
            "mute" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                AgentExecResult(true, "Volume muted.", "volume")
            }
            "unmute" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                AgentExecResult(true, "Volume unmuted.", "volume")
            }
            else -> AgentExecResult(false, "Specify level (0-100) or delta (up/down/mute/unmute).", "volume")
        }
    }

    private fun execFlashlight(ctx: Context, on: Boolean): AgentExecResult {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = cm.cameraIdList.firstOrNull { id ->
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return AgentExecResult(false, "Flashlight not available on this device.", "flashlight")
        cm.setTorchMode(cameraId, on)
        return AgentExecResult(true, if (on) "Flashlight turned ON." else "Flashlight turned OFF.", "flashlight")
    }

    private fun execOpenApp(ctx: Context, name: String): AgentExecResult {
        val target = name.trim().lowercase(Locale.getDefault())
        if (target.isEmpty()) return AgentExecResult(false, "App name is empty.", "open_app")
        val pm = ctx.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, 0)
        val match = apps.firstOrNull { it.loadLabel(pm).toString().lowercase(Locale.getDefault()) == target }
            ?: apps.firstOrNull { it.loadLabel(pm).toString().lowercase(Locale.getDefault()).contains(target) }
            ?: return AgentExecResult(false, "App \"$name\" not found.", "open_app")
        val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: return AgentExecResult(false, "Could not launch ${match.loadLabel(pm)}.", "open_app")
        val svc = ForgeAccessibilityService.instance
        val beforePkg = svc?.getScreenFingerprint()?.first
        ctx.startActivity(launch)
        if (svc != null) {
            Thread.sleep(450L)
            val afterPkg = svc.getScreenFingerprint().first
            val targetPkg = match.activityInfo.packageName
            if (afterPkg == targetPkg) {
                return AgentExecResult(true, "Opened ${match.loadLabel(pm)} (verified on screen ✓).", "open_app")
            } else if (afterPkg.isNotEmpty() && afterPkg != beforePkg) {
                return AgentExecResult(true, "Launched ${match.loadLabel(pm)} (screen changed ✓).", "open_app")
            }
        }
        return AgentExecResult(true, "Opened ${match.loadLabel(pm)}.", "open_app")
    }

    private fun execSearchWeb(ctx: Context, query: String): AgentExecResult {
        val q = query.trim()
        if (q.isEmpty()) return AgentExecResult(false, "Search query is empty.", "search_web")
        val enc = URLEncoder.encode(q, "UTF-8")
        val uri = Uri.parse("https://www.google.com/search?q=$enc")
        val brave = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage("com.brave.browser")
            putExtra(Browser.EXTRA_APPLICATION_ID, ctx.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            ctx.startActivity(brave)
            AgentExecResult(true, "Searching \"$q\" in Brave.", "search_web")
        } catch (_: Exception) {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            AgentExecResult(true, "Searching \"$q\" in browser.", "search_web")
        }
    }

    private fun execPhoneInfo(ctx: Context, what: String): AgentExecResult {
        return when (what.trim().lowercase(Locale.getDefault())) {
            "battery" -> {
                val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                val status = if (bm.isCharging) "charging" else "not charging"
                AgentExecResult(true, "Battery is $pct% ($status).", "phone_info")
            }
            "time" -> {
                val t = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
                AgentExecResult(true, "Current time is $t.", "phone_info")
            }
            "date" -> {
                val d = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.getDefault()).format(Date())
                AgentExecResult(true, "Today is $d.", "phone_info")
            }
            else -> AgentExecResult(false, "Unknown info request: $what", "phone_info")
        }
    }

    private fun execSaveMemory(vault: ForgeMemoryVault, fact: String): AgentExecResult {
        val clean = fact.trim()
        if (clean.isEmpty()) return AgentExecResult(false, "Nothing to remember.", "save_memory")
        val ok = vault.saveFact("notes", clean)
        return AgentExecResult(ok, if (ok) "Saved to memory: $clean" else "Already remembered.", "save_memory")
    }

    private fun sendMediaKey(ctx: Context, keyCode: Int) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    private fun execReadScreen(): AgentExecResult {
        val svc = ForgeAccessibilityService.instance
            ?: return AgentExecResult(false, "Turn on FORGE Accessibility to read the screen.", "read_screen")
        val summary = svc.readScreenSummary(24)
        return AgentExecResult(true, summary, "read_screen")
    }

    private fun execPointAt(label: String): AgentExecResult {
        val clean = label.trim()
        if (clean.isEmpty()) return AgentExecResult(false, "Provide a button or text label to point at.", "point_at")
        val svc = ForgeAccessibilityService.instance
            ?: return AgentExecResult(false, "Turn on FORGE Accessibility to highlight buttons.", "point_at")
        val ok = svc.pointAtElement(clean)
        return if (ok) {
            AgentExecResult(true, "Highlighted '$clean' on screen.", "point_at")
        } else {
            AgentExecResult(false, "Could not find '$clean' on the current screen.", "point_at")
        }
    }

    private fun execDownloadFile(ctx: Context, url: String, asAudio: Boolean): AgentExecResult {
        val clean = url.trim()
        if (clean.isEmpty()) return AgentExecResult(false, "Provide a valid http/https URL to download.", "download_file")
        if (asAudio) {
            return AgentExecResult(true, ForgeAudioExtractor.startAudioDownload(ctx, clean), "download_file")
        }
        val item = ForgeDownloadService.enqueueUrl(ctx, clean, autoStart = true)
            ?: return AgentExecResult(false, "Invalid download URL: '$clean'.", "download_file")
        return AgentExecResult(true, "Queued download '${item.filename}'.", "download_file")
    }

    private fun execDownloadCtrl(ctx: Context, action: String): AgentExecResult {
        return when (action.trim().lowercase(Locale.getDefault())) {
            "pause" -> {
                ForgeDownloadService.pauseAll(ctx)
                AgentExecResult(true, "All downloads paused.", "download_ctrl")
            }
            "resume" -> {
                ForgeDownloadService.resumeAll(ctx)
                AgentExecResult(true, "Resuming downloads.", "download_ctrl")
            }
            "status" -> AgentExecResult(true, ForgeDownloadStore.statusSummary(ctx), "download_ctrl")
            else -> AgentExecResult(false, "Use action pause, resume, or status.", "download_ctrl")
        }
    }

    private fun execFileOp(ctx: Context, args: JSONObject): AgentExecResult {
        val op = args.optString("op", "search")
        val q = args.optString("q", "")
        val to = args.optString("to", "")
        val out = ForgeFileOps.executeOp(ctx, op, q, to)
        return AgentExecResult(true, out, "file_op")
    }

    private fun execTapButton(label: String): AgentExecResult {
        val clean = label.trim()
        if (clean.isEmpty()) return AgentExecResult(false, "Provide a button label to tap.", "tap_button")
        val svc = ForgeAccessibilityService.instance
            ?: return AgentExecResult(false, "Turn on FORGE Accessibility to tap buttons.", "tap_button")
        val before = svc.getScreenFingerprint()
        val clicked = svc.clickElementByLabel(clean)
        if (!clicked) {
            return AgentExecResult(false, "Could not find '$clean' to tap.", "tap_button")
        }
        // Upgrade #4: Verify screen actually changed after tapping
        Thread.sleep(450L)
        val after = svc.getScreenFingerprint()
        val verified = after.first != before.first || after.second != before.second
        return if (verified) {
            AgentExecResult(true, "Tapped '$clean' (screen updated ✓).", "tap_button")
        } else {
            AgentExecResult(true, "Tapped '$clean' (no screen change detected).", "tap_button")
        }
    }
}
