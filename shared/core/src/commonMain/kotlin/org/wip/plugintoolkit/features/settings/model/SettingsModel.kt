package org.wip.plugintoolkit.features.settings.model

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.features.controls.model.CanvasControlScheme
import org.wip.plugintoolkit.features.repository.model.ExtensionRepo
import org.wip.plugintoolkit.features.shortcuts.model.ShortcutSettings

/**
 * Root data structure aggregating all setting groups.
 */
@Serializable
data class AppSettings(
    val appearance: AppearanceSettings = AppearanceSettings(),
    val localization: LocalizationSettings = LocalizationSettings(),
    val general: GeneralSettings = GeneralSettings(),
    val logging: LoggingSettings = LoggingSettings(),
    val notifications: NotificationSettings = NotificationSettings(),
    val extensions: ExtensionSettings = ExtensionSettings(),
    val jobs: JobSettings = JobSettings(),
    val autoUpdate: AutoUpdateSettings = AutoUpdateSettings(),
    val flows: FlowSettings = FlowSettings(),
    val shortcuts: ShortcutSettings = ShortcutSettings(),
    val controls: CanvasControlScheme = CanvasControlScheme(),
    val debug: DebugSettings = DebugSettings()
)

/**
 * Connection line rendering style in the Flow Editor canvas.
 */
@Serializable
enum class ConnectionCurveStyle {
    CardinalSpline,
    @Deprecated("Use CardinalSpline instead")
    Bezier,
    Straight,
    Orthogonal
}

/**
 * Step transition behavior for orthogonal connection wires.
 */
@Serializable
enum class OrthogonalStepMode {
    Auto,
    Middle,
    Before,
    After
}

/**
 * Material 3 dynamic palette style options for theme color generation.
 *
 * [Standard] keeps neutral surfaces achromatic while applying the accent color to primary roles;
 * all other entries map 1:1 to MaterialKolor's `PaletteStyle` variants.
 */
@Serializable
enum class ThemePaletteStyle {
    Standard,
    TonalSpot,
    Expressive,
    Vibrant,
    Neutral,
    Monochrome,
    Fidelity,
    Content,
    Rainbow,
    FruitSalad,
    Cmf
}

/**
 * Visual styling and theme configuration options.
 */
@Serializable
data class AppearanceSettings(
    val theme: AppTheme = AppTheme.System,
    val accentColor: Long = 0xFF6200EE, // Default purple
    val followSystemAccent: Boolean = true,
    val paletteStyle: ThemePaletteStyle = ThemePaletteStyle.Standard,
    val sidebarStartMode: SidebarStartMode = SidebarStartMode.Remember,
    val isSidebarCollapsed: Boolean = false,
    val compactPanelsByDefault: Boolean = false,
    val useCustomTitleBar: Boolean = true,
    val connectionStyle: ConnectionCurveStyle = ConnectionCurveStyle.CardinalSpline,
    val connectionRoundness: Float = 0.5f,
    val orthogonalStepMode: OrthogonalStepMode = OrthogonalStepMode.Auto
)

/**
 * Sidebar initial display state options on launch.
 */
@Serializable
enum class SidebarStartMode {
    Expanded,
    Collapsed,
    Remember
}

/**
 * Application theme mode options.
 */
@Serializable
enum class AppTheme {
    System,
    Light,
    Dark,
    Amoled
}

/**
 * Main window initial display state options on launch.
 */
@Serializable
enum class WindowStartMode {
    Normal,
    Minimized,
    Maximized,
    Fullscreen
}

/**
 * Locale and timezone settings configuration.
 */
@Serializable
data class LocalizationSettings(
    val language: AppLanguage = AppLanguage.English,
    val timezone: String = "UTC",
    val useSystemTimezone: Boolean = true,
    val useSystemLanguage: Boolean = true
)

/**
 * Supported application UI languages.
 */
@Serializable
enum class AppLanguage(val label: String) {
    Italian("Italiano"),
    English("English")
}

/**
 * Storage location strategy for application cache and temporary files.
 */
@Serializable
enum class CacheManagementMode {
    SystemManaged,
    ApplicationManaged
}

/**
 * Configuration for a scratch disk location used for temporary buffers and job execution sandboxes.
 */
@Serializable
data class ScratchDiskConfig(
    val id: String = "",
    val path: String = "",
    val priority: Int = 1,
    val enabled: Boolean = true
)

/**
 * General application layout, animation, and startup behavior.
 */
