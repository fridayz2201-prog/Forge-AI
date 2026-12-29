package com.forgeai.app.core

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import com.forgeai.app.overlay.CommandResult
import com.forgeai.app.agent.ForgeAgent
import com.forgeai.app.overlay.ForgeCommandRouter
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

class ForgeViewModel(app: Application) : AndroidViewModel(app) {
    private val _uiState = MutableStateFlow(ForgeUiState())
    @Volatile private var swarmCancelled = false
    val uiState: StateFlow<ForgeUiState> = _uiState.asStateFlow()

    private val memPrefs by lazy {
        getApplication<Application>().getSharedPreferences("forge_local_memory", Context.MODE_PRIVATE)
    }
    private val memoryVault by lazy { ForgeMemoryVault(getApplication()) }
    private var lastChatUserQuery: String = ""
    private var pendingAgentToolCall: com.forgeai.app.agent.AgentToolCall? = null 

    init {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { loadLocalMemories() }
            runCatching {
                val crashFile = File(getApplication<Application>().filesDir, "last_crash.txt")
                if (crashFile.exists()) {
                    val firstLine = crashFile.readText().lineSequence()
                        .firstOrNull { it.contains("Exception") || it.contains("Error") }
                        ?: crashFile.readText().take(160)
                    crashFile.delete()
                    setBanner("Last crash: ${firstLine.trim().take(180)}", true)
                }
            }
        }
        if (!ForgeNative.isLoaded) {
            setBanner("Native core not loaded: ${ForgeNative.loadError ?: "build libforge_core.so"}", true)
        } else {
            refreshAll()
        }
    }

    fun clearBanner() {
        _uiState.update { it.copy(bannerMessage = null, bannerIsError = false) }
    }

    private fun setBanner(msg: String, isError: Boolean = false) {
        _uiState.update { it.copy(bannerMessage = msg, bannerIsError = isError) }
    }

    fun refreshAll() {
        if (!ForgeNative.isLoaded) return
        viewModelScope.launch(Dispatchers.IO) {
            refreshDashboardSync()
            refreshModelsSync()
            refreshDownloadsSync()
            refreshConversationsSync()
            refreshBenchmarksSync()
            refreshSettingsSync()
            // Auto-reload last used model if the app process was restarted
            if (_uiState.value.dashboard.loadedModelId == null) {
                val lastId = memPrefs.getString("last_model_id", null)
                if (!lastId.isNullOrBlank() && _uiState.value.models.any { it.id == lastId }) {
                    val raw = ForgeNative.nativeLoadModel(lastId, true)
                    if (runCatching { JSONObject(raw).optBoolean("ok") }.getOrDefault(false)) {
                        refreshModelsSync()
                        refreshDashboardSync()
                    }
                }
            }
        }
    }

    fun refreshDashboard() {
        if (!ForgeNative.isLoaded) return
        viewModelScope.launch(Dispatchers.IO) { refreshDashboardSync() }
    }

    private fun refreshDashboardSync() {
        val raw = ForgeNative.nativeGetDashboard()
        parseOkDataObject(raw)?.let { data ->
            val hwJson = data.optJSONObject("hardware") ?: JSONObject()
            val resJson = data.optJSONObject("resources") ?: JSONObject()
            val stJson = data.optJSONObject("storage") ?: JSONObject()
            val actArr = data.optJSONArray("recent_activity") ?: JSONArray()

            val activities = buildList {
                for (i in 0 until actArr.length()) {
                    val o = actArr.getJSONObject(i)
                    add(
                        ActivityItem(
                            id = o.optLong("id"),
                            category = o.optString("category"),
                            message = o.optString("message"),
                            createdAt = o.optString("created_at")
                        )
                    )
                }
            }

            val dupArr = stJson.optJSONArray("duplicate_groups") ?: JSONArray()
            val dups = buildList {
                for (i in 0 until dupArr.length()) {
                    val o = dupArr.getJSONObject(i)
                    val ids = o.optJSONArray("model_ids") ?: JSONArray()
                    val names = o.optJSONArray("model_names") ?: JSONArray()
                    add(
                        DuplicateGroup(
                            sha256 = o.optString("sha256"),
                            modelIds = (0 until ids.length()).map { ids.getString(it) },
                            modelNames = (0 until names.length()).map { names.getString(it) },
                            wastedBytes = o.optLong("wasted_bytes")
                        )
                    )
                }
            }

            val dashboard = DashboardState(
                installedModelCount = data.optInt("installed_model_count"),
                loadedModelId = data.optString("loaded_model_id").takeIf { it.isNotEmpty() && it != "null" },
                loadedModelName = data.optString("loaded_model_name").takeIf { it.isNotEmpty() && it != "null" },
                inferenceBackendAvailable = data.optBoolean("inference_backend_available"),
                inferenceStatus = data.optString("inference_status"),
                hardware = HardwareInfo(
                    deviceModel = hwJson.optString("device_model"),
                    socHint = hwJson.optString("soc_hint"),
                    cpuArch = hwJson.optString("cpu_arch"),
                    cpuCores = hwJson.optInt("cpu_cores"),
                    androidVersion = hwJson.optString("android_version"),
                    totalRamMb = hwJson.optLong("total_ram_mb"),
                    availableRamMb = hwJson.optLong("available_ram_mb"),
                    safeModelBudgetMb = hwJson.optLong("safe_model_budget_mb"),
                    availableStorageMb = hwJson.optLong("available_storage_mb"),
                    totalStorageMb = hwJson.optLong("total_storage_mb"),
                    gpuInfo = hwJson.optString("gpu_info"),
                    gpuAccelerationVerified = hwJson.optBoolean("gpu_acceleration_verified")
                ),
                resources = ResourceSnapshot(
                    totalRamMb = resJson.optLong("total_ram_mb"),
                    availableRamMb = resJson.optLong("available_ram_mb"),
                    usedRamMb = resJson.optLong("used_ram_mb"),
                    cpuUsagePercent = if (resJson.isNull("cpu_usage_percent")) null else resJson.optDouble("cpu_usage_percent").toFloat(),
                    processRssMb = resJson.optLong("process_rss_mb"),
                    availableStorageMb = resJson.optLong("available_storage_mb"),
                    totalStorageMb = resJson.optLong("total_storage_mb"),
                    thermalCelsius = if (resJson.isNull("thermal_celsius")) null else resJson.optDouble("thermal_celsius").toFloat(),
                    lowMemoryWarning = resJson.optBoolean("low_memory_warning")
                ),
                storage = StorageSummary(
                    modelDir = stJson.optString("model_dir"),
                    totalModelsBytes = stJson.optLong("total_models_bytes"),
                    tempPartBytes = stJson.optLong("temp_part_bytes"),
                    freeDiskMb = stJson.optLong("free_disk_mb"),
                    totalDiskMb = stJson.optLong("total_disk_mb"),
                    modelCount = stJson.optInt("model_count"),
                    duplicateGroups = dups
                ),
                recentActivity = activities
            )
            _uiState.update { it.copy(dashboard = dashboard) }
        }
    }

    fun updateLibraryFilters(search: String? = null, format: String? = null, sort: String? = null) {
        _uiState.update {
            it.copy(
                searchQuery = search ?: it.searchQuery,
                formatFilter = format ?: it.formatFilter,
                sortBy = sort ?: it.sortBy
            )
        }
        viewModelScope.launch(Dispatchers.IO) { refreshModelsSync() }
    }

    private fun refreshModelsSync() {
        val st = _uiState.value
        val raw = ForgeNative.nativeListModels(st.searchQuery, st.formatFilter, st.sortBy)
        parseOkDataArray(raw)?.let { arr ->
            val list = buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        ModelItem(
                            id = o.optString("id"),
                            name = o.optString("name"),
                            filePath = o.optString("file_path"),
                            format = o.optString("format"),
                            fileSizeBytes = o.optLong("file_size_bytes"),
                            sha256 = o.optString("sha256"),
                            quantization = o.optString("quantization"),
                            architecture = o.optString("architecture").takeIf { it.isNotEmpty() && it != "null" },
                            parameterHintB = if (o.isNull("parameter_hint_b")) null else o.optDouble("parameter_hint_b").toFloat(),
                            ggufVersion = if (o.isNull("gguf_version")) null else o.optInt("gguf_version"),
                            importSource = o.optString("import_source"),
                            compatibilityStatus = o.optString("compatibility_status"),
                            estimatedRamMb = o.optLong("estimated_ram_mb"),
                            runtimeStatus = o.optString("runtime_status"),
                            lastUsedAt = o.optString("last_used_at").takeIf { it.isNotEmpty() && it != "null" },
                            createdAt = o.optString("created_at")
                        )
                    )
                }
            }
            _uiState.update { current ->
                val updatedSelected = current.selectedModel?.let { sel -> list.find { it.id == sel.id } }
                current.copy(models = list, selectedModel = updatedSelected ?: current.selectedModel)
            }
        }
    }

    fun selectModel(model: ModelItem) {
        _uiState.update { it.copy(selectedModel = model, selectedCompatibility = null) }
        if (!ForgeNative.isLoaded) return
        viewModelScope.launch(Dispatchers.IO) {
            val raw = ForgeNative.nativeCheckCompatibility(model.id)
            parseOkDataObject(raw)?.let { o ->
                val report = CompatibilityReport(
                    level = o.optString("level"),
                    canLoad = o.optBoolean("can_load"),
                    requiresConfirmation = o.optBoolean("requires_confirmation"),
                    estimatedRamMb = o.optLong("estimated_ram_mb"),
                    availableBudgetMb = o.optLong("available_budget_mb"),
                    reason = o.optString("reason"),
                    recommendation = o.optString("recommendation")
                )
                _uiState.update { it.copy(selectedCompatibility = report) }
            }
        }
    }

    fun importFromUri(uri: Uri) {
        if (!ForgeNative.isLoaded) {
            setBanner("Native library unavailable. Build libforge_core.so first.", true)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isImporting = true, importStatusText = "Reading selected file via SAF...") }
            val ctx = getApplication<Application>()
            val displayName = queryDisplayName(uri) ?: "imported_model.gguf"
            val stagingFile = File(ctx.cacheDir, "saf_stage_${System.currentTimeMillis()}_$displayName")
            try {
                ctx.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(stagingFile).use { output ->
                        val buf = ByteArray(256 * 1024)
                        var read: Int
                        while (input.read(buf).also { read = it } != -1) {
                            output.write(buf, 0, read)
                        }
                    }
                } ?: throw IllegalStateException("Cannot open input stream from SAF URI")

                _uiState.update { it.copy(importStatusText = "Verifying format, SHA-256 & importing...") }
                val raw = ForgeNative.nativeImportModel(stagingFile.absolutePath, displayName)
                val obj = JSONObject(raw)
                if (obj.optBoolean("ok")) {
                    setBanner("Imported $displayName successfully.")
                    refreshModelsSync()
                    refreshDashboardSync()
                } else {
                    setBanner(obj.optString("error", "Import failed"), true)
                }
            } catch (e: Exception) {
                setBanner("Import failed: ${e.message}", true)
            } finally {
                if (stagingFile.exists()) stagingFile.delete()
                _uiState.update { it.copy(isImporting = false, importStatusText = "") }
            }
        }
    }

    fun importFromFile(file: File) {
        if (!ForgeNative.isLoaded) {
            setBanner("Native library unavailable. Build libforge_core.so first.", true)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isImporting = true, importStatusText = "Importing ${file.name}...") }
            try {
                if (!file.exists() || !file.canRead()) {
                    throw IllegalStateException("Cannot read ${file.name}")
                }
                val raw = ForgeNative.nativeImportModel(file.absolutePath, file.name)
                val obj = JSONObject(raw)
                if (obj.optBoolean("ok")) {
                    setBanner("Imported ${file.name} successfully.")
                    refreshModelsSync()
                    refreshDashboardSync()
                } else {
                    setBanner(obj.optString("error", "Import failed"), true)
                }
            } catch (e: Exception) {
                setBanner("Import failed: ${e.message}", true)
            } finally {
                _uiState.update { it.copy(isImporting = false, importStatusText = "") }
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        val resolver = getApplication<Application>().contentResolver
        return resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }

    fun startDownload(url: String, preferredName: String, expectedSha256: String) {
        if (!ForgeNative.isLoaded) return
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update {
                it.copy(
                    isDownloading = true,
                    downloadStatusText = "Connecting over HTTPS...",
                    downloadProgressFraction = null
                )
            }
            val raw = ForgeNative.nativeDownloadModel(
                url.trim(),
                preferredName.trim(),
                expectedSha256.trim(),
                object : DownloadProgressCallback {
                    override fun onProgress(progressJson: String) {
                        val p = runCatching { JSONObject(progressJson) }.getOrNull() ?: return
                        val status = p.optString("status")
                        val bytes = p.optLong("bytes_downloaded")
                        val pct = if (p.isNull("percent")) null else p.optDouble("percent").toFloat()
                        _uiState.update {
                            it.copy(
                                downloadStatusText = "$status: ${formatBytes(bytes)}" +
                                    (pct?.let { v -> " (${v.toInt()}%)" } ?: ""),
                                downloadProgressFraction = pct?.div(100f)
                            )
                        }
                    }
                }
            )
            val obj = JSONObject(raw)
            if (obj.optBoolean("ok")) {
                setBanner("Download completed and verified.")
                refreshModelsSync()
                refreshDashboardSync()
            } else {
                setBanner(obj.optString("error", "Download stopped"), true)
            }
            refreshDownloadsSync()
            _uiState.update { it.copy(isDownloading = false, downloadProgressFraction = null) }
        }
    }

    fun pauseDownload() {
        if (ForgeNative.isLoaded) ForgeNative.nativePauseDownload()
    }

    fun cancelDownload() {
        if (ForgeNative.isLoaded) ForgeNative.nativeCancelDownload()
    }

    private fun refreshDownloadsSync() {
        val arr = parseOkDataArray(ForgeNative.nativeListDownloads()) ?: return
        val list = buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                add(
                    DownloadItem(
                        id = o.optString("id"),
                        url = o.optString("url"),
                        fileName = o.optString("file_name"),
                        destPath = o.optString("dest_path"),
                        bytesDownloaded = o.optLong("bytes_downloaded"),
                        totalBytes = if (o.isNull("total_bytes")) null else o.optLong("total_bytes"),
                        status = o.optString("status"),
                        errorMessage = o.optString("error_message").takeIf { it.isNotEmpty() && it != "null" },
                        updatedAt = o.optString("updated_at")
                    )
                )
            }
        }
        _uiState.update { it.copy(downloads = list) }
    }

    fun loadModel(modelId: String, confirmedRisk: Boolean = false) {
        if (!ForgeNative.isLoaded) return
        viewModelScope.launch(Dispatchers.IO) {
            val raw = ForgeNative.nativeLoadModel(modelId, confirmedRisk)
            val obj = JSONObject(raw)
            if (obj.optBoolean("ok")) {
                memPrefs.edit().putString("last_model_id", modelId).apply()
                _uiState.update { it.copy(pendingConfirmModelId = null, pendingConfirmReason = null) }
                setBanner("Model loaded and ready for offline chat.")
                refreshModelsSync()
                refreshDashboardSync()
            } else {
                val err = obj.optString("error", "Failed to load model")
                if (err.contains("CONFIRM_REQUIRED:")) {
                    _uiState.update {
                        it.copy(
                            pendingConfirmModelId = modelId,
                            pendingConfirmReason = err.substringAfter("CONFIRM_REQUIRED:").trim()
                        )
                    }
                } else {
                    setBanner(err, true)
                }
            }
        }
    }

    fun dismissRiskDialog() {
        _uiState.update { it.copy(pendingConfirmModelId = null, pendingConfirmReason = null) }
    }

    fun unloadModel() {
        if (!ForgeNative.isLoaded) return
        viewModelScope.launch(Dispatchers.IO) {
            memPrefs.edit().remove("last_model_id").apply()
            ForgeNative.nativeUnloadModel()
            setBanner("Model unloaded to free RAM.")
            refreshModelsSync()
            refreshDashboardSync()
        }
    }

    fun renameModel(modelId: String, newName: String) {
        if (!ForgeNative.isLoaded) return
        viewModelScope.launch(Dispatchers.IO) {
            val obj = JSONObject(ForgeNative.nativeRenameModel(modelId, newName))
            if (obj.optBoolean("ok")) {
                refreshModelsSync()
                setBanner("Model renamed.")
            } else {
                setBanner(obj.optString("error", "Rename failed"), true)
            }
        }
    }

    fun deleteModel(modelId: String) {
        if (!ForgeNative.isLoaded) return
        viewModelScope.launch(Dispatchers.IO) {
            val obj = JSONObject(ForgeNative.nativeDeleteModel(modelId))
            if (obj.optBoolean("ok")) {
                _uiState.update { it.copy(selectedModel = null, selectedCompatibility = null) }
                refreshModelsSync()
                refreshDashboardSync()
                setBanner("Model deleted.")
            } else {
                setBanner(obj.optString("error", "Delete failed"), true)
            }
        }
    }

    private fun refreshConversationsSync() {
        val arr = parseOkDataArray(ForgeNative.nativeListConversations()) ?: return
        val convs = buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                add(
                    ConversationItem(
                        id = o.optString("id"),
                        title = o.optString("title"),
                        modelId = o.optString("model_id").takeIf { it.isNotEmpty() && it != "null" },
                        systemPrompt = o.optString("system_prompt")
                    )
                )
            }
        }
        val activeId = _uiState.value.activeConversationId ?: convs.firstOrNull()?.id
        _uiState.update { it.copy(conversations = convs, activeConversationId = activeId) }
        if (activeId != null) {
            refreshMessagesSync(activeId)
        }
    }

    private fun refreshMessagesSync(convId: String) {
        val arr = parseOkDataArray(ForgeNative.nativeListMessages(convId)) ?: return
        val msgs = buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                add(
                    ChatMessage(
                        id = o.optString("id"),
                        role = o.optString("role"),
                        content = ForgeContextEye.stripCtxTag(ForgeMemoryVault.stripInjectedTag(o.optString("content"))),
                        tokensGenerated = if (o.isNull("tokens_generated")) null else o.optInt("tokens_generated"),
                        durationMs = if (o.isNull("duration_ms")) null else o.optLong("duration_ms")
                    )
                )
            }
        }
        _uiState.update { it.copy(messages = msgs) }
    }

    private fun buildLiveTimeLine(): String {
        val fmt = java.text.SimpleDateFormat("EEEE, MMMM d, yyyy HH:mm", java.util.Locale.getDefault())
        val tz = java.util.TimeZone.getDefault().id
        return "Current local date and time: ${fmt.format(java.util.Date())} ($tz)."
    }

    private fun buildSystemPromptWithMemory(): String {
        val base = _uiState.value.settings.defaultSystemPrompt.trim()
        val summary = runCatching { memoryVault.buildCoreSystemSummary() }.getOrDefault("")
        val parts = mutableListOf<String>()
        if (base.isNotEmpty()) parts.add(base)
        parts.add(ForgeAgent.AGENT_TOOL_PROMPT)
        parts.add(buildLiveTimeLine())
        if (summary.isNotEmpty()) parts.add("Remember about the user:\n$summary")
        return parts.joinToString("\n\n")
    }

    private fun loadLocalMemories() {
        // One-time migration from legacy SharedPreferences to plain Markdown vault
        if (!memPrefs.getBoolean("migrated_to_md_vault_v1", false)) {
            val saved = memPrefs.getString("facts_json", "[]") ?: "[]"
            val arr = runCatching { JSONArray(saved) }.getOrDefault(JSONArray())
            for (i in 0 until arr.length()) {
                val item = arr.optString(i).trim()
                if (item.isNotEmpty()) memoryVault.saveFact("notes", item)
            }
            memPrefs.edit().putBoolean("migrated_to_md_vault_v1", true).apply()
        }
        _uiState.update { it.copy(localMemories = memoryVault.listRecent(50)) }
    }

    fun addLocalMemory(fact: String) {
        val clean = fact.trim()
        if (clean.isEmpty()) return
        val saved = memoryVault.saveFact("notes", clean)
        _uiState.update { it.copy(localMemories = memoryVault.listRecent(50)) }
        if (saved) setBanner("Saved to Markdown memory vault.")
    }

    fun removeLocalMemory(index: Int) {
        val current = _uiState.value.localMemories
        if (index !in current.indices) return
        memoryVault.removeFact(current[index])
        _uiState.update { it.copy(localMemories = memoryVault.listRecent(50)) }
    }

    fun newConversation() {
        if (!ForgeNative.isLoaded) return
        viewModelScope.launch(Dispatchers.IO) {
            if (_uiState.value.isGenerating) {
                ForgeNative.nativeStopGeneration()
            }
            val created = parseOkDataObject(
                ForgeNative.nativeCreateConversation(
                    "New Chat",
                    buildSystemPromptWithMemory()
                )
            ) ?: return@launch
            val newId = created.optString("id")
            _uiState.update {
                it.copy(
                    activeConversationId = newId,
                    messages = emptyList(),
                    isGenerating = false,
                    streamingBuffer = "",
                    liveGenTokens = 0,
                    liveTokensPerSec = 0.0
                )
            }
            refreshConversationsSync()
        }
    }

    fun updateLiveHandoffBuffer(text: String) {
        _uiState.update { it.copy(isGenerating = true, streamingBuffer = text) }
    }

    fun finishLiveHandoff() {
        _uiState.update { it.copy(isGenerating = false, streamingBuffer = "") }
    }

    fun switchConversation(convId: String) {
        if (!ForgeNative.isLoaded || convId == _uiState.value.activeConversationId) return
        viewModelScope.launch(Dispatchers.IO) {
            if (_uiState.value.isGenerating) {
                ForgeNative.nativeStopGeneration()
            }
            _uiState.update {
                it.copy(
                    activeConversationId = convId,
                    isGenerating = false,
                    streamingBuffer = "",
                    liveGenTokens = 0,
                    liveTokensPerSec = 0.0
                )
            }
            refreshMessagesSync(convId)
        }
    }

    fun sendChatMessage(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
          try {
            // Run ALL Forge voice/app commands inside Chat mode too — even when no AI model is loaded
            var promptText = clean
            when (val cmd = ForgeCommandRouter.tryExecute(getApplication(), clean, lastChatUserQuery)) {
                is CommandResult.Handled -> {
                    val now = System.currentTimeMillis()
                    _uiState.update {
                        it.copy(
                            messages = it.messages +
                                ChatMessage(id = "cmd-u-$now", role = "user", content = clean) +
                                ChatMessage(id = "cmd-a-${now + 1}", role = "assistant", content = cmd.message)
                        )
                    }
                    return@launch
                }
                is CommandResult.PromptRewrite -> {
                    promptText = cmd.promptForLlm
                }
                is CommandResult.None -> {
                    lastChatUserQuery = clean
                }
            }
            if (!ForgeNative.isLoaded) {
                setBanner("Load an AI model to chat — fast commands like 'download <url>' already work offline.", false)
                return@launch
            }

            var convId = _uiState.value.activeConversationId
            if (convId == null) {
                val created = parseOkDataObject(
                    ForgeNative.nativeCreateConversation(
                        clean.take(36),
                        buildSystemPromptWithMemory()
                    )
                ) ?: return@launch
                convId = created.optString("id")
                _uiState.update { it.copy(activeConversationId = convId) }
            }

            // Safety net: auto-reload last used model if it got unloaded before send
            if (_uiState.value.dashboard.loadedModelId == null) {
                val lastId = memPrefs.getString("last_model_id", null)
                if (!lastId.isNullOrBlank()) {
                    val reloadRaw = ForgeNative.nativeLoadModel(lastId, true)
                    if (runCatching { JSONObject(reloadRaw).optBoolean("ok") }.getOrDefault(false)) {
                        refreshModelsSync()
                        refreshDashboardSync()
                    } else {
                        setBanner("Please load a model from Models first.", true)
                        return@launch
                    }
                } else {
                    setBanner("Please load a model from Models first.", true)
                    return@launch
                }
            }

            val genStartMs = System.currentTimeMillis()
            var tokCount = 0
            swarmCancelled = false

            _uiState.update {
                it.copy(
                    isGenerating = true,
                    streamingBuffer = "",
                    activeSwarmRoleId = null,
                    liveGenTokens = 0,
                    liveTokensPerSec = 0.0,
                    messages = it.messages + ChatMessage(id = "tmp-u-${System.currentTimeMillis()}", role = "user", content = clean)
                )
            }

            // Swarm Mode: sequential 4-role relay (Architect -> Builder -> Critic -> Finalizer)
            // Zero-reload smart pairing when roles share the same GGUF model, early exit on PASS.
            if (ForgeSwarm.isEnabled(getApplication())) {
                runSwarmRelay(convId, clean)
                return@launch
            }

            // Zero-polling 20-signal ambient context line (~1-5 ms on demand) + memory recall
            val ctxLine = runCatching {
                ForgeContextEye.buildCompactLine(
                    getApplication<Application>(),
                    userQuery = clean,
                    loadedModelName = _uiState.value.dashboard.loadedModelName,
                    contextSize = _uiState.value.settings.contextLength
                )
            }.getOrDefault("")
            val recalled = runCatching { memoryVault.recallRelevant(clean) }.getOrDefault(emptyList())
            val memPrefix = if (recalled.isNotEmpty()) {
                "${ForgeMemoryVault.MEM_TAG_START} ${recalled.joinToString("; ")}${ForgeMemoryVault.MEM_TAG_END} "
            } else {
                ""
            }
            val skillTag = runCatching {
                ForgeSkills.buildActiveSkillTag(getApplication<Application>(), clean)
            }.getOrDefault("")
            val prefixBuilder = StringBuilder()
            if (ctxLine.isNotEmpty()) prefixBuilder.append(ctxLine).append(" ")
            if (skillTag.isNotEmpty()) prefixBuilder.append(skillTag).append(" ")
            if (memPrefix.isNotEmpty()) prefixBuilder.append(memPrefix)
            var nextPrompt = prefixBuilder.toString() + promptText

            // Real Agent Loop (max 3 steps) with early-stop once a complete TOOL: line arrives.
            // Saves 2-5s per tool call on Snapdragon 732G and guarantees zero runaway loops.
            val allowAgentTools = ForgeAgent.mightNeedTool(clean)
            val maxSteps = if (allowAgentTools) ForgeAgent.MAX_STEPS else 2
            var retriedNoTool = false
            for (step in 1..maxSteps) {
                val streamSb = StringBuilder(512)
                var lastUiPushMs = 0L
                var earlyStoppedForTool = false

                val raw = ForgeNative.nativeGenerateChat(
                    convId,
                    nextPrompt,
                    object : TokenCallback {
                        override fun onToken(token: String) {
                            tokCount += 1
                            streamSb.append(token)
                            // Zero-allocation fast check: only allocate String when '}' appears after 'TOOL:'
                            if (allowAgentTools && !earlyStoppedForTool && tokCount >= 5 && streamSb.length <= 240) {
                                val toolIdx = streamSb.indexOf("TOOL:")
                                if (toolIdx >= 0 && streamSb.indexOf("}", toolIdx) > toolIdx &&
                                    ForgeAgent.hasCompleteToolLine(streamSb.toString())
                                ) {
                                    earlyStoppedForTool = true
                                    ForgeNative.nativeStopGeneration()
                                    return
                                }
                            }
                            val now = System.currentTimeMillis()
                            if (tokCount == 1 || now - lastUiPushMs >= 100L) {
                                lastUiPushMs = now
                                val snapshot = streamSb.toString()
                                val elapsedSec = ((now - genStartMs) / 1000.0).coerceAtLeast(0.05)
                                val tps = tokCount / elapsedSec
                                _uiState.update {
                                    it.copy(
                                        streamingBuffer = snapshot,
                                        liveGenTokens = tokCount,
                                        liveTokensPerSec = tps
                                    )
                                }
                            }
                        }
                    }
                )
                val obj = JSONObject(raw)
                val fullOut = streamSb.toString().trim()
                val toolCall = if (allowAgentTools) ForgeAgent.parseToolCall(fullOut) else null

                if (toolCall == null) {
                    if (!allowAgentTools && !retriedNoTool && fullOut.startsWith("TOOL:", ignoreCase = true)) {
                        retriedNoTool = true
                        nextPrompt = "Answer this question directly in plain text. Do NOT output TOOL: or JSON. Question: $clean"
                        continue
                    }
                    if (!obj.optBoolean("ok") && !earlyStoppedForTool) {
                        setBanner(obj.optString("error", "Generation failed"), true)
                    }
                    break
                }

                // Upgrade #3: Two-tier safety gate — pause and ask Allow/Cancel for risky tools
                if (ForgeAgent.isRisky(toolCall)) {
                    pendingAgentToolCall = toolCall
                    val desc = ForgeAgent.describeForConfirm(toolCall)
                    _uiState.update {
                        it.copy(
                            isGenerating = false,
                            streamingBuffer = "",
                            pendingAgentToolLabel = desc
                        )
                    }
                    break
                }

                // Execute validated safe tool against real Android services
                val execRes = ForgeAgent.execute(getApplication(), toolCall, memoryVault)
                if (toolCall.name == "save_memory" && execRes.ok) {
                    _uiState.update { it.copy(localMemories = memoryVault.listRecent(50)) }
                }

                val stepBadge = "⚙ ${execRes.toolName}: ${execRes.summary}"
                _uiState.update {
                    it.copy(
                        streamingBuffer = "",
                        messages = it.messages + ChatMessage(
                            id = "agent-$step-${System.currentTimeMillis()}",
                            role = "assistant",
                            content = stepBadge
                        )
                    )
                }

                if (step >= ForgeAgent.MAX_STEPS) {
                    break
                }
                nextPrompt = "TOOL_RESULT (${execRes.toolName}): ${execRes.summary}"
            }
            _uiState.update { it.copy(isGenerating = false, streamingBuffer = "", activeSwarmRoleId = null) }
            refreshConversationsSync()
            refreshMessagesSync(convId)
            refreshDashboardSync()
            // Save new user facts/preferences in the background after reply finishes
            runCatching {
                if (memoryVault.autoCapture(clean).isNotEmpty()) {
                    _uiState.update { it.copy(localMemories = memoryVault.listRecent(50)) }
                }
            }
          } catch (t: Throwable) {
            runCatching {
                val sw = java.io.StringWriter()
                t.printStackTrace(java.io.PrintWriter(sw))
                File(getApplication<Application>().filesDir, "last_crash.txt")
                    .writeText(sw.toString().take(4000))
            }
            _uiState.update { it.copy(isGenerating = false, streamingBuffer = "", activeSwarmRoleId = null) }
            setBanner("Chat error: ${t.javaClass.simpleName}: ${t.message ?: "unknown"}", true)
          }
        }
    }


    fun confirmPendingAgentTool() {
        val call = pendingAgentToolCall ?: return
        pendingAgentToolCall = null
        _uiState.update { it.copy(pendingAgentToolLabel = null) }
        viewModelScope.launch(Dispatchers.IO) {
            val res = ForgeAgent.execute(getApplication(), call, memoryVault)
            _uiState.update {
                it.copy(
                    messages = it.messages + ChatMessage(
                        id = "agent-ok-${System.currentTimeMillis()}",
                        role = "assistant",
                        content = "⚙ ${res.toolName}: ${res.summary}"
                    )
                )
            }
        }
    }

    fun cancelPendingAgentTool() {
        val call = pendingAgentToolCall
        pendingAgentToolCall = null
        _uiState.update {
            it.copy(
                pendingAgentToolLabel = null,
                messages = if (call != null) {
                    it.messages + ChatMessage(
                        id = "agent-cancel-${System.currentTimeMillis()}",
                        role = "assistant",
                        content = "Cancelled ${call.name}."
                    )
                } else it.messages
            )
        }
    }

    fun prefillDraft(rawDraft: String) {
        if (!ForgeNative.isLoaded) return
        val st = _uiState.value
        if (st.isGenerating || st.dashboard.loadedModelId == null) return
        val convId = st.activeConversationId ?: return
        // Guard: only prefill up to the last completed word (prevents re-eval while backspacing a typo)
        val safePrefix = rawDraft.substringBeforeLast(' ', "").trim()
        if (safePrefix.length < 4) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { ForgeNative.nativePrefillChat(convId, safePrefix) }
        }
    }

    private suspend fun runSwarmRelay(convId: String, userGoal: String) {
        val app = getApplication<Application>()
        val assignments = ForgeSwarm.getAllAssignments(app)
        val installedIds = _uiState.value.models.mapTo(HashSet()) { it.id }
        var currentModelId = _uiState.value.dashboard.loadedModelId

        var architectPlan = ""
        var builderDraft = ""
        var criticNotes = ""
        val roles = SwarmRole.entries

        for (role in roles) {
            if (swarmCancelled) break

            // Zero-reload smart pairing: only reload GGUF when assigned model exists and differs
            val targetId = assignments[role]
            if (targetId != null && targetId != currentModelId && targetId in installedIds) {
                _uiState.update {
                    it.copy(activeSwarmRoleId = role.id, streamingBuffer = "")
                }
                val loadRaw = ForgeNative.nativeLoadModel(targetId, true)
                val loadedOk = runCatching { JSONObject(loadRaw).optBoolean("ok") }.getOrDefault(false)
                if (loadedOk) {
                    currentModelId = targetId
                    refreshModelsSync()
                    refreshDashboardSync()
                }
            }

            if (swarmCancelled) break

            val rolePrompt = when (role) {
                SwarmRole.ARCHITECT -> buildString {
                    append(role.systemRule).append('\n')
                    append("Goal: ").append(userGoal)
                }
                SwarmRole.BUILDER -> buildString {
                    append(role.systemRule).append('\n')
                    append("Goal: ").append(userGoal).append('\n')
                    if (architectPlan.isNotEmpty()) {
                        append("Plan:\n").append(architectPlan.take(360))
                    }
                }
                SwarmRole.CRITIC -> buildString {
                    append(role.systemRule).append('\n')
                    append("Goal: ").append(userGoal).append('\n')
                    append("Draft:\n").append(builderDraft.take(650))
                }
                SwarmRole.FINALIZER -> buildString {
                    append(role.systemRule).append('\n')
                    append("Goal: ").append(userGoal).append('\n')
                    append("Draft:\n").append(builderDraft.take(520)).append('\n')
                    append("Critic:\n").append(criticNotes.take(300))
                }
            }

            val turnStartMs = System.currentTimeMillis()
            var turnTokens = 0
            val streamSb = StringBuilder(512)
            var lastUiPushMs = 0L

            _uiState.update {
                it.copy(
                    isGenerating = true,
                    activeSwarmRoleId = role.id,
                    streamingBuffer = "",
                    liveGenTokens = 0,
                    liveTokensPerSec = 0.0
                )
            }

            val raw = ForgeNative.nativeGenerateChat(
                convId,
                rolePrompt,
                object : TokenCallback {
                    override fun onToken(token: String) {
                        turnTokens += 1
                        streamSb.append(token)
                        val now = System.currentTimeMillis()
                        if (turnTokens == 1 || now - lastUiPushMs >= 100L) {
                            lastUiPushMs = now
                            val snapshot = streamSb.toString()
                            val elapsedSec = ((now - turnStartMs) / 1000.0).coerceAtLeast(0.05)
                            _uiState.update {
                                it.copy(
                                    streamingBuffer = snapshot,
                                    liveGenTokens = turnTokens,
                                    liveTokensPerSec = turnTokens / elapsedSec
                                )
                            }
                        }
                    }
                }
            )

            val turnDurationMs = (System.currentTimeMillis() - turnStartMs).coerceAtLeast(1L)
            val cleanOut = ForgeSwarm.stripThinkTags(streamSb.toString()).ifEmpty {
                val err = runCatching { JSONObject(raw).optString("error") }.getOrDefault("")
                if (err.isNotEmpty()) "Error: $err" else "(empty)"
            }

            val tagged = ForgeSwarm.tagMessage(role, cleanOut)
            _uiState.update {
                it.copy(
                    streamingBuffer = "",
                    messages = it.messages + ChatMessage(
                        id = "swarm-${role.id}-$turnStartMs",
                        role = "assistant",
                        content = tagged,
                        tokensGenerated = turnTokens,
                        durationMs = turnDurationMs
                    )
                )
            }

            when (role) {
                SwarmRole.ARCHITECT -> architectPlan = cleanOut
                SwarmRole.BUILDER -> builderDraft = cleanOut
                SwarmRole.CRITIC -> {
                    criticNotes = cleanOut
                    // Early exit: if Critic says PASS, skip Finalizer to save time & battery
                    if (ForgeSwarm.isPassVerdict(cleanOut)) {
                        break
                    }
                }
                SwarmRole.FINALIZER -> {}
            }
        }

        _uiState.update {
            it.copy(
                isGenerating = false,
                streamingBuffer = "",
                activeSwarmRoleId = null
            )
        }
        refreshConversationsSync()
        refreshDashboardSync()
    }

    fun stopGeneration() {
        swarmCancelled = true
        if (ForgeNative.isLoaded) ForgeNative.nativeStopGeneration()
    }

    fun clearAllConversations() {
        if (!ForgeNative.isLoaded) return
        viewModelScope.launch(Dispatchers.IO) {
            ForgeNative.nativeStopGeneration()
            _uiState.update {
                it.copy(
                    isGenerating = false,
                    streamingBuffer = "",
                    conversations = emptyList(),
                    activeConversationId = null,
                    messages = emptyList()
                )
            }
            ForgeNative.nativeClearConversations()
            setBanner("Chat history cleared.")
        }
    }

    fun runBenchmark(maxTokens: Int = 64) {
        if (!ForgeNative.isLoaded) return
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isBenchmarking = true) }
            val obj = JSONObject(ForgeNative.nativeRunBenchmark(maxTokens))
            if (obj.optBoolean("ok")) {
                refreshBenchmarksSync()
                refreshDashboardSync()
                setBanner("Benchmark completed.")
            } else {
                setBanner(obj.optString("error", "Benchmark failed"), true)
            }
            _uiState.update { it.copy(isBenchmarking = false) }
        }
    }

    private fun refreshBenchmarksSync() {
        val arr = parseOkDataArray(ForgeNative.nativeListBenchmarks()) ?: return
        val list = buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                add(
                    BenchmarkItem(
                        id = o.optString("id"),
                        modelId = o.optString("model_id"),
                        modelName = o.optString("model_name"),
                        loadTimeMs = o.optLong("load_time_ms"),
                        ttftMs = o.optLong("ttft_ms"),
                        tokensGenerated = o.optInt("tokens_generated"),
                        tokensPerSecond = o.optDouble("tokens_per_second"),
                        totalDurationMs = o.optLong("total_duration_ms"),
                        approxRssMb = o.optLong("approx_rss_mb"),
                        threads = o.optInt("threads"),
                        contextLength = o.optInt("context_length"),
                        createdAt = o.optString("created_at")
                    )
                )
            }
        }
        _uiState.update { it.copy(benchmarks = list) }
    }

    fun cleanupTempFiles() {
        if (!ForgeNative.isLoaded) return
        viewModelScope.launch(Dispatchers.IO) {
            val data = parseOkDataObject(ForgeNative.nativeCleanupTempFiles())
            val freed = data?.optLong("freed_bytes") ?: 0L
            setBanner("Cleaned ${formatBytes(freed)} of temporary files.")
            refreshDashboardSync()
        }
    }

    private fun refreshSettingsSync() {
        val o = parseOkDataObject(ForgeNative.nativeGetSettings()) ?: return
        _uiState.update {
            it.copy(
                settings = AppSettings(
                    darkMode = o.optBoolean("dark_mode", true),
                    lowMemoryMode = o.optBoolean("low_memory_mode", false),
                    cpuThreads = o.optInt("cpu_threads", 2),
                    contextLength = o.optInt("context_length", 2048),
                    defaultModelId = o.optString("default_model_id").takeIf { s -> s.isNotEmpty() && s != "null" },
                    downloadDir = o.optString("download_dir", "models"),
                    idleUnloadSeconds = o.optLong("idle_unload_seconds", 600),
                    enableGpuExperimental = o.optBoolean("enable_gpu_experimental", false),
                    temperature = o.optDouble("temperature", 0.7).toFloat(),
                    maxGenTokens = o.optInt("max_gen_tokens", 512),
                    defaultSystemPrompt = o.optString("default_system_prompt"),
                    privacyDisableRemoteChecks = o.optBoolean("privacy_disable_remote_checks", true)
                )
            )
        }
    }

    fun saveSettings(updated: AppSettings) {
        if (!ForgeNative.isLoaded) return
        viewModelScope.launch(Dispatchers.IO) {
            val json = JSONObject().apply {
                put("dark_mode", updated.darkMode)
                put("low_memory_mode", updated.lowMemoryMode)
                put("cpu_threads", updated.cpuThreads)
                put("context_length", updated.contextLength)
                put("default_model_id", updated.defaultModelId ?: JSONObject.NULL)
                put("download_dir", updated.downloadDir)
                put("idle_unload_seconds", updated.idleUnloadSeconds)
                put("enable_gpu_experimental", updated.enableGpuExperimental)
                put("temperature", updated.temperature.toDouble())
                put("max_gen_tokens", updated.maxGenTokens)
                put("default_system_prompt", updated.defaultSystemPrompt)
                put("privacy_disable_remote_checks", updated.privacyDisableRemoteChecks)
            }.toString()
            val obj = JSONObject(ForgeNative.nativeSaveSettings(json))
            if (obj.optBoolean("ok")) {
                _uiState.update { it.copy(settings = updated) }
                setBanner("Settings saved.")
                refreshDashboardSync()
            } else {
                setBanner(obj.optString("error", "Invalid settings"), true)
            }
        }
    }

    fun exportConversation(onResult: (String) -> Unit) {
        val convId = _uiState.value.activeConversationId ?: return
        if (!ForgeNative.isLoaded) return
        viewModelScope.launch(Dispatchers.IO) {
            parseOkDataObject(ForgeNative.nativeExportConversation(convId))?.let { o ->
                onResult(o.optString("markdown"))
            }
        }
    }

    fun exportMetadata(onResult: (String) -> Unit) {
        if (!ForgeNative.isLoaded) return
        viewModelScope.launch(Dispatchers.IO) {
            parseOkDataObject(ForgeNative.nativeExportMetadata())?.let { o ->
                onResult(o.optString("json"))
            }
        }
    }

    private fun parseOkDataObject(raw: String): JSONObject? {
        return runCatching {
            val root = JSONObject(raw)
            if (root.optBoolean("ok")) root.optJSONObject("data") else null
        }.getOrNull()
    }

    private fun parseOkDataArray(raw: String): JSONArray? {
        return runCatching {
            val root = JSONObject(raw)
            if (root.optBoolean("ok")) root.optJSONArray("data") else null
        }.getOrNull()
    }
}
