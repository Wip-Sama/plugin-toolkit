package org.wip.plugintoolkit.core

import io.ktor.client.HttpClient
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.koin.test.KoinTest
import org.koin.test.get
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.utils.FileSystem
import org.wip.plugintoolkit.core.utils.SemanticRegistry
import org.wip.plugintoolkit.features.flows.logic.FlowExecutionGuard
import org.wip.plugintoolkit.features.job.logic.FlowInvalidationEngine
import org.wip.plugintoolkit.features.job.logic.FlowRunRepository
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.SandboxCleanupManager
import org.wip.plugintoolkit.features.job.logic.ScratchDiskManager
import org.wip.plugintoolkit.features.job.logic.SystemNodeExecutorRegistry
import org.wip.plugintoolkit.features.job.logic.TimeEstimationService
import org.wip.plugintoolkit.features.job.logic.TimingHistoryRepository
import org.wip.plugintoolkit.features.plugin.logic.CapabilityExecutionService
import org.wip.plugintoolkit.features.plugin.logic.PluginLifecycleCoordinator
import org.wip.plugintoolkit.features.plugin.logic.PluginLifecycleManager
import org.wip.plugintoolkit.features.plugin.logic.PluginLockProvider
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.logic.PluginRegistry
import org.wip.plugintoolkit.features.plugin.logic.PluginSettingsService
import org.wip.plugintoolkit.features.plugin.model.PluginSettingsStore
import org.wip.plugintoolkit.features.plugin.sdui.PluginUiSessionManager
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StandaloneKoinResolutionTest : KoinTest {

    private val testPluginId = "org.test.standalone"

    @BeforeTest
    fun setUp() {
        startKoin {
            modules(
                coroutineModule,
                createStandaloneLogicModule(),
                module {
                    single<SystemConfig> { DefaultSystemConfig() }
                }
            )
        }
    }

    @AfterTest
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun testStandaloneLogicModuleResolvesCoreServices() {
        val jobManager: JobManager = get()
        val pluginManager: PluginManager = get()
        val pluginRegistry: PluginRegistry = get()
        val settingsRepository: SettingsRepository = get()
        val notificationService: NotificationService = get()
        val lifecycleManager: PluginLifecycleManager = get()
        val coordinator: PluginLifecycleCoordinator = get()
        val lockProvider: PluginLockProvider = get()
        val systemNodeExecutorRegistry: SystemNodeExecutorRegistry = get()
        val sandboxCleanupManager: SandboxCleanupManager = get()
        val scratchDiskManager: ScratchDiskManager = get()
        val uiSessionManager: PluginUiSessionManager = get()
        val semanticRegistry: SemanticRegistry = get()
        val settingsPersistence: SettingsPersistence = get()
        val fileSystem: FileSystem = get()
        val json: Json = get()
        val httpClient: HttpClient = get()
        val capabilityExecutionService: CapabilityExecutionService = get()
        val pluginSettingsService: PluginSettingsService = get()
        val timingHistoryRepository: TimingHistoryRepository = get()
        val timeEstimationService: TimeEstimationService = get()
        val flowRunRepository: FlowRunRepository = get()
        val flowInvalidationEngine: FlowInvalidationEngine = get()

        assertNotNull(jobManager)
        assertNotNull(pluginManager)
        assertNotNull(pluginRegistry)
        assertNotNull(settingsRepository)
        assertNotNull(notificationService)
        assertNotNull(lifecycleManager)
        assertNotNull(coordinator)
        assertNotNull(lockProvider)
        assertNotNull(systemNodeExecutorRegistry)
        assertNotNull(sandboxCleanupManager)
        assertNotNull(scratchDiskManager)
        assertNotNull(uiSessionManager)
        assertNotNull(semanticRegistry)
        assertNotNull(settingsPersistence)
        assertNotNull(fileSystem)
        assertNotNull(json)
        assertNotNull(httpClient)
        assertNotNull(capabilityExecutionService)
        assertNotNull(pluginSettingsService)
        assertNotNull(timingHistoryRepository)
        assertNotNull(timeEstimationService)
        assertNotNull(flowRunRepository)
        assertNotNull(flowInvalidationEngine)
        assertEquals(timingHistoryRepository, jobManager.workerDependencies.timingHistoryRepository)
        assertEquals(timeEstimationService, jobManager.workerDependencies.timeEstimationService)
        httpClient.close()

        // Verify ScratchDiskManager is wired with SettingsRepository & SettingsPersistence (not 0-arg drift)
        val repoField = ScratchDiskManager::class.java.getDeclaredField("settingsRepository").apply {
            isAccessible = true
        }
        val persistenceField = ScratchDiskManager::class.java.getDeclaredField("settingsPersistence").apply {
            isAccessible = true
        }
        assertEquals(settingsRepository, repoField.get(scratchDiskManager))
        assertNotNull(persistenceField.get(scratchDiskManager))
    }

    @Test
    fun testStandalonePluginManagerSafeExecutionWithoutMarketplace() = runTest {
        val pluginManager: PluginManager = get()

        // Calling marketplace-dependent methods safely returns empty or failure without crashing
        assertTrue(pluginManager.installedPlugins.value.isEmpty())
        assertNull(pluginManager.getUpdate(testPluginId))
        assertNull(pluginManager.fetchRemoteChangelog(testPluginId))
        assertEquals(emptyList(), pluginManager.getManagedFolders())

        val updateResult = pluginManager.updateLocal(testPluginId, "/dummy/path.jar")
        assertTrue(updateResult.isFailure)
        assertTrue(updateResult.exceptionOrNull() is UnsupportedOperationException)

        // Plugin settings operations work independently
        val store = pluginManager.loadPluginSettings(testPluginId)
        assertNotNull(store)
        pluginManager.savePluginSettings(testPluginId, PluginSettingsStore())
    }

    @Test
    fun testIsolatedKoinApplicationRepeatedOpenCloseAndPostCloseProvidersNeverThrowOrTouchGlobalContext() = runTest {
        stopKoin()
        assertNull(GlobalContext.getOrNull())

        val tempRoot = Files.createTempDirectory("ptk_isolated_koin_cycles").toFile()
        try {
            repeat(3) { cycle ->
                val cycleDir = tempRoot.resolve("cycle_$cycle").apply { mkdirs() }
                val config = PortableSystemConfig(cycleDir.absolutePath)
                val isolatedApp = koinApplication {
                    modules(
                        coroutineModule,
                        if (cycle % 2 == 0) logicModule else createStandaloneLogicModule(),
                        module {
                            single<SystemConfig> { config }
                        }
                    )
                }

                val koin = isolatedApp.koin
                val jobManager = koin.get<JobManager>()
                val lifecycleManager = koin.get<PluginLifecycleManager>()
                val httpClient = koin.get<HttpClient>()
                val flowGuard = koin.getOrNull<FlowExecutionGuard>()

                assertNotNull(jobManager.workerDependencies.pluginManager)
                assertNotNull(jobManager.workerDependencies.lifecycleCoordinator)
                assertNotNull(jobManager.workerDependencies.executorRegistry)
                assertNull(GlobalContext.getOrNull(), "Isolated koinApplication must never populate GlobalContext")

                jobManager.stopAll()
                httpClient.close()
                isolatedApp.close()

                // Post-close lookups from captured Koin Scope lambdas must degrade gracefully without ClosedScopeException
                assertNull(jobManager.workerDependencies.pluginManager)
                assertNull(jobManager.workerDependencies.lifecycleCoordinator)
                assertNotNull(
                    jobManager.workerDependencies.executorRegistry,
                    "Eagerly wired executorRegistry must remain available without querying a closed Koin Scope"
                )
                if (flowGuard != null) {
                    assertFalse(flowGuard.isFlowLocked("nonexistent_flow"))
                }
                assertTrue(lifecycleManager.ensureSafeToUnload(listOf(testPluginId)).isSuccess)
                assertNull(GlobalContext.getOrNull())
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