@Serializable
data class GeneralSettings(
    val scaling: Float = 1.0f,
    val animationsEnabled: Boolean = true,
    val launchAtStartup: Boolean = false,
    val launchMinimizedAtStartup: Boolean = true,
    val windowStartMode: WindowStartMode = WindowStartMode.Normal,
    val closeToTray: Boolean = false,
    val cacheManagement: CacheManagementMode = CacheManagementMode.SystemManaged,
    val singleInstanceLock: Boolean = true,
    val maxMemoryMb: Int = DEFAULT_MAX_MEMORY_MB,
    val scratchDisks: List<ScratchDiskConfig> = emptyList()
) {
    fun effectiveMaxMemoryMb(): Int = maxMemoryMb.coerceAtLeast(MIN_MAX_MEMORY_MB)

    fun sortedScratchDisks(): List<ScratchDiskConfig> =
        scratchDisks.sortedWith(compareBy<ScratchDiskConfig> { it.priority }.thenBy { it.path })

    companion object {
        const val MIN_MAX_MEMORY_MB: Int = 1024
        const val DEFAULT_MAX_MEMORY_MB: Int = 2048
    }
}

/**
 * System logging severity levels and retention policies.
 */
@Serializable
data class LoggingSettings(
    val level: LogLevel = LogLevel.Info,
    val logsToKeep: Int = 7,
    val compressOldLogs: Boolean = true,
    val compressedLogsToKeep: Int = 14,
    val maxLogFileSizeMb: Int = DEFAULT_MAX_LOG_FILE_SIZE_MB,
    val maxTotalLogSizeMb: Int = DEFAULT_MAX_TOTAL_LOG_SIZE_MB
) {
    companion object {
        const val DEFAULT_MAX_LOG_FILE_SIZE_MB: Int = 15
        const val MIN_MAX_LOG_FILE_SIZE_MB: Int = 1
        const val MAX_MAX_LOG_FILE_SIZE_MB: Int = 500
        const val DEFAULT_MAX_TOTAL_LOG_SIZE_MB: Int = 150
        const val MIN_MAX_TOTAL_LOG_SIZE_MB: Int = 10
        const val MAX_MAX_TOTAL_LOG_SIZE_MB: Int = 5000
    }
}

/**
 * Logging severity level filter thresholds.
 */
@Serializable
enum class LogLevel {
    Verbose,
    Debug,
    Info,
    Warn,
    Error,
    Assert
}

/**
 * In-app toasts, system notification center settings, and notification filters.
 */
@Serializable
data class NotificationSettings(
    val enableToasts: Boolean = true,
    val toastAutoDismiss: Boolean = true,
    val toastDismissTime: Int = 5, // seconds
    val enableSystemNotifications: Boolean = true,
    val showInfo: Boolean = true,
    val showWarning: Boolean = true,
    val showError: Boolean = true,
    val history: NotificationHistorySettings = NotificationHistorySettings()
)

/**
 * Retention duration configuration for notification history log.
 */
@Serializable
data class NotificationHistorySettings(
    val retentionDays: Int = 7 // Default 7 days, up to 30 (1 month)
)

/**
 * Action taken when an active plugin is unplugged during execution.
 */
@Serializable
enum class PluginUnplugBehavior {
    Block,
    StopJobs
}

/**
 * Host file system access restriction mode for plugins.
 */
@Serializable
enum class FileAccessMode {
    Blacklist,
    Whitelist,
    Unrestricted
}

/**
 * Extension and plugin ecosystem security and installation settings.
 *
 * When [fileAccessMode] is [FileAccessMode.Blacklist], [blacklistedDirectories] represents
 * additive custom directories layered on top of built-in protected system paths (never replacing
 * built-in defaults). Use [effectiveBlacklist] to build the combined blacklist cleanly.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ExtensionSettings(
    val repositories: List<ExtensionRepo> = emptyList(),
    val packageSourceOverrides: Map<String, String> = emptyMap(), // pkg to repo url
    val pluginFolders: List<String> = emptyList(), // managed install locations
    val pluginUnplugBehavior: PluginUnplugBehavior = PluginUnplugBehavior.Block,
    val strictSignatureChecking: Boolean = true,
    val fileAccessMode: FileAccessMode = FileAccessMode.Blacklist,
    @JsonNames("customBlacklist")
    val blacklistedDirectories: List<String> = emptyList(),
    val allowedDirectories: List<String> = emptyList(),
    val pluginSettingsInPlace: Boolean = false
) {
    /**
     * Returns trimmed, non-blank, deduplicated user-configured blacklist directories while
     * preserving declaration order.
     */
    fun normalizedCustomBlacklist(caseInsensitive: Boolean = FileUtils.isWindows): List<String> =
        normalizeDirectoryList(blacklistedDirectories, caseInsensitive)

    /**
     * Returns trimmed, non-blank, deduplicated user-configured whitelist directories while
     * preserving declaration order.
     */
    fun normalizedAllowedDirectories(caseInsensitive: Boolean = FileUtils.isWindows): List<String> =
        normalizeDirectoryList(allowedDirectories, caseInsensitive)

    /**
     * Combines [builtinBlacklist] with user-configured [blacklistedDirectories] additively.
     * Built-in protected directories are always retained even when custom blacklist entries are set.
     */
    fun effectiveBlacklist(
        builtinBlacklist: List<String>,
        caseInsensitive: Boolean = FileUtils.isWindows
    ): List<String> = normalizeDirectoryList(builtinBlacklist + blacklistedDirectories, caseInsensitive)

    private fun normalizeDirectoryList(
        entries: List<String>,
        caseInsensitive: Boolean
    ): List<String> {
        val seen = LinkedHashSet<String>()
        val result = mutableListOf<String>()
        for (raw in entries) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val key = if (caseInsensitive) trimmed.lowercase() else trimmed
            if (seen.add(key)) {
                result.add(trimmed)
            }
        }
        return result
    }
}

