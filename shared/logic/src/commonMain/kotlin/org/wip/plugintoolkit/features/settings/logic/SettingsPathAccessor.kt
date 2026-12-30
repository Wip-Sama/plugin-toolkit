package org.wip.plugintoolkit.features.settings.logic

import kotlinx.serialization.Serializable
import org.wip.plugintoolkit.features.settings.model.AppLanguage
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.AppTheme
import org.wip.plugintoolkit.features.settings.model.CacheManagementMode
import org.wip.plugintoolkit.features.settings.model.ConnectionCurveStyle
import org.wip.plugintoolkit.features.settings.model.FileAccessMode
import org.wip.plugintoolkit.features.settings.model.GeneralSettings
import org.wip.plugintoolkit.features.settings.model.JobSettings
import org.wip.plugintoolkit.features.settings.model.LogLevel
import org.wip.plugintoolkit.features.settings.model.LoggingSettings
import org.wip.plugintoolkit.features.settings.model.OrthogonalStepMode
import org.wip.plugintoolkit.features.settings.model.PluginUnplugBehavior
import org.wip.plugintoolkit.features.settings.model.SidebarStartMode
import org.wip.plugintoolkit.features.settings.model.ThemePaletteStyle
import org.wip.plugintoolkit.features.settings.model.WindowStartMode

/**
 * Self-describing metadata and current value for a single dot-path setting inside [AppSettings].
 */
@Serializable
data class SettingDescriptor(
    val path: String,
    val section: String,
    val type: String,
    val value: String,
    val defaultValue: String,
    val description: String,
    val allowedValues: List<String>? = null,
    val range: String? = null
)

private data class SettingFieldSpec(
    val path: String,
    val section: String,
    val type: String,
    val description: String,
    val allowedValues: List<String>? = null,
    val range: String? = null,
    val getter: (AppSettings) -> String,
    val setter: (AppSettings, String) -> Result<AppSettings>
)

/**
 * Typed dot-path reader, writer, validator, and reset utility for [AppSettings].
 *
 * Used by headless frontends (CLI, future MCP/TUI) to inspect and mutate application
 * settings using the same validation ranges enforced in the GUI settings definitions.
 * Note: side effects such as OS startup registration must be triggered by callers
 * when `general.launchAtStartup` or `general.launchMinimizedAtStartup` changes.
 */
object SettingsPathAccessor {
    private val DEFAULTS = AppSettings()

    private const val MIN_SCALING = 0.5f
    private const val MAX_SCALING = 3.0f
    private const val MIN_LOGS_TO_KEEP = 1
    private const val MAX_LOGS_TO_KEEP = 30
    private const val MIN_COMPRESSED_LOGS_TO_KEEP = 1
    private const val MAX_COMPRESSED_LOGS_TO_KEEP = 90
    private const val MIN_CONCURRENT_JOBS = 1
    private const val MAX_CONCURRENT_JOBS = 10
    private const val MIN_HISTORY_LENGTH = 50
    private const val MAX_HISTORY_LENGTH = 1000
    private const val MIN_ENDED_JOBS = 5
    private const val MAX_ENDED_JOBS = 100
    private const val MIN_LOG_LINES = -1
    private const val MAX_LOG_LINES = 10000
    private const val MIN_LOG_LINE_LENGTH = -1
    private const val MAX_LOG_LINE_LENGTH = 10000
    private const val MIN_PLUGIN_TIMEOUT_MS = -1L
    private const val MAX_PLUGIN_TIMEOUT_MS = 3600000L
    private const val MIN_RETRIES = 1
    private const val MAX_RETRIES = 10
    private const val MIN_TOAST_DISMISS_SECONDS = 1
    private const val MAX_TOAST_DISMISS_SECONDS = 60
    private const val MIN_NOTIFICATION_RETENTION_DAYS = 1
    private const val MAX_NOTIFICATION_RETENTION_DAYS = 30
    private const val MIN_CONNECTION_ROUNDNESS = 0f
    private const val MAX_CONNECTION_ROUNDNESS = 1f

    private fun parseBoolean(path: String, raw: String): Result<Boolean> =
        when (raw.trim().lowercase()) {
            "true", "1", "yes", "on" -> Result.success(true)
            "false", "0", "no", "off" -> Result.success(false)
            else -> Result.failure(
                IllegalArgumentException("Invalid boolean value '$raw' for '$path'. Expected true or false.")
            )
        }

