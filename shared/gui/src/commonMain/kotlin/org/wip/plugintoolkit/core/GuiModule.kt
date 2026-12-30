package org.wip.plugintoolkit.core

import kotlinx.coroutines.CoroutineScope
import org.koin.core.module.Module
import org.koin.core.module.dsl.viewModel
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.ui.DialogService
import org.wip.plugintoolkit.features.flows.viewmodel.ActiveFlowEditorTracker
import org.wip.plugintoolkit.features.flows.viewmodel.FlowClipboardService
import org.wip.plugintoolkit.features.flows.viewmodel.FlowEditorViewModel
import org.wip.plugintoolkit.features.flows.viewmodel.FlowViewModel
import org.wip.plugintoolkit.features.flows.viewmodel.InMemoryFlowClipboardService
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.ScratchDiskManager
import org.wip.plugintoolkit.features.job.logic.TimingHistoryRepository
import org.wip.plugintoolkit.features.job.viewmodel.JobPredictedDurationTracker
import org.wip.plugintoolkit.features.job.viewmodel.JobViewModel
import org.wip.plugintoolkit.features.navigation.GuiNavigationBus
import org.wip.plugintoolkit.features.navigation.viewmodel.AppViewModel
import org.wip.plugintoolkit.features.plugin.logic.PluginRegistry
import org.wip.plugintoolkit.features.plugin.sdui.PlatformUiHostBridge
import org.wip.plugintoolkit.features.plugin.sdui.PluginUiHostBridge
import org.wip.plugintoolkit.features.plugin.viewmodel.InteractiveToolsViewModel
import org.wip.plugintoolkit.features.plugin.viewmodel.PluginManagerViewModel
import org.wip.plugintoolkit.features.plugin.viewmodel.PluginSessionTrustStore
import org.wip.plugintoolkit.features.plugin.viewmodel.PluginSettingsViewModel
import org.wip.plugintoolkit.features.plugin.viewmodel.PluginViewModel
import org.wip.plugintoolkit.features.plugin.viewmodel.SinglePluginHostViewModel
import org.wip.plugintoolkit.features.repository.viewmodel.PluginRepoViewModel
import org.wip.plugintoolkit.features.settings.definitions.appearanceDefinitions
import org.wip.plugintoolkit.features.settings.definitions.jobDefinitions
import org.wip.plugintoolkit.features.settings.definitions.loggingDefinitions
import org.wip.plugintoolkit.features.settings.definitions.notificationDefinitions
import org.wip.plugintoolkit.features.settings.definitions.pluginDefinitions
import org.wip.plugintoolkit.features.settings.definitions.systemDefinitions
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.utils.SettingsRegistry
import org.wip.plugintoolkit.features.settings.utils.build
import org.wip.plugintoolkit.features.settings.viewmodel.AppUpdateStore
import org.wip.plugintoolkit.features.settings.viewmodel.NotificationViewModel
import org.wip.plugintoolkit.features.settings.viewmodel.SettingsSearchViewModel
import org.wip.plugintoolkit.features.settings.viewmodel.SettingsViewModel
import org.wip.plugintoolkit.features.shortcuts.engine.ShortcutDispatcher
import org.wip.plugintoolkit.features.shortcuts.engine.ShortcutRegistry
import org.wip.plugintoolkit.features.shortcuts.engine.StandardShortcutRegistry
import org.wip.plugintoolkit.features.shortcuts.logic.ShortcutManager

/**
 * Minimal GUI Koin module for standalone single-plugin execution.
 * Pairs with `createStandaloneLogicModule()` without requiring repository marketplace,
 * flow editor, or full desktop navigation bindings.
 */
val standaloneGuiModule: Module = module {
    single { DialogService() }
    single<PluginUiHostBridge> { PlatformUiHostBridge }
    single(createdAtStart = true) {
        JobPredictedDurationTracker(
            jobManager = get(),
            scope = get<CoroutineScope>(named("AppScope"))
        )
    }
    viewModel { (pkg: String) -> PluginSettingsViewModel(pkg, get(), get()) }
    viewModel { JobViewModel(get()) }
    viewModel { params ->
        val entry = params.getOrNull<PluginEntry>() ?: get<PluginEntry>()
        SinglePluginHostViewModel(
            pluginEntry = entry,
            jobManager = get(),
            notificationService = get(),
            pluginManager = get(),
            uiSessionManager = getOrNull(),
            hostBridge = get()
        )
    }
}

