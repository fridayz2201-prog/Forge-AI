package com.forgeai.app.core

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

enum class TermuxBridgeStatus {
    READY,
    NEEDS_PERMISSION,
    NOT_INSTALLED
}

/**
 * Zero-daemon, zero-polling, one-shot bridge to Termux via RUN_COMMAND Intent.
 * Uses 0 idle RAM and 0 idle battery.
 */
object ForgeTermuxBridge {

    const val TERMUX_PKG = "com.termux"
    const val TERMUX_API_PKG = "com.termux.api"
    const val RUN_COMMAND_PERMISSION = "com.termux.permission.RUN_COMMAND"
    private const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
    private const val SERVICE_CLASS = "com.termux.app.RunCommandService"
    private const val BASH_PATH = "/data/data/com.termux/files/usr/bin/bash"
    private const val HOME_DIR = "/data/data/com.termux/files/home"

    const val BOOTSTRAP_CMD =
        "mkdir -p ~/.termux && (grep -qxF 'allow-external-apps = true' ~/.termux/termux.properties 2>/dev/null || echo 'allow-external-apps = true' >> ~/.termux/termux.properties) && termux-setup-storage && pkg install -y python ffmpeg termux-api && pip install -U yt-dlp"

    fun isTermuxInstalled(ctx: Context): Boolean = isPackageInstalled(ctx, TERMUX_PKG)

    fun isTermuxApiInstalled(ctx: Context): Boolean = isPackageInstalled(ctx, TERMUX_API_PKG)

    private fun isPackageInstalled(ctx: Context, pkg: String): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                ctx.packageManager.getPackageInfo(pkg, 0)
            }
            true
        }.getOrDefault(false)
    }

    fun hasRunPermission(ctx: Context): Boolean {
        return ContextCompat.checkSelfPermission(ctx, RUN_COMMAND_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun getStatus(ctx: Context): TermuxBridgeStatus {
        if (!isTermuxInstalled(ctx)) return TermuxBridgeStatus.NOT_INSTALLED
        if (!hasRunPermission(ctx)) return TermuxBridgeStatus.NEEDS_PERMISSION
        return TermuxBridgeStatus.READY
    }

    fun statusSummary(ctx: Context): String {
        val shizuku = ForgeShizukuBridge.getStatus(ctx)
        val termux = getStatus(ctx)
        val api = if (isTermuxApiInstalled(ctx)) "READY" else "NOT_INSTALLED"
        return "Bridges — Shizuku: $shizuku • Termux: $termux • Termux:API: $api"
    }

    fun copyBootstrapCommand(ctx: Context): Boolean {
        return runCatching {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("FORGE Termux setup", BOOTSTRAP_CMD))
            true
        }.getOrDefault(false)
    }

    fun openTermux(ctx: Context): Boolean {
        val launch = ctx.packageManager.getLaunchIntentForPackage(TERMUX_PKG) ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { ctx.startActivity(launch); true }.getOrDefault(false)
    }

    fun runShell(ctx: Context, command: String, background: Boolean = false): String {
        val clean = command.trim()
        if (clean.isEmpty()) return "Provide a Termux command to run."
        when (getStatus(ctx)) {
            TermuxBridgeStatus.NOT_INSTALLED ->
                return "Termux is not installed. Install Termux from F-Droid or GitHub first."
            TermuxBridgeStatus.NEEDS_PERMISSION ->
                return "Grant FORGE 'RUN_COMMAND' permission in Features → Connect All Bridges."
            TermuxBridgeStatus.READY -> Unit
        }
        val intent = Intent(ACTION_RUN_COMMAND).apply {
            component = ComponentName(TERMUX_PKG, SERVICE_CLASS)
            putExtra("com.termux.RUN_COMMAND_PATH", BASH_PATH)
            putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-lc", clean))
            putExtra("com.termux.RUN_COMMAND_WORKDIR", HOME_DIR)
            putExtra("com.termux.RUN_COMMAND_BACKGROUND", background)
        }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && background) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
            "Sent to Termux: $clean"
        }.getOrElse { e ->
            "Termux bridge failed (${e.javaClass.simpleName}). Check allow-external-apps=true in Termux."
        }
    }

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\"'\"'") + "'"

    fun downloadYtMp3(ctx: Context, url: String): String {
        val q = shellQuote(url.trim())
        return runShell(ctx, "yt-dlp -P /sdcard/Download -x --audio-format mp3 $q", background = false)
    }

    fun downloadYtVideo(ctx: Context, url: String): String {
        val q = shellQuote(url.trim())
        return runShell(ctx, "yt-dlp -P /sdcard/Download $q", background = false)
    }

    fun wifiScan(ctx: Context): String {
        if (!isTermuxApiInstalled(ctx)) return "Install Termux:API (same source as Termux) for Wi-Fi scan."
        return runShell(ctx, "termux-wifi-scaninfo", background = false)
    }

    fun snapPhoto(ctx: Context): String {
        if (!isTermuxApiInstalled(ctx)) return "Install Termux:API (same source as Termux) for camera."
        val out = "/sdcard/Download/forge_${System.currentTimeMillis()}.jpg"
        return runShell(ctx, "termux-camera-photo -c 0 $out", background = true)
    }

    fun transmitIr(ctx: Context, freqHz: Int, patternCsv: String): String {
        if (!isTermuxApiInstalled(ctx)) return "Install Termux:API (same source as Termux) for IR blaster."
        val cleanPattern = patternCsv.filter { it.isDigit() || it == ',' }
        if (cleanPattern.isEmpty()) return "Provide IR pattern, e.g. ir 38000 9000,4500,560,560"
        return runShell(ctx, "termux-infrared-transmit -f $freqHz $cleanPattern", background = true)
    }
}
