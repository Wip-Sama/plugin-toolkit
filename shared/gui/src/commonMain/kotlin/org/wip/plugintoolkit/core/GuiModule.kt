package org.wip.plugintoolkit.core

import org.koin.core.module.Module
import org.koin.dsl.module
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.ui.DialogService
import org.wip.plugintoolkit.features.flows.viewmodel.ActiveFlowEditorTracker
import org.wip.plugintoolkit.features.flows.viewmodel.FlowEditorViewModel
import org.wip.plugintoolkit.features.flows.viewmodel.FlowViewModel
import org.wip.plugintoolkit.features.job.viewmodel.JobViewModel
import org.wip.plugintoolkit.features.navigation.GuiNavigationBus
import org.wip.plugintoolkit.features.navigation.viewmodel.AppViewModel
import org.wip.plugintoolkit.features.plugin.logic.PluginRegistry
import org.wip.plugintoolkit.features.plugin.sdui.PlatformUiHostBridge
import org.wip.plugintoolkit.features.plugin.sdui.PluginUiHostBridge
import org.wip.plugintoolkit.features.plugin.viewmodel.PluginManagerViewModel
import org.wip.plugintoolkit.features.plugin.viewmodel.PluginSettingsViewModel
import org.wip.plugintoolkit.features.plugin.viewmodel.PluginViewModel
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
import org.wip.plugintoolkit.features.settings.viewmodel.NotificationViewModel
import org.wip.plugintoolkit.features.settings.viewmodel.SettingsSearchViewModel
import org.wip.plugintoolkit.features.settings.viewmodel.SettingsViewModel
import org.wip.plugintoolkit.features.shortcuts.logic.ShortcutManager
import org.wip.plugintoolkit.features.shortcuts.engine.ShortcutRegistry
import org.wip.plugintoolkit.features.shortcuts.engine.ShortcutDispatcher
import org.wip.plugintoolkit.features.shortcuts.engine.StandardShortcutRegistry

val guiModule: Module = module {
    single { DialogService() }
    single { GuiNavigationBus() }
    single { ShortcutManager(get()) }
    single { StandardShortcutRegistry() }
    single<ShortcutRegistry> { get<StandardShortcutRegistry>() }
    single<ShortcutDispatcher> { get<StandardShortcutRegistry>() }
    single<SettingsRegistry> {
        val settingsViewModel: SettingsViewModel = get()
        val notificationViewModel: NotificationViewModel = get()
        val appConfig: SystemConfig = get()

        SettingsRegistry.build {
            appearanceDefinitions()
            systemDefinitions(settingsViewModel, appConfig)
            loggingDefinitions(settingsViewModel)
            jobDefinitions()
            notificationDefinitions(notificationViewModel)
            pluginDefinitions()
        }
    }
    single { PluginViewModel(get(), get(), get()) }
    single { SettingsViewModel(get(), get(), get(), get()) }
    single { FlowViewModel(get(), getOrNull(), getOrNull()) }
    single { ActiveFlowEditorTracker() }
    single<org.wip.plugintoolkit.features.flows.viewmodel.FlowClipboardService> { org.wip.plugintoolkit.features.flows.viewmodel.InMemoryFlowClipboardService() }
    factory { (flowName: String) ->
        FlowEditorViewModel(
            initialFlowName = flowName,
            flowRepository = get(),
            settingsPersistence = getOrNull<SettingsPersistence>(),
            notificationService = getOrNull<NotificationService>(),
            pluginRegistry = getOrNull<PluginRegistry>(),
            activeFlowEditorTracker = getOrNull<ActiveFlowEditorTracker>(),
            settingsRepository = getOrNull<SettingsRepository>(),
            jobManager = getOrNull<org.wip.plugintoolkit.features.job.logic.JobManager>(),
            clipboardService = getOrNull<org.wip.plugintoolkit.features.flows.viewmodel.FlowClipboardService>() ?: org.wip.plugintoolkit.features.flows.viewmodel.InMemoryFlowClipboardService()
        )
    }
    factory { NotificationViewModel(get()) }
    factory { SettingsSearchViewModel(get()) }
    factory { PluginRepoViewModel(get(), get(), get(), get(), get(), get(), get(), get()) }
    single { PluginManagerViewModel(get(), get(), get(), get(), get(), get(), get(), get()) }
    factory { (pkg: String) -> PluginSettingsViewModel(pkg, get(), get()) }
    factory { JobViewModel(get()) }
    single<PluginUiHostBridge> { PlatformUiHostBridge }
    factory { (entry: org.wip.plugintoolkit.api.PluginEntry) -> org.wip.plugintoolkit.features.plugin.viewmodel.SinglePluginHostViewModel(entry, get(), get(), get(), getOrNull(), get()) }
    factory { org.wip.plugintoolkit.features.plugin.viewmodel.SinglePluginHostViewModel(get(), get(), get(), get(), getOrNull(), get()) }
    factory { org.wip.plugintoolkit.features.plugin.viewmodel.InteractiveToolsViewModel(get(), getOrNull(), getOrNull(), get()) }
    factory { AppViewModel(get(), get()) }
}
