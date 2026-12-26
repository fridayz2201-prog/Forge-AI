package com.forgeai.app.overlay

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.provider.AlarmClock
import android.provider.Browser
import android.provider.CalendarContract
import android.provider.Settings
import android.view.KeyEvent
import com.forgeai.app.download.ForgeAudioExtractor
import com.forgeai.app.core.ForgeShizukuBridge
import com.forgeai.app.files.ForgeFileOps
import com.forgeai.app.download.ForgeDownloadService
import com.forgeai.app.download.ForgeDownloadStore
import com.forgeai.app.download.extractFirstUrl
import com.forgeai.app.music.ForgeMusicLibrary
import com.forgeai.app.music.ForgeMusicService
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed class CommandResult {
    data class Handled(val message: String, val speak: Boolean = true, val dismissHud: Boolean = false) : CommandResult()
    data class PromptRewrite(val promptForLlm: String, val statusLabel: String) : CommandResult()
    data object None : CommandResult()
}

/**
 * Fast, offline command router supporting 19 easy voice commands on Android 12+.
 * Falls back to CommandResult.None so open-ended questions go to the local Qwen LLM.
 */
object ForgeCommandRouter {

    fun tryExecute(ctx: Context, rawText: String, lastUserQuery: String = ""): CommandResult {
        var text = rawText.trim()
        if (text.isEmpty()) return CommandResult.None
        // Strip natural wake/polite lead-ins so phrasing stays super flexible
        text = text.replaceFirst(
            Regex("(?i)^(?:hey\\s+|ok\\s+|yo\\s+|hai\\s+|halo\\s+)?(?:forge[,\\s]+)?(?:please\\s+|can you\\s+|could you\\s+|would you\\s+|tolong\\s+|bisa\\s+|boleh\\s+)?"),
            ""
        ).trim()
        if (text.isEmpty()) return CommandResult.None
        val lower = text.lowercase(Locale.getDefault()).trimEnd('.', '!', '?')

        // ---- 1. Battery (#10, EN + ID) ----
        if (lower.contains("battery") || lower.contains("baterai")) {
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val charging = bm.isCharging
            val msg = if (lower.contains("baterai")) {
                "Baterai $pct%" + if (charging) " dan sedang diisi." else ", tidak sedang diisi."
            } else {
                "Battery is $pct%" + if (charging) " and charging." else ", not charging."
            }
            return CommandResult.Handled(msg)
        }

        // ---- 2. Time & Date (#11, EN + ID) ----
        if (lower.contains("jam berapa") || lower.contains("pukul berapa") || lower == "jam") {
            val t = SimpleDateFormat("HH:mm", Locale("id", "ID")).format(Date())
            return CommandResult.Handled("Sekarang jam $t.")
        }
        if (lower == "time" || lower.contains("what time")) {
            val t = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
            return CommandResult.Handled("It's $t.")
        }
        if (lower.contains("tanggal berapa") || lower.contains("hari apa") || lower == "tanggal") {
            val d = SimpleDateFormat("EEEE, d MMMM yyyy", Locale("id", "ID")).format(Date())
            return CommandResult.Handled("Hari ini $d.")
        }
        if (lower == "date" || lower.contains("what's the date") || lower.contains("today's date") || lower.contains("what day")) {
            val d = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.getDefault()).format(Date())
            return CommandResult.Handled("Today is $d.")
        }

        // ---- 3. Take a note (existing) ----
        val notePrefixes = listOf(
            "take a note and write ", "take a note saying ", "take a note ",
            "write a note saying ", "write a note ", "create a note ",
            "make a note ", "new note ", "note "
        )
        for (p in notePrefixes) {
            if (lower.startsWith(p)) {
                val body = text.substring(p.length).trim()
                if (body.isNotEmpty()) return CommandResult.Handled(openNoteWithText(ctx, body))
            }
        }

