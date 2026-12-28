package org.wip.plugintoolkit.core

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.koin.core.parameter.parametersOf
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.Requirements
import org.wip.plugintoolkit.core.model.ComposeLocalizedString
import org.wip.plugintoolkit.core.model.LocalizedString
import org.wip.plugintoolkit.features.flows.viewmodel.FlowEditorViewModel
import org.wip.plugintoolkit.features.flows.viewmodel.FlowViewModel
import org.wip.plugintoolkit.features.job.viewmodel.JobViewModel
import org.wip.plugintoolkit.features.navigation.viewmodel.AppViewModel
import org.wip.plugintoolkit.features.plugin.viewmodel.InteractiveToolsViewModel
import org.wip.plugintoolkit.features.plugin.viewmodel.PluginManagerViewModel
import org.wip.plugintoolkit.features.plugin.viewmodel.PluginSettingsViewModel
import org.wip.plugintoolkit.features.plugin.viewmodel.PluginViewModel
import org.wip.plugintoolkit.features.plugin.viewmodel.SinglePluginHostViewModel
import org.wip.plugintoolkit.features.repository.viewmodel.PluginRepoViewModel
import org.wip.plugintoolkit.features.settings.utils.SettingsRegistry
import org.wip.plugintoolkit.features.settings.viewmodel.AppUpdateStore
import org.wip.plugintoolkit.features.settings.viewmodel.NotificationViewModel
import org.wip.plugintoolkit.features.settings.viewmodel.SettingsSearchViewModel
import org.wip.plugintoolkit.features.settings.viewmodel.SettingsViewModel

@OptIn(ExperimentalCoroutinesApi::class)
class GuiModuleVerificationTest {

    private val testDispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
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

    @Test
    fun testStandaloneGuiModuleResolvesCleanlyWithSingleUnifiedHostViewModel() {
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
                    // Avoid initializing PlatformPathUtils' JVM-global lazy Koin delegate
                    single<NotificationService> { mockk(relaxed = true) }
                    single<SettingsPersistence> { fakeSettingsPersistence() }
                }
            )
        }

        try {
            val koin = app.koin
            val vmDefault = koin.get<SinglePluginHostViewModel>()
            val vmParam = koin.get<SinglePluginHostViewModel> { parametersOf(paramEntry) }
            assertEquals("org.test.default", vmDefault.pluginId)
            assertEquals("org.test.param", vmParam.pluginId)
            assertNotSame(vmDefault, vmParam)

            assertNotSame(koin.get<JobViewModel>(), koin.get<JobViewModel>())
            val settingsVm1 = koin.get<PluginSettingsViewModel> { parametersOf("org.test.default") }
            val settingsVm2 = koin.get<PluginSettingsViewModel> { parametersOf("org.test.default") }
            assertNotSame(settingsVm1, settingsVm2)
        } finally {
            app.close()
        }
    }

    @Test
    fun testFullGuiModuleUsesNonSingletonViewModelsAndSharedUpdateStore() {
        val app = koinApplication {
            modules(
                coroutineModule,
                logicModule,
                guiModule,
                module {
                    single<SystemConfig> { fakeSystemConfig() }
                    // Avoid initializing PlatformPathUtils' JVM-global lazy Koin delegate
                    single<NotificationService> { mockk(relaxed = true) }
                    single<SettingsPersistence> { fakeSettingsPersistence() }
                }
            )
        }

        try {
            val koin = app.koin
            val settingsRegistry = koin.get<SettingsRegistry>()
            assertTrue(settingsRegistry.definitions.value.isNotEmpty())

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
        } finally {
            app.close()
        }
    }
}
