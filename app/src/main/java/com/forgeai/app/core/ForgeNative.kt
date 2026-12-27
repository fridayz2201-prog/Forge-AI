package com.forgeai.app.core

import android.util.Log

interface TokenCallback {
    fun onToken(token: String)
}

interface DownloadProgressCallback {
    fun onProgress(progressJson: String)
}

/**
 * JNI bridge to `libforge_core.so` (Rust) and `libllama_bridge.so` (C++ / llama.cpp).
 * All methods exchange structured JSON envelopes:
 *   {"ok": true, "data": ...} or {"ok": false, "error": "..."}
 */
object ForgeNative {
    private const val TAG = "ForgeNative"
    var isLoaded: Boolean = false
        private set
    var loadError: String? = null
        private set

    init {
        try {
            // Load C++ bridge first so Rust dynamic symbols resolve cleanly.
            try {
                System.loadLibrary("llama_bridge")
            } catch (e: UnsatisfiedLinkError) {
                Log.w(TAG, "libllama_bridge.so not loaded: ${e.message}")
            }
            System.loadLibrary("forge_core")
            isLoaded = true
        } catch (e: UnsatisfiedLinkError) {
            loadError = e.message ?: "Failed to load native libraries"
            Log.e(TAG, "Native load failure: $loadError")
        }
    }

    fun safeInit(dataDir: String, androidVersion: String, deviceModel: String): String {
        if (!isLoaded) {
            return """{"ok":false,"error":"Native library missing: ${loadError ?: "build libforge_core.so first"}"}"""
        }
        return nativeInit(dataDir, androidVersion, deviceModel)
    }

    external fun nativeInit(dataDir: String, androidVersion: String, deviceModel: String): String
    external fun nativeGetDashboard(): String
    external fun nativeListModels(search: String, formatFilter: String, sortBy: String): String
    external fun nativeCheckCompatibility(modelId: String): String
    external fun nativeImportModel(sourcePath: String, displayName: String): String
    external fun nativeDownloadModel(
        url: String,
        preferredName: String,
        expectedSha256: String,
        callback: DownloadProgressCallback
    ): String
    external fun nativePauseDownload()
    external fun nativeCancelDownload()
    external fun nativeListDownloads(): String
    external fun nativeLoadModel(modelId: String, confirmedRisk: Boolean): String
    external fun nativeUnloadModel()
    external fun nativeOnTrimMemory(level: Int)
    external fun nativeRenameModel(modelId: String, newName: String): String
    external fun nativeDeleteModel(modelId: String): String
    external fun nativeCreateConversation(title: String, systemPrompt: String): String
    external fun nativeListConversations(): String
    external fun nativeListMessages(convId: String): String
    external fun nativeClearConversations(): String
    external fun nativeGenerateChat(convId: String, userMsg: String, callback: TokenCallback): String
    external fun nativeStopGeneration()
    external fun nativePrefillChat(convId: String, draftText: String): Boolean
    external fun nativeRunBenchmark(maxTokens: Int): String
    external fun nativeListBenchmarks(): String
    external fun nativeCleanupTempFiles(): String
    external fun nativeGetSettings(): String
    external fun nativeSaveSettings(settingsJson: String): String
    external fun nativeExportMetadata(): String
    external fun nativeExportConversation(convId: String): String
}