    private fun parseIntInRange(path: String, raw: String, min: Int, max: Int? = null): Result<Int> {
        val parsed = raw.trim().toIntOrNull()
            ?: return Result.failure(IllegalArgumentException("Invalid integer value '$raw' for '$path'."))
        if (parsed < min || (max != null && parsed > max)) {
            val rangeDesc = if (max != null) "$min..$max" else ">= $min"
            return Result.failure(IllegalArgumentException("Value $parsed for '$path' is out of range ($rangeDesc)."))
        }
        return Result.success(parsed)
    }

    private fun parseLongInRange(path: String, raw: String, min: Long, max: Long): Result<Long> {
        val parsed = raw.trim().toLongOrNull()
            ?: return Result.failure(IllegalArgumentException("Invalid integer value '$raw' for '$path'."))
        if (parsed < min || parsed > max) {
            return Result.failure(IllegalArgumentException("Value $parsed for '$path' is out of range ($min..$max)."))
        }
        return Result.success(parsed)
    }

    private fun parseFloatInRange(path: String, raw: String, min: Float, max: Float): Result<Float> {
        val parsed = raw.trim().toFloatOrNull()
            ?: return Result.failure(IllegalArgumentException("Invalid number value '$raw' for '$path'."))
        if (parsed.isNaN() || parsed < min || parsed > max) {
            return Result.failure(IllegalArgumentException("Value $parsed for '$path' is out of range ($min..$max)."))
        }
        return Result.success(parsed)
    }

    private inline fun <reified E : Enum<E>> parseEnum(path: String, raw: String, values: List<E>): Result<E> {
        val match = values.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
            ?: return Result.failure(
                IllegalArgumentException(
                    "Invalid value '$raw' for '$path'. Allowed values: ${values.joinToString(", ") { it.name }}."
                )
            )
        return Result.success(match)
    }

