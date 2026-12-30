package org.wip.plugintoolkit

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.navigation3.runtime.rememberNavBackStack
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.wip.plugintoolkit.core.model.localized
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.theme.AppTheme
import org.wip.plugintoolkit.core.ui.DialogService
import org.wip.plugintoolkit.core.ui.LocalLanguage
import org.wip.plugintoolkit.core.utils.PlatformLocalization
import org.wip.plugintoolkit.features.flows.viewmodel.ActiveFlowEditorTracker
import org.wip.plugintoolkit.features.flows.viewmodel.FlowViewModel
import org.wip.plugintoolkit.features.job.ui.JobBadge
import org.wip.plugintoolkit.features.navigation.GuiNavigationBus
import org.wip.plugintoolkit.features.navigation.model.Screen
import org.wip.plugintoolkit.features.navigation.model.ScreenNavConfig
import org.wip.plugintoolkit.features.navigation.viewmodel.AppViewModel
import org.wip.plugintoolkit.features.plugin.viewmodel.PluginViewModel
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.SidebarStartMode
import org.wip.plugintoolkit.features.settings.viewmodel.SettingsViewModel
import org.wip.plugintoolkit.features.shortcuts.logic.ShortcutManager
import org.wip.plugintoolkit.features.shortcuts.model.ShortcutSituation
import org.wip.plugintoolkit.features.shortcuts.ui.LiveShortcutZoningOverlay
import org.wip.plugintoolkit.features.shortcuts.ui.ShortcutProvider
import org.wip.plugintoolkit.features.controls.ui.CanvasControlSchemeProvider
import org.wip.plugintoolkit.shared.components.TooltipProvider
import org.wip.plugintoolkit.shared.components.sidebar.SidebarElement
import org.wip.plugintoolkit.ui.AppNavigation
import org.wip.plugintoolkit.ui.AppScaffold
import org.wip.plugintoolkit.ui.AppUpdateDialogs
import org.jetbrains.compose.resources.stringResource
import plugintoolkit.composeapp.generated.resources.*

@Composable
fun App(
    viewModel: SettingsViewModel = koinViewModel(),
    pluginViewModel: PluginViewModel = koinViewModel(),
    appViewModel: AppViewModel = koinViewModel(),
    notificationService: NotificationService = koinInject(),
    dialogService: DialogService = koinInject(),
    flowViewModel: FlowViewModel = koinViewModel(),
    activeFlowEditorTracker: ActiveFlowEditorTracker = koinInject(),
    shortcutManager: ShortcutManager = koinInject(),
    guiNavigationBus: GuiNavigationBus = koinInject()
) {
    val settings by viewModel.settings.collectAsState()
    val languageCode by viewModel.currentLanguageCode.collectAsState()
    val isLoaded by viewModel.isLoaded.collectAsState()

    // Immediately set/update default locale during composition to avoid race conditions
    // where stringResource() evaluates before LaunchedEffect runs.
    PlatformLocalization.setApplicationLanguage(languageCode)

    // Provide the current language via CompositionLocal so all UI elements can react to language changes
    // This preserves navigation state while allowing string resources to update
    CompositionLocalProvider(LocalLanguage provides languageCode) {
        AppContentImpl(
            settings = settings,
            viewModel = viewModel,
            pluginViewModel = pluginViewModel,
            appViewModel = appViewModel,
            notificationService = notificationService,
            dialogService = dialogService,
            flowViewModel = flowViewModel,
            activeFlowEditorTracker = activeFlowEditorTracker,
            shortcutManager = shortcutManager,
            guiNavigationBus = guiNavigationBus
        )
    }
}


