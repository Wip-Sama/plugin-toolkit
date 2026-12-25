package org.wip.plugintoolkit.control.model

import kotlinx.serialization.Serializable

/**
 * High-level runtime status snapshot of the hosting PluginToolkit instance.
 */
@Serializable
data class SystemStatusDto(
    val appVersion: String,
    val ownerType: String,
    val isPortable: Boolean,
    val guiAvailable: Boolean,
    val pid: Long? = null,
    val installedPluginsCount: Int,
    val loadedPluginsCount: Int,
    val flowsCount: Int,
    val activeJobsCount: Int,
    val queuedJobsCount: Int,
    val pausedJobsCount: Int,
    val reposCount: Int,
    val usedMemoryBytes: Long,
    val maxMemoryBytes: Long
)

/**
 * Canonical filesystem paths used by the active instance.
 */
@Serializable
data class SystemPathsDto(
    val appDataDir: String,
    val settingsFile: String,
    val pluginsDir: String,
    val flowsDir: String,
    val jobsDir: String,
    val logsDir: String,
    val cacheDir: String,
    val scratchDisks: List<String> = emptyList()
)

@Serializable
data class LogFileEntryDto(
    val name: String,
    val path: String,
    val sizeBytes: Long
)

@Serializable
data class LogTailDto(
    val filePath: String,
    val lines: List<String>
)

@Serializable
data class CacheStatusDto(
    val cacheDir: String,
    val fileCount: Int,
    val totalSizeBytes: Long
)

@Serializable
data class DoctorCheckDto(
    val id: String,
    val label: String,
    val ok: Boolean,
    val message: String,
    val severity: String = if (ok) "OK" else "WARN"
)

@Serializable
data class DoctorReportDto(
    val healthy: Boolean,
    val checks: List<DoctorCheckDto>
)

@Serializable
data class UpdateCheckDto(
    val updateAvailable: Boolean,
    val currentVersion: String,
    val latestVersion: String? = null,
    val changelog: String? = null,
    val fileName: String? = null,
    val sizeBytes: Long? = null,
    val downloadUrl: String? = null,
    val checksum: String? = null
)

@Serializable
data class UpdateInstallDto(
    val status: String,
    val filePath: String? = null,
    val cached: Boolean = false,
    val runningJobCount: Int = 0,
    val message: String
)

/**
 * Toolkit-layer navigation targets decoupled from Compose/GUI `Screen` classes.
 * Mapped to concrete `Screen` destinations inside `DesktopGuiBridge`.
 */
@Serializable
sealed interface GuiNavigationTarget {
    @Serializable
    data object Main : GuiNavigationTarget

    @Serializable
    data object FlowManager : GuiNavigationTarget

    @Serializable
    data class FlowRunner(val flowName: String? = null) : GuiNavigationTarget

    @Serializable
    data class FlowEditor(val flowName: String) : GuiNavigationTarget

    @Serializable
    data object Settings : GuiNavigationTarget

    @Serializable
    data object JobDashboard : GuiNavigationTarget

    @Serializable
    data object Plugins : GuiNavigationTarget

    @Serializable
    data class Plugin(val id: String, val scrollToSetting: String? = null) : GuiNavigationTarget

    @Serializable
    data class PluginManager(val pluginId: String? = null, val scrollToSetting: String? = null) : GuiNavigationTarget

    @Serializable
    data object PluginRepo : GuiNavigationTarget

    @Serializable
    data class InteractiveTools(
        val pluginId: String? = null,
        val capabilityName: String? = null
    ) : GuiNavigationTarget
}
