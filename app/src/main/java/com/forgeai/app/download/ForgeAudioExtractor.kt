package com.forgeai.app.download

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import com.forgeai.app.music.ForgeMusicLibrary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.Locale

/**
 * Lightweight, zero-dependency audio extraction & converter pipeline:
 * 1) Direct audio links (.mp3/.m4a/.flac/.wav/.ogg/.opus) -> downloaded directly via ForgeDownloadService.
 * 2) Direct video links (.mp4/.webm/.mkv/.mov/.3gp) -> downloaded via ForgeDownloadService, then
 *    audio track stripped natively to .m4a using Android's MediaExtractor + MediaMuxer (0 KB extra deps).
 * 3) Webpage links (YouTube/TikTok/etc.) -> if user configured a Cobalt-compatible Converter API URL
 *    in Downloads -> Settings, sends POST JSON to fetch the direct audio URL and queues it.
 *    Otherwise copies the link and opens Brave so the user can convert it; ForgeDownloadWatcher
 *    auto-adds the finished audio file to FORGE Music.
 */
object ForgeAudioExtractor {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val AUDIO_EXTS = setOf("mp3", "m4a", "flac", "wav", "ogg", "aac", "opus")
    private val VIDEO_EXTS = setOf("mp4", "mkv", "webm", "avi", "mov", "3gp")

    fun isDirectAudioUrl(url: String): Boolean {
        val ext = extFromUrl(url)
        return ext in AUDIO_EXTS
    }

    fun isDirectVideoUrl(url: String): Boolean {
        val ext = extFromUrl(url)
        return ext in VIDEO_EXTS
    }

    private fun extFromUrl(url: String): String {
        return url.substringBefore('?').substringBefore('#').substringAfterLast('.', "")
            .lowercase(Locale.getDefault())
    }

    /**
     * Entry point for "download <url> as mp3" / "convert <url> to mp3".
     * Returns an immediate human-readable status message.
     */
    fun startAudioDownload(ctx: Context, rawUrl: String): String {
        val appCtx = ctx.applicationContext
        val url = rawUrl.trim()
        if (!isValidDownloadUrl(url)) return "Please provide a valid http:// or https:// link."

        // Case 1: Already a direct audio file
        if (isDirectAudioUrl(url)) {
            val item = ForgeDownloadService.enqueueUrl(appCtx, url, autoStart = true, extractAudioAfter = false)
            return if (item != null) "Downloading audio directly: '${item.filename}'."
            else "Could not queue that audio link."
        }

        // Case 2: Direct video file -> download & extract audio track natively to .m4a
        if (isDirectVideoUrl(url)) {
            val item = ForgeDownloadService.enqueueUrl(appCtx, url, autoStart = true, extractAudioAfter = true)
            return if (item != null) {
                "Downloading '${item.filename}' and extracting audio to .m4a natively when finished."
            } else {
                "Could not queue that video link."
            }
        }

        // Case 3: Webpage link (e.g. YouTube/social) -> use optional Converter API endpoint
        val apiUrl = ForgeDownloadStore.getSettings(appCtx).converterApiUrl.trim()
        if (apiUrl.isNotEmpty() && isValidDownloadUrl(apiUrl)) {
            scope.launch {
                val resolved = requestCobaltAudioUrl(apiUrl, url)
                if (resolved != null) {
                    val customName = resolved.second ?: "audio_${System.currentTimeMillis()}.mp3"
                    ForgeDownloadService.enqueueUrl(
                        appCtx,
                        resolved.first,
                        customName = customName,
                        autoStart = true,
                        extractAudioAfter = false
                    )
                } else {
                    copyAndFallbackNotice(appCtx, url)
                }
            }
            return "Asking your converter API for an MP3 link and queuing it in FORGE Downloads."
        }

        // Case 4: No converter API set -> copy link & open in browser so user can convert
        copyAndFallbackNotice(appCtx, url)
        return "Webpage links need a Converter API URL in Downloads -> Settings (like Cobalt) to convert automatically. I copied the link and opened it in your browser — once the MP3 finishes, FORGE Music picks it up automatically."
    }

    private fun copyAndFallbackNotice(ctx: Context, url: String) {
        runCatching {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("FORGE Audio Link", url))
        }
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
        }
    }

    /**
     * Calls a Cobalt-compatible JSON endpoint:
     * POST {"url": "...", "downloadMode": "audio", "audioFormat": "mp3"}
     * Expects JSON with "url" (and optional "filename").
     */
    private fun requestCobaltAudioUrl(apiUrl: String, targetUrl: String): Pair<String, String?>? {
        var conn: HttpURLConnection? = null
        return try {
            val endpoint = if (apiUrl.endsWith("/")) apiUrl else "$apiUrl/"
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 30_000
                doOutput = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("User-Agent", "FORGE-AI/0.16.0")
            }
            val payload = JSONObject()
                .put("url", targetUrl)
                .put("downloadMode", "audio")
                .put("audioFormat", "mp3")
                .toString()
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream ?: return null
            val body = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            if (code !in 200..299) return null

            val json = JSONObject(body)
            val dlUrl = json.optString("url", "").trim()
            if (!isValidDownloadUrl(dlUrl)) return null
            val fname = json.optString("filename", "").trim().ifBlank { null }
            Pair(dlUrl, fname)
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Natively strips the audio track from a downloaded video file into an .m4a file
     * using Android's built-in MediaExtractor + MediaMuxer (no FFmpeg, no re-encoding).
     * Returns the extracted .m4a File on success, or null if unsupported.
     */
    fun extractAudioTrack(ctx: Context, sourceVideo: File): File? {
        if (!sourceVideo.exists() || sourceVideo.length() <= 0L) return null
        val baseName = sourceVideo.nameWithoutExtension.ifBlank { "audio_${System.currentTimeMillis()}" }
        val outFile = File(sourceVideo.parentFile, "$baseName.m4a")
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            extractor.setDataSource(sourceVideo.absolutePath)
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || audioFormat == null) return null

            extractor.selectTrack(audioTrackIndex)
            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val muxTrack = muxer.addTrack(audioFormat)
            muxer.start()

            val maxInput = runCatching { audioFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) }.getOrDefault(0)
            val bufSize = if (maxInput > 0) maxInput else 256 * 1024
            val buffer = ByteBuffer.allocate(bufSize)
            val info = MediaCodec.BufferInfo()

            while (true) {
                info.offset = 0
                info.size = extractor.readSampleData(buffer, 0)
                if (info.size < 0) break
                info.presentationTimeUs = extractor.sampleTime
                info.flags = extractor.sampleFlags
                muxer.writeSampleData(muxTrack, buffer, info)
                extractor.advance()
            }

            muxer.stop()
            muxer.release()
            muxer = null

            // Notify MediaStore & refresh FORGE Music library
            MediaScannerConnection.scanFile(
                ctx.applicationContext,
                arrayOf(outFile.absolutePath),
                arrayOf("audio/mp4"),
                null
            )
            if (ForgeMusicLibrary.hasAudioPermission(ctx.applicationContext)) {
                scope.launch { ForgeMusicLibrary.scan(ctx.applicationContext) }
            }
            outFile
        } catch (_: Throwable) {
            runCatching { outFile.delete() }
            null
        } finally {
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }
}