        // ---- 4. Show / Set Alarm (#1, #2) ----
        if (lower.contains("show alarm") || lower.contains("my alarm") || lower == "alarms") {
            return openSafe(ctx, Intent(AlarmClock.ACTION_SHOW_ALARMS), "Opening your alarms.")
        }
        if (lower.contains("alarm")) {
            val m = Regex("""(\d{1,2})(?::(\d{2})|\s+(\d{2}))?\s*(am|pm)?""").find(lower)
            if (m != null) {
                var hour = m.groupValues[1].toIntOrNull() ?: 7
                val min = (m.groupValues[2].ifEmpty { m.groupValues[3] }).toIntOrNull() ?: 0
                val ampm = m.groupValues[4]
                if (ampm == "pm" && hour in 1..11) hour += 12
                if (ampm == "am" && hour == 12) hour = 0
                hour = hour.coerceIn(0, 23)
                val safeMin = min.coerceIn(0, 59)
                val i = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(AlarmClock.EXTRA_HOUR, hour)
                    putExtra(AlarmClock.EXTRA_MINUTES, safeMin)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                }
                val label = String.format(Locale.getDefault(), "%02d:%02d", hour, safeMin)
                return openSafe(ctx, i, "Alarm set for $label.")
            }
        }

        // ---- 5. Timer (EN + ID) ----
        Regex("""(?:timer|pengatur waktu)\s+(?:for\s+|selama\s+)?(\d+)\s*(second|sec|minute|min|hour|hr|detik|menit|jam)s?""").find(lower)?.let { m ->
            val amount = m.groupValues[1].toIntOrNull() ?: return@let
            val unit = m.groupValues[2]
            val sec = when {
                unit.startsWith("h") || unit == "jam" -> amount * 3600
                unit.startsWith("m") -> amount * 60
                else -> amount
            }
            val i = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, sec)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            }
            val msg = if (unit in listOf("detik", "menit", "jam")) "Timer diatur selama $amount $unit." else "Timer set for $amount $unit."
            return openSafe(ctx, i, msg)
        }

        // ---- 6. Flashlight (EN + ID) ----
        if (lower.contains("flashlight") || lower.contains("torch") || lower.contains("senter")) {
            if (lower.contains("off") || lower.contains("stop") || lower.contains("close") ||
                lower.contains("mati") || lower.contains("tutup")) {
                return CommandResult.Handled(setTorch(ctx, false))
            }
            if (lower.contains("on") || lower.contains("start") || lower.contains("open") ||
                lower.contains("nyala") || lower.contains("hidup") || lower.contains("buka")) {
                return CommandResult.Handled(setTorch(ctx, true))
            }
        }

        // ---- 7. Call / Dial (#3) ----
        if (lower.startsWith("call ") || lower.startsWith("dial ")) {
            val target = text.substringAfter(' ').trim()
            val digits = target.filter { it.isDigit() || it == '+' }
            val i = if (digits.length >= 3) {
                Intent(Intent.ACTION_DIAL, Uri.parse("tel:$digits"))
            } else {
                Intent(Intent.ACTION_DIAL)
            }
            return openSafe(ctx, i, if (digits.length >= 3) "Opening dialer for $digits." else "Opening dialer for $target.")
        }

        // ---- 8. SMS / WhatsApp draft (#4) ----
        if (lower.startsWith("whatsapp ")) {
            val body = text.substring(9).trim()
            val i = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                setPackage("com.whatsapp")
                putExtra(Intent.EXTRA_TEXT, body)
            }
            return openSafe(ctx, i, "Opening WhatsApp with your message.", "WhatsApp not installed.")
        }
        if (lower.startsWith("text ") || lower.startsWith("sms ")) {
            val body = text.substringAfter(' ').trim()
            val i = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")).apply {
                putExtra("sms_body", body)
            }
            return openSafe(ctx, i, "Opening SMS draft.")
        }

        // ---- 9. Media Playback (FORGE Music built-in offline player) ----
        if (lower in listOf("driver mode on", "turn on driver mode", "enable driver mode")) {
            ForgeMusicService.setDriverMode(ctx, true)
            val pct = ForgeMusicLibrary.loadDriverVolumePref(ctx)
            return CommandResult.Handled("Driver Mode ON. Volume locked at $pct%.")
        }
        if (lower in listOf("driver mode off", "turn off driver mode", "disable driver mode")) {
            ForgeMusicService.setDriverMode(ctx, false)
            return CommandResult.Handled("Driver Mode OFF.")
        }

        // ---- Fast-lane Device Settings via Native APIs / Shizuku (zero AI wait) ----
        val settingMap = mapOf(
            "shizuku status" to "status",
            "connect shizuku" to "connect",
            "grant shizuku" to "connect",
            "wifi on" to "wifi_on", "turn on wifi" to "wifi_on", "enable wifi" to "wifi_on",
            "wifi off" to "wifi_off", "turn off wifi" to "wifi_off", "disable wifi" to "wifi_off",
            "mobile data on" to "data_on", "data on" to "data_on", "turn on data" to "data_on", "turn on mobile data" to "data_on",
            "mobile data off" to "data_off", "data off" to "data_off", "turn off data" to "data_off", "turn off mobile data" to "data_off",
            "bluetooth on" to "bt_on", "bt on" to "bt_on", "turn on bluetooth" to "bt_on",
            "bluetooth off" to "bt_off", "bt off" to "bt_off", "turn off bluetooth" to "bt_off",
            "airplane mode on" to "airplane_on", "flight mode on" to "airplane_on", "turn on airplane mode" to "airplane_on",
            "airplane mode off" to "airplane_off", "flight mode off" to "airplane_off", "turn off airplane mode" to "airplane_off",
            "gps on" to "gps_on", "location on" to "gps_on", "turn on gps" to "gps_on", "turn on location" to "gps_on",
            "gps off" to "gps_off", "location off" to "gps_off", "turn off gps" to "gps_off", "turn off location" to "gps_off",
            "battery saver on" to "battery_saver_on", "power saver on" to "battery_saver_on", "turn on battery saver" to "battery_saver_on",
            "battery saver off" to "battery_saver_off", "power saver off" to "battery_saver_off", "turn off battery saver" to "battery_saver_off",
            "auto sync on" to "sync_on", "sync on" to "sync_on",
            "auto sync off" to "sync_off", "sync off" to "sync_off",
            "dark mode on" to "dark_on", "dark mode off" to "dark_off",
            "nfc on" to "nfc_on", "nfc off" to "nfc_off",
            "dnd on" to "dnd_on", "do not disturb on" to "dnd_on",
            "dnd off" to "dnd_off", "do not disturb off" to "dnd_off",
            "auto rotate on" to "autorotate_on", "auto rotate off" to "autorotate_off",
            // Bahasa Indonesia Shizuku / device settings
            "wifi hidup" to "wifi_on", "nyalakan wifi" to "wifi_on", "hidupkan wifi" to "wifi_on",
            "wifi mati" to "wifi_off", "matikan wifi" to "wifi_off",
            "data hidup" to "data_on", "nyalakan data" to "data_on", "hidupkan data" to "data_on", "data seluler hidup" to "data_on",
            "data mati" to "data_off", "matikan data" to "data_off", "data seluler mati" to "data_off",
            "bluetooth hidup" to "bt_on", "nyalakan bluetooth" to "bt_on", "hidupkan bluetooth" to "bt_on",
            "bluetooth mati" to "bt_off", "matikan bluetooth" to "bt_off",
            "mode pesawat hidup" to "airplane_on", "nyalakan mode pesawat" to "airplane_on",
            "mode pesawat mati" to "airplane_off", "matikan mode pesawat" to "airplane_off",
            "gps hidup" to "gps_on", "lokasi hidup" to "gps_on", "nyalakan gps" to "gps_on", "nyalakan lokasi" to "gps_on",
            "gps mati" to "gps_off", "lokasi mati" to "gps_off", "matikan gps" to "gps_off", "matikan lokasi" to "gps_off",
            "hemat baterai hidup" to "battery_saver_on", "nyalakan hemat baterai" to "battery_saver_on",
            "hemat baterai mati" to "battery_saver_off", "matikan hemat baterai" to "battery_saver_off",
            "mode gelap hidup" to "dark_on", "nyalakan mode gelap" to "dark_on",
            "mode gelap mati" to "dark_off", "matikan mode gelap" to "dark_off",
            "nfc hidup" to "nfc_on", "nyalakan nfc" to "nfc_on",
            "nfc mati" to "nfc_off", "matikan nfc" to "nfc_off",
            "jangan ganggu hidup" to "dnd_on", "jangan ganggu mati" to "dnd_off",
            "putar otomatis hidup" to "autorotate_on", "putar otomatis mati" to "autorotate_off"
        )
        settingMap[lower]?.let { act ->
            return CommandResult.Handled(ForgeShizukuBridge.executeSetting(ctx, act))
        }
        Regex("""^(?:refresh rate\s+)?(60|90|120)\s*hz$""", RegexOption.IGNORE_CASE).find(lower)?.let { m ->
            return CommandResult.Handled(ForgeShizukuBridge.executeSetting(ctx, "refresh_rate", m.groupValues[1]))
        }
        Regex("""^(?:set\s+|atur\s+)?(?:brightness|kecerahan)\s+(?:to\s+|ke\s+)?(\d{1,3})%?$""", RegexOption.IGNORE_CASE).find(lower)?.let { m ->
            return CommandResult.Handled(ForgeShizukuBridge.executeSetting(ctx, "brightness", m.groupValues[1]))
        }
        if (lower in listOf("pause", "pause music", "stop music", "jeda", "jeda musik", "hentikan musik")) {
            val music = ForgeMusicService.instance
            if (music != null && ForgeMusicService.playback.value.currentTrack != null) {
                music.pause()
                return CommandResult.Handled("Paused.")
            }
            sendMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PAUSE)
            return CommandResult.Handled("Paused.")
        }
        if (lower in listOf("play any music", "play random music", "shuffle music", "play shuffle music", "play my music")) {
            val songs = ForgeMusicLibrary.state.value.songs
            if (songs.isNotEmpty()) {
                ForgeMusicService.playQueue(ctx, songs, (0 until songs.size).random(), shuffle = true)
                return CommandResult.Handled("Shuffling your music in FORGE.", speak = true, dismissHud = true)
            }
            return CommandResult.Handled("No songs loaded yet. Open the Music tab and tap Grant Permission & Scan.")
        }
        if (lower in listOf("play music", "resume music", "play song", "open music")) {
            val music = ForgeMusicService.instance
            if (music != null && ForgeMusicService.playback.value.currentTrack != null && lower != "open music") {
                music.resume()
                return CommandResult.Handled("Resumed music.")
            }
            val songs = ForgeMusicLibrary.state.value.songs
            if (songs.isNotEmpty()) {
                ForgeMusicService.playQueue(ctx, songs, 0, shuffle = false)
                return CommandResult.Handled("Playing your music in FORGE.", speak = true, dismissHud = true)
            }
            return CommandResult.Handled("No songs loaded yet. Open the Music tab and tap Grant Permission & Scan.")
        }
        if (lower in listOf("play", "resume")) {
            val music = ForgeMusicService.instance
            if (music != null && ForgeMusicService.playback.value.currentTrack != null) {
                music.resume()
                return CommandResult.Handled("Playing.")
            }
            sendMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PLAY)
            return CommandResult.Handled("Playing.")
        }
        if (lower in listOf("next", "next song", "skip", "skip song", "next track")) {
            val music = ForgeMusicService.instance
            if (music != null && ForgeMusicService.playback.value.currentTrack != null) {
                music.next()
                return CommandResult.Handled("Skipped to next song.")
            }
            sendMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_NEXT)
            return CommandResult.Handled("Skipped to next song.")
        }
        if (lower in listOf("previous", "previous song", "last song", "back song")) {
            val music = ForgeMusicService.instance
            if (music != null && ForgeMusicService.playback.value.currentTrack != null) {
                music.previous()
                return CommandResult.Handled("Previous song.")
            }
            sendMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            return CommandResult.Handled("Previous song.")
        }

        // ---- 10. Volume Control (#7) ----
        if (lower.contains("volume") || lower == "mute" || lower == "unmute") {
            return CommandResult.Handled(handleVolume(ctx, lower))
        }

        // ---- 11. Screen Brightness (#8) ----
        if (lower.contains("brightness") || lower.contains("dim screen") || lower.contains("dim the screen")) {
            return CommandResult.Handled(handleBrightness(ctx, lower))
        }

        // ---- 12. Quick Settings Panels (#9) ----
        if (lower.contains("wifi") || lower.contains("wi-fi")) {
            return openSafe(ctx, Intent(Settings.Panel.ACTION_WIFI), "Opening Wi-Fi settings.")
        }
        if (lower.contains("bluetooth")) {
            return openSafe(ctx, Intent(Settings.ACTION_BLUETOOTH_SETTINGS), "Opening Bluetooth settings.")
        }
        if (lower.contains("hotspot")) {
            return openSafe(ctx, Intent(Settings.ACTION_WIRELESS_SETTINGS), "Opening hotspot settings.")
        }
        if (lower.contains("airplane")) {
            return openSafe(ctx, Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS), "Opening airplane mode settings.")
        }

        // ---- 12c. Download Manager (fast-lane) ----
        val hasHttpUrl = lower.contains("http://") || lower.contains("https://")
        val wantsAudio = lower.contains("mp3") || lower.contains(" as audio") ||
            lower.contains(" to audio") || lower.startsWith("extract audio ") ||
            lower.startsWith("convert ")
        if (wantsAudio && hasHttpUrl) {
            val url = extractFirstUrl(text)
            if (url != null) {
                return CommandResult.Handled(ForgeAudioExtractor.startAudioDownload(ctx, url))
            }
        }
        // Song-name MP3 flow: "give me mp3 of Bruno Mars - Die With A Smile"
        if (lower.contains("mp3") && !hasHttpUrl) {
            val songMatch = Regex(
                """(?i)(?:give me|get me|download|find|grab|fetch|make|save)?\s*(?:the\s+|an?\s+|this\s+)?mp3\s+(?:of|for|from)?\s*(.+)$"""
            ).find(text)
                ?: Regex(
                    """(?i)(?:download|get|grab|save)\s+(.+?)\s+(?:as|to|in)\s+mp3\b"""
                ).find(text)
            val songQuery = songMatch?.groupValues?.getOrNull(1)
                ?.trim()
                ?.trimEnd('.', '!', '?')
                ?.trim()
                .orEmpty()
            if (songQuery.length >= 2 && songQuery.lowercase(Locale.getDefault()) !in listOf("this", "it", "link", "url", "that")) {
                val enc = URLEncoder.encode(songQuery, "UTF-8")
                val ytUri = Uri.parse("https://www.youtube.com/results?search_query=$enc")
                val braveIntent = Intent(Intent.ACTION_VIEW, ytUri).apply {
                    setPackage("com.brave.browser")
                    putExtra(Browser.EXTRA_APPLICATION_ID, ctx.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                return try {
                    ctx.startActivity(braveIntent)
                    CommandResult.Handled(
                        "Opened YouTube in Brave for '$songQuery'. Copy the video link and switch back to FORGE — tap MP3 on the banner to grab it.",
                        dismissHud = true
                    )
                } catch (_: Exception) {
                    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, ytUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    CommandResult.Handled(
                        "Opened YouTube search for '$songQuery'. Copy the video link and switch back to FORGE — tap MP3 on the banner to grab it.",
                        dismissHud = true
                    )
                }
            }
        }
        if (lower.startsWith("download ") && (lower.contains("http://") || lower.contains("https://"))) {
            val url = extractFirstUrl(text)
            if (url != null) {
                val item = ForgeDownloadService.enqueueUrl(ctx, url, autoStart = true)
                return if (item != null) {
                    CommandResult.Handled("Queued download: ${item.filename}.")
                } else {
                    CommandResult.Handled("Could not queue that URL.")
                }
            }
        }
        if (lower in listOf("pause downloads", "pause download", "pause all downloads")) {
            ForgeDownloadService.pauseAll(ctx)
            return CommandResult.Handled("All downloads paused.")
        }
        if (lower in listOf("resume downloads", "resume download", "resume all downloads")) {
            ForgeDownloadService.resumeAll(ctx)
            return CommandResult.Handled("Resuming downloads.")
        }
        if (lower in listOf("download status", "downloads status", "my downloads", "active downloads")) {
            return CommandResult.Handled(ForgeDownloadStore.statusSummary(ctx))
        }
        if (lower in listOf("open downloads", "show downloads", "download manager")) {
            ForgeDownloadService.openDownloadsTick.value = System.currentTimeMillis()
            val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (launch != null) runCatching { ctx.startActivity(launch) }
            return CommandResult.Handled("Opening Downloads.", dismissHud = true)
        }

        // ---- 12d. Full File Manager Engine (all 20 fast-lane commands) ----
        if (lower in listOf("confirm delete", "yes delete", "confirm deletion")) {
            return CommandResult.Handled(ForgeFileOps.confirmPendingDelete())
        }
        if (lower in listOf("cancel delete", "abort delete", "no delete")) {
            return CommandResult.Handled(ForgeFileOps.cancelPendingDelete())
        }
        if (lower in listOf("clear selection", "unselect all", "deselect all")) {
            return CommandResult.Handled(ForgeFileOps.clearSelection())
        }
        if (lower in listOf("find largest files", "largest files", "biggest files")) {
            return CommandResult.Handled(ForgeFileOps.findLargestFiles())
        }
        if (lower in listOf("find largest folders", "largest folders", "biggest folders", "heavy folders")) {
            return CommandResult.Handled(ForgeFileOps.findLargestFolders())
        }
        if (lower in listOf("find empty folders", "empty folders", "find 0 byte folders", "find zero byte folders")) {
            return CommandResult.Handled(ForgeFileOps.findEmptyFolders())
        }
        val deleteZeroFolderRe = Regex(
            """^(?:delete|remove|clean|clear)\s+(?:all\s+|every\s+)?(?:folders?|dirs?|directories?)\s+(?:that\s+)?(?:has|have|with|of)?\s*(?:0|zero)\s*[- ]?bytes?(?:\s+weight)?$|^delete\s+(?:0|zero)\s*[- ]?bytes?\s+folders?$|^delete\s+(?:all\s+)?empty\s+folders?$|^remove\s+(?:all\s+)?empty\s+folders?$""",
            RegexOption.IGNORE_CASE
        )
        if (deleteZeroFolderRe.matches(lower.trim())) {
            return CommandResult.Handled(ForgeFileOps.stageDeleteZeroByteFolders())
        }
        if (lower in listOf("find duplicate files", "find duplicates", "duplicate files")) {
            return CommandResult.Handled(ForgeFileOps.findDuplicateFiles())
        }
        Regex("""(?i)(?:find|search)\s+old\s+files(?:\s+older\s+than\s+(\d+)\s*days?)?""").find(text)?.let { m ->
            val days = m.groupValues[1].toIntOrNull() ?: 30
            return CommandResult.Handled(ForgeFileOps.findOldFiles(days))
        }
        Regex("""(?i)(?:search|find)\s+(?:me\s+)?(?:every\s+|any\s+)?(?:files?|folders?|dirs?|directories?)\s+(?:that\s+)?starts?\s+with\s+(.+)$""").find(text)?.let { m ->
            return CommandResult.Handled(ForgeFileOps.searchStartsWith(m.groupValues[1].trim().trimEnd('.')))
        }
        Regex("""(?i)(?:search|find)\s+(?:me\s+)?(?:every\s+|any\s+)?(?:files?|folders?|dirs?|directories?)\s+(?:that\s+)?ends?\s+with\s+(.+)$""").find(text)?.let { m ->
            return CommandResult.Handled(ForgeFileOps.searchEndsWith(m.groupValues[1].trim().trimEnd('.')))
        }
        Regex("""(?i)(?:search|find)\s+(?:me\s+)?(?:files?|folders?|dirs?|directories?)\s+(.+)$""").find(text)?.let { m ->
            return CommandResult.Handled(ForgeFileOps.searchContains(m.groupValues[1].trim()))
        }
        Regex("""(?i)^folder\s+size\s+(?:of\s+)?(.+)$""").find(text)?.let { m ->
            return CommandResult.Handled(ForgeFileOps.folderSize(m.groupValues[1].trim()))
        }
        Regex("""(?i)^list\s+files?\s+(?:in\s+)?(.+)$""").find(text)?.let { m ->
            return CommandResult.Handled(ForgeFileOps.listFolder(m.groupValues[1].trim()))
        }
        Regex("""(?i)^file\s+info\s+(?:for\s+|of\s+)?(.+)$""").find(text)?.let { m ->
            return CommandResult.Handled(ForgeFileOps.fileInfo(m.groupValues[1].trim()))
        }
        Regex("""(?i)^open\s+file\s+(.+)$""").find(text)?.let { m ->
            return CommandResult.Handled(ForgeFileOps.openFile(ctx, m.groupValues[1].trim()))
        }
        Regex("""(?i)^select\s+files?\s+(.+)$""").find(text)?.let { m ->
            val pat = m.groupValues[1].trim()
            val mapped = when {
                pat.lowercase(Locale.getDefault()).startsWith("starting with ") -> "starts:" + pat.substring(14).trim()
                pat.lowercase(Locale.getDefault()).startsWith("starts with ") -> "starts:" + pat.substring(12).trim()
                pat.lowercase(Locale.getDefault()).startsWith("ending with ") -> "ends:" + pat.substring(12).trim()
                pat.lowercase(Locale.getDefault()).startsWith("ends with ") -> "ends:" + pat.substring(10).trim()
                else -> pat
            }
            return CommandResult.Handled(ForgeFileOps.selectByPattern(mapped))
        }
        Regex("""(?i)^move\s+selected\s+to\s+(.+)$""").find(text)?.let { m ->
            return CommandResult.Handled(ForgeFileOps.moveSelected(m.groupValues[1].trim()))
        }
        Regex("""(?i)^move\s+file\s+(.+?)\s+to\s+(.+)$""").find(text)?.let { m ->
            return CommandResult.Handled(ForgeFileOps.moveSingle(m.groupValues[1].trim(), m.groupValues[2].trim()))
        }
        Regex("""(?i)^copy\s+selected\s+to\s+(.+)$""").find(text)?.let { m ->
            return CommandResult.Handled(ForgeFileOps.copySelected(m.groupValues[1].trim()))
        }
        Regex("""(?i)^copy\s+file\s+(.+?)\s+to\s+(.+)$""").find(text)?.let { m ->
            return CommandResult.Handled(ForgeFileOps.copySingle(m.groupValues[1].trim(), m.groupValues[2].trim()))
        }
        Regex("""(?i)^rename\s+file\s+(.+?)\s+to\s+(.+)$""").find(text)?.let { m ->
            return CommandResult.Handled(ForgeFileOps.renameSingle(m.groupValues[1].trim(), m.groupValues[2].trim()))
        }
        Regex("""(?i)^create\s+folder\s+(.+?)(?:\s+in\s+(.+))?$""").find(text)?.let { m ->
            return CommandResult.Handled(ForgeFileOps.createFolder(m.groupValues[1].trim(), m.groupValues[2].trim()))
        }
        if (lower in listOf("zip selected", "compress selected")) {
            return CommandResult.Handled(ForgeFileOps.zipSelected())
        }
        Regex("""(?i)^(?:zip|compress)\s+(.+)$""").find(text)?.let { m ->
            return CommandResult.Handled(ForgeFileOps.zipSingle(m.groupValues[1].trim()))
        }
        Regex("""(?i)^(?:unzip|extract)\s+(.+)$""").find(text)?.let { m ->
            return CommandResult.Handled(ForgeFileOps.unzipSingle(m.groupValues[1].trim()))
        }
        if (lower in listOf("delete selected", "remove selected")) {
            return CommandResult.Handled(ForgeFileOps.stageDelete("selected"))
        }
        Regex("""(?i)^delete\s+(?:every\s+)?files?\s+(?:that\s+)?starts?\s+with\s+(.+)$""").find(text)?.let { m ->
            return CommandResult.Handled(ForgeFileOps.stageDelete("starts:" + m.groupValues[1].trim()))
        }
        Regex("""(?i)^delete\s+(?:every\s+)?files?\s+(?:that\s+)?ends?\s+with\s+(.+)$""").find(text)?.let { m ->
            return CommandResult.Handled(ForgeFileOps.stageDelete("ends:" + m.groupValues[1].trim()))
        }
        Regex("""(?i)^delete\s+file\s+(.+)$""").find(text)?.let { m ->
            return CommandResult.Handled(ForgeFileOps.stageDelete(m.groupValues[1].trim()))
        }

        // ---- 12b. Escalate last question (or new one) to ChatGPT Temporary Chat ----
        val askGptRegex = Regex("(?i)^(?:let'?s\\s+)?(?:ask\\s+chat\\s*gpt|ask\\s+gpt)(?:\\s+about\\s+that|\\s+that|\\s+this)?(?:\\s*[:,]?\\s+(.+))?$")
        askGptRegex.find(text)?.let { m ->
            val explicit = m.groupValues[1].trim()
                .replaceFirst(Regex("(?i)^(?:about\\s+that|that|this)$"), "")
                .trim()
            val query = explicit.ifEmpty { lastUserQuery.trim() }
            if (query.isEmpty()) {
                return CommandResult.Handled("Ask me a question first, or say: ask ChatGPT <your question>.")
            }
            return openChatGptTempChat(ctx, query)
        }

        // ---- 13. Google Maps Navigation (#13) ----
        val navPrefixes = listOf("navigate to ", "navigate ", "directions to ", "directions ", "map ")
        for (p in navPrefixes) {
            if (lower.startsWith(p)) {
                val place = text.substring(p.length).trim()
                if (place.isNotEmpty()) {
                    val uri = Uri.parse("google.navigation:q=" + Uri.encode(place))
                    val i = Intent(Intent.ACTION_VIEW, uri).setPackage("com.google.android.apps.maps")
                    return openSafe(ctx, i, "Navigating to $place.", "Google Maps not found.")
                }
            }
        }

        // ---- 13b. Auto Scroll 1-10 (minutes) for Reels / TikTok ----
        if (lower in listOf("stop scroll", "stop auto scroll", "auto scroll off", "cancel scroll", "cancel auto scroll")) {
            val svc = ForgeAccessibilityService.instance
            return if (svc != null && svc.stopAutoScroll()) {
                CommandResult.Handled("Auto scroll stopped.", speak = true, dismissHud = true)
            } else {
                CommandResult.Handled("Auto scroll wasn't running.")
            }
        }
        Regex("(?i)^auto\\s*scroll\\s+(10|[1-9])(?:\\s*(?:min|minute|minutes))?$").find(lower)?.let { m ->
            val mins = m.groupValues[1].toIntOrNull() ?: return@let
            val svc = ForgeAccessibilityService.instance
            return if (svc != null && svc.startAutoScroll(mins)) {
                val label = if (mins == 1) "1 minute" else "$mins minutes"
                CommandResult.Handled("Auto scroll ON every $label.", speak = true, dismissHud = true)
            } else {
                openSafe(
                    ctx,
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                    "Turn on FORGE Accessibility to use auto scroll."
                )
            }
        }

        // ---- 13c. Open Website <domain/url> in Brave ----
        val siteRegex = Regex("(?i)^(?:open\\s+website|open\\s+site|go\\s+to\\s+website|visit)\\s+(.+)$")
        siteRegex.find(text)?.let { m ->
            val rawSite = m.groupValues[1].trim().trimEnd('.', '!', '?')
                .replace(Regex("(?i)\\s+dot\\s+"), ".")
                .replace(Regex("\\s*\\.\\s*"), ".")
                .replace(" ", "")
            if (rawSite.isNotEmpty()) {
                val url = when {
                    rawSite.startsWith("http://", ignoreCase = true) ||
                        rawSite.startsWith("https://", ignoreCase = true) -> rawSite
                    rawSite.contains(".") -> "https://$rawSite"
                    else -> "https://$rawSite.com"
                }
                return openInBrave(ctx, url, "Opening $rawSite in Brave.")
            }
        }

        // ---- 14. Open YouTube & Web Search directly in Brave ----
        if (lower in listOf(
                "open youtube on brave", "open youtube in brave",
                "youtube on brave", "youtube in brave", "open youtube"
            )
        ) {
            return openInBrave(ctx, "https://m.youtube.com", "Opening YouTube in Brave.")
        }
        val playYtRegex = Regex("(?i)^(?:open\\s+youtube\\s+(?:and\\s+)?play|play\\s+on\\s+youtube|play|search\\s+youtube\\s+for|youtube\\s+search|youtube)\\s+(.+?)(?:\\s+(?:on|in)\\s+(?:youtube|brave))*$")
        if (lower != "play" && lower != "play music" && lower != "play song") {
            playYtRegex.find(text)?.let { m ->
                val q = m.groupValues[1].trim().trim('"', '\'')
                if (q.isNotEmpty()) {
                    if (!lower.contains("youtube") && !lower.contains("brave")) {
                        val localMatch = ForgeMusicLibrary.findLocalSongByQuery(q)
                        if (localMatch != null) {
                            val songs = ForgeMusicLibrary.state.value.songs
                            val idx = songs.indexOfFirst { it.id == localMatch.id }.coerceAtLeast(0)
                            ForgeMusicService.playQueue(ctx, songs, idx, shuffle = false)
                            return CommandResult.Handled(
                                "Playing ${localMatch.title} offline.",
                                speak = true,
                                dismissHud = true
                            )
                        }
                    }
                    val enc = URLEncoder.encode(q, "UTF-8")
                    val wantsAutoPlay = lower.startsWith("play ") || lower.startsWith("open youtube and play") || lower.startsWith("open youtube play")
                    val res = openInBrave(
                        ctx,
                        "https://m.youtube.com/results?search_query=$enc",
                        if (wantsAutoPlay) "Playing $q on YouTube." else "Opening YouTube for $q in Brave."
                    )
                    if (wantsAutoPlay) {
                        val svc = ForgeAccessibilityService.instance
                        if (svc != null) {
                            svc.scheduleClickFirstYouTubeVideo(initialDelayMs = 2400L)
                        } else {
                            return CommandResult.Handled(
                                "Opened $q in Brave. Turn on FORGE Accessibility to auto-play.",
                                speak = true,
                                dismissHud = true
                            )
                        }
                    }
                    return res
                }
            }
        }
        if (lower.startsWith("search ") || lower.startsWith("google ") || lower.startsWith("brave ")) {
            val q = text.replaceFirst(Regex("(?i)^(search|google|brave)\\s+(for\\s+)?"), "")
                .replaceFirst(Regex("(?i)\\s+(?:on|in)\\s+(?:brave|google|browser)$"), "")
                .trim()
            if (q.isNotEmpty()) {
                val enc = URLEncoder.encode(q, "UTF-8")
                return openInBrave(
                    ctx,
                    "https://www.google.com/search?q=$enc",
                    "Searching $q in Brave."
                )
            }
        }

        // ---- 15. Calendar Event / Reminder (#15) ----
        if (lower.startsWith("remind me ") || lower.startsWith("calendar ")) {
            val title = text.replaceFirst(Regex("(?i)^(remind me to|remind me|calendar)\\s+"), "").trim()
            val i = Intent(Intent.ACTION_INSERT).apply {
                data = CalendarContract.Events.CONTENT_URI
                putExtra(CalendarContract.Events.TITLE, title.ifEmpty { "Reminder" })
            }
            return openSafe(ctx, i, "Opening calendar for: $title")
        }

        // ---- 16. Read / Summarize Clipboard (#16) ----
        if (lower.contains("clipboard")) {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString()?.trim().orEmpty()
            if (clip.isEmpty()) return CommandResult.Handled("Your clipboard is empty.")
            if (lower.contains("summarize") || lower.contains("summary") || lower.contains("explain")) {
                return CommandResult.PromptRewrite(
                    "Summarize this clearly in 2 short sentences:\n$clip",
                    "Summarizing clipboard..."
                )
            }
            return CommandResult.Handled(clip.take(400))
        }

        // ---- 17 & 18. Accessibility Actions: Screenshot, Home, Recents, Lock ----
        if (lower.contains("screenshot")) {
            val svc = ForgeAccessibilityService.instance
            return if (svc != null && svc.takeScreenshotAction()) {
                CommandResult.Handled("Screenshot taken.")
            } else {
                openSafe(ctx, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), "Turn on FORGE Accessibility to take screenshots.")
            }
        }
        if (lower == "go home" || lower == "home screen") {
            val svc = ForgeAccessibilityService.instance
            return if (svc != null && svc.goHomeAction()) {
                CommandResult.Handled("Going home.", speak = false)
            } else {
                openSafe(ctx, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), "Turn on FORGE Accessibility first.")
            }
        }
        if (lower == "recents" || lower.contains("recent apps")) {
            val svc = ForgeAccessibilityService.instance
            return if (svc != null && svc.recentsAction()) {
                CommandResult.Handled("Opening recent apps.", speak = false)
            } else {
                openSafe(ctx, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), "Turn on FORGE Accessibility first.")
            }
        }
        if (lower == "lock" || lower == "lock screen") {
            val svc = ForgeAccessibilityService.instance
            return if (svc != null && svc.lockScreenAction()) {
                CommandResult.Handled("Locked.", speak = false)
            } else {
                openSafe(ctx, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), "Turn on FORGE Accessibility to lock screen.")
            }
        }

        // ---- 19. Read Unread Notifications (#19) ----
        if (lower.contains("notification") || lower.contains("what did i miss")) {
            val nl = ForgeNotificationListener.instance
            return if (nl != null) {
                CommandResult.Handled(nl.readRecentSummary())
            } else {
                openSafe(ctx, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS), "Turn on FORGE Notification Access first.")
            }
        }

        // ---- 20. Quick AI Prompt Shortcuts (#20) ----
        if (lower.startsWith("translate ")) {
            return CommandResult.PromptRewrite(
                "Translate clearly and only give the translation: $text",
                "Translating..."
            )
        }
        if (lower.startsWith("fix grammar")) {
            val body = text.substringAfter("grammar").trimStart(':', ' ')
            return CommandResult.PromptRewrite(
                "Fix grammar and spelling only, keep it natural: $body",
                "Fixing grammar..."
            )
        }
        if (lower.startsWith("explain ")) {
            val body = text.substring(8).trim()
            return CommandResult.PromptRewrite(
                "Explain simply like I'm a beginner in 2 short sentences: $body",
                "Explaining..."
            )
        }

        // ---- 21. Offline Calculator & Conversions (#12) ----
        tryMathOrConvert(lower)?.let { return CommandResult.Handled(it) }

        // ---- 22. Open any installed app (existing) ----
        for (p in listOf("open ", "launch ", "start ")) {
            if (lower.startsWith(p)) {
                val target = lower.substring(p.length).trim()
                if (target.isNotEmpty()) return CommandResult.Handled(launchAppByName(ctx, target))
            }
        }

        return CommandResult.None
    }

    private fun tryMathOrConvert(lower: String): String? {
        // X% of Y
        Regex("""(\d+(?:\.\d+)?)\s*(?:%|percent)\s+of\s+(\d+(?:\.\d+)?)""").find(lower)?.let { m ->
            val pct = m.groupValues[1].toDouble()
            val total = m.groupValues[2].toDouble()
            return "${fmtNum(pct)}% of ${fmtNum(total)} is ${fmtNum(total * pct / 100.0)}."
        }
        // Unit conversions
        Regex("""(\d+(?:\.\d+)?)\s*(miles?|mi|km|kilometers?|kg|lb|pounds?|c|f)\s+(?:to|in)\s+(miles?|mi|km|kilometers?|kg|lb|pounds?|c|f)""").find(lower)?.let { m ->
            val v = m.groupValues[1].toDouble()
            val from = m.groupValues[2].first()
            val to = m.groupValues[3].first()
            val res = when {
                from == 'm' && to == 'k' -> v * 1.60934 to "km"
                from == 'k' && to == 'm' -> v / 1.60934 to "miles"
                from == 'k' && (to == 'l' || to == 'p') -> v * 2.20462 to "lb"
                (from == 'l' || from == 'p') && to == 'k' -> v / 2.20462 to "kg"
                from == 'c' && to == 'f' -> (v * 9.0 / 5.0 + 32.0) to "°F"
                from == 'f' && to == 'c' -> ((v - 32.0) * 5.0 / 9.0) to "°C"
                else -> null
            }
            if (res != null) return "${fmtNum(v)} = ${fmtNum(res.first)} ${res.second}."
        }
        // Simple arithmetic (a + b, a - b, a * b, a / b)
        Regex("""(\d+(?:\.\d+)?)\s*(\+|plus|-|minus|\*|x|times|/|divided by)\s*(\d+(?:\.\d+)?)""").find(lower)?.let { m ->
            val a = m.groupValues[1].toDouble()
            val op = m.groupValues[2]
            val b = m.groupValues[3].toDouble()
            val r = when (op) {
                "+", "plus" -> a + b
                "-", "minus" -> a - b
                "*", "x", "times" -> a * b
                "/", "divided by" -> if (b != 0.0) a / b else return "Cannot divide by zero."
                else -> return null
            }
            return "${fmtNum(r)}."
        }
        return null
    }

    private fun fmtNum(v: Double): String {
        return if (v % 1.0 == 0.0) v.toLong().toString() else String.format(Locale.getDefault(), "%.2f", v)
    }

    private fun handleVolume(ctx: Context, lower: String): String {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (lower.contains("unmute")) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
            return "Unmuted."
        }
        if (lower.contains("mute")) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
            return "Muted."
        }
        Regex("""(\d{1,3})""").find(lower)?.let { m ->
            val pct = (m.groupValues[1].toIntOrNull() ?: 50).coerceIn(0, 100)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, (max * pct) / 100, AudioManager.FLAG_SHOW_UI)
            return "Volume set to $pct%."
        }
        if (lower.contains("up") || lower.contains("louder") || lower.contains("increase")) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            return "Volume up."
        }
        if (lower.contains("down") || lower.contains("quieter") || lower.contains("lower")) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            return "Volume down."
        }
        return "Try: volume up, volume down, mute, or volume 50."
    }

    private fun handleBrightness(ctx: Context, lower: String): String {
        if (!Settings.System.canWrite(ctx)) {
            val i = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${ctx.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { ctx.startActivity(i) }
            return "Allow 'Modify system settings' for FORGE to control brightness."
        }
        val level = when {
            lower.contains("max") || lower.contains("full") || lower.contains("high") -> 255
            lower.contains("dim") || lower.contains("low") || lower.contains("min") -> 25
            else -> Regex("""(\d{1,3})""").find(lower)?.groupValues?.get(1)?.toIntOrNull()
                ?.coerceIn(5, 100)?.let { (it * 255) / 100 } ?: 128
        }
        Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, level)
        val pct = (level * 100) / 255
        return "Brightness set to $pct%."
    }

    private fun sendMediaKey(ctx: Context, keyCode: Int) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    private fun openChatGptTempChat(ctx: Context, query: String): CommandResult {
        val pm = ctx.packageManager
        val launch = pm.getLaunchIntentForPackage("com.openai.chatgpt")
            ?: run {
                val mainIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
                val apps = pm.queryIntentActivities(mainIntent, 0)
                val match = apps.firstOrNull {
                    val name = it.loadLabel(pm).toString().lowercase(Locale.getDefault())
                    name.contains("chatgpt") || name.contains("chat gpt")
                }
                match?.let { pm.getLaunchIntentForPackage(it.activityInfo.packageName) }
            }
            ?: return CommandResult.Handled("ChatGPT app not found on this device.")

        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(launch)
            val svc = ForgeAccessibilityService.instance
            if (svc != null) {
                svc.scheduleAskChatGptTemporaryChat(query, initialDelayMs = 2000L)
                CommandResult.Handled("Asking ChatGPT in Temporary Chat.", speak = true, dismissHud = true)
            } else {
                CommandResult.Handled(
                    "Opened ChatGPT. Turn on FORGE Accessibility to auto-type and send.",
                    speak = true,
                    dismissHud = true
                )
            }
        } catch (_: Exception) {
            CommandResult.Handled("Could not open ChatGPT.")
        }
    }


    private fun openInBrave(ctx: Context, url: String, okMsg: String): CommandResult {
        val uri = Uri.parse(url)
        val braveIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage("com.brave.browser")
            putExtra(Browser.EXTRA_APPLICATION_ID, ctx.packageName) // Reuse 1 single tab
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            ctx.startActivity(braveIntent)
            CommandResult.Handled(okMsg, speak = true, dismissHud = true)
        } catch (_: Exception) {
            // Fallback to default browser if Brave isn't installed
            val fallback = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                ctx.startActivity(fallback)
                CommandResult.Handled(okMsg.replace(" in Brave", ""), speak = true, dismissHud = true)
            } catch (_: Exception) {
                CommandResult.Handled("Could not open browser on this device.")
            }
        }
    }

    private fun openSafe(ctx: Context, intent: Intent, okMsg: String, failMsg: String = "Could not open that on this device."): CommandResult {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            CommandResult.Handled(okMsg)
        } catch (_: Exception) {
            CommandResult.Handled(failMsg)
        }
    }

    private fun openNoteWithText(ctx: Context, body: String): String {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "FORGE Note")
            putExtra(Intent.EXTRA_TEXT, body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            ctx.startActivity(Intent.createChooser(shareIntent, "Save note to...").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "Opening notes with: \"$body\""
        } catch (_: Exception) {
            "Could not open a notes app."
        }
    }

    private fun setTorch(ctx: Context, enabled: Boolean): String {
        return try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return "Flashlight not available."
            cm.setTorchMode(cameraId, enabled)
            if (enabled) "Flashlight turned on." else "Flashlight turned off."
        } catch (_: Exception) {
            "Could not toggle flashlight."
        }
    }

    private fun launchAppByName(ctx: Context, target: String): String {
        val pm = ctx.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, 0)
        val match = apps.firstOrNull { it.loadLabel(pm).toString().lowercase(Locale.getDefault()) == target }
            ?: apps.firstOrNull { it.loadLabel(pm).toString().lowercase(Locale.getDefault()).contains(target) }
        return if (match != null) {
            val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (launch != null) {
                ctx.startActivity(launch)
                "Opening ${match.loadLabel(pm)}."
            } else {
                "Could not launch ${match.loadLabel(pm)}."
            }
        } else {
            "App \"$target\" not found."
        }
    }
}