/**
 * Background job engine execution concurrency, timeouts, retry policies, timing estimation,
 * and durable flow run retention preferences.
 */
@Serializable
data class JobSettings(
    val maxConcurrentJobs: Int = 2,
    val saveHistory: Boolean = true,
    val maxHistoryLength: Int = 200,
    val maxLogLines: Int = 100,
    val maxLogLineLength: Int = 1000,
    val maxEndedJobs: Int = 20,
    val pluginTimeoutMs: Long = 600000L,
    val enableTransientRetries: Boolean = true,
    val maxRetries: Int = 2,
    val resourceSamplingIntervalMs: Long = DEFAULT_RESOURCE_SAMPLING_INTERVAL_MS,
    val enableTimeEstimation: Boolean = true,
    val maxTimeEstimationSamplesPerTarget: Int = DEFAULT_MAX_TIME_ESTIMATION_SAMPLES_PER_TARGET,
    val maxRetainedFlowRuns: Int = DEFAULT_MAX_RETAINED_FLOW_RUNS,
    val maxFlowRunsTotalSizeMb: Int = DEFAULT_MAX_FLOW_RUNS_TOTAL_SIZE_MB
) {
    /**
     * Returns [maxTimeEstimationSamplesPerTarget] clamped to the supported safe range (`10..500`).
     */
    fun effectiveMaxTimeEstimationSamplesPerTarget(): Int =
        maxTimeEstimationSamplesPerTarget.coerceIn(
            MIN_TIME_ESTIMATION_SAMPLES_PER_TARGET,
            MAX_TIME_ESTIMATION_SAMPLES_PER_TARGET
        )

    /**
     * Returns [maxRetainedFlowRuns] clamped to the supported safe range (`1..500`).
     */
    fun effectiveMaxRetainedFlowRuns(): Int =
        maxRetainedFlowRuns.coerceIn(
            MIN_RETAINED_FLOW_RUNS,
            MAX_RETAINED_FLOW_RUNS
        )

    /**
     * Returns [maxFlowRunsTotalSizeMb] clamped to the supported safe range (`64..102400`).
     */
    fun effectiveMaxFlowRunsTotalSizeMb(): Int =
        maxFlowRunsTotalSizeMb.coerceIn(
            MIN_FLOW_RUNS_TOTAL_SIZE_MB,
            MAX_FLOW_RUNS_TOTAL_SIZE_MB
        )

    companion object {
        const val DEFAULT_RESOURCE_SAMPLING_INTERVAL_MS: Long = 5000L
        const val MIN_RESOURCE_SAMPLING_INTERVAL_MS: Long = 100L
        const val MAX_RESOURCE_SAMPLING_INTERVAL_MS: Long = 60000L
        const val DEFAULT_MAX_TIME_ESTIMATION_SAMPLES_PER_TARGET: Int = 50
        const val MIN_TIME_ESTIMATION_SAMPLES_PER_TARGET: Int = 10
        const val MAX_TIME_ESTIMATION_SAMPLES_PER_TARGET: Int = 500
        const val DEFAULT_MAX_RETAINED_FLOW_RUNS: Int = 25
        const val MIN_RETAINED_FLOW_RUNS: Int = 1
        const val MAX_RETAINED_FLOW_RUNS: Int = 500
        const val DEFAULT_MAX_FLOW_RUNS_TOTAL_SIZE_MB: Int = 1024
        const val MIN_FLOW_RUNS_TOTAL_SIZE_MB: Int = 64
        const val MAX_FLOW_RUNS_TOTAL_SIZE_MB: Int = 102400
    }
}

/**
 * Automatic application software update checking options.
 */
@Serializable
data class AutoUpdateSettings(
    val enabled: Boolean = true,
    val checkOnStartup: Boolean = true,
    val lastCheckTimestamp: Long = 0,
    val pendingUpdateVersion: String? = null
)

/**
 * Visual automation flow editor preferences.
 */
@Serializable
data class FlowSettings(
    val autosave: Boolean = true,
    val defaultConnectionStyle: ConnectionCurveStyle = ConnectionCurveStyle.CardinalSpline,
    val defaultConnectionRoundness: Float = 0.5f,
    val defaultOrthogonalStepMode: OrthogonalStepMode = OrthogonalStepMode.Auto,
    val defaultOrthogonalPortLead: Boolean = false,
    val hideConnectionPointsUnlessHovered: Boolean = false
)

/**
 * Developer and debugging diagnostics settings.
 */
@Serializable
data class DebugSettings(
    val liveShortcutZoning: Boolean = false,
    val showPointerZone: Boolean = false
)
