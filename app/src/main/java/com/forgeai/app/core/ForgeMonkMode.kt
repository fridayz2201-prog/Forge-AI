package com.forgeai.app.core

import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.forgeai.app.download.DownloadStatus
import com.forgeai.app.download.ForgeDownloadService
import com.forgeai.app.download.ForgeDownloadStore
import com.forgeai.app.overlay.ForgeOverlayService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

data class MonkTip(
    val title: String,
    val detail: String,
    val ok: Boolean,
    val actionLabel: String? = null,
    val actionIntent: String? = null
)

data class MonkReport(
    val enabled: Boolean = false,
    val batteryPct: Int = -1,
    val isCharging: Boolean = false,
    val tempC: Float = 0f,
    val voltageMv: Int = 0,
    val availRamMb: Long = 0L,
    val totalRamMb: Long = 0L,
    val powerSaveOn: Boolean = false,
    val efficiencyScore: Int = 0,
    val tips: List<MonkTip> = emptyList(),
    val autoActionsDone: List<String> = emptyList()
)

/**
 * Monk Mode — ultra-light battery efficiency state & live phone scanner.
 * Zero background polling, 0% battery when idle.
 */
object ForgeMonkMode {

    private const val PREFS = "forge_monk_prefs"
    private const val KEY_ENABLED = "monk_enabled"

    private val _report = MutableStateFlow(MonkReport())
    val report: StateFlow<MonkReport> = _report.asStateFlow()

