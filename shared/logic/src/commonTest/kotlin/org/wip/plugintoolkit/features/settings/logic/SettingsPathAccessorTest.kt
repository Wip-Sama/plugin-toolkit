package org.wip.plugintoolkit.features.settings.logic

import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.AppTheme
import org.wip.plugintoolkit.features.settings.model.FileAccessMode
import org.wip.plugintoolkit.features.settings.model.LogLevel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SettingsPathAccessorTest {

    @Test
    fun testListAllAndFilterBySection() {
        val settings = AppSettings()
        val all = SettingsPathAccessor.listAll(settings)
        assertTrue(all.size > 30)

        val loggingOnly = SettingsPathAccessor.listAll(settings, section = "logging")
        assertTrue(loggingOnly.isNotEmpty())
        assertTrue(loggingOnly.all { it.section == "logging" })
    }

    @Test
    fun testGetAndSetSupportedTypes() {
        val initial = AppSettings()

        val updatedBool = SettingsPathAccessor.set(initial, "general.singleInstanceLock", "false").getOrThrow()
        assertFalse(updatedBool.general.singleInstanceLock)

        val updatedInt = SettingsPathAccessor.set(updatedBool, "jobs.maxConcurrentJobs", "5").getOrThrow()
        assertEquals(5, updatedInt.jobs.maxConcurrentJobs)

        val updatedLong = SettingsPathAccessor.set(updatedInt, "jobs.pluginTimeoutMs", "120000").getOrThrow()
        assertEquals(120000L, updatedLong.jobs.pluginTimeoutMs)

        val updatedFloat = SettingsPathAccessor.set(updatedLong, "general.scaling", "1.25").getOrThrow()
        assertEquals(1.25f, updatedFloat.general.scaling)

        val updatedString = SettingsPathAccessor.set(updatedFloat, "localization.timezone", "Europe/Rome").getOrThrow()
        assertEquals("Europe/Rome", updatedString.localization.timezone)

        val updatedEnum = SettingsPathAccessor.set(updatedString, "logging.level", "debug").getOrThrow()
        assertEquals(LogLevel.Debug, updatedEnum.logging.level)

        val updatedTheme = SettingsPathAccessor.set(updatedEnum, "appearance.theme", "AMOLED").getOrThrow()
        assertEquals(AppTheme.Amoled, updatedTheme.appearance.theme)

        val updatedAccess = SettingsPathAccessor.set(updatedTheme, "extensions.fileAccessMode", "whitelist").getOrThrow()
        assertEquals(FileAccessMode.Whitelist, updatedAccess.extensions.fileAccessMode)

        val descriptor = SettingsPathAccessor.get(updatedAccess, "jobs.maxConcurrentJobs").getOrThrow()
        assertEquals("5", descriptor.value)
        assertEquals("2", descriptor.defaultValue)
    }

    @Test
    fun testValidationRejectsOutOfRangeAndUnknownPaths() {
        val settings = AppSettings()

        assertTrue(SettingsPathAccessor.set(settings, "jobs.maxConcurrentJobs", "0").isFailure)
        assertTrue(SettingsPathAccessor.set(settings, "jobs.maxConcurrentJobs", "99").isFailure)
        assertTrue(SettingsPathAccessor.set(settings, "general.maxMemoryMb", "512").isFailure)
        assertTrue(SettingsPathAccessor.set(settings, "flows.defaultConnectionRoundness", "1.5").isFailure)
        assertTrue(SettingsPathAccessor.set(settings, "logging.level", "NotALevel").isFailure)
        assertTrue(SettingsPathAccessor.set(settings, "nonexistent.setting", "value").isFailure)
        assertTrue(SettingsPathAccessor.get(settings, "nonexistent.setting").isFailure)
    }

    @Test
    fun testResetSingleAndAll() {
        val modified = AppSettings().let {
            SettingsPathAccessor.set(it, "jobs.maxConcurrentJobs", "8").getOrThrow()
        }.let {
            SettingsPathAccessor.set(it, "logging.level", "Error").getOrThrow()
        }

        val partialReset = SettingsPathAccessor.reset(modified, "jobs.maxConcurrentJobs").getOrThrow()
        assertEquals(2, partialReset.jobs.maxConcurrentJobs)
        assertEquals(LogLevel.Error, partialReset.logging.level)

        val fullReset = SettingsPathAccessor.reset(partialReset, null).getOrThrow()
        assertEquals(AppSettings(), fullReset)
    }

    @Test
    fun testLoggingSizeLimitPathsAndRanges() {
        val settings = AppSettings()

        val loggingPaths = SettingsPathAccessor.listAll(settings, section = "logging").map { it.path }
        assertTrue("logging.maxLogFileSizeMb" in loggingPaths)
        assertTrue("logging.maxTotalLogSizeMb" in loggingPaths)

        val fileSizeDesc = SettingsPathAccessor.get(settings, "logging.maxLogFileSizeMb").getOrThrow()
        assertEquals("15", fileSizeDesc.value)
        assertEquals("15", fileSizeDesc.defaultValue)
        assertEquals("1..500", fileSizeDesc.range)

        val totalSizeDesc = SettingsPathAccessor.get(settings, "logging.maxTotalLogSizeMb").getOrThrow()
        assertEquals("150", totalSizeDesc.value)
        assertEquals("150", totalSizeDesc.defaultValue)
        assertEquals("10..5000", totalSizeDesc.range)

        // Valid boundaries
        assertEquals(1, SettingsPathAccessor.set(settings, "logging.maxLogFileSizeMb", "1").getOrThrow().logging.maxLogFileSizeMb)
        assertEquals(500, SettingsPathAccessor.set(settings, "logging.maxLogFileSizeMb", "500").getOrThrow().logging.maxLogFileSizeMb)
        assertEquals(10, SettingsPathAccessor.set(settings, "logging.maxTotalLogSizeMb", "10").getOrThrow().logging.maxTotalLogSizeMb)
        assertEquals(5000, SettingsPathAccessor.set(settings, "logging.maxTotalLogSizeMb", "5000").getOrThrow().logging.maxTotalLogSizeMb)

        // Out-of-range rejections
        assertTrue(SettingsPathAccessor.set(settings, "logging.maxLogFileSizeMb", "0").isFailure)
        assertTrue(SettingsPathAccessor.set(settings, "logging.maxLogFileSizeMb", "501").isFailure)
        assertTrue(SettingsPathAccessor.set(settings, "logging.maxTotalLogSizeMb", "9").isFailure)
        assertTrue(SettingsPathAccessor.set(settings, "logging.maxTotalLogSizeMb", "5001").isFailure)

        // Reset restores defaults
        val modified = SettingsPathAccessor.set(settings, "logging.maxLogFileSizeMb", "42").getOrThrow()
        val reset = SettingsPathAccessor.reset(modified, "logging.maxLogFileSizeMb").getOrThrow()
        assertEquals(15, reset.logging.maxLogFileSizeMb)
    }

    @Test
    fun testJobTimeEstimationSettingsPathsAndRanges() {
        val settings = AppSettings()
        val jobPaths = SettingsPathAccessor.listAll(settings, section = "jobs").map { it.path }
        assertTrue("jobs.enableTimeEstimation" in jobPaths)
        assertTrue("jobs.maxTimeEstimationSamplesPerTarget" in jobPaths)

        val enableDesc = SettingsPathAccessor.get(settings, "jobs.enableTimeEstimation").getOrThrow()
        assertEquals("true", enableDesc.value)
        assertEquals("true", enableDesc.defaultValue)

        val samplesDesc = SettingsPathAccessor.get(settings, "jobs.maxTimeEstimationSamplesPerTarget").getOrThrow()
        assertEquals("50", samplesDesc.value)
        assertEquals("50", samplesDesc.defaultValue)
        assertEquals("10..500", samplesDesc.range)

        val disabled = SettingsPathAccessor.set(settings, "jobs.enableTimeEstimation", "false").getOrThrow()
        assertFalse(disabled.jobs.enableTimeEstimation)
        assertEquals(
            10,
            SettingsPathAccessor.set(disabled, "jobs.maxTimeEstimationSamplesPerTarget", "10")
                .getOrThrow().jobs.maxTimeEstimationSamplesPerTarget
        )
        assertEquals(
            500,
            SettingsPathAccessor.set(disabled, "jobs.maxTimeEstimationSamplesPerTarget", "500")
                .getOrThrow().jobs.maxTimeEstimationSamplesPerTarget
        )

        assertTrue(SettingsPathAccessor.set(settings, "jobs.maxTimeEstimationSamplesPerTarget", "9").isFailure)
        assertTrue(SettingsPathAccessor.set(settings, "jobs.maxTimeEstimationSamplesPerTarget", "501").isFailure)

        val reset = SettingsPathAccessor.reset(disabled, "jobs.enableTimeEstimation").getOrThrow()
        assertTrue(reset.jobs.enableTimeEstimation)
    }

    @Test
    fun testJobFlowRunRetentionSettingsPathsAndRanges() {
        val settings = AppSettings()
        val jobPaths = SettingsPathAccessor.listAll(settings, section = "jobs").map { it.path }
        assertTrue("jobs.maxRetainedFlowRuns" in jobPaths)
        assertTrue("jobs.maxFlowRunsTotalSizeMb" in jobPaths)

        val countDesc = SettingsPathAccessor.get(settings, "jobs.maxRetainedFlowRuns").getOrThrow()
        assertEquals("25", countDesc.value)
        assertEquals("25", countDesc.defaultValue)
        assertEquals("1..500", countDesc.range)

        val sizeDesc = SettingsPathAccessor.get(settings, "jobs.maxFlowRunsTotalSizeMb").getOrThrow()
        assertEquals("1024", sizeDesc.value)
        assertEquals("1024", sizeDesc.defaultValue)
        assertEquals("64..102400", sizeDesc.range)

        assertEquals(1, SettingsPathAccessor.set(settings, "jobs.maxRetainedFlowRuns", "1").getOrThrow().jobs.maxRetainedFlowRuns)
        assertEquals(500, SettingsPathAccessor.set(settings, "jobs.maxRetainedFlowRuns", "500").getOrThrow().jobs.maxRetainedFlowRuns)
        assertEquals(64, SettingsPathAccessor.set(settings, "jobs.maxFlowRunsTotalSizeMb", "64").getOrThrow().jobs.maxFlowRunsTotalSizeMb)
        assertEquals(102400, SettingsPathAccessor.set(settings, "jobs.maxFlowRunsTotalSizeMb", "102400").getOrThrow().jobs.maxFlowRunsTotalSizeMb)

        assertTrue(SettingsPathAccessor.set(settings, "jobs.maxRetainedFlowRuns", "0").isFailure)
        assertTrue(SettingsPathAccessor.set(settings, "jobs.maxRetainedFlowRuns", "501").isFailure)
        assertTrue(SettingsPathAccessor.set(settings, "jobs.maxFlowRunsTotalSizeMb", "63").isFailure)
        assertTrue(SettingsPathAccessor.set(settings, "jobs.maxFlowRunsTotalSizeMb", "102401").isFailure)

        val modified = SettingsPathAccessor.set(settings, "jobs.maxRetainedFlowRuns", "77").getOrThrow()
        assertEquals(25, SettingsPathAccessor.reset(modified, "jobs.maxRetainedFlowRuns").getOrThrow().jobs.maxRetainedFlowRuns)
    }
}
