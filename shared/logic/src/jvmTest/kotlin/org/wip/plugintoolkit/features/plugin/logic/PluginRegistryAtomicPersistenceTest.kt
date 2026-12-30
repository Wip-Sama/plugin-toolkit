package org.wip.plugintoolkit.features.plugin.logic

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.core.PortableSystemConfig
import org.wip.plugintoolkit.core.loomDispatcher
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import org.wip.plugintoolkit.features.settings.logic.JvmSettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PluginRegistryAtomicPersistenceTest {

    private lateinit var tempDir: File
    private val json = Json { ignoreUnknownKeys = true }

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("plugin_registry_atomic_test").toFile()
    }

    @AfterTest
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun testPluginRegistryWritesInstalledPluginsSynchronouslyAndAtomically() = runTest {
        val config = PortableSystemConfig(tempDir.absolutePath)
        val settingsRepo = SettingsRepository(JvmSettingsPersistence(config), backgroundScope)
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, config)
        registry.initialize()

        val defaultFolder = File(registry.getDefaultPluginFolder())
        val registryFile = File(defaultFolder, config.INSTALLED_PLUGINS_FILE_NAME)
        val pluginDir = File(defaultFolder, "org.test.atomic").apply { mkdirs() }

        val plugin = InstalledPlugin(
            pkg = "org.test.atomic",
            name = "Atomic Plugin",
            version = "1.0.0",
            installPath = pluginDir.absolutePath,
            isEnabled = true
        )

        registry.addOrUpdatePlugin(plugin)
        assertTrue(registryFile.isFile, "installed_plugins.json must exist immediately after addOrUpdatePlugin")
        val afterAdd = json.decodeFromString<List<InstalledPlugin>>(registryFile.readText(Charsets.UTF_8))
        assertEquals(listOf("1.0.0"), afterAdd.map { it.version })

        registry.updatePlugin("org.test.atomic") { it.copy(version = "1.1.0") }
        val afterUpdate = json.decodeFromString<List<InstalledPlugin>>(registryFile.readText(Charsets.UTF_8))
        assertEquals(listOf("1.1.0"), afterUpdate.map { it.version })

        registry.removePlugin("org.test.atomic")
        val afterRemove = json.decodeFromString<List<InstalledPlugin>>(registryFile.readText(Charsets.UTF_8))
        assertTrue(afterRemove.isEmpty())

        val leftoverTmps = defaultFolder.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue(leftoverTmps.isEmpty(), "Expected no leftover .tmp files in plugin folder, found: $leftoverTmps")
    }
}