    private val fields: List<SettingFieldSpec> = listOf(
        // Appearance
        enumField("appearance.theme", "appearance", "Application theme mode", AppTheme.entries, { it.appearance.theme }) { s, v ->
            s.copy(appearance = s.appearance.copy(theme = v))
        },
        boolField("appearance.followSystemAccent", "appearance", "Follow operating system accent color", { it.appearance.followSystemAccent }) { s, v ->
            s.copy(appearance = s.appearance.copy(followSystemAccent = v))
        },
        longColorField("appearance.accentColor", "appearance", "Accent color ARGB value (decimal or 0xAARRGGBB hex)", { it.appearance.accentColor }) { s, v ->
            s.copy(appearance = s.appearance.copy(accentColor = v))
        },
        enumField("appearance.paletteStyle", "appearance", "Material 3 dynamic palette style", ThemePaletteStyle.entries, { it.appearance.paletteStyle }) { s, v ->
            s.copy(appearance = s.appearance.copy(paletteStyle = v))
        },
        enumField("appearance.sidebarStartMode", "appearance", "Initial sidebar display state", SidebarStartMode.entries, { it.appearance.sidebarStartMode }) { s, v ->
            s.copy(appearance = s.appearance.copy(sidebarStartMode = v))
        },
        boolField("appearance.isSidebarCollapsed", "appearance", "Whether the sidebar is collapsed", { it.appearance.isSidebarCollapsed }) { s, v ->
            s.copy(appearance = s.appearance.copy(isSidebarCollapsed = v))
        },
        boolField("appearance.compactPanelsByDefault", "appearance", "Start panels in compact mode", { it.appearance.compactPanelsByDefault }) { s, v ->
            s.copy(appearance = s.appearance.copy(compactPanelsByDefault = v))
        },
        boolField("appearance.useCustomTitleBar", "appearance", "Use custom desktop window title bar", { it.appearance.useCustomTitleBar }) { s, v ->
            s.copy(appearance = s.appearance.copy(useCustomTitleBar = v))
        },
        // Localization
        enumField("localization.language", "localization", "Application language", AppLanguage.entries, { it.localization.language }) { s, v ->
            s.copy(localization = s.localization.copy(language = v))
        },
        boolField("localization.useSystemLanguage", "localization", "Follow operating system language", { it.localization.useSystemLanguage }) { s, v ->
            s.copy(localization = s.localization.copy(useSystemLanguage = v))
        },
        stringField("localization.timezone", "localization", "Manual timezone identifier (e.g. UTC, Europe/Rome)", { it.localization.timezone }) { s, v ->
            s.copy(localization = s.localization.copy(timezone = v))
        },
        boolField("localization.useSystemTimezone", "localization", "Follow operating system timezone", { it.localization.useSystemTimezone }) { s, v ->
            s.copy(localization = s.localization.copy(useSystemTimezone = v))
        },
        // General
        floatField("general.scaling", "general", "UI scaling factor", MIN_SCALING, MAX_SCALING, { it.general.scaling }) { s, v ->
            s.copy(general = s.general.copy(scaling = v))
        },
        boolField("general.animationsEnabled", "general", "Enable UI animations", { it.general.animationsEnabled }) { s, v ->
            s.copy(general = s.general.copy(animationsEnabled = v))
        },
        boolField("general.launchAtStartup", "general", "Launch application on OS startup", { it.general.launchAtStartup }) { s, v ->
            s.copy(general = s.general.copy(launchAtStartup = v))
        },
        boolField("general.launchMinimizedAtStartup", "general", "Launch minimized to tray on OS startup", { it.general.launchMinimizedAtStartup }) { s, v ->
            s.copy(general = s.general.copy(launchMinimizedAtStartup = v))
        },
        enumField("general.windowStartMode", "general", "Initial main window display mode", WindowStartMode.entries, { it.general.windowStartMode }) { s, v ->
            s.copy(general = s.general.copy(windowStartMode = v))
        },
        boolField("general.closeToTray", "general", "Minimize to system tray when closing window", { it.general.closeToTray }) { s, v ->
            s.copy(general = s.general.copy(closeToTray = v))
        },
        enumField("general.cacheManagement", "general", "Cache directory management strategy", CacheManagementMode.entries, { it.general.cacheManagement }) { s, v ->
            s.copy(general = s.general.copy(cacheManagement = v))
        },
        boolField("general.singleInstanceLock", "general", "Enforce single running application instance", { it.general.singleInstanceLock }) { s, v ->
            s.copy(general = s.general.copy(singleInstanceLock = v))
        },
        intMinField("general.maxMemoryMb", "general", "Maximum heap memory allocation in MB", GeneralSettings.MIN_MAX_MEMORY_MB, { it.general.maxMemoryMb }) { s, v ->
            s.copy(general = s.general.copy(maxMemoryMb = v))
        },
        // Logging
        enumField("logging.level", "logging", "Minimum logging severity threshold", LogLevel.entries, { it.logging.level }) { s, v ->
            s.copy(logging = s.logging.copy(level = v))
        },
        intField("logging.logsToKeep", "logging", "Number of active log files to keep", MIN_LOGS_TO_KEEP, MAX_LOGS_TO_KEEP, { it.logging.logsToKeep }) { s, v ->
            s.copy(logging = s.logging.copy(logsToKeep = v))
        },
        boolField("logging.compressOldLogs", "logging", "Compress rotated log files", { it.logging.compressOldLogs }) { s, v ->
            s.copy(logging = s.logging.copy(compressOldLogs = v))
        },
        intField("logging.compressedLogsToKeep", "logging", "Number of compressed log archives to keep", MIN_COMPRESSED_LOGS_TO_KEEP, MAX_COMPRESSED_LOGS_TO_KEEP, { it.logging.compressedLogsToKeep }) { s, v ->
            s.copy(logging = s.logging.copy(compressedLogsToKeep = v))
        },
        intField(
            "logging.maxLogFileSizeMb",
            "logging",
            "Maximum size in MB per active log file before rotation",
            LoggingSettings.MIN_MAX_LOG_FILE_SIZE_MB,
            LoggingSettings.MAX_MAX_LOG_FILE_SIZE_MB,
            { it.logging.maxLogFileSizeMb }
        ) { s, v ->
            s.copy(logging = s.logging.copy(maxLogFileSizeMb = v))
        },
        intField(
            "logging.maxTotalLogSizeMb",
            "logging",
            "Maximum total disk size in MB across all log files",
            LoggingSettings.MIN_MAX_TOTAL_LOG_SIZE_MB,
            LoggingSettings.MAX_MAX_TOTAL_LOG_SIZE_MB,
            { it.logging.maxTotalLogSizeMb }
        ) { s, v ->
            s.copy(logging = s.logging.copy(maxTotalLogSizeMb = v))
        },
        // Notifications
        boolField("notifications.enableToasts", "notifications", "Enable in-app toast messages", { it.notifications.enableToasts }) { s, v ->
            s.copy(notifications = s.notifications.copy(enableToasts = v))
        },
        boolField("notifications.toastAutoDismiss", "notifications", "Automatically dismiss toast messages", { it.notifications.toastAutoDismiss }) { s, v ->
            s.copy(notifications = s.notifications.copy(toastAutoDismiss = v))
        },
        intField("notifications.toastDismissTime", "notifications", "Toast auto-dismiss duration in seconds", MIN_TOAST_DISMISS_SECONDS, MAX_TOAST_DISMISS_SECONDS, { it.notifications.toastDismissTime }) { s, v ->
            s.copy(notifications = s.notifications.copy(toastDismissTime = v))
        },
        boolField("notifications.enableSystemNotifications", "notifications", "Enable operating system notifications", { it.notifications.enableSystemNotifications }) { s, v ->
            s.copy(notifications = s.notifications.copy(enableSystemNotifications = v))
        },
        boolField("notifications.showInfo", "notifications", "Show info-level system notifications", { it.notifications.showInfo }) { s, v ->
            s.copy(notifications = s.notifications.copy(showInfo = v))
        },
        boolField("notifications.showWarning", "notifications", "Show warning-level system notifications", { it.notifications.showWarning }) { s, v ->
            s.copy(notifications = s.notifications.copy(showWarning = v))
        },
        boolField("notifications.showError", "notifications", "Show error-level system notifications", { it.notifications.showError }) { s, v ->
            s.copy(notifications = s.notifications.copy(showError = v))
        },
        intField("notifications.history.retentionDays", "notifications", "Days to retain notification history", MIN_NOTIFICATION_RETENTION_DAYS, MAX_NOTIFICATION_RETENTION_DAYS, { it.notifications.history.retentionDays }) { s, v ->
            s.copy(notifications = s.notifications.copy(history = s.notifications.history.copy(retentionDays = v)))
        },
        // Extensions
        enumField("extensions.pluginUnplugBehavior", "extensions", "Action when unloading an active plugin", PluginUnplugBehavior.entries, { it.extensions.pluginUnplugBehavior }) { s, v ->
            s.copy(extensions = s.extensions.copy(pluginUnplugBehavior = v))
        },
        boolField("extensions.strictSignatureChecking", "extensions", "Require valid signatures for installed plugins", { it.extensions.strictSignatureChecking }) { s, v ->
            s.copy(extensions = s.extensions.copy(strictSignatureChecking = v))
        },
        enumField("extensions.fileAccessMode", "extensions", "Host filesystem access policy for plugins", FileAccessMode.entries, { it.extensions.fileAccessMode }) { s, v ->
            s.copy(extensions = s.extensions.copy(fileAccessMode = v))
        },
        boolField("extensions.pluginSettingsInPlace", "extensions", "Open plugin settings in an in-place dialog", { it.extensions.pluginSettingsInPlace }) { s, v ->
            s.copy(extensions = s.extensions.copy(pluginSettingsInPlace = v))
        },
        // Jobs
        intField("jobs.maxConcurrentJobs", "jobs", "Maximum concurrent background jobs", MIN_CONCURRENT_JOBS, MAX_CONCURRENT_JOBS, { it.jobs.maxConcurrentJobs }) { s, v ->
            s.copy(jobs = s.jobs.copy(maxConcurrentJobs = v))
        },
        boolField("jobs.saveHistory", "jobs", "Persist job event history", { it.jobs.saveHistory }) { s, v ->
            s.copy(jobs = s.jobs.copy(saveHistory = v))
        },
        intField("jobs.maxHistoryLength", "jobs", "Maximum job history entries retained", MIN_HISTORY_LENGTH, MAX_HISTORY_LENGTH, { it.jobs.maxHistoryLength }) { s, v ->
            s.copy(jobs = s.jobs.copy(maxHistoryLength = v))
        },
        intField("jobs.maxEndedJobs", "jobs", "Maximum ended job records retained", MIN_ENDED_JOBS, MAX_ENDED_JOBS, { it.jobs.maxEndedJobs }) { s, v ->
            s.copy(jobs = s.jobs.copy(maxEndedJobs = v))
        },
        intField("jobs.maxLogLines", "jobs", "Maximum log lines kept per job (-1 for unlimited)", MIN_LOG_LINES, MAX_LOG_LINES, { it.jobs.maxLogLines }) { s, v ->
            s.copy(jobs = s.jobs.copy(maxLogLines = v))
        },
        intField("jobs.maxLogLineLength", "jobs", "Maximum characters per job log line (-1 for unlimited)", MIN_LOG_LINE_LENGTH, MAX_LOG_LINE_LENGTH, { it.jobs.maxLogLineLength }) { s, v ->
            s.copy(jobs = s.jobs.copy(maxLogLineLength = v))
        },
        longField("jobs.pluginTimeoutMs", "jobs", "Maximum plugin execution timeout in ms (-1 for infinite)", MIN_PLUGIN_TIMEOUT_MS, MAX_PLUGIN_TIMEOUT_MS, { it.jobs.pluginTimeoutMs }) { s, v ->
            s.copy(jobs = s.jobs.copy(pluginTimeoutMs = v))
        },
        boolField("jobs.enableTransientRetries", "jobs", "Retry plugins on transient network failures", { it.jobs.enableTransientRetries }) { s, v ->
            s.copy(jobs = s.jobs.copy(enableTransientRetries = v))
        },
        intField("jobs.maxRetries", "jobs", "Maximum automatic retry attempts", MIN_RETRIES, MAX_RETRIES, { it.jobs.maxRetries }) { s, v ->
            s.copy(jobs = s.jobs.copy(maxRetries = v))
        },
        longField(
            "jobs.resourceSamplingIntervalMs",
            "jobs",
            "Resource usage sampling interval in ms",
            JobSettings.MIN_RESOURCE_SAMPLING_INTERVAL_MS,
            JobSettings.MAX_RESOURCE_SAMPLING_INTERVAL_MS,
            { it.jobs.resourceSamplingIntervalMs }
        ) { s, v ->
            s.copy(jobs = s.jobs.copy(resourceSamplingIntervalMs = v))
        },
        boolField(
            "jobs.enableTimeEstimation",
            "jobs",
            "Enable historical runtime estimation for capabilities and flows",
            { it.jobs.enableTimeEstimation }
        ) { s, v ->
            s.copy(jobs = s.jobs.copy(enableTimeEstimation = v))
        },
        intField(
            "jobs.maxTimeEstimationSamplesPerTarget",
            "jobs",
            "Maximum timing history samples retained per capability or flow",
            JobSettings.MIN_TIME_ESTIMATION_SAMPLES_PER_TARGET,
            JobSettings.MAX_TIME_ESTIMATION_SAMPLES_PER_TARGET,
            { it.jobs.maxTimeEstimationSamplesPerTarget }
        ) { s, v ->
            s.copy(jobs = s.jobs.copy(maxTimeEstimationSamplesPerTarget = v))
        },
        intField(
            "jobs.maxRetainedFlowRuns",
            "jobs",
            "Maximum durable flow runs retained on disk before garbage collection",
            JobSettings.MIN_RETAINED_FLOW_RUNS,
            JobSettings.MAX_RETAINED_FLOW_RUNS,
            { it.jobs.maxRetainedFlowRuns }
        ) { s, v ->
            s.copy(jobs = s.jobs.copy(maxRetainedFlowRuns = v))
        },
        intField(
            "jobs.maxFlowRunsTotalSizeMb",
            "jobs",
            "Maximum total disk size in MB across retained durable flow runs",
            JobSettings.MIN_FLOW_RUNS_TOTAL_SIZE_MB,
            JobSettings.MAX_FLOW_RUNS_TOTAL_SIZE_MB,
            { it.jobs.maxFlowRunsTotalSizeMb }
        ) { s, v ->
            s.copy(jobs = s.jobs.copy(maxFlowRunsTotalSizeMb = v))
        },
        // Auto-Update
        boolField("autoUpdate.enabled", "autoUpdate", "Enable automatic application update checks", { it.autoUpdate.enabled }) { s, v ->
            s.copy(autoUpdate = s.autoUpdate.copy(enabled = v))
        },
        boolField("autoUpdate.checkOnStartup", "autoUpdate", "Check for application updates on startup", { it.autoUpdate.checkOnStartup }) { s, v ->
            s.copy(autoUpdate = s.autoUpdate.copy(checkOnStartup = v))
        },
        // Flows
        boolField("flows.autosave", "flows", "Automatically save flow edits", { it.flows.autosave }) { s, v ->
            s.copy(flows = s.flows.copy(autosave = v))
        },
        enumField(
            "flows.defaultConnectionStyle",
            "flows",
            "Default wire curve style in flow editor",
            listOf(ConnectionCurveStyle.CardinalSpline, ConnectionCurveStyle.Straight, ConnectionCurveStyle.Orthogonal),
            { it.flows.defaultConnectionStyle }
        ) { s, v ->
            s.copy(flows = s.flows.copy(defaultConnectionStyle = v))
        },
        floatField("flows.defaultConnectionRoundness", "flows", "Default wire curve roundness factor", MIN_CONNECTION_ROUNDNESS, MAX_CONNECTION_ROUNDNESS, { it.flows.defaultConnectionRoundness }) { s, v ->
            s.copy(flows = s.flows.copy(defaultConnectionRoundness = v))
        },
        enumField("flows.defaultOrthogonalStepMode", "flows", "Default orthogonal wire step mode", OrthogonalStepMode.entries, { it.flows.defaultOrthogonalStepMode }) { s, v ->
            s.copy(flows = s.flows.copy(defaultOrthogonalStepMode = v))
        },
        boolField("flows.defaultOrthogonalPortLead", "flows", "Enable orthogonal port lead by default", { it.flows.defaultOrthogonalPortLead }) { s, v ->
            s.copy(flows = s.flows.copy(defaultOrthogonalPortLead = v))
        },
        boolField("flows.hideConnectionPointsUnlessHovered", "flows", "Hide connection points unless hovered", { it.flows.hideConnectionPointsUnlessHovered }) { s, v ->
            s.copy(flows = s.flows.copy(hideConnectionPointsUnlessHovered = v))
        },
        // Debug
        boolField("debug.liveShortcutZoning", "debug", "Enable live shortcut zoning overlay", { it.debug.liveShortcutZoning }) { s, v ->
            s.copy(debug = s.debug.copy(liveShortcutZoning = v))
        },
        boolField("debug.showPointerZone", "debug", "Show pointer zone in debug overlay", { it.debug.showPointerZone }) { s, v ->
            s.copy(debug = s.debug.copy(showPointerZone = v))
        }
    )