@Composable
private fun AppContentImpl(
    settings: AppSettings,
    viewModel: SettingsViewModel,
    pluginViewModel: PluginViewModel,
    appViewModel: AppViewModel,
    notificationService: NotificationService,
    dialogService: DialogService,
    flowViewModel: FlowViewModel,
    activeFlowEditorTracker: ActiveFlowEditorTracker,
    shortcutManager: ShortcutManager,
    guiNavigationBus: GuiNavigationBus
) {
    // Read from LocalLanguage to make this composable recompose when language changes
    val currentLanguage = LocalLanguage.current

    val general = settings.general
    val density = LocalDensity.current
    val customDensity = remember(density, general.scaling) {
        Density(
            density = density.density * general.scaling,
            fontScale = density.fontScale * general.scaling
        )
    }

    CompositionLocalProvider(LocalDensity provides customDensity) {
        AppTheme(appearance = settings.appearance) {
            CanvasControlSchemeProvider(settings.controls) {
                ShortcutProvider(shortcutManager) {
                    TooltipProvider {
                val backStack = rememberNavBackStack(ScreenNavConfig, Screen.Main)
                val currentScreen: Screen = (backStack.lastOrNull() ?: Screen.Main) as Screen

                LaunchedEffect(currentScreen) {
                    if (currentScreen !is Screen.FlowEditor) {
                        val zones = when (currentScreen) {
                            is Screen.Settings -> setOf(ShortcutSituation.Global, ShortcutSituation.Settings)
                            is Screen.JobDashboard -> setOf(ShortcutSituation.Global, ShortcutSituation.JobTerminal)
                            else -> setOf(ShortcutSituation.Global)
                        }
                        shortcutManager.setActiveSituations(zones)
                        shortcutManager.setPointerSituation(null)
                    }
                }

                val pluginManagerViewModel: org.wip.plugintoolkit.features.plugin.viewmodel.PluginManagerViewModel = koinViewModel()
                androidx.compose.runtime.LaunchedEffect(pluginManagerViewModel) {
                    pluginManagerViewModel.navigationEvent.collect { targetScreen ->
                        backStack.clear()
                        backStack.add(targetScreen)
                    }
                }

                LaunchedEffect(guiNavigationBus) {
                    guiNavigationBus.requests.collect { targetScreen ->
                        backStack.clear()
                        backStack.add(targetScreen)
                    }
                }
    
                val baseSections = appViewModel.sections
                val sections = remember(baseSections, currentScreen) {
                    val isEditingFlow = currentScreen is Screen.FlowEditor
                    val newSections = baseSections.toMutableList()
                    val mgtIndex = newSections.indexOfFirst { section ->
                        section.elements.any { it.id == Screen.FlowManager }
                    }
                    if (mgtIndex != -1) {
                        val mgtSection = newSections[mgtIndex]
                        val newElements = mgtSection.elements.toMutableList()
                        val flowManagerIndex = newElements.indexOfFirst { it.id == Screen.FlowManager }
                        val insertIndex = if (flowManagerIndex >= 0) flowManagerIndex + 1 else newElements.size
    
                        val editorId = currentScreen as? Screen.FlowEditor ?: Screen.FlowEditor("")
    
                        val editorElement = SidebarElement(
                            id = editorId as Screen,
                            icon = Icons.Default.Edit,
                            title = Res.string.tab_editor.localized,
                            isVisible = isEditingFlow
                        )
                        newElements.add(insertIndex, editorElement)
                        newSections[mgtIndex] = mgtSection.copy(elements = newElements)
                    }
                    newSections
                }
                val bottomSections = remember(appViewModel.bottomSections) {
                    appViewModel.bottomSections.map { section ->
                        section.copy(elements = section.elements.map { element ->
                            if (element.id == Screen.JobDashboard) {
                                element.copy(trailingContent = { JobBadge(it) })
                            } else element
                        })
                    }
                }
    
                val hasUnsavedChanges by activeFlowEditorTracker.hasUnsavedChanges.collectAsState()
    
                val displayScreen = when (currentScreen) {
                    is Screen.FlowRunner -> Screen.FlowRunner()
                    is Screen.Plugin -> Screen.Plugins
                    is Screen.PluginManager -> Screen.PluginManager()
                    is Screen.InteractiveTools -> Screen.InteractiveTools()
                    else -> currentScreen
                }

                // Render UI normally without destroying the composition tree.
                // Recomposition is triggered reactively since the screens and localized strings
                // read from LocalLanguage / trigger recomposition.
                val dialogUnsavedChangesTitle = stringResource(Res.string.dialog_unsaved_changes)
                Box(modifier = Modifier.fillMaxSize()) {
                    AppScaffold(
                        settings = settings,
                        sections = sections,
                        bottomSections = bottomSections,
                        currentScreen = displayScreen,
                        onScreenSelected = { screen ->
                            if (currentScreen != screen) {
                                if (currentScreen is Screen.FlowEditor && hasUnsavedChanges) {
                                    dialogService.showConfirmation(
                                        title = dialogUnsavedChangesTitle,
                                        message = "All the unsaved data will be lost. Are you sure you want to exit?",
                                        onConfirm = {
                                            activeFlowEditorTracker.discardChanges()
                                            backStack.clear()
                                            backStack.add(screen)
                                        }
                                    )
                                } else {
                                    backStack.clear()
                                    backStack.add(screen)
                                }
                            }
                        },
                        notificationService = notificationService,
                        dialogService = dialogService,
                        onToggleNavbarState = { collapsed ->
                            if (settings.appearance.sidebarStartMode == SidebarStartMode.Remember) {
                                viewModel.updateSettings { current ->
                                    current.copy(appearance = current.appearance.copy(isSidebarCollapsed = collapsed))
                                }
                            }
                        }
                    ) {
                        AppNavigation(
                            backStack = backStack,
                            currentScreen = currentScreen,
                            activeFlowEditorTracker = activeFlowEditorTracker,
                            dialogService = dialogService,
                            notificationService = notificationService,
                            flowViewModel = flowViewModel,
                            settingsViewModel = viewModel
                        )
                    }

                    if (settings.debug.liveShortcutZoning) {
                        LiveShortcutZoningOverlay(
                            shortcutManager = shortcutManager,
                            showPointerZone = settings.debug.showPointerZone,
                            modifier = Modifier.align(Alignment.TopEnd)
                        )
                    }
                }
    
                AppUpdateDialogs(viewModel = viewModel)
            }
        }
    }
}
}
}
