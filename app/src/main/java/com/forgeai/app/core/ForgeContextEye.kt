package com.forgeai.app.core

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.CalendarContract
import android.provider.Settings
import com.forgeai.app.download.DownloadStatus
import com.forgeai.app.download.ForgeDownloadStore
import com.forgeai.app.download.formatSpeed
import com.forgeai.app.music.ForgeMusicLibrary
import com.forgeai.app.music.ForgeMusicService
import com.forgeai.app.overlay.ForgeAccessibilityService
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Zero-polling, zero-RAM-overhead ambient context reader.
 * Reads phone state ONLY when the user sends a prompt (takes ~1–5 ms).
 * Produces one compact ~45–65 token line omitting empty/default fields.
 */
object ForgeContextEye {

    fun buildCompactLine(
        ctx: Context,
        loadedModelName: String? = null,
        contextSize: Int? = null
    ): String {
        val parts = ArrayList<String>(14)
        val now = Date()
        val cal = Calendar.getInstance()

        // 1. Exact date, weekday, time & timezone + 2. Time-of-day label
        val dateStr = SimpleDateFormat("EEE MMM d, yyyy HH:mm", Locale.getDefault()).format(now)
        val tzShort = TimeZone.getDefault().getDisplayName(false, TimeZone.SHORT, Locale.getDefault())
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val period = when (hour) {
            in 5..11 -> "morning"
            in 12..16 -> "afternoon"
            in 17..21 -> "evening"
            else -> "late night"
        }
        parts.add("$dateStr $tzShort ($period)")

        // 3. Next alarm
        runCatching {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val next = am.nextAlarmClock?.triggerTime ?: 0L
            if (next > System.currentTimeMillis()) {
                val alarmStr = SimpleDateFormat("EEE HH:mm", Locale.getDefault()).format(Date(next))
                parts.add("Alarm: $alarmStr")
            }
        }

        // 4. Today's calendar event (only if READ_CALENDAR already granted)
        runCatching {
            val endOfDay = (cal.clone() as Calendar).apply {
                set(Calendar.HOUR_OF_DAY, 23)
                set(Calendar.MINUTE, 59)
                set(Calendar.SECOND, 59)
            }.timeInMillis
            val sel = "${CalendarContract.Events.DTSTART} >= ? AND ${CalendarContract.Events.DTSTART} <= ?"
            val args = arrayOf(System.currentTimeMillis().toString(), endOfDay.toString())
            ctx.contentResolver.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(CalendarContract.Events.TITLE, CalendarContract.Events.DTSTART),
                sel,
                args,
                "${CalendarContract.Events.DTSTART} ASC"
            )?.use { c ->
                if (c.moveToFirst()) {
                    val title = c.getString(0)?.trim()?.take(28).orEmpty()
                    val t = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(c.getLong(1)))
                    if (title.isNotEmpty()) parts.add("Next event: $title ($t)")
                }
            }
        }

        // 5. Battery % & charging + 6. Temperature
        runCatching {
            val batt = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (batt != null) {
                val level = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = batt.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                val pct = (level * 100) / scale
                val status = batt.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
                val tempC = batt.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
                val chg = if (charging) "+" else ""
                val tempStr = if (tempC > 0f) " ${tempC.toInt()}C" else ""
                parts.add("Bat: $pct%$chg$tempStr")
            }
        }

        // 7. Free RAM
        runCatching {
            val actMgr = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            actMgr.getMemoryInfo(mi)
            val freeGb = mi.availMem / (1024.0 * 1024.0 * 1024.0)
            parts.add(String.format(Locale.US, "RAM: %.1fG free", freeGb))
        }

        // 8. Free storage
        runCatching {
            val sf = StatFs(Environment.getDataDirectory().path)
            val freeGb = (sf.availableBlocksLong * sf.blockSizeLong) / (1024.0 * 1024.0 * 1024.0)
            parts.add(String.format(Locale.US, "Disk: %.0fG free", freeGb))
        }

        // 9. Power Save / DND
        runCatching {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isPowerSaveMode) parts.add("PowerSave: ON")
        }
        runCatching {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL) {
                parts.add("DND: ON")
            }
        }

        // 10. Network state
        runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            val net = when {
                caps == null -> "Offline"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile"
                else -> "Online"
            }
            parts.add("Net: $net")
        }

        // 11. Headphones / Bluetooth audio + 12. Ringer & media volume %
        runCatching {
            val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val outputs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val bt = outputs.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
            val wired = outputs.any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
            if (bt) parts.add("Audio: BT")
            else if (wired) parts.add("Audio: Wired")

            val ringer = when (audio.ringerMode) {
                AudioManager.RINGER_MODE_SILENT -> "Silent"
                AudioManager.RINGER_MODE_VIBRATE -> "Vibrate"
                else -> null
            }
            val maxV = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val curV = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            val volPct = (curV * 100) / maxV
            if (ringer != null) parts.add("$ringer Vol:$volPct%") else parts.add("Vol:$volPct%")
        }

        // 13. Screen brightness %
        runCatching {
            val b = Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
            val pct = ((b * 100) / 255).coerceIn(0, 100)
            parts.add("Bright:$pct%")
        }

        // 14. Active foreground app (via AccessibilityService if enabled)
        runCatching {
            val pkg = ForgeAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString()
            if (!pkg.isNullOrBlank()) {
                val label = pkg.substringAfterLast('.')
                parts.add("App:$label")
            }
        }

        // 15. Currently playing song + 16. Driver Mode
        val play = ForgeMusicService.playback.value
        play.currentTrack?.let { tr ->
            val st = if (play.isPlaying) "playing" else "paused"
            parts.add("Music:${tr.title.take(28)}($st)")
        }
        if (ForgeMusicLibrary.loadDriverModePref(ctx)) {
            val vol = ForgeMusicLibrary.loadDriverVolumePref(ctx)
            parts.add("Driver:ON(${vol}%)")
        }

        // 17. Active downloads (omit when 0)
        runCatching {
            val dl = ForgeDownloadStore.snapshot.value.items.filter { it.status == DownloadStatus.DOWNLOADING }
            if (dl.isNotEmpty()) {
                val spd = formatSpeed(dl.sumOf { it.speedBps })
                parts.add("DL:${dl.size}($spd)")
            }
        }

        // 18. Short clipboard preview (single line, max 60 chars, only if non-empty)
        runCatching {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString()
                ?.replace('\n', ' ')?.replace('\r', ' ')?.trim().orEmpty()
            if (clip.isNotEmpty()) {
                parts.add("Clip:'${clip.take(60)}'")
            }
        }

        // 19. Orientation & loaded model
        val orient = if (ctx.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) "land" else null
        if (orient != null) parts.add(orient)
        if (!loadedModelName.isNullOrBlank()) {
            val m = loadedModelName.removeSuffix(".gguf").take(20)
            val ctxInfo = if (contextSize != null && contextSize > 0) " c$contextSize" else ""
            parts.add("Model:$m$ctxInfo")
        }

        // 20. Locale/region hint (zero GPS drain)
        val region = Locale.getDefault().country
        if (!region.isNullOrBlank()) parts.add("Reg:$region")

        return "[CTX: ${parts.joinToString(" | ")}]"
    }
}
