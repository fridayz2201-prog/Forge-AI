package com.forgeai.app.core

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.provider.Settings
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Method

enum class ShizukuStatus {
    NOT_INSTALLED,
    NOT_RUNNING,
    NEEDS_PERMISSION,
    READY
}

/**
 * Zero-overhead, auto-connecting Shizuku bridge for privileged Android settings.
 * Uses zero background polling or extra services — runs one-shot shell commands
 * strictly when invoked by the user or ForgeAgent.
 */
object ForgeShizukuBridge {

    const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    private const val REQ_CODE = 7321

    fun isInstalled(ctx: Context): Boolean {
        return runCatching {
            ctx.packageManager.getPackageInfo(SHIZUKU_PKG, 0)
            true
        }.getOrDefault(false)
    }

    fun getStatus(ctx: Context): ShizukuStatus {
        if (!isInstalled(ctx)) return ShizukuStatus.NOT_INSTALLED
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) return ShizukuStatus.NOT_RUNNING
        val perm = runCatching { Shizuku.checkSelfPermission() }.getOrDefault(PackageManager.PERMISSION_DENIED)
        return if (perm == PackageManager.PERMISSION_GRANTED) ShizukuStatus.READY else ShizukuStatus.NEEDS_PERMISSION
    }

    fun requestPermission(): Boolean {
        return runCatching {
            if (!Shizuku.pingBinder()) return false
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return true
            Shizuku.requestPermission(REQ_CODE)
            true
        }.getOrDefault(false)
    }

    fun openShizukuApp(ctx: Context): Boolean {
        return runCatching {
            val intent = ctx.packageManager.getLaunchIntentForPackage(SHIZUKU_PKG)
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return false
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun statusText(ctx: Context): String {
        return when (getStatus(ctx)) {
            ShizukuStatus.NOT_INSTALLED -> "Shizuku not installed. Install Shizuku from Play Store or F-Droid."
            ShizukuStatus.NOT_RUNNING -> "Shizuku is installed but not running. Open Shizuku and tap Start (Wireless debugging)."
            ShizukuStatus.NEEDS_PERMISSION -> {
                requestPermission()
                "Shizuku is running. Tap Allow on the popup to wire it to FORGE."
            }
            ShizukuStatus.READY -> "Shizuku connected & ready. Full device settings unlocked."
        }
    }

    private fun findNewProcessMethod(): Method? {
        return runCatching {
            Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }
        }.getOrNull()
    }

    fun runShell(ctx: Context, command: String): Pair<Boolean, String> {
        when (getStatus(ctx)) {
            ShizukuStatus.NOT_INSTALLED -> return false to "Shizuku is not installed."
            ShizukuStatus.NOT_RUNNING -> return false to "Shizuku is not running. Open Shizuku and tap Start."
            ShizukuStatus.NEEDS_PERMISSION -> {
                requestPermission()
                return false to "Tap Allow on the Shizuku permission popup, then try again."
            }
            ShizukuStatus.READY -> Unit
        }
        return runCatching {
            val method = findNewProcessMethod()
                ?: return false to "Shizuku newProcess API unavailable on this version."
            val proc = method.invoke(null, arrayOf("sh", "-c", command), null, null) as? Process
                ?: return false to "Failed to start Shizuku shell process."
            val out = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText().trim() }
            val err = BufferedReader(InputStreamReader(proc.errorStream)).use { it.readText().trim() }
            val code = proc.waitFor()
            if (code == 0) {
                true to out
            } else {
                false to (err.ifBlank { out.ifBlank { "Command failed (exit $code)." } })
            }
        }.getOrElse { t ->
            false to "Shizuku error: ${t.message ?: t.javaClass.simpleName}"
        }
    }

    /**
     * Executes a named device setting change. Uses zero-overhead native Android APIs
     * when available (volume, brightness), and Shizuku for protected system toggles.
     */
    fun executeSetting(ctx: Context, rawAction: String, rawValue: String = ""): String {
        val action = rawAction.trim().lowercase().replace("-", "_").replace(" ", "_")
        val value = rawValue.trim()

        return when (action) {
            "status", "shizuku_status" -> statusText(ctx)
            "connect", "request_permission" -> {
                val st = getStatus(ctx)
                if (st == ShizukuStatus.NOT_RUNNING) {
                    openShizukuApp(ctx)
                    "Opening Shizuku. Tap Start, then return to FORGE."
                } else {
                    statusText(ctx)
                }
            }

            // Native zero-overhead volume control
            "volume" -> {
                val pct = value.toIntOrNull()?.coerceIn(0, 100)
                    ?: return "Specify volume 0–100."
                runCatching {
                    val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    val target = ((pct * max) / 100f).toInt().coerceIn(0, max)
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                    "Media volume set to $pct%."
                }.getOrElse { "Could not set volume: ${it.message}" }
            }

            // Brightness: native if WRITE_SETTINGS granted, else Shizuku
            "brightness" -> {
                val pct = value.toIntOrNull()?.coerceIn(1, 100)
                    ?: return "Specify brightness 1–100."
                val level = ((pct * 255) / 100).coerceIn(1, 255)
                if (Settings.System.canWrite(ctx)) {
                    runCatching {
                        Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                        Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, level)
                        "Brightness set to $pct%."
                    }.getOrElse { "Could not set brightness: ${it.message}" }
                } else {
                    val (ok, msg) = runShell(ctx, "settings put system screen_brightness_mode 0 && settings put system screen_brightness $level")
                    if (ok) "Brightness set to $pct%." else msg
                }
            }

            // Protected system toggles via Shizuku
            "wifi_on" -> runToggle(ctx, "svc wifi enable", "Wi-Fi turned ON.")
            "wifi_off" -> runToggle(ctx, "svc wifi disable", "Wi-Fi turned OFF.")
            "data_on", "mobile_data_on" -> runToggle(ctx, "svc data enable", "Mobile Data turned ON.")
            "data_off", "mobile_data_off" -> runToggle(ctx, "svc data disable", "Mobile Data turned OFF.")
            "bt_on", "bluetooth_on" -> runToggle(ctx, "cmd bluetooth_manager enable", "Bluetooth turned ON.")
            "bt_off", "bluetooth_off" -> runToggle(ctx, "cmd bluetooth_manager disable", "Bluetooth turned OFF.")
            "airplane_on", "flight_on" -> runToggle(ctx, "cmd connectivity airplane-mode enable", "Airplane Mode turned ON.")
            "airplane_off", "flight_off" -> runToggle(ctx, "cmd connectivity airplane-mode disable", "Airplane Mode turned OFF.")
            "gps_on", "location_on" -> runToggle(ctx, "settings put secure location_mode 3", "Location/GPS turned ON.")
            "gps_off", "location_off" -> runToggle(ctx, "settings put secure location_mode 0", "Location/GPS turned OFF.")
            "nfc_on" -> runToggle(ctx, "svc nfc enable", "NFC turned ON.")
            "nfc_off" -> runToggle(ctx, "svc nfc disable", "NFC turned OFF.")
            "battery_saver_on", "power_saver_on" -> runToggle(ctx, "settings put global low_power 1", "Battery Saver turned ON.")
            "battery_saver_off", "power_saver_off" -> runToggle(ctx, "settings put global low_power 0", "Battery Saver turned OFF.")
            "sync_on", "auto_sync_on" -> runToggle(ctx, "settings put global auto_sync_master 1", "Auto-Sync turned ON.")
            "sync_off", "auto_sync_off" -> runToggle(ctx, "settings put global auto_sync_master 0", "Auto-Sync turned OFF.")
            "dark_on", "dark_mode_on" -> runToggle(ctx, "cmd uimode night yes", "Dark Mode turned ON.")
            "dark_off", "dark_mode_off" -> runToggle(ctx, "cmd uimode night no", "Dark Mode turned OFF.")
            "dnd_on" -> runToggle(ctx, "cmd notification set_dnd priority", "Do Not Disturb turned ON.")
            "dnd_off" -> runToggle(ctx, "cmd notification set_dnd off", "Do Not Disturb turned OFF.")
            "autorotate_on", "auto_rotate_on" -> runToggle(ctx, "settings put system accelerometer_rotation 1", "Auto-Rotate turned ON.")
            "autorotate_off", "auto_rotate_off" -> runToggle(ctx, "settings put system accelerometer_rotation 0", "Auto-Rotate turned OFF.")

            "refresh_rate" -> {
                val hz = value.filter { it.isDigit() }.toIntOrNull()?.coerceIn(60, 120)
                    ?: return "Specify refresh rate: 60, 90, or 120."
                runToggle(
                    ctx,
                    "settings put system peak_refresh_rate ${hz}.0 && settings put system min_refresh_rate ${hz}.0",
                    "Refresh rate set to ${hz}Hz."
                )
            }

            "screen_timeout" -> {
                val secs = value.filter { it.isDigit() }.toIntOrNull()?.coerceIn(15, 1800)
                    ?: return "Specify timeout in seconds (15–1800)."
                runToggle(
                    ctx,
                    "settings put system screen_off_timeout ${secs * 1000}",
                    "Screen timeout set to ${secs}s."
                )
            }

            else -> "Unknown setting action '$action'."
        }
    }

    private fun runToggle(ctx: Context, cmd: String, okMsg: String): String {
        val (ok, out) = runShell(ctx, cmd)
        return if (ok) okMsg else out
    }
}