    fun isEnabled(ctx: Context): Boolean {
        return ctx.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)
    }

    fun setEnabled(ctx: Context, enabled: Boolean, unloadAi: (() -> Unit)? = null): MonkReport {
        val appCtx = ctx.applicationContext
        appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()

        val done = mutableListOf<String>()
        if (enabled) {
            // 1. Unload AI model to free RAM & stop background CPU
            runCatching {
                if (unloadAi != null) {
                    unloadAi()
                    done.add("Unloaded AI model (freed RAM & CPU)")
                } else if (ForgeNative.isLoaded) {
                    ForgeNative.nativeUnloadModel()
                    done.add("Unloaded AI model (freed RAM & CPU)")
                }
            }
            // 2. Pause active downloads
            runCatching {
                val activeDl = ForgeDownloadStore.getItems(appCtx)
                    .count { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED }
                if (activeDl > 0) {
                    ForgeDownloadService.pauseAll(appCtx)
                    done.add("Paused $activeDl active/queued download(s)")
                }
            }
            // 3. Dim screen to ~15% if WRITE_SETTINGS is granted
            runCatching {
                if (Settings.System.canWrite(appCtx)) {
                    Settings.System.putInt(appCtx.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                    Settings.System.putInt(appCtx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 38)
                    done.add("Dimmed screen brightness to ~15%")
                }
            }
            // 4. Stop floating HUD overlay to cut background wakeups
            runCatching {
                appCtx.stopService(Intent(appCtx, ForgeOverlayService::class.java))
                done.add("Stopped floating HUD overlay")
            }
        }
        return scan(appCtx, done)
    }

    fun scan(ctx: Context, autoActionsDone: List<String> = emptyList()): MonkReport {
        val appCtx = ctx.applicationContext
        val enabled = isEnabled(appCtx)

        // Battery telemetry
        val bm = appCtx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(-1, 100)
        val charging = bm.isCharging
        val battIntent = appCtx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val rawTemp = battIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val tempC = rawTemp / 10f
        val voltageMv = battIntent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0

        // RAM telemetry
        val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val mem = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(mem)
        val availMb = mem.availMem / (1024L * 1024L)
        val totalMb = mem.totalMem / (1024L * 1024L)

        // Power Saver
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val powerSave = pm.isPowerSaveMode

        // Connectivity
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val onWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val onCell = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true

        // Bluetooth
        val btOn = runCatching {
            @Suppress("DEPRECATION")
            BluetoothAdapter.getDefaultAdapter()?.isEnabled == true
        }.getOrDefault(false)

        // Brightness
        val brightness = runCatching {
            Settings.System.getInt(appCtx.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(128)
        val brightnessPct = ((brightness / 255f) * 100f).toInt().coerceIn(0, 100)

        // Active downloads
        val dlActive = runCatching {
            ForgeDownloadStore.getItems(appCtx)
                .count { it.status == DownloadStatus.DOWNLOADING }
        }.getOrDefault(0)

        val tips = mutableListOf<MonkTip>()
        var score = 100

        if (powerSave) {
            tips.add(MonkTip("Battery Saver", "ON — background throttling active", true))
        } else {
            score -= 20
            tips.add(MonkTip("Battery Saver", "OFF — turn ON to cut standby drain", false, "Open", Settings.ACTION_BATTERY_SAVER_SETTINGS))
        }

        if (brightnessPct <= 25) {
            tips.add(MonkTip("Brightness", "$brightnessPct% — very efficient", true))
        } else {
            score -= 15
            tips.add(MonkTip("Brightness", "$brightnessPct% — lower under 25% for long life", false, "Display", Settings.ACTION_DISPLAY_SETTINGS))
        }

        if (onCell && !onWifi) {
            score -= 15
            tips.add(MonkTip("Mobile Data", "Active — cellular radio drains 2-3x more than Wi-Fi or Airplane Mode", false, "Airplane", Settings.ACTION_AIRPLANE_MODE_SETTINGS))
        } else if (onWifi) {
            tips.add(MonkTip("Network", "Wi-Fi (efficient). Turn off when sleeping for ~1%/hr", true))
        } else {
            tips.add(MonkTip("Network", "Offline / Airplane — maximum standby savings", true))
        }

        if (btOn) {
            score -= 10
            tips.add(MonkTip("Bluetooth", "ON — turn off if no earbuds/watch connected", false, "Bluetooth", Settings.ACTION_BLUETOOTH_SETTINGS))
        } else {
            tips.add(MonkTip("Bluetooth", "OFF", true))
        }

        if (dlActive > 0) {
            score -= 15
            tips.add(MonkTip("Downloads", "$dlActive active transfer(s) running", false))
        } else {
            tips.add(MonkTip("Downloads", "Idle (0% drain)", true))
        }

        if (tempC >= 38f) {
            score -= 10
            tips.add(MonkTip("Temperature", String.format(Locale.getDefault(), "%.1f°C — warm battery drains faster", tempC), false))
        } else if (tempC > 0f) {
            tips.add(MonkTip("Temperature", String.format(Locale.getDefault(), "%.1f°C — cool & healthy", tempC), true))
        }

        if (availMb < 1200L) {
            score -= 10
            tips.add(MonkTip("Background RAM", "${availMb} MB free — close heavy apps in Recents", false))
        } else {
            tips.add(MonkTip("Background RAM", "${availMb} MB free", true))
        }

        tips.add(MonkTip("Location / GPS", "Turn off GPS when not delivering to hit ~1%/hr standby", true, "Location", Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            tips.add(MonkTip("Refresh Rate & Sync", "Keep 60Hz & pause Auto-Sync when you want extreme battery", true, "Sync", Settings.ACTION_SYNC_SETTINGS))
        }

        val finalReport = MonkReport(
            enabled = enabled,
            batteryPct = pct,
            isCharging = charging,
            tempC = tempC,
            voltageMv = voltageMv,
            availRamMb = availMb,
            totalRamMb = totalMb,
            powerSaveOn = powerSave,
            efficiencyScore = score.coerceIn(0, 100),
            tips = tips,
            autoActionsDone = autoActionsDone
        )
        _report.value = finalReport
        return finalReport
    }

    fun summaryText(ctx: Context): String {
        val r = scan(ctx)
        val okCount = r.tips.count { it.ok }
        val needCount = r.tips.count { !it.ok }
        return buildString {
            append("Monk Mode is ${if (r.enabled) "ON" else "OFF"} • Score: ${r.efficiencyScore}/100\n")
            append("Battery: ${r.batteryPct}% (${if (r.isCharging) "charging" else "on battery"}) • ${String.format(Locale.getDefault(), "%.1f°C", r.tempC)} • RAM free: ${r.availRamMb} MB\n")
            append("$okCount optimal, $needCount tip(s) to improve:\n")
            r.tips.filter { !it.ok }.forEach { t ->
                append("- ${t.title}: ${t.detail}\n")
            }
        }.trimEnd()
    }
}
