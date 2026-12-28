package com.forgeai.app.core

data class HardwareInfo(
    val deviceModel: String = "Poco X3 NFC",
    val socHint: String = "Snapdragon 732G (Kryo 470)",
    val cpuArch: String = "aarch64",
    val cpuCores: Int = 8,
    val androidVersion: String = "12",
    val totalRamMb: Long = 0,
    val availableRamMb: Long = 0,
    val safeModelBudgetMb: Long = 0,
    val availableStorageMb: Long = 0,
    val totalStorageMb: Long = 0,
    val gpuInfo: String = "Adreno (CPU NEON fallback)",
    val gpuAccelerationVerified: Boolean = false
)

data class ResourceSnapshot(
    val totalRamMb: Long = 0,
    val availableRamMb: Long = 0,
    val usedRamMb: Long = 0,
    val cpuUsagePercent: Float? = null,
    val processRssMb: Long = 0,
    val availableStorageMb: Long = 0,
    val totalStorageMb: Long = 0,
    val thermalCelsius: Float? = null,
    val lowMemoryWarning: Boolean = false
)

data class DuplicateGroup(
    val sha256: String,
    val modelIds: List<String>,
    val modelNames: List<String>,
    val wastedBytes: Long
)

data class StorageSummary(
    val modelDir: String = "",
    val totalModelsBytes: Long = 0,
    val tempPartBytes: Long = 0,
    val freeDiskMb: Long = 0,
    val totalDiskMb: Long = 0,
    val modelCount: Int = 0,
    val duplicateGroups: List<DuplicateGroup> = emptyList()
)

data class ActivityItem(
    val id: Long,
    val category: String,
    val message: String,
    val createdAt: String
)

data class DashboardState(
    val installedModelCount: Int = 0,
    val loadedModelId: String? = null,
    val loadedModelName: String? = null,
    val inferenceBackendAvailable: Boolean = false,
    val inferenceStatus: String = "Initializing...",
    val hardware: HardwareInfo = HardwareInfo(),
    val resources: ResourceSnapshot = ResourceSnapshot(),
    val storage: StorageSummary = StorageSummary(),
    val recentActivity: List<ActivityItem> = emptyList()
)

data class ModelItem(
    val id: String,
    val name: String,
    val filePath: String,
    val format: String,
    val fileSizeBytes: Long,
    val sha256: String,
    val quantization: String,
    val architecture: String?,
    val parameterHintB: Float?,
    val ggufVersion: Int?,
    val importSource: String,
    val compatibilityStatus: String,
    val estimatedRamMb: Long,
    val runtimeStatus: String,
    val lastUsedAt: String?,
    val createdAt: String
)

data class CompatibilityReport(
    val level: String,
    val canLoad: Boolean,
    val requiresConfirmation: Boolean,
    val estimatedRamMb: Long,
    val availableBudgetMb: Long,
    val reason: String,
    val recommendation: String
)

data class DownloadItem(
    val id: String,
    val url: String,
    val fileName: String,
    val destPath: String,
    val bytesDownloaded: Long,
    val totalBytes: Long?,
    val status: String,
    val errorMessage: String?,
    val updatedAt: String
)

data class ChatMessage(
    val id: String,
    val role: String,
    val content: String,
    val tokensGenerated: Int? = null,
    val durationMs: Long? = null,
    val isStreaming: Boolean = false
)

data class ConversationItem(
    val id: String,
    val title: String,
    val modelId: String?,
    val systemPrompt: String
)

data class BenchmarkItem(
    val id: String,
    val modelId: String,
    val modelName: String,
    val loadTimeMs: Long,
    val ttftMs: Long,
    val tokensGenerated: Int,
    val tokensPerSecond: Double,
    val totalDurationMs: Long,
    val approxRssMb: Long,
    val threads: Int,
    val contextLength: Int,
    val createdAt: String
)

data class AppSettings(
    val darkMode: Boolean = true,
    val lowMemoryMode: Boolean = false,
    val cpuThreads: Int = 2,
    val contextLength: Int = 1024,
    val defaultModelId: String? = null,
    val downloadDir: String = "models",
    val idleUnloadSeconds: Long = 600,
    val enableGpuExperimental: Boolean = false,
    val temperature: Float = 0.7f,
    val maxGenTokens: Int = 192,
    val defaultSystemPrompt: String = "Be concise and helpful.",
    val privacyDisableRemoteChecks: Boolean = true
)

data class ForgeUiState(
    val dashboard: DashboardState = DashboardState(),
    val models: List<ModelItem> = emptyList(),
    val selectedModel: ModelItem? = null,
    val selectedCompatibility: CompatibilityReport? = null,
    val downloads: List<DownloadItem> = emptyList(),
    val downloadStatusText: String = "",
    val downloadProgressFraction: Float? = null,
    val isDownloading: Boolean = false,
    val isImporting: Boolean = false,
    val importStatusText: String = "",
    val conversations: List<ConversationItem> = emptyList(),
    val activeConversationId: String? = null,
    val messages: List<ChatMessage> = emptyList(),
    val isGenerating: Boolean = false,
    val streamingBuffer: String = "",
    val activeSwarmRoleId: String? = null,
    val liveTokensPerSec: Double = 0.0,
    val liveGenTokens: Int = 0,
    val localMemories: List<String> = emptyList(),
    val benchmarks: List<BenchmarkItem> = emptyList(),
    val isBenchmarking: Boolean = false,
    val settings: AppSettings = AppSettings(),
    val searchQuery: String = "",
    val formatFilter: String = "All",
    val sortBy: String = "recent",
    val pendingConfirmModelId: String? = null,
    val pendingConfirmReason: String? = null,
    val pendingAgentToolLabel: String? = null,
    val bannerMessage: String? = null,
    val bannerIsError: Boolean = false
)

fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return "%.1f KB".format(kb)
    val mb = kb / 1024.0
    if (mb < 1024) return "%.1f MB".format(mb)
    val gb = mb / 1024.0
    return "%.2f GB".format(gb)
}
