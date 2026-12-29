package org.wip.plugintoolkit.core

import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.wip.plugintoolkit.core.update.UpdateService
import org.wip.plugintoolkit.core.utils.PlatformPathUtils
import org.wip.plugintoolkit.core.utils.StartupManager
import org.wip.plugintoolkit.features.settings.definitions.systemDefinitions
import org.wip.plugintoolkit.features.settings.logic.JvmSettingsPersistence
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.GeneralSettings
import org.wip.plugintoolkit.features.settings.model.SettingDefinition
import org.wip.plugintoolkit.features.settings.utils.SettingsRegistry
import org.wip.plugintoolkit.features.settings.utils.build
import org.wip.plugintoolkit.features.settings.viewmodel.SettingsViewModel
import java.io.File

class PortableSystemConfigTest {

    @After
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun testPortableSystemConfigProperties() {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "portable_test_dir")
        val config = PortableSystemConfig(baseDir = tempDir.absolutePath)

        assertTrue(config.isPortable)
        assertNull(config.WINDOWS_STARTUP_REGISTRY_PATH)
        assertNull(config.LINUX_AUTOSTART_DIR)
        assertNull(config.LINUX_DESKTOP_FILENAME)

        val normalizedExpectedData = tempDir.absolutePath.replace('\\', '/').removeSuffix("/") + "/data"
        assertEquals(normalizedExpectedData, config.getAppDataDir())

