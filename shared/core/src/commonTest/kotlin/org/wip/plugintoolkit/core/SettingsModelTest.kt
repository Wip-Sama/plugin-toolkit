package org.wip.plugintoolkit.core

import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.features.settings.model.AppearanceSettings
import org.wip.plugintoolkit.features.settings.model.ConnectionCurveStyle
import org.wip.plugintoolkit.features.settings.model.ExtensionSettings
import org.wip.plugintoolkit.features.settings.model.FileAccessMode
import org.wip.plugintoolkit.features.settings.model.GeneralSettings
import org.wip.plugintoolkit.features.settings.model.JobSettings
import org.wip.plugintoolkit.features.settings.model.LogLevel
import org.wip.plugintoolkit.features.settings.model.LoggingSettings
import org.wip.plugintoolkit.features.settings.model.SidebarStartMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SettingsModelTest {
    @Test
    fun testGeneralSettingsDefaults() {
        val settings = GeneralSettings()
        assertTrue(settings.singleInstanceLock, "Single instance lock should default to true")
        assertEquals(2048, settings.maxMemoryMb, "Max memory should default to 2048 MB")
    }

    @Test
    fun testGeneralSettingsSerialization() {
        val original = GeneralSettings(singleInstanceLock = false, maxMemoryMb = 4096)
        val json = Json { encodeDefaults = true }
        val serialized = json.encodeToString(GeneralSettings.serializer(), original)
        val deserialized = json.decodeFromString(GeneralSettings.serializer(), serialized)

        assertEquals(original, deserialized)
    }

    @Test
    fun testEffectiveMaxMemoryMb() {
        val defaultSettings = GeneralSettings()
        assertEquals(GeneralSettings.DEFAULT_MAX_MEMORY_MB, defaultSettings.effectiveMaxMemoryMb())

        val subMinSettings = GeneralSettings(maxMemoryMb = 512)
        assertEquals(GeneralSettings.MIN_MAX_MEMORY_MB, subMinSettings.effectiveMaxMemoryMb(), "Values below minimum should be clamped to 1024 MB")

        val customSettings = GeneralSettings(maxMemoryMb = 3500)
        assertEquals(3500, customSettings.effectiveMaxMemoryMb(), "Custom values >= 1024 MB should be retained")
    }

    @Test
    fun testAppearanceSettingsDefaults() {
        val settings = AppearanceSettings()
        assertEquals(SidebarStartMode.Remember, settings.sidebarStartMode)
        assertEquals(false, settings.isSidebarCollapsed)
        assertEquals(false, settings.compactPanelsByDefault)
        assertEquals(ConnectionCurveStyle.CardinalSpline, settings.connectionStyle)
        assertEquals(0.5f, settings.connectionRoundness)
    }

    @Test
    fun testAppearanceSettingsSerialization() {
        val original = AppearanceSettings(
            sidebarStartMode = SidebarStartMode.Collapsed,
            isSidebarCollapsed = true,
            compactPanelsByDefault = true,
            connectionStyle = ConnectionCurveStyle.Straight,
            connectionRoundness = 0.8f
        )
        val json = Json { encodeDefaults = true }
        val serialized = json.encodeToString(AppearanceSettings.serializer(), original)
        val deserialized = json.decodeFromString(AppearanceSettings.serializer(), serialized)

        assertEquals(original, deserialized)
        assertEquals(SidebarStartMode.Collapsed, deserialized.sidebarStartMode)
        assertEquals(true, deserialized.isSidebarCollapsed)
        assertEquals(true, deserialized.compactPanelsByDefault)
        assertEquals(ConnectionCurveStyle.Straight, deserialized.connectionStyle)
        assertEquals(0.8f, deserialized.connectionRoundness)
    }

    @Test
    fun testExtensionSettingsAdditiveBlacklistPreservesBuiltins() {
        val builtins = listOf("C:\\Windows", "/etc", "/usr")

        val defaultSettings = ExtensionSettings()
        assertEquals(FileAccessMode.Blacklist, defaultSettings.fileAccessMode)
        assertEquals(builtins, defaultSettings.effectiveBlacklist(builtins, caseInsensitive = true))

        val withCustom = ExtensionSettings(
            blacklistedDirectories = listOf("  /custom/secret  ", "", "   ", "c:\\windows", "/custom/secret", "/extra")
        )
        assertEquals(
            listOf("/custom/secret", "c:\\windows", "/extra"),
            withCustom.normalizedCustomBlacklist()
        )
        assertEquals(
            listOf("C:\\Windows", "/etc", "/usr", "/custom/secret", "/extra"),
            withCustom.effectiveBlacklist(builtins, caseInsensitive = true),
            "Custom blacklist must be strictly additive on top of built-in defaults (case-insensitive dedup)"
        )
        assertEquals(
            listOf("C:\\Windows", "/etc", "/usr", "/custom/secret", "c:\\windows", "/extra"),
            withCustom.effectiveBlacklist(builtins, caseInsensitive = false),
            "Case-sensitive dedup should preserve distinct case entries while keeping built-in defaults"
        )
    }

    @Test
    fun testExtensionSettingsSerializationSupportsCustomBlacklistAlias() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val legacyJson = """{"fileAccessMode":"Blacklist","customBlacklist":["/private/data","/opt/secrets"]}"""
        val decoded = json.decodeFromString(ExtensionSettings.serializer(), legacyJson)
        assertEquals(listOf("/private/data", "/opt/secrets"), decoded.blacklistedDirectories)

        val encoded = json.encodeToString(ExtensionSettings.serializer(), decoded)
        assertTrue(encoded.contains("\"blacklistedDirectories\""))
        val roundTripped = json.decodeFromString(ExtensionSettings.serializer(), encoded)
        assertEquals(decoded, roundTripped)
    }

    @Test
    fun testExtensionSettingsNormalizedListsHonorCaseSensitivity() {
        val settings = ExtensionSettings(
            blacklistedDirectories = listOf("C:\\Secret", "c:\\secret", "  /opt/Private  "),
            allowedDirectories = listOf("D:\\Work", "d:\\work", "", "  ")
        )
        assertEquals(
            listOf("C:\\Secret", "/opt/Private"),
            settings.normalizedCustomBlacklist(caseInsensitive = true)
        )
        assertEquals(
            listOf("C:\\Secret", "c:\\secret", "/opt/Private"),
            settings.normalizedCustomBlacklist(caseInsensitive = false)
        )
        assertEquals(
            listOf("D:\\Work"),
            settings.normalizedAllowedDirectories(caseInsensitive = true)
        )
        assertEquals(
            listOf("D:\\Work", "d:\\work"),
            settings.normalizedAllowedDirectories(caseInsensitive = false)
        )
    }

    @Test
    fun testLoggingSettingsDefaultsAndBackwardCompatibleSerialization() {
        val defaults = LoggingSettings()
        assertEquals(LogLevel.Info, defaults.level)
        assertEquals(7, defaults.logsToKeep)
        assertEquals(true, defaults.compressOldLogs)
        assertEquals(14, defaults.compressedLogsToKeep)
        assertEquals(15, defaults.maxLogFileSizeMb)
        assertEquals(150, defaults.maxTotalLogSizeMb)

        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        // Legacy JSON missing maxLogFileSizeMb / maxTotalLogSizeMb must deserialize with defaults
        val legacyJson = """{"level":"Debug","logsToKeep":5,"compressOldLogs":false,"compressedLogsToKeep":10}"""
        val decodedLegacy = json.decodeFromString(LoggingSettings.serializer(), legacyJson)
        assertEquals(LogLevel.Debug, decodedLegacy.level)
        assertEquals(5, decodedLegacy.logsToKeep)
        assertEquals(false, decodedLegacy.compressOldLogs)
        assertEquals(10, decodedLegacy.compressedLogsToKeep)
        assertEquals(15, decodedLegacy.maxLogFileSizeMb)
        assertEquals(150, decodedLegacy.maxTotalLogSizeMb)

        // Custom values round-trip cleanly
        val custom = LoggingSettings(
            level = LogLevel.Warn,
            logsToKeep = 10,
            compressOldLogs = true,
            compressedLogsToKeep = 20,
            maxLogFileSizeMb = 50,
            maxTotalLogSizeMb = 500
        )
        val encoded = json.encodeToString(LoggingSettings.serializer(), custom)
        assertEquals(custom, json.decodeFromString(LoggingSettings.serializer(), encoded))
    }

    @Test
    fun testJobSettingsTimeEstimationDefaultsClampingAndBackwardCompatibility() {
        val defaults = JobSettings()
        assertTrue(defaults.enableTimeEstimation)
        assertEquals(50, defaults.maxTimeEstimationSamplesPerTarget)
        assertEquals(50, defaults.effectiveMaxTimeEstimationSamplesPerTarget())

        assertEquals(10, JobSettings(maxTimeEstimationSamplesPerTarget = 1).effectiveMaxTimeEstimationSamplesPerTarget())
        assertEquals(500, JobSettings(maxTimeEstimationSamplesPerTarget = 9_999).effectiveMaxTimeEstimationSamplesPerTarget())
        assertEquals(125, JobSettings(maxTimeEstimationSamplesPerTarget = 125).effectiveMaxTimeEstimationSamplesPerTarget())

        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val legacyJson = """{"maxConcurrentJobs":4,"saveHistory":false}"""
        val decoded = json.decodeFromString(JobSettings.serializer(), legacyJson)
        assertEquals(4, decoded.maxConcurrentJobs)
        assertEquals(false, decoded.saveHistory)
        assertEquals(true, decoded.enableTimeEstimation)
        assertEquals(50, decoded.maxTimeEstimationSamplesPerTarget)

        val config = DefaultSystemConfig()
        assertEquals("timing_history.json", config.TIMING_HISTORY_FILE_NAME)
        assertEquals("flow_runs", config.FLOW_RUNS_DIR_NAME)
    }

    @Test
    fun testJobSettingsFlowRunRetentionDefaultsClampingAndBackwardCompatibility() {
        val defaults = JobSettings()
        assertEquals(25, defaults.maxRetainedFlowRuns)
        assertEquals(1024, defaults.maxFlowRunsTotalSizeMb)
        assertEquals(25, defaults.effectiveMaxRetainedFlowRuns())
        assertEquals(1024, defaults.effectiveMaxFlowRunsTotalSizeMb())

        assertEquals(1, JobSettings(maxRetainedFlowRuns = 0).effectiveMaxRetainedFlowRuns())
        assertEquals(1, JobSettings(maxRetainedFlowRuns = -10).effectiveMaxRetainedFlowRuns())
        assertEquals(500, JobSettings(maxRetainedFlowRuns = 999).effectiveMaxRetainedFlowRuns())
        assertEquals(120, JobSettings(maxRetainedFlowRuns = 120).effectiveMaxRetainedFlowRuns())

        assertEquals(64, JobSettings(maxFlowRunsTotalSizeMb = 10).effectiveMaxFlowRunsTotalSizeMb())
        assertEquals(102400, JobSettings(maxFlowRunsTotalSizeMb = 500000).effectiveMaxFlowRunsTotalSizeMb())
        assertEquals(2048, JobSettings(maxFlowRunsTotalSizeMb = 2048).effectiveMaxFlowRunsTotalSizeMb())

        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val legacyJson = """{"maxConcurrentJobs":3,"saveHistory":true}"""
        val decodedLegacy = json.decodeFromString(JobSettings.serializer(), legacyJson)
        assertEquals(3, decodedLegacy.maxConcurrentJobs)
        assertEquals(25, decodedLegacy.maxRetainedFlowRuns)
        assertEquals(1024, decodedLegacy.maxFlowRunsTotalSizeMb)

        val custom = JobSettings(maxRetainedFlowRuns = 40, maxFlowRunsTotalSizeMb = 4096)
        val encoded = json.encodeToString(JobSettings.serializer(), custom)
        assertEquals(custom, json.decodeFromString(JobSettings.serializer(), encoded))
    }
}