val guiModule: Module = module {
    includes(standaloneGuiModule)

    single { GuiNavigationBus() }
    single { ShortcutManager(get()) }
    single { StandardShortcutRegistry() }
    single<ShortcutRegistry> { get<StandardShortcutRegistry>() }
    single<ShortcutDispatcher> { get<StandardShortcutRegistry>() }
    single { ActiveFlowEditorTracker() }
    single<FlowClipboardService> { InMemoryFlowClipboardService() }
    single { PluginSessionTrustStore() }
    single {
        AppUpdateStore(
            repository = get(),
            updateService = get(),
            jobManager = get(),
            scope = get<CoroutineScope>(named("AppScope"))
        )
    }
    single<SettingsRegistry> {
        val settingsViewModel: SettingsViewModel = get()
        val notificationViewModel: NotificationViewModel = get()
        val appConfig: SystemConfig = get()
        val dialogService: DialogService = get()
        val notificationService: NotificationService = get()
        val scratchDiskManager: ScratchDiskManager = get()
        val timingHistoryRepository: TimingHistoryRepository = get()
        val appScope: CoroutineScope = get(named("AppScope"))

        SettingsRegistry.build {
            appearanceDefinitions()
            systemDefinitions(
                viewModel = settingsViewModel,
                appConfig = appConfig,
                dialogService = dialogService,
                notificationService = notificationService,
                scratchDiskManager = scratchDiskManager
            )
            loggingDefinitions(settingsViewModel)
            jobDefinitions(
                dialogService = dialogService,
                notificationService = notificationService,
                timingHistoryRepository = timingHistoryRepository,
                scope = appScope
            )
            notificationDefinitions(notificationViewModel)
            pluginDefinitions(dialogService)
        }
    }

    viewModel {
        PluginViewModel(
            jobManager = get(),
            notificationService = get(),
            pluginManager = get()
        )
    }
    viewModel {
        SettingsViewModel(
            repository = get(),
            updateService = get(),
            notificationService = get(),
            jobManager = get(),
            updateStore = get()
        )
    }
    viewModel {
        FlowViewModel(
            flowRepository = get(),
            notificationService = getOrNull(),
            pluginRegistry = getOrNull(),
            jobManager = getOrNull(),
            lockTracker = getOrNull(),
            pluginManager = getOrNull()
        )
    }
    viewModel { (flowName: String) ->
        FlowEditorViewModel(
            initialFlowName = flowName,
            flowRepository = get(),
            settingsPersistence = getOrNull<SettingsPersistence>(),
            notificationService = getOrNull<NotificationService>(),
            pluginRegistry = getOrNull<PluginRegistry>(),
            activeFlowEditorTracker = getOrNull<ActiveFlowEditorTracker>(),
            settingsRepository = getOrNull<SettingsRepository>(),
            jobManager = getOrNull<JobManager>(),
            clipboardService = getOrNull<FlowClipboardService>() ?: InMemoryFlowClipboardService(),
            pluginManager = getOrNull()
        )
    }
    viewModel { NotificationViewModel(get()) }
    viewModel { SettingsSearchViewModel(get()) }
    viewModel {
        PluginRepoViewModel(
            repoManager = get(),
            pluginManager = get(),
            flowViewModel = get(),
            notificationService = get(),
            dialogService = get(),
            settingsRepository = get(),
            jobManager = get(),
            appConfig = get(),
            json = get()
        )
    }
    viewModel {
        PluginManagerViewModel(
            pluginManager = get(),
            dialogService = get(),
            settingsRepository = get(),
            repoManager = get(),
            jobManager = get(),
            flowViewModel = get(),
            appConfig = get(),
            notificationService = get(),
            sessionTrustStore = get()
        )
    }
    viewModel {
        InteractiveToolsViewModel(
            pluginManager = get(),
            uiSessionManager = getOrNull(),
            notificationService = getOrNull(),
            hostBridge = get()
        )
    }
    viewModel { AppViewModel() }
}
