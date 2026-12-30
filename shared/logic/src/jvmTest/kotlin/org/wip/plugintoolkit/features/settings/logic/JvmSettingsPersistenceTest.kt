package org.wip.plugintoolkit.features.settings.logic

import kotlinx.coroutines.test.runTest
import org.wip.plugintoolkit.core.PortableSystemConfig
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.GeneralSettings
import org.wip.plugintoolkit.features.settings.model.LoggingSettings
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JvmSettingsPersistenceTest {

    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("jvm_settings_persistence_test").toFile()
    }

    @AfterTest
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun testAtomicSaveRoundTripAndOverwriteLeaveNoTempFiles() = runTest {
        val config = PortableSystemConfig(tempDir.absolutePath)
        val persistence = JvmSettingsPersistence(config, isTransient = false)
        val dataDir = File(config.getAppDataDir())
        val settingsFile = File(dataDir, config.SETTINGS_FILE_NAME)

        val first = AppSettings(
            general = GeneralSettings(maxMemoryMb = 4096),
            logging = LoggingSettings(maxLogFileSizeMb = 25, maxTotalLogSizeMb = 250)
        )
        persistence.save(first)
        assertTrue(settingsFile.isFile)
        assertEquals(first, persistence.load())

        val second = first.copy(
            general = first.general.copy(maxMemoryMb = 8192),
            logging = first.logging.copy(maxLogFileSizeMb = 100, maxTotalLogSizeMb = 1000)
        )
        persistence.save(second)
        assertEquals(second, persistence.load())

        val leftoverTmps = dataDir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue(leftoverTmps.isEmpty(), "Expected no leftover .tmp files, found: $leftoverTmps")
    }

    @Test
    fun testTransientModeSuppressesDiskWrites() = runTest {
        val config = PortableSystemConfig(tempDir.absolutePath)
        val persistence = JvmSettingsPersistence(config, isTransient = true)
        val settingsFile = File(config.getAppDataDir(), config.SETTINGS_FILE_NAME)

        persistence.save(AppSettings(general = GeneralSettings(maxMemoryMb = 8192)))
        assertFalse(settingsFile.exists(), "Transient mode must not create settings.json")
        assertEquals(AppSettings(), persistence.load())
    }
}