    private val fieldsByPath: Map<String, SettingFieldSpec> = fields.associateBy { it.path.lowercase() }

    /**
     * Lists descriptors for all supported scalar/enum settings, optionally filtered by [section].
     */
    fun listAll(settings: AppSettings, section: String? = null): List<SettingDescriptor> {
        val targetSection = section?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        return fields
            .filter { targetSection == null || it.section.lowercase() == targetSection }
            .map { it.toDescriptor(settings) }
    }

    /**
     * Retrieves the descriptor for a single setting at [path].
     */
    fun get(settings: AppSettings, path: String): Result<SettingDescriptor> {
        val spec = fieldsByPath[path.trim().lowercase()]
            ?: return Result.failure(NoSuchElementException("Unknown setting path: '$path'."))
        return Result.success(spec.toDescriptor(settings))
    }

    /**
     * Validates and applies [rawValue] to the setting identified by [path], returning the updated [AppSettings].
     */
    fun set(settings: AppSettings, path: String, rawValue: String): Result<AppSettings> {
        val spec = fieldsByPath[path.trim().lowercase()]
            ?: return Result.failure(NoSuchElementException("Unknown setting path: '$path'."))
        return spec.setter(settings, rawValue)
    }

    /**
     * Resets either a single setting at [path] or all settings (when [path] is null) to defaults.
     */
    fun reset(settings: AppSettings, path: String? = null): Result<AppSettings> {
        if (path == null) return Result.success(DEFAULTS)
        val spec = fieldsByPath[path.trim().lowercase()]
            ?: return Result.failure(NoSuchElementException("Unknown setting path: '$path'."))
        val defaultValue = spec.getter(DEFAULTS)
        return spec.setter(settings, defaultValue)
    }

