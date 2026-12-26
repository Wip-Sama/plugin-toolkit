package org.wip.plugintoolkit.features.plugin.logic

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.AppConfig
import org.wip.plugintoolkit.api.DataProcessor
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.core.loomDispatcher
import org.wip.plugintoolkit.core.utils.FileSystem
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import org.wip.plugintoolkit.features.plugin.model.PluginSettingsStore
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.PluginUnplugBehavior
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

class PluginLifecycleManagerTest {

    private class FakeFileSystem : FileSystem {
        val files = mutableMapOf<String, String>()
        override fun exists(path: String): Boolean = files.containsKey(path)
        override fun mkdirs(path: String): Boolean = true
        override fun copyFile(source: String, destination: String) {}
        override fun deleteDirectory(path: String): Boolean = true
        override fun readFileFromZip(zipPath: String, fileName: String): String? = null
        override fun listFiles(path: String): List<String> = emptyList()
        override fun saveFile(path: String, content: ByteArray) {
            files[path] = content.decodeToString()
        }

        override fun readFile(path: String): String? = files[path]
        override fun writeFile(path: String, content: String) {
            files[path] = content
        }
    }

    private class FakeSettingsPersistence : SettingsPersistence {
        var settings = AppSettings()
        override suspend fun load(): AppSettings = settings
        override suspend fun save(settings: AppSettings) {
            this.settings = settings
        }

        override fun getSettingsDir(): String = "/tmp"
        override fun getJobsDir(): String = "/tmp/jobs"
        override fun openLogFolder() {}
        override fun openLatestLog() {}
    }

