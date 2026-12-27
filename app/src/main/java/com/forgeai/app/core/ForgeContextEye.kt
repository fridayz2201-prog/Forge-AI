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
 * Ultra-fast, zero-polling ambient context engine.
 * Always emits only a tiny ~8-token clock tag so Qwen prefill stays instant.
 * Extra phone signals (battery, RAM, disk, calendar, audio, clipboard, app)
 * are read and attached ONLY when the user's message actually asks about them.
 */
object ForgeContextEye {

    private val CTX_PREFIX_RE = Regex("""^\[[^\]]{6,160}\]\s*""")

    fun stripCtxTag(text: String): String {
        var out = text
        var guard = 0
        while (guard < 4 && CTX_PREFIX_RE.containsMatchIn(out)) {
            out = CTX_PREFIX_RE.replaceFirst(out, "")
            guard++
        }
        return out
    }

    fun buildCompactLine(
        ctx: Context,
        userQuery: String = "",
        loadedModelName: String? = null,
        contextSize: Int? = null
    ): String {
        val q = userQuery.lowercase(Locale.getDefault())
        val parts = ArrayList<String>(6)
        val now = Date()
        val cal = Calendar.getInstance()

        // Always-on tiny clock tag (~8 tokens, <0.1 ms, zero IPC)
        val dateStr = SimpleDateFormat("EEE MMM d HH:mm", Locale.getDefault()).format(now)
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val period = when (hour) {
            in 5..11 -> "morn"
            in 12..16 -> "aft"
            in 17..21 -> "eve"
            else -> "night"
        }
        parts.add("$dateStr $period")

        // Only run heavier lookups when the query actually cares about them
        val wantSchedule = q.contains("alarm") || q.contains("event") || q.contains("calendar") ||
            q.contains("schedule") || q.contains("meeting") || q.contains("remind") || q.contains("tomorrow") ||
            q.contains("jadwal") || q.contains("acara") || q.contains("kalender") || q.contains("rapat") || q.contains("besok")
        val wantPower = q.contains("bat") || q.contains("charg") || q.contains("power") ||
            q.contains("hot") || q.contains("temp") || q.contains("drain") || q.contains("percent") || q.contains("dnd") ||
            q.contains("baterai") || q.contains("cas") || q.contains("daya") || q.contains("panas") || q.contains("suhu") || q.contains("boros")
        val wantPerf = q.contains("ram") || q.contains("mem") || q.contains("slow") ||
            q.contains("lag") || q.contains("speed") || q.contains("model") || q.contains("ctx") ||
            q.contains("memori") || q.contains("lambat") || q.contains("lemot") || q.contains("kecepatan")
        val wantDisk = q.contains("disk") || q.contains("storage") || q.contains("space") ||
            q.contains("full") || q.contains("gb") || q.contains("size") || q.contains("file") ||
            q.contains("penyimpanan") || q.contains("ruang") || q.contains("penuh") || q.contains("ukuran") || q.contains("berkas")
        val wantNet = q.contains("wifi") || q.contains("wi-fi") || q.contains("net") ||
            q.contains("data") || q.contains("online") || q.contains("offline") || q.contains("signal") ||
            q.contains("sinyal") || q.contains("jaringan")
        val wantAudio = q.contains("music") || q.contains("song") || q.contains("vol") ||
            q.contains("sound") || q.contains("audio") || q.contains("bluetooth") || q.contains("silent") || q.contains("driver") ||
            q.contains("musik") || q.contains("lagu") || q.contains("suara") || q.contains("hening")
        val wantBright = q.contains("bright") || q.contains("screen") || q.contains("dim") || q.contains("dark") ||
            q.contains("kecerahan") || q.contains("layar") || q.contains("redup") || q.contains("gelap")
        val wantApp = q.contains("app") || q.contains("screen") || q.contains("this") || q.contains("here") || q.contains("what is") ||
            q.contains("aplikasi") || q.contains("apa ini")
        val wantDl = q.contains("download") || q.contains("dl") || q.contains("unduh")
        val wantClip = q.contains("clip") || q.contains("paste") || q.contains("copy") || q.contains("copied") || q.contains("summarize") ||
            q.contains("salin") || q.contains("tempel") || q.contains("ringkas")

        if (wantSchedule) {
            runCatching {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val next = am.nextAlarmClock?.triggerTime ?: 0L
                if (next > System.currentTimeMillis()) {
                    parts.add("Alarm:${SimpleDateFormat("EEE HH:mm", Locale.getDefault()).format(Date(next))}")
                }
            }
            runCatching {
                val endOfDay = (cal.clone() as Calendar).apply {
                    set(Calendar.HOUR_OF_DAY, 23); set(Calendar.MINUTE, 59); set(Calendar.SECOND, 59)
                }.timeInMillis
                ctx.contentResolver.query(
                    CalendarContract.Events.CONTENT_URI,
                    arrayOf(CalendarContract.Events.TITLE, CalendarContract.Events.DTSTART),
                    "${CalendarContract.Events.DTSTART} >= ? AND ${CalendarContract.Events.DTSTART} <= ?",
                    arrayOf(System.currentTimeMillis().toString(), endOfDay.toString()),
                    "${CalendarContract.Events.DTSTART} ASC"
                )?.use { c ->
                    if (c.moveToFirst()) {
                        val t = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(c.getLong(1)))
                        val title = c.getString(0)?.trim()?.take(24).orEmpty()
                        if (title.isNotEmpty()) parts.add("Event:$title($t)")
                    }
                }
            }
        }