    private fun SettingFieldSpec.toDescriptor(settings: AppSettings): SettingDescriptor = SettingDescriptor(
        path = path,
        section = section,
        type = type,
        value = getter(settings),
        defaultValue = getter(DEFAULTS),
        description = description,
        allowedValues = allowedValues,
        range = range
    )

    private fun boolField(
        path: String,
        section: String,
        description: String,
        getter: (AppSettings) -> Boolean,
        setter: (AppSettings, Boolean) -> AppSettings
    ): SettingFieldSpec = SettingFieldSpec(
        path = path,
        section = section,
        type = "boolean",
        description = description,
        allowedValues = listOf("true", "false"),
        getter = { getter(it).toString() },
        setter = { s, raw -> parseBoolean(path, raw).map { setter(s, it) } }
    )

    private fun intField(
        path: String,
        section: String,
        description: String,
        min: Int,
        max: Int,
        getter: (AppSettings) -> Int,
        setter: (AppSettings, Int) -> AppSettings
    ): SettingFieldSpec = SettingFieldSpec(
        path = path,
        section = section,
        type = "int",
        description = description,
        range = "$min..$max",
        getter = { getter(it).toString() },
        setter = { s, raw -> parseIntInRange(path, raw, min, max).map { setter(s, it) } }
    )

