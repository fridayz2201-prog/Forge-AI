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
import com.forgeai.app.music.ForgeMusicLibrary
import com.forgeai.app.music.ForgeMusicService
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
        "You are FORGE, an offline Android agent.\n" +
        "When the user wants a phone action, reply with ONE line only:\n" +
        "TOOL: <name> <json>\n" +
        "Tools:\n" +
        "- play_music {\"query\":\"\"} (local song; \"\"=shuffle)\n" +
        "- music_ctrl {\"action\":\"pause|resume|next|prev\"}\n" +
        "- set_alarm {\"hour\":6,\"minute\":30}\n" +
        "- set_timer {\"seconds\":60}\n" +
        "- volume {\"level\":50} or {\"delta\":\"up|down|mute|unmute\"}\n" +
        "- flashlight {\"on\":true}\n" +
        "- open_app {\"name\":\"brave\"}\n" +
        "- search_web {\"query\":\"topic\"}\n" +
        "- phone_info {\"what\":\"battery|time|date\"}\n" +
        "- save_memory {\"fact\":\"short fact\"}\n" +
        "After TOOL_RESULT, call another tool if needed or give a brief friendly reply.\n" +
        "If no tool is needed, answer directly."

    private val TOOL_LINE_REGEX = Regex("""(?im)^TOOL:\s*([a-z_]+)\s*(\{.*\})\s*$""")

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
        "save_memory"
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
        ctx.startActivity(launch)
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
}