    @Test
    fun testSettingsCaching() = runTest {
        val fileSystem = FakeFileSystem()
        val persistence = FakeSettingsPersistence()
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val mockAppConfig = io.mockk.mockk<org.wip.plugintoolkit.core.SystemConfig>(relaxed = true)
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, mockAppConfig)
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fileSystem)

        val pkg = "test.plugin"
        registry.addOrUpdatePlugin(
            InstalledPlugin(
                pkg = pkg,
                name = "Test",
                version = "1.0.0",
                installPath = "/tmp/test.plugin"
            )
        )

        val store = PluginSettingsStore(settings = mapOf("key" to JsonPrimitive("value")))
        lifecycleManager.savePluginSettings(pkg, store)

        // First load should hit disk (fake) and cache
        val loaded1 = lifecycleManager.loadPluginSettings(pkg)
        // Second load should hit cache
        val loaded2 = lifecycleManager.loadPluginSettings(pkg)

        println("Asserting loaded1 === loaded2")
        assertSame(loaded1, loaded2, "Should return cached instance")

        // Update settings
        val newStore = PluginSettingsStore(settings = mapOf("key" to JsonPrimitive("new-value")))
        println("Saving new settings")
        lifecycleManager.savePluginSettings(pkg, newStore)

        println("Loading settings again")
        val loaded3 = lifecycleManager.loadPluginSettings(pkg)
        println("Asserting loaded1 !== loaded3")
        assertNotSame(loaded1, loaded3, "Should return new instance after save")
        println("Asserting value is correct")
        assertEquals("new-value", (loaded3.settings["key"] as JsonPrimitive).content)
        println("Asserting newStore === loaded3")
        println("Asserting newStore === loaded3")
        assertSame(newStore, loaded3, "Should return the same instance that was saved")
        println("Test completed successfully")
    }

    @Test
    fun testPluginContextUpdateSettingPersistsAndUpdatesCache() = runTest {
        val fileSystem = FakeFileSystem()
        val persistence = FakeSettingsPersistence()
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val mockAppConfig = io.mockk.mockk<org.wip.plugintoolkit.core.SystemConfig>(relaxed = true)
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, mockAppConfig)
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fileSystem)

        val pkg = "test.plugin.context"
        registry.addOrUpdatePlugin(
            InstalledPlugin(
                pkg = pkg,
                name = "Test",
                version = "1.0.0",
                installPath = "/tmp/test.plugin.context"
            )
        )

        val context = lifecycleManager.createPluginContext(pkg)
        context.updateSetting("api_key", "secret-token-xyz")
        context.updateSetting("enabled_flag", true)

        assertEquals("secret-token-xyz", context.getStringSetting("api_key"))
        assertEquals(true, context.getBooleanSetting("enabled_flag"))

        val loadedFromDisk = lifecycleManager.loadPluginSettings(pkg)
        assertEquals("secret-token-xyz", (loadedFromDisk.settings["api_key"] as JsonPrimitive).content)
        assertEquals(true, (loadedFromDisk.settings["enabled_flag"] as JsonPrimitive).content.toBooleanStrict())

        val stateStore = lifecycleManager.pluginSettingsState.value[pkg]
        assertEquals("secret-token-xyz", (stateStore?.settings?.get("api_key") as? JsonPrimitive)?.content)
    }

    @Test
    fun testLoadPluginCatchesError() = runTest {
        val fileSystem = FakeFileSystem()
        val persistence = FakeSettingsPersistence()
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val mockAppConfig = io.mockk.mockk<org.wip.plugintoolkit.core.SystemConfig>(relaxed = true)
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, mockAppConfig)
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fileSystem)

        val pkg = "test.error.plugin"
        registry.addOrUpdatePlugin(
            InstalledPlugin(
                pkg = pkg,
                name = "Test",
                version = "1.0.0",
                installPath = "/tmp/test.plugin",
                isEnabled = true,
                targetAppVersion = AppConfig.VERSION
            )
        )

        io.mockk.mockkObject(PluginLoader)
        try {
            io.mockk.every { PluginLoader.loadPlugin(any(), any(), any(), any()) } throws Error("Incompatible plugin")

            val result = lifecycleManager.loadPlugin(pkg)

            kotlin.test.assertTrue(result.isFailure, "Result should be failure when an Error is thrown")
            val exception = result.exceptionOrNull()
            kotlin.test.assertNotNull(exception, "Exception should not be null")
            kotlin.test.assertTrue(
                exception.message?.contains("Fatal error loading plugin classes") == true,
                "Exception message should indicate fatal error"
            )

            // Check if loadError was updated
            val updatedPlugin = registry.getPlugin(pkg)
            kotlin.test.assertEquals(
                "Fatal error loading plugin classes",
                updatedPlugin?.loadError,
                "Load error should be set on the plugin"
            )
        } finally {
            io.mockk.unmockkAll()
        }
    }

    @Test
    fun testRefreshLocksCatchesNoClassDefFoundError() = runTest {
        val fileSystem = FakeFileSystem()
        val persistence = FakeSettingsPersistence()
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val mockAppConfig = io.mockk.mockk<org.wip.plugintoolkit.core.SystemConfig>(relaxed = true)
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, mockAppConfig)
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fileSystem)

        val pkg = "test.noclassdef.plugin"
        registry.addOrUpdatePlugin(
            InstalledPlugin(
                pkg = pkg,
                name = "NoClassDefPlugin",
                version = "1.0.0",
                installPath = "/tmp/test.noclassdef.plugin",
                isEnabled = true
            )
        )

        val mockEntry = io.mockk.mockk<PluginEntry>()
        val mockProcessor = io.mockk.mockk<DataProcessor>()
        io.mockk.coEvery { mockProcessor.refreshLocks(any()) } throws NoClassDefFoundError("it/krzeminski/snakeyaml/engine/kmp/exceptions/MarkedYamlEngineException")
        io.mockk.every { mockEntry.getProcessor() } returns Result.success(mockProcessor)
        io.mockk.every { mockEntry.getManifest() } returns Result.success(io.mockk.mockk(relaxed = true))
        io.mockk.mockkObject(PluginLoader)

        try {
            io.mockk.every { PluginLoader.getPluginById(pkg) } returns mockEntry

            val locks = lifecycleManager.refreshLocks(pkg)
            kotlin.test.assertEquals(emptyMap(), locks, "refreshLocks must catch NoClassDefFoundError and return emptyMap")
        } finally {
            PluginLoader.unloadAll()
            io.mockk.unmockkAll()
        }
    }

    @Test
    fun testCoordinatorActorSurvivesErrorAndAllowsDisabling() = runTest {
        val fileSystem = FakeFileSystem()
        val persistence = FakeSettingsPersistence()
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val mockAppConfig = io.mockk.mockk<org.wip.plugintoolkit.core.SystemConfig>(relaxed = true)
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, mockAppConfig)
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fileSystem)
        val coordinator = PluginLifecycleCoordinator(registry, jobManager, lifecycleManager, backgroundScope)

        val pkg = "test.broken.plugin"
        registry.addOrUpdatePlugin(
            InstalledPlugin(
                pkg = pkg,
                name = "BrokenPlugin",
                version = "1.0.0",
                installPath = "/tmp/test.broken.plugin",
                isEnabled = true,
                isValidated = true
            )
        )

        io.mockk.mockkObject(PluginLoader)
        try {
            io.mockk.every { PluginLoader.loadPlugin(any(), any(), any(), any()) } throws NoClassDefFoundError("MissingClass")
            io.mockk.every { PluginLoader.unloadPlugin(any()) } throws NoClassDefFoundError("MissingClassOnUnload")

            // Attempt to load plugin (which triggers Error)
            val loadResult = coordinator.loadPlugin(pkg)
            kotlin.test.assertTrue(loadResult.isFailure, "Load must fail cleanly")

            // Coordinator actor must still be alive and process SetEnabled(false) immediately
            val disableResult = coordinator.setEnabled(pkg, false)
            kotlin.test.assertTrue(disableResult.isSuccess, "Disabling plugin must succeed even after fatal load error")

            val updatedPlugin = registry.getPlugin(pkg)
            kotlin.test.assertEquals(false, updatedPlugin?.isEnabled, "Plugin isEnabled must be updated to false")
        } finally {
            io.mockk.unmockkAll()
        }
    }

    @Test
    fun testEnsureSafeToUnloadIgnoresPluginInstallationJobs() = runTest {
        val fileSystem = FakeFileSystem()
        val persistence = FakeSettingsPersistence()
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        settingsRepo.updateSettings { it.copy(extensions = it.extensions.copy(pluginUnplugBehavior = PluginUnplugBehavior.Block)) }
        val mockAppConfig = io.mockk.mockk<org.wip.plugintoolkit.core.SystemConfig>(relaxed = true)
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, mockAppConfig)
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fileSystem)

        val pkg = "test.installing.plugin"
        val installJob = BackgroundJob(
            id = "install_job_1",
            name = "Installing Test",
            type = JobType.PluginInstallation,
            pluginId = pkg,
            capabilityName = "install"
        )
        jobManager.enqueueJob(installJob)
        jobManager.waitForNextJob()

        val result = lifecycleManager.ensureSafeToUnload(listOf(pkg))
        kotlin.test.assertTrue(result.isSuccess, "PluginInstallation job must not block unloading")
    }

    @Test
    fun testEnsureSafeToUnloadBlocksWhenCapabilityJobRunning() = runTest {
        val fileSystem = FakeFileSystem()
        val persistence = FakeSettingsPersistence()
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        settingsRepo.updateSettings { it.copy(extensions = it.extensions.copy(pluginUnplugBehavior = PluginUnplugBehavior.Block)) }
        val mockAppConfig = io.mockk.mockk<org.wip.plugintoolkit.core.SystemConfig>(relaxed = true)
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, mockAppConfig)
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fileSystem)

        val pkg = "test.busy.plugin"
        val capabilityJob = BackgroundJob(
            id = "cap_job_1",
            name = "Running Capability",
            type = JobType.Capability,
            pluginId = pkg,
            capabilityName = "process"
        )
        jobManager.enqueueJob(capabilityJob)
        jobManager.waitForNextJob()

        val result = lifecycleManager.ensureSafeToUnload(listOf(pkg))
        kotlin.test.assertTrue(result.isFailure, "Capability job should block unloading when behavior is Block")
    }

    @Test
    fun testEnsureSafeToUnloadBlocksWhenFlowJobRunningDirectlyForPlugin() = runTest {
        val fileSystem = FakeFileSystem()
        val persistence = FakeSettingsPersistence()
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        settingsRepo.updateSettings { it.copy(extensions = it.extensions.copy(pluginUnplugBehavior = PluginUnplugBehavior.Block)) }
        val mockAppConfig = io.mockk.mockk<org.wip.plugintoolkit.core.SystemConfig>(relaxed = true)
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, mockAppConfig)
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fileSystem)

        val pkg = "test.flow.plugin"
        val flowJob = BackgroundJob(
            id = "flow_job_1",
            name = "Running Flow",
            type = JobType.Flow,
            pluginId = pkg,
            capabilityName = "myFlow"
        )
        jobManager.enqueueJob(flowJob)
        jobManager.waitForNextJob()

        val result = lifecycleManager.ensureSafeToUnload(listOf(pkg))
        kotlin.test.assertTrue(result.isFailure, "Flow job should block unloading when behavior is Block")
    }

    @Test
    fun testEnsureSafeToUnloadBlocksWhenFlowJobUsesPluginInsideFlow() = runTest {
        val fileSystem = FakeFileSystem()
        val persistence = FakeSettingsPersistence()
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        settingsRepo.updateSettings { it.copy(extensions = it.extensions.copy(pluginUnplugBehavior = PluginUnplugBehavior.Block)) }
        val mockAppConfig = io.mockk.mockk<org.wip.plugintoolkit.core.SystemConfig>(relaxed = true)
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, mockAppConfig)
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fileSystem)

        val pkg = "test.nested.flow.plugin"
        val flow = org.wip.plugintoolkit.features.flows.model.Flow(
            name = "TestFlow",
            nodes = listOf(
                org.wip.plugintoolkit.features.flows.model.Node.CapabilityNode(
                    id = 1L,
                    position = org.wip.plugintoolkit.features.flows.model.Offset.Zero,
                    pluginInfo = org.wip.plugintoolkit.api.PluginInfo(id = pkg, name = "Plugin", version = "1.0", description = ""),
                    capability = org.wip.plugintoolkit.api.Capability("cap", "desc", returnType = org.wip.plugintoolkit.api.DataType.Primitive(org.wip.plugintoolkit.api.PrimitiveType.STRING)),
                    inputs = emptyList(),
                    outputs = emptyList()
                )
            )
        )
        val mockFlowRepo = io.mockk.mockk<org.wip.plugintoolkit.features.flows.logic.FlowRepository>(relaxed = true)
        io.mockk.every { mockFlowRepo.flows } returns kotlinx.coroutines.flow.MutableStateFlow(listOf(flow))

        org.koin.core.context.startKoin {
            modules(
                org.koin.dsl.module {
                    single { mockFlowRepo }
                }
            )
        }
        try {
            val flowJob = BackgroundJob(
                id = "flow_job_nested",
                name = "Running Flow with Plugin",
                type = JobType.Flow,
                pluginId = "system",
                capabilityName = "TestFlow"
            )
            jobManager.enqueueJob(flowJob)
            jobManager.waitForNextJob()

            val result = lifecycleManager.ensureSafeToUnload(listOf(pkg))
            kotlin.test.assertTrue(result.isFailure, "Flow job using plugin should block unloading when behavior is Block")
        } finally {
            org.koin.core.context.stopKoin()
        }
    }
}