    private fun intMinField(
        path: String,
        section: String,
        description: String,
        min: Int,
        getter: (AppSettings) -> Int,
        setter: (AppSettings, Int) -> AppSettings
    ): SettingFieldSpec = SettingFieldSpec(
        path = path,
        section = section,
        type = "int",
        description = description,
        range = ">= $min",
        getter = { getter(it).toString() },
        setter = { s, raw -> parseIntInRange(path, raw, min, null).map { setter(s, it) } }
    )

    private fun longField(
        path: String,
        section: String,
        description: String,
        min: Long,
        max: Long,
        getter: (AppSettings) -> Long,
        setter: (AppSettings, Long) -> AppSettings
    ): SettingFieldSpec = SettingFieldSpec(
        path = path,
        section = section,
        type = "long",
        description = description,
        range = "$min..$max",
        getter = { getter(it).toString() },
        setter = { s, raw -> parseLongInRange(path, raw, min, max).map { setter(s, it) } }
    )

    private fun longColorField(
        path: String,
        section: String,
        description: String,
        getter: (AppSettings) -> Long,
        setter: (AppSettings, Long) -> AppSettings
    ): SettingFieldSpec = SettingFieldSpec(
        path = path,
        section = section,
        type = "color",
        description = description,
        getter = { "0x${getter(it).toULong().toString(16).uppercase().padStart(8, '0')}" },
        setter = { s, raw ->
            val trimmed = raw.trim()
            val parsed = when {
                trimmed.startsWith("0x", ignoreCase = true) -> trimmed.substring(2).toULongOrNull(16)?.toLong()
                trimmed.startsWith("#") -> {
                    val hex = trimmed.substring(1)
                    val normalized = if (hex.length == 6) "FF$hex" else hex
                    normalized.toULongOrNull(16)?.toLong()
                }
                else -> trimmed.toLongOrNull()
            }
            if (parsed == null) {
                Result.failure(IllegalArgumentException("Invalid color value '$raw' for '$path'. Expected 0xAARRGGBB, #RRGGBB, or decimal long."))
            } else {
                Result.success(setter(s, parsed))
            }
        }
    )