        if (wantPower) {
            runCatching {
                val batt = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                if (batt != null) {
                    val lvl = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val sc = batt.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                    val status = batt.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    val chg = if (status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL) "+" else ""
                    val tempC = batt.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10
                    parts.add("Bat:${(lvl * 100) / sc}%$chg ${tempC}C")
                }
            }
            runCatching {
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
                if (pm.isPowerSaveMode) parts.add("PowerSave:ON")
            }
            runCatching {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL) parts.add("DND:ON")
            }
        }

        if (wantPerf) {
            runCatching {
                val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val mi = ActivityManager.MemoryInfo()
                am.getMemoryInfo(mi)
                parts.add(String.format(Locale.US, "RAM:%.1fG", mi.availMem / (1024.0 * 1024.0 * 1024.0)))
            }
            if (!loadedModelName.isNullOrBlank()) {
                val c = if (contextSize != null && contextSize > 0) " c$contextSize" else ""
                parts.add("Model:${loadedModelName.removeSuffix(".gguf").take(18)}$c")
            }
        }

        if (wantDisk) {
            runCatching {
                val sf = StatFs(Environment.getDataDirectory().path)
                val freeGb = (sf.availableBlocksLong * sf.blockSizeLong) / (1024.0 * 1024.0 * 1024.0)
                parts.add(String.format(Locale.US, "Disk:%.0fG", freeGb))
            }
        }

        if (wantNet) {
            runCatching {
                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val caps = cm.getNetworkCapabilities(cm.activeNetwork)
                val net = when {
                    caps == null -> "Off"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WiFi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cell"
                    else -> "On"
                }
                parts.add("Net:$net")
            }
        }

        if (wantAudio) {
            runCatching {
                val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val maxV = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val pct = (audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100) / maxV
                parts.add("Vol:$pct%")
                val outputs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                if (outputs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }) {
                    parts.add("BT:On")
                }
            }
            ForgeMusicService.playback.value.currentTrack?.let { tr ->
                val st = if (ForgeMusicService.playback.value.isPlaying) "play" else "pause"
                parts.add("Song:${tr.title.take(22)}($st)")
            }
            if (ForgeMusicLibrary.loadDriverModePref(ctx)) parts.add("Driver:ON")
        }

        if (wantBright) {
            runCatching {
                val b = Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
                parts.add("Bright:${((b * 100) / 255).coerceIn(0, 100)}%")
            }
        }

        if (wantApp) {
            runCatching {
                val pkg = ForgeAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString()
                if (!pkg.isNullOrBlank()) parts.add("App:${pkg.substringAfterLast('.')}")
            }
        }

        if (wantDl) {
            runCatching {
                val dl = ForgeDownloadStore.snapshot.value.items.filter { it.status == DownloadStatus.DOWNLOADING }
                if (dl.isNotEmpty()) parts.add("DL:${dl.size}(${formatSpeed(dl.sumOf { it.speedBps })})")
            }
        }

        if (wantClip) {
            runCatching {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString()
                    ?.replace('\n', ' ')?.replace('\r', ' ')?.trim().orEmpty()
                if (clip.isNotEmpty()) parts.add("Clip:'${clip.take(60)}'")
            }
        }

        return "[${parts.joinToString("|")}]"
    }
}