        // App-managed cache
        assertEquals("$normalizedExpectedData/cache", config.getCacheDir(systemManaged = false))
    }

    @Test
    fun testDefaultSystemConfigProperties() {
        val config = DefaultSystemConfig()

        assertFalse(config.isPortable)
        assertEquals("HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run", config.WINDOWS_STARTUP_REGISTRY_PATH)
        assertEquals(".config/autostart", config.LINUX_AUTOSTART_DIR)
        assertEquals("plugintoolkit.desktop", config.LINUX_DESKTOP_FILENAME)
    }

    @Test
    fun testUpdateServiceDisabledInPortableMode() = runBlocking {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "portable_test_dir")
        val portableConfig = PortableSystemConfig(baseDir = tempDir.absolutePath)
        val updateService = UpdateService(appConfig = portableConfig)

        val updateResult = updateService.checkForUpdates()
        assertNull(updateResult)
    }

    @Test
    fun testStartupManagerDisabledInPortableMode() = runBlocking {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "portable_test_dir")
        val portableConfig = PortableSystemConfig(baseDir = tempDir.absolutePath)

        StartupManager.setLaunchAtStartup(portableConfig, enabled = true, minimized = true)
        assertFalse(StartupManager.isLaunchAtStartupEnabled(portableConfig))
        assertNull(GlobalContext.getOrNull())
    }

    @Test
    fun testSettingsRegistryPortableDefinitions() {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "portable_test_dir")
        val portableConfig = PortableSystemConfig(baseDir = tempDir.absolutePath)
        val mockViewModel = mockk<SettingsViewModel>(relaxed = true)

        val registry = SettingsRegistry.build {
            systemDefinitions(mockViewModel, portableConfig)
        }

        val settings = AppSettings()
        val allDefinitions = registry.definitions.value

        // Startup setting should be disabled
        val startupDef = allDefinitions.find { it.id == "general.launchAtStartup" }
        assertTrue(startupDef != null)
        assertFalse(startupDef!!.enabled(settings))

        // Minimized startup setting should be disabled
        val minStartupDef = allDefinitions.find { it.id == "general.launchMinimizedAtStartup" }
        assertTrue(minStartupDef != null)
        assertFalse(minStartupDef!!.enabled(settings))

        // Cache management setting should be present
        val cacheDef = allDefinitions.find { it.id == "general.cacheManagement" }
        assertTrue(cacheDef != null)
        assertTrue(cacheDef is SettingDefinition.DropdownSetting<*>)

        // Scratch disks setting should be present
        val scratchDef = allDefinitions.find { it.id == "general.scratchDisks" }
        assertTrue(scratchDef != null)
        assertTrue(scratchDef is SettingDefinition.CustomSetting)

        // Auto update setting should be omitted
        val autoUpdateDef = allDefinitions.find { it.id == "autoUpdate.enabled" }
        assertNull(autoUpdateDef)
    }

    @Test
    fun testSettingsRegistryDefaultDefinitions() {
        val defaultConfig = DefaultSystemConfig()
        val mockViewModel = mockk<SettingsViewModel>(relaxed = true)

        val registry = SettingsRegistry.build {
            systemDefinitions(mockViewModel, defaultConfig)
        }

        val settings = AppSettings()
        val allDefinitions = registry.definitions.value

        // Startup setting should be enabled
        val startupDef = allDefinitions.find { it.id == "general.launchAtStartup" }
        assertTrue(startupDef != null)
        assertTrue(startupDef!!.enabled(settings))

        // Scratch disks setting should be present
        val defaultScratchDef = allDefinitions.find { it.id == "general.scratchDisks" }
        assertTrue(defaultScratchDef != null)
        assertTrue(defaultScratchDef is SettingDefinition.CustomSetting)

        // Auto update setting should be present
        val autoUpdateDef = allDefinitions.find { it.id == "autoUpdate.enabled" }
        assertTrue(autoUpdateDef != null)
    }

    @Test
    fun testPortableNoHostLeakage() = runBlocking {
        // First exercise DefaultSystemConfig to prove PlatformPathUtils / JvmSettingsPersistence
        // never cache a prior SystemConfig across test execution orders.
        val defaultConfig = DefaultSystemConfig()
        assertEquals(defaultConfig.getAppDataDir(), PlatformPathUtils.getAppDataDir(defaultConfig))

        val sandboxDir = File(System.getProperty("java.io.tmpdir"), "portable_leakage_test_" + System.currentTimeMillis())
        sandboxDir.mkdirs()
        try {
            val portableConfig = PortableSystemConfig(baseDir = sandboxDir.absolutePath)
            assertEquals(portableConfig.getAppDataDir(), PlatformPathUtils.getAppDataDir(portableConfig))

            val persistence = JvmSettingsPersistence(portableConfig)
            val customSettings = AppSettings(
                general = GeneralSettings(
                    scaling = 1.5f,
                    closeToTray = true
                )
            )
            persistence.save(customSettings)

            // Verify written file is in sandbox
            val settingsFile = File(sandboxDir, "data/settings.json")
            assertTrue("settings.json must exist in sandbox/data", settingsFile.exists())

            // Verify persistence loads the saved settings from sandbox
            val loaded = persistence.load()
            assertEquals(1.5f, loaded.general.scaling)
            assertTrue(loaded.general.closeToTray)

            // Verify getJobsDir is in sandbox
            val jobsDir = File(persistence.getJobsDir())
            assertTrue(jobsDir.absolutePath.startsWith(sandboxDir.absolutePath))
            assertTrue(jobsDir.exists())
            assertNull(GlobalContext.getOrNull())
        } finally {
            sandboxDir.deleteRecursively()
        }
    }

    @Test
    fun testPortableConfigIgnoresPopulatedGlobalContextDefaultSystemConfig() = runBlocking {
        val sandboxDir = File(System.getProperty("java.io.tmpdir"), "portable_order_test_" + System.currentTimeMillis())
        sandboxDir.mkdirs()
        startKoin {
            modules(module {
                single<SystemConfig> { DefaultSystemConfig() }
            })
        }
        try {
            val portableConfig = PortableSystemConfig(baseDir = sandboxDir.absolutePath)
            assertEquals(portableConfig.getAppDataDir(), PlatformPathUtils.getAppDataDir(portableConfig))
            assertEquals(portableConfig.getCacheDir(false), PlatformPathUtils.getCacheDir(portableConfig, false))

            val persistence = JvmSettingsPersistence(portableConfig)
            assertEquals(portableConfig.getAppDataDir(), persistence.getSettingsDir())
            assertFalse(StartupManager.isLaunchAtStartupEnabled(portableConfig))
        } finally {
            stopKoin()
            sandboxDir.deleteRecursively()
        }
    }
}
