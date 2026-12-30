package org.wip.plugintoolkit.core

import io.ktor.client.HttpClient
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.koin.core.context.GlobalContext
import org.koin.core.parameter.parametersOf
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.koin.test.check.checkModules
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.Requirements
import org.wip.plugintoolkit.core.model.ComposeLocalizedString
import org.wip.plugintoolkit.core.model.LocalizedString
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.ui.DialogService
import org.wip.plugintoolkit.core.update.AppUpdateOrchestrator
import org.wip.plugintoolkit.core.update.UpdateService
import org.wip.plugintoolkit.core.utils.FileSystem
import org.wip.plugintoolkit.core.utils.SemanticRegistry
import org.wip.plugintoolkit.features.flows.logic.FlowExecutionGuard
import org.wip.plugintoolkit.features.flows.logic.FlowExecutionService
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.logic.FlowTransferService
import org.wip.plugintoolkit.features.flows.logic.ReactiveCapabilityLockTracker
import org.wip.plugintoolkit.features.flows.viewmodel.ActiveFlowEditorTracker
import org.wip.plugintoolkit.features.flows.viewmodel.FlowClipboardService
import org.wip.plugintoolkit.features.flows.viewmodel.FlowEditorViewModel
import org.wip.plugintoolkit.features.flows.viewmodel.FlowViewModel
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.SandboxCleanupManager
import org.wip.plugintoolkit.features.job.logic.ScratchDiskManager
import org.wip.plugintoolkit.features.job.logic.SystemNodeExecutorRegistry
import org.wip.plugintoolkit.features.job.logic.TimeEstimationService
import org.wip.plugintoolkit.features.job.logic.TimingHistoryRepository
import org.wip.plugintoolkit.features.job.viewmodel.JobPredictedDurationTracker
import org.wip.plugintoolkit.features.job.viewmodel.JobViewModel
import org.wip.plugintoolkit.features.navigation.GuiNavigationBus
import org.wip.plugintoolkit.features.navigation.viewmodel.AppViewModel
import org.wip.plugintoolkit.features.plugin.logic.CapabilityExecutionService
import org.wip.plugintoolkit.features.plugin.logic.PluginFolderManager
import org.wip.plugintoolkit.features.plugin.logic.PluginInstaller
import org.wip.plugintoolkit.features.plugin.logic.PluginLifecycleCoordinator
import org.wip.plugintoolkit.features.plugin.logic.PluginLifecycleManager
import org.wip.plugintoolkit.features.plugin.logic.PluginLockProvider
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.logic.PluginRegistry
import org.wip.plugintoolkit.features.plugin.logic.PluginScanner
import org.wip.plugintoolkit.features.plugin.logic.PluginSettingsService
import org.wip.plugintoolkit.features.plugin.sdui.PluginUiHostBridge
import org.wip.plugintoolkit.features.plugin.sdui.PluginUiSessionManager
import org.wip.plugintoolkit.features.plugin.viewmodel.InteractiveToolsViewModel
import org.wip.plugintoolkit.features.plugin.viewmodel.PluginManagerViewModel
import org.wip.plugintoolkit.features.plugin.viewmodel.PluginSessionTrustStore
import org.wip.plugintoolkit.features.plugin.viewmodel.PluginSettingsViewModel
import org.wip.plugintoolkit.features.plugin.viewmodel.PluginViewModel
import org.wip.plugintoolkit.features.plugin.viewmodel.SinglePluginHostViewModel
import org.wip.plugintoolkit.features.repository.logic.RepoInstallService
import org.wip.plugintoolkit.features.repository.logic.RepoManager
import org.wip.plugintoolkit.features.repository.viewmodel.PluginRepoViewModel
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.utils.SettingsRegistry
import org.wip.plugintoolkit.features.settings.viewmodel.AppUpdateStore
import org.wip.plugintoolkit.features.settings.viewmodel.NotificationViewModel
import org.wip.plugintoolkit.features.settings.viewmodel.SettingsSearchViewModel
import org.wip.plugintoolkit.features.settings.viewmodel.SettingsViewModel
import org.wip.plugintoolkit.features.shortcuts.engine.ShortcutDispatcher
import org.wip.plugintoolkit.features.shortcuts.engine.ShortcutRegistry
import org.wip.plugintoolkit.features.shortcuts.engine.StandardShortcutRegistry
import org.wip.plugintoolkit.features.shortcuts.logic.ShortcutManager
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class GuiModuleVerificationTest {

    private val testDispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setUp() {
        assertNull(GlobalContext.getOrNull(), "GlobalContext must be empty before each DI verification test")
        Dispatchers.setMain(testDispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        assertNull(GlobalContext.getOrNull(), "GlobalContext must remain empty after each DI verification test")
    }

    private fun fakePluginEntry(id: String = "org.test.standalone"): PluginEntry {
        val manifest = PluginManifest(
            manifestVersion = "1.0",
            plugin = PluginInfo(id = id, name = "Test", version = "1.0.0", description = "Test"),
            requirements = Requirements(minMemoryMb = 128, minExecutionTimeMs = 1000),
            capabilities = emptyList()
        )
        return mockk<PluginEntry>(relaxed = true).also {
            every { it.getManifest() } returns Result.success(manifest)
        }
    }

    private fun fakeSystemConfig(): SystemConfig = mockk<SystemConfig>(relaxed = true).also {
        every { it.PLUGINS_DIR_NAME } returns "plugins"
        every { it.JOBS_DIR_NAME } returns "jobs"
        every { it.getAppDataDir() } returns System.getProperty("java.io.tmpdir")
    }

    private fun fakeSettingsPersistence(): SettingsPersistence = mockk<SettingsPersistence>(relaxed = true).also {
        every { it.getSettingsDir() } returns System.getProperty("java.io.tmpdir")
        every { it.getJobsDir() } returns System.getProperty("java.io.tmpdir")
    }

    @Suppress("DEPRECATION")
    @Test
    fun testStandaloneGraphCheckModulesPassesWithoutGlobalContext() {
        val defaultEntry = fakePluginEntry("org.test.default")
        val paramEntry = fakePluginEntry("org.test.param")
        koinApplication {
            modules(
                coroutineModule,
                createStandaloneLogicModule(),
                standaloneGuiModule,
                module {
                    single<SystemConfig> { fakeSystemConfig() }
                    single<PluginEntry> { defaultEntry }
                    single<NotificationService> { mockk(relaxed = true) }
                    single<SettingsPersistence> { fakeSettingsPersistence() }
                }
            )
        }.checkModules {
            withParameter<PluginSettingsViewModel> { "org.test.default" }
            withParameter<SinglePluginHostViewModel> { paramEntry }
        }
        assertNull(GlobalContext.getOrNull(), "checkModules for standalone graph must not populate GlobalContext")
    }

    @Suppress("DEPRECATION")
    @Test
    fun testDesktopGraphCheckModulesPassesWithoutGlobalContext() {
        val defaultEntry = fakePluginEntry("org.test.desktop")
        koinApplication {
            modules(
                coroutineModule,
                logicModule,
                guiModule,
                module {
                    single<SystemConfig> { fakeSystemConfig() }
                    single<NotificationService> { mockk(relaxed = true) }
                    single<SettingsPersistence> { fakeSettingsPersistence() }
                }
            )
        }.checkModules {
            withParameter<PluginSettingsViewModel> { "org.test.default" }
            withParameter<SinglePluginHostViewModel> { defaultEntry }
            withParameter<FlowEditorViewModel> { "flowA" }
        }
        assertNull(GlobalContext.getOrNull(), "checkModules for desktop graph must not populate GlobalContext")
    }

    @Test
    fun testStandaloneGuiModuleResolvesAllBindingsCleanlyWithoutGlobalContext() {
        val defaultEntry = fakePluginEntry("org.test.default")
        val paramEntry = fakePluginEntry("org.test.param")
        val app = koinApplication {
            modules(
                coroutineModule,
                createStandaloneLogicModule(),
                standaloneGuiModule,
                module {
                    single<SystemConfig> { fakeSystemConfig() }
                    single<PluginEntry> { defaultEntry }
                    single<NotificationService> { mockk(relaxed = true) }
                    single<SettingsPersistence> { fakeSettingsPersistence() }
                }
            )
        }

        var httpClient: HttpClient? = null
        try {
            val koin = app.koin
            assertNotNull(koin.get<SemanticRegistry>())
            assertNotNull(koin.get<SettingsPersistence>())
            assertNotNull(koin.get<SettingsRepository>())
            assertNotNull(koin.get<NotificationService>())
            assertNotNull(koin.get<FileSystem>())
            assertNotNull(koin.get<Json>())
            httpClient = koin.get<HttpClient>()
            assertNotNull(httpClient)
            assertNotNull(koin.get<PluginLockProvider>())
            assertNotNull(koin.get<PluginRegistry>())
            assertNotNull(koin.get<PluginLifecycleManager>())
            assertNotNull(koin.get<PluginLifecycleCoordinator>())
            val pluginManager = koin.get<PluginManager>()
            assertNotNull(pluginManager)
            assertTrue(pluginManager.loadedPluginEntries.value.isEmpty())
            assertNotNull(koin.get<SandboxCleanupManager>())
            assertNotNull(koin.get<ScratchDiskManager>())
            assertNotNull(koin.get<TimingHistoryRepository>())
            assertNotNull(koin.get<TimeEstimationService>())
            assertNotNull(koin.get<JobPredictedDurationTracker>())
            assertNotNull(koin.get<JobManager>())
            assertNotNull(koin.get<CapabilityExecutionService>())
            assertNotNull(koin.get<PluginSettingsService>())
            assertNotNull(koin.get<SystemNodeExecutorRegistry>())
            assertNotNull(koin.get<PluginUiSessionManager>())
            assertNotNull(koin.get<DialogService>())
            assertNotNull(koin.get<PluginUiHostBridge>())

            val vmDefault = koin.get<SinglePluginHostViewModel>()
            val vmParam = koin.get<SinglePluginHostViewModel> { parametersOf(paramEntry) }
            assertEquals("org.test.default", vmDefault.pluginId)
            assertEquals("org.test.param", vmParam.pluginId)
            assertNotSame(vmDefault, vmParam)

            assertNotSame(koin.get<JobViewModel>(), koin.get<JobViewModel>())
            val settingsVm1 = koin.get<PluginSettingsViewModel> { parametersOf("org.test.default") }
            val settingsVm2 = koin.get<PluginSettingsViewModel> { parametersOf("org.test.default") }
            assertNotSame(settingsVm1, settingsVm2)
            assertNull(GlobalContext.getOrNull(), "Standalone resolution must not populate GlobalContext")
        } finally {
            httpClient?.close()
            app.close()
        }
    }

    @Test
    fun testFullGuiModuleResolvesAllBindingsAndUsesNonSingletonViewModels() {
        val defaultEntry = fakePluginEntry("org.test.desktop")
        val app = koinApplication {
            modules(
                coroutineModule,
                logicModule,
                guiModule,
                module {
                    single<SystemConfig> { fakeSystemConfig() }
                    single<NotificationService> { mockk(relaxed = true) }
                    single<SettingsPersistence> { fakeSettingsPersistence() }
                }
            )
        }

        var httpClient: HttpClient? = null
        try {
            val koin = app.koin
            assertNotNull(koin.get<SemanticRegistry>())
            assertNotNull(koin.get<SettingsPersistence>())
            assertNotNull(koin.get<SettingsRepository>())
            assertNotNull(koin.get<NotificationService>())
            assertNotNull(koin.get<FileSystem>())
            assertNotNull(koin.get<Json>())
            httpClient = koin.get<HttpClient>()
            assertNotNull(httpClient)
            assertNotNull(koin.get<RepoManager>())
            assertNotNull(koin.get<PluginLockProvider>())
            assertNotNull(koin.get<PluginRegistry>())
            assertNotNull(koin.get<PluginLifecycleManager>())
            assertNotNull(koin.get<PluginLifecycleCoordinator>())
            assertNotNull(koin.get<PluginFolderManager>())
            assertNotNull(koin.get<PluginInstaller>())
            assertNotNull(koin.get<PluginScanner>())
            val pluginManager = koin.get<PluginManager>()
            assertNotNull(pluginManager)
            assertTrue(pluginManager.loadedPluginEntries.value.isEmpty())
            assertNotNull(koin.get<SandboxCleanupManager>())
            assertNotNull(koin.get<ScratchDiskManager>())
            assertNotNull(koin.get<JobManager>())
            assertNotNull(koin.get<FlowExecutionGuard>())
            assertNotNull(koin.get<FlowRepository>())
            assertNotNull(koin.get<ReactiveCapabilityLockTracker>())
            assertNotNull(koin.get<SystemNodeExecutorRegistry>())
            assertNotNull(koin.get<UpdateService>())
            assertNotNull(koin.get<AppUpdateOrchestrator>())
            assertNotNull(koin.get<CapabilityExecutionService>())
            assertNotNull(koin.get<PluginSettingsService>())
            assertNotNull(koin.get<FlowExecutionService>())
            assertNotNull(koin.get<FlowTransferService>())
            assertNotNull(koin.get<RepoInstallService>())
            assertNotNull(koin.get<PluginUiSessionManager>())
            assertNotNull(koin.get<DialogService>())
            assertNotNull(koin.get<PluginUiHostBridge>())
            assertNotNull(koin.get<GuiNavigationBus>())
            assertNotNull(koin.get<ShortcutManager>())
            val standardRegistry = koin.get<StandardShortcutRegistry>()
            assertSame(standardRegistry, koin.get<ShortcutRegistry>())
            assertSame(standardRegistry, koin.get<ShortcutDispatcher>())
            assertNotNull(koin.get<ActiveFlowEditorTracker>())
            assertNotNull(koin.get<FlowClipboardService>())
            assertNotNull(koin.get<PluginSessionTrustStore>())

            val settingsRegistry = koin.get<SettingsRegistry>()
            assertTrue(settingsRegistry.definitions.value.isNotEmpty())
            val settingIds = settingsRegistry.definitions.value.map { it.id }.toSet()
            assertTrue("jobs.enableTimeEstimation" in settingIds)
            assertTrue("jobs.maxTimeEstimationSamplesPerTarget" in settingIds)
            assertTrue("jobs.clearTimeEstimationHistory" in settingIds)
            assertNotNull(koin.get<TimingHistoryRepository>())
            assertNotNull(koin.get<TimeEstimationService>())

            val store1 = koin.get<AppUpdateStore>()
            val store2 = koin.get<AppUpdateStore>()
            assertSame(store1, store2)

            assertNotSame(koin.get<SettingsViewModel>(), koin.get<SettingsViewModel>())
            assertNotSame(koin.get<PluginViewModel>(), koin.get<PluginViewModel>())
            assertNotSame(koin.get<FlowViewModel>(), koin.get<FlowViewModel>())
            assertNotSame(koin.get<PluginManagerViewModel>(), koin.get<PluginManagerViewModel>())
            assertNotSame(koin.get<NotificationViewModel>(), koin.get<NotificationViewModel>())
            assertNotSame(koin.get<SettingsSearchViewModel>(), koin.get<SettingsSearchViewModel>())
            assertNotSame(koin.get<PluginRepoViewModel>(), koin.get<PluginRepoViewModel>())
            assertNotSame(koin.get<InteractiveToolsViewModel>(), koin.get<InteractiveToolsViewModel>())
            assertNotSame(koin.get<JobViewModel>(), koin.get<JobViewModel>())
            assertNotSame(
                koin.get<PluginSettingsViewModel> { parametersOf("org.test.default") },
                koin.get<PluginSettingsViewModel> { parametersOf("org.test.default") }
            )
            assertNotSame(
                koin.get<SinglePluginHostViewModel> { parametersOf(defaultEntry) },
                koin.get<SinglePluginHostViewModel> { parametersOf(defaultEntry) }
            )

            val editor1 = koin.get<FlowEditorViewModel> { parametersOf("flowA") }
            val editor2 = koin.get<FlowEditorViewModel> { parametersOf("flowA") }
            assertNotSame(editor1, editor2)

            val appVm = koin.get<AppViewModel>()
            appVm.sections.forEach { section ->
                section.title?.let { title ->
                    assertFalse(title is LocalizedString.Raw, "Section title must be localized resource: $title")
                    assertTrue(title is ComposeLocalizedString)
                }
                section.elements.forEach { element ->
                    assertFalse(element.title is LocalizedString.Raw, "Nav element title must be localized resource: ${element.title}")
                    assertTrue(element.title is ComposeLocalizedString)
                }
            }
            assertNull(GlobalContext.getOrNull(), "Desktop resolution must not populate GlobalContext")
        } finally {
            httpClient?.close()
            app.close()
        }
    }
}
