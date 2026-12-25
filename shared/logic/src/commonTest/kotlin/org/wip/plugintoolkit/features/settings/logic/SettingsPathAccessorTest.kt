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
}