    private fun floatField(
        path: String,
        section: String,
        description: String,
        min: Float,
        max: Float,
        getter: (AppSettings) -> Float,
        setter: (AppSettings, Float) -> AppSettings
    ): SettingFieldSpec = SettingFieldSpec(
        path = path,
        section = section,
        type = "float",
        description = description,
        range = "$min..$max",
        getter = { getter(it).toString() },
        setter = { s, raw -> parseFloatInRange(path, raw, min, max).map { setter(s, it) } }
    )

    private fun stringField(
        path: String,
        section: String,
        description: String,
        getter: (AppSettings) -> String,
        setter: (AppSettings, String) -> AppSettings
    ): SettingFieldSpec = SettingFieldSpec(
        path = path,
        section = section,
        type = "string",
        description = description,
        getter = getter,
        setter = { s, raw ->
            if (raw.isBlank()) {
                Result.failure(IllegalArgumentException("Value for '$path' cannot be blank."))
            } else {
                Result.success(setter(s, raw.trim()))
            }
        }
    )

    private inline fun <reified E : Enum<E>> enumField(
        path: String,
        section: String,
        description: String,
        values: List<E>,
        crossinline getter: (AppSettings) -> E,
        crossinline setter: (AppSettings, E) -> AppSettings
    ): SettingFieldSpec = SettingFieldSpec(
        path = path,
        section = section,
        type = "enum",
        description = description,
        allowedValues = values.map { it.name },
        getter = { getter(it).name },
        setter = { s, raw -> parseEnum(path, raw, values).map { setter(s, it) } }
    )
}
