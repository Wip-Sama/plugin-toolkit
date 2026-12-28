package org.wip.plugintoolkit.features.plugin.viewmodel

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.DataProcessor
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.Requirements
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PluginViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private val jobManager = mockk<JobManager>(relaxed = true)
    private val notificationService = mockk<NotificationService>(relaxed = true)
    private val pluginManager = mockk<PluginManager>(relaxed = true)
    private val loadedIdsFlow = MutableStateFlow<Set<String>>(emptySet())
    private val installedFlow = MutableStateFlow<List<InstalledPlugin>>(emptyList())

    private var catalogEntries: List<PluginEntry> = emptyList()
    private val fakeCatalog = object : LoadedPluginCatalog {
        override fun getLoadedPlugins(): List<PluginEntry> = catalogEntries
        override fun getPluginById(pluginId: String): PluginEntry? =
            catalogEntries.find { it.getManifest().getOrNull()?.plugin?.id == pluginId }
    }

    private fun fakeEntry(id: String, capName: String = "run"): PluginEntry {
        val manifest = PluginManifest(
            manifestVersion = "1.0",
            plugin = PluginInfo(id = id, name = "Plugin $id", version = "1.0.0", description = "Test"),
            requirements = Requirements(minMemoryMb = 64, minExecutionTimeMs = 1000),
            capabilities = listOf(
                Capability(
                    name = capName,
                    description = "Cap",
                    returnType = DataType.Primitive(PrimitiveType.STRING)
                )
            )
        )
        return object : PluginEntry {
            override fun getManifest(): Result<PluginManifest> = Result.success(manifest)
            override fun getProcessor(): Result<DataProcessor> = Result.failure(UnsupportedOperationException())
            override fun setDebug(isDebug: Boolean) {}
        }
    }

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        every { pluginManager.loadedPlugins } returns loadedIdsFlow
        every { pluginManager.installedPlugins } returns installedFlow
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun testLoadedPluginsSyncReactivelyFromCatalogAndClearsSelectionOnUnload() = runTest(testDispatcher) {
        val entry = fakeEntry("org.test.alpha")
        catalogEntries = listOf(entry)
        loadedIdsFlow.value = setOf("org.test.alpha")

        val viewModel = PluginViewModel(
            jobManager = jobManager,
            notificationService = notificationService,
            pluginManager = pluginManager,
            loadedPluginCatalog = fakeCatalog
        )

        assertEquals(1, viewModel.loadedPlugins.size)
        viewModel.selectPlugin(entry)
        viewModel.selectCapability(entry.getManifest().getOrThrow().capabilities.first())
        assertNotNull(viewModel.selectedPlugin)
        assertNotNull(viewModel.selectedCapability)

        // Simulate unloading plugin through PluginManager
        catalogEntries = emptyList()
        loadedIdsFlow.value = emptySet()
        advanceUntilIdle()

        assertTrue(viewModel.loadedPlugins.isEmpty())
        assertNull(viewModel.selectedPlugin)
        assertNull(viewModel.selectedCapability)
    }

    @Test
    fun testLoadPluginDelegatesToPluginManagerLoadWhenInstalled() = runTest(testDispatcher) {
        val entry = fakeEntry("org.test.installed")
        installedFlow.value = listOf(
            InstalledPlugin(
                pkg = "org.test.installed",
                name = "Installed Plugin",
                version = "1.0.0",
                description = "Desc",
                jarFileName = "installed.jar",
                installPath = "/plugins",
                isEnabled = true,
                isValidated = true
            )
        )
        coEvery { pluginManager.loadPlugin("org.test.installed") } answers {
            catalogEntries = listOf(entry)
            loadedIdsFlow.value = setOf("org.test.installed")
            Result.success(Unit)
        }

        val viewModel = PluginViewModel(
            jobManager = jobManager,
            notificationService = notificationService,
            pluginManager = pluginManager,
            loadedPluginCatalog = fakeCatalog
        )
        viewModel.jarPath = "/plugins/installed.jar"
        viewModel.loadPlugin()
        advanceUntilIdle()

        coVerify(exactly = 1) { pluginManager.loadPlugin("org.test.installed") }
        assertEquals(entry, viewModel.selectedPlugin)
    }

    @Test
    fun testLoadPluginInstallsLocalWhenNotYetInstalled() = runTest(testDispatcher) {
        every { pluginManager.getManagedFolders() } returns listOf("/managed/plugins")
        coEvery { pluginManager.installLocal("/tmp/new.jar", "/managed/plugins") } returns Result.success(Unit)

        val viewModel = PluginViewModel(
            jobManager = jobManager,
            notificationService = notificationService,
            pluginManager = pluginManager,
            loadedPluginCatalog = fakeCatalog
        )
        viewModel.jarPath = "/tmp/new.jar"
        viewModel.loadPlugin()
        advanceUntilIdle()

        coVerify(exactly = 1) { pluginManager.installLocal("/tmp/new.jar", "/managed/plugins") }
    }

    @Test
    fun testUnloadPluginDelegatesToPluginManagerAndClearsSelection() = runTest(testDispatcher) {
        val entry = fakeEntry("org.test.unload")
        catalogEntries = listOf(entry)
        loadedIdsFlow.value = setOf("org.test.unload")
        coEvery { pluginManager.unloadPlugin("org.test.unload") } answers {
            catalogEntries = emptyList()
            loadedIdsFlow.value = emptySet()
        }

        val viewModel = PluginViewModel(
            jobManager = jobManager,
            notificationService = notificationService,
            pluginManager = pluginManager,
            loadedPluginCatalog = fakeCatalog
        )
        viewModel.selectPlugin(entry)
        viewModel.unloadPlugin()
        advanceUntilIdle()

        coVerify(exactly = 1) { pluginManager.unloadPlugin("org.test.unload") }
        assertNull(viewModel.selectedPlugin)
        assertTrue(viewModel.loadedPlugins.isEmpty())
    }
}
