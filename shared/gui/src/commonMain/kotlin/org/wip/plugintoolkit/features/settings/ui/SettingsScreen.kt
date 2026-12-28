package org.wip.plugintoolkit.features.settings.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import org.wip.plugintoolkit.shared.components.menu.ToolkitAppBarRow
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.layout.ListDetailPaneScaffoldRole
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import org.wip.plugintoolkit.core.model.resolve
import org.wip.plugintoolkit.core.utils.PlatformVerticalScrollbar
import org.wip.plugintoolkit.shared.components.AdaptiveAppBarOverflowButton
import org.wip.plugintoolkit.shared.components.AdaptiveBackNavigationButton
import org.wip.plugintoolkit.shared.components.AdaptiveConstrainedContent
import org.wip.plugintoolkit.shared.components.AdaptivePaneHeader
import org.wip.plugintoolkit.shared.components.ToolkitAdaptiveListDetailWorkspace
import org.wip.plugintoolkit.shared.components.adaptiveOuterHorizontalPadding
import org.wip.plugintoolkit.shared.components.sidebar.SidebarSection
import org.wip.plugintoolkit.shared.components.sidebar.ToolkitFloatingSidebar
import org.wip.plugintoolkit.shared.components.sidebar.ToolkitFloatingSidebarScaffold
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.navigation3.runtime.NavEntry
import kotlinx.coroutines.delay
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import org.wip.plugintoolkit.ui.desktopNavTransitionSpec
import org.wip.plugintoolkit.ui.detailPaneSurfaceColor
import org.wip.plugintoolkit.ui.opaqueNavEntry
import androidx.savedstate.serialization.SavedStateConfiguration
import kotlinx.serialization.Serializable
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.wip.plugintoolkit.core.model.localized
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.core.ui.DialogService
import org.wip.plugintoolkit.features.settings.model.SettingDefinition
import org.wip.plugintoolkit.features.settings.model.SettingsEvent
import org.wip.plugintoolkit.features.settings.model.SettingsToast
import org.wip.plugintoolkit.features.settings.utils.LocalSettingsRegistry
import org.wip.plugintoolkit.features.settings.utils.LocalSettingsResolvedStrings
import org.wip.plugintoolkit.features.settings.utils.LocalSettingsSearchQuery
import org.wip.plugintoolkit.features.settings.utils.SettingText
import org.wip.plugintoolkit.features.settings.utils.resolve
import org.wip.plugintoolkit.features.settings.viewmodel.SettingsSearchViewModel
import org.wip.plugintoolkit.features.settings.viewmodel.SettingsViewModel
import org.wip.plugintoolkit.features.shortcuts.logic.ShortcutManager
import org.wip.plugintoolkit.features.shortcuts.ui.ShortcutsSettingsView
import plugintoolkit.composeapp.generated.resources.nav_shortcuts
import plugintoolkit.composeapp.generated.resources.shortcuts_reset_all
import plugintoolkit.composeapp.generated.resources.shortcuts_reset_all_confirm
import plugintoolkit.composeapp.generated.resources.shortcuts_title
import org.wip.plugintoolkit.shared.components.settings.SettingsGroup
import org.wip.plugintoolkit.shared.components.settings.SettingsItem
import org.wip.plugintoolkit.shared.components.settings.getGroupedShape
import org.wip.plugintoolkit.shared.components.sidebar.NavigationSidebar
import org.wip.plugintoolkit.shared.components.sidebar.SidebarElement
import org.wip.plugintoolkit.shared.components.sidebar.SidebarSectionData
import org.wip.plugintoolkit.shared.components.verticalFadingEdges
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.nav_notification_history
import plugintoolkit.composeapp.generated.resources.section_about
import plugintoolkit.composeapp.generated.resources.section_general
import plugintoolkit.composeapp.generated.resources.section_plugins_manager
import plugintoolkit.composeapp.generated.resources.section_plugins_repositories
import plugintoolkit.composeapp.generated.resources.section_system
import plugintoolkit.composeapp.generated.resources.setting_appearance
import plugintoolkit.composeapp.generated.resources.settings_global_search_notice
import plugintoolkit.composeapp.generated.resources.settings_no_global_results
import plugintoolkit.composeapp.generated.resources.settings
import plugintoolkit.composeapp.generated.resources.settings_feature_placeholder
import plugintoolkit.composeapp.generated.resources.settings_no_results
import plugintoolkit.composeapp.generated.resources.settings_search_placeholder
import plugintoolkit.composeapp.generated.resources.settings_search_whole
import plugintoolkit.composeapp.generated.resources.update_check_failed
import plugintoolkit.composeapp.generated.resources.update_check_started
import plugintoolkit.composeapp.generated.resources.update_new_version_found
import plugintoolkit.composeapp.generated.resources.update_no_updates

/**
 * Internal route keys for the Settings master-detail navigation.
 */
@Serializable
sealed interface SettingNavKey : NavKey {
    @Serializable
    data object Appearance : SettingNavKey

    @Serializable
    data object SystemSettings : SettingNavKey

    @Serializable
    data object PluginRepo : SettingNavKey

    @Serializable
    data object PluginManager : SettingNavKey

    @Serializable
    data object NotificationHistory : SettingNavKey

    @Serializable
    data object Shortcuts : SettingNavKey

    @Serializable
    data object About : SettingNavKey

    @Serializable
    data object BroadSearch : SettingNavKey
}

/** Nav3 configuration for Settings internal navigation. */
val SettingNavConfig = SavedStateConfiguration {
    serializersModule = SerializersModule {
        polymorphic(NavKey::class) {
            subclass(SettingNavKey.Appearance::class, SettingNavKey.Appearance.serializer())
            subclass(SettingNavKey.SystemSettings::class, SettingNavKey.SystemSettings.serializer())
            subclass(SettingNavKey.PluginRepo::class, SettingNavKey.PluginRepo.serializer())
            subclass(SettingNavKey.PluginManager::class, SettingNavKey.PluginManager.serializer())
            subclass(SettingNavKey.NotificationHistory::class, SettingNavKey.NotificationHistory.serializer())
            subclass(SettingNavKey.Shortcuts::class, SettingNavKey.Shortcuts.serializer())
            subclass(SettingNavKey.About::class, SettingNavKey.About.serializer())
            subclass(SettingNavKey.BroadSearch::class, SettingNavKey.BroadSearch.serializer())
        }
    }
}

@OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3AdaptiveApi::class,
    ExperimentalMaterial3ExpressiveApi::class
)
@Composable
fun SettingsScreen(
    modifier: Modifier = Modifier,
    viewModel: SettingsViewModel = koinViewModel(),
    searchViewModel: SettingsSearchViewModel = koinViewModel(),
    notificationService: NotificationService = koinInject(),
    shortcutManager: ShortcutManager = koinInject(),
    dialogService: DialogService = koinInject()
) {
    val settings by viewModel.settings.collectAsState()

    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            when (event) {
                is SettingsEvent.ShowToast -> {
                    val message = when (event.toast) {
                        SettingsToast.UpdateCheckStarted -> getString(Res.string.update_check_started)
                        SettingsToast.UpdateNewVersionFound -> getString(
                            Res.string.update_new_version_found,
                            *event.args.toTypedArray()
                        )

                        SettingsToast.UpdateNoUpdates -> getString(Res.string.update_no_updates)
                        SettingsToast.UpdateCheckFailed -> getString(Res.string.update_check_failed)
                    }
                    notificationService.toast(message)
                }
            }
        }
    }

    val backStack = rememberNavBackStack(SettingNavConfig, SettingNavKey.Appearance as SettingNavKey)
    val currentKey = backStack.lastOrNull() ?: SettingNavKey.BroadSearch
    val searchQuery = searchViewModel.searchQuery
    val allDefinitions by searchViewModel.allDefinitions.collectAsState()
    val registry = searchViewModel.registry
    val searchFocusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        delay(50)
        runCatching { searchFocusRequester.requestFocus() }
    }

    // Resolve all settings and shortcut strings in composition to avoid runBlocking in ViewModel logic
    val resolvedStrings = allDefinitions.flatMap {
        listOfNotNull(it.title, it.subtitle, it.sectionTitle)
    }.distinct().associateWith { it.resolve() }

    val resolvedShortcutStrings = searchViewModel.shortcutActions.flatMap {
        listOf(it.title, it.description)
    }.distinct().associateWith { it.resolve() }

    val applicationSection = SidebarSectionData(
        title = Res.string.section_general.localized, elements = listOf(
            SidebarElement(SettingNavKey.Appearance, Icons.Default.Palette, Res.string.setting_appearance.localized),
            SidebarElement(SettingNavKey.SystemSettings, Icons.Default.Settings, Res.string.section_system.localized),
            SidebarElement(SettingNavKey.Shortcuts, Icons.Default.Keyboard, Res.string.nav_shortcuts.localized),
            SidebarElement(
                SettingNavKey.NotificationHistory,
                Icons.Default.History,
                Res.string.nav_notification_history.localized
            ),
        )
    )

    val aboutSection = SidebarSectionData(
        title = Res.string.section_about.localized, elements = listOf(
            SidebarElement(SettingNavKey.About, Icons.Default.Info, Res.string.section_about.localized)
        )
    )

    val scope = rememberCoroutineScope()

    ToolkitAdaptiveListDetailWorkspace<SettingNavKey>(
        listPaneWidth = ToolkitTheme.dimensions.floatingSidebarDefaultWidth,
        modifier = modifier.onPreviewKeyEvent { event ->
            if (event.isCtrlPressed && event.key == Key.F && event.type == KeyEventType.KeyDown) {
                searchFocusRequester.requestFocus()
                true
            } else false
        },
        listPane = { navigator ->
            ToolkitFloatingSidebar(
                navigationKey = Unit,
                animateNavigation = false,
                modifier = Modifier.fillMaxSize()
            ) {
                val sidebarScrollState = rememberScrollState()
                ToolkitFloatingSidebarScaffold(
                    title = stringResource(Res.string.settings),
                    headerExtraContent = {
                        org.wip.plugintoolkit.shared.components.ToolkitTextField(
                            value = searchQuery,
                            onValueChange = { searchViewModel.searchQuery = it },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = ToolkitTheme.spacing.medium)
                                .focusRequester(searchFocusRequester),
                            placeholder = { Text(stringResource(Res.string.settings_search_placeholder)) },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.Search,
                                    contentDescription = stringResource(Res.string.settings_search_placeholder)
                                )
                            },
                            singleLine = true
                        )
                    },
                    bottomContent = {
                        SidebarSection(
                            section = aboutSection,
                            currentSelection = currentKey,
                            onItemSelected = { route ->
                                if (backStack.lastOrNull() != route) {
                                    backStack.add(route)
                                }
                                if (route is SettingNavKey) {
                                    scope.launch {
                                        navigator.navigateTo(ListDetailPaneScaffoldRole.Detail, route)
                                    }
                                }
                            },
                            isExpanded = true
                        )
                    }
                ) {
                    val scrollbarReserve = if (sidebarScrollState.maxValue > 0) {
                        ToolkitTheme.dimensions.sduiScrollbarEndPadding
                    } else {
                        ToolkitTheme.spacing.none
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalFadingEdges(
                                scrollState = sidebarScrollState,
                                topFadeLength = ToolkitTheme.spacing.large,
                                bottomFadeLength = ToolkitTheme.spacing.large,
                                almostOpaque = ToolkitTheme.opacity.almostOpaque
                            )
                            .verticalScroll(sidebarScrollState)
                            .padding(end = scrollbarReserve)
                    ) {
                        SidebarSection(
                            section = applicationSection,
                            currentSelection = currentKey,
                            onItemSelected = { route ->
                                if (backStack.lastOrNull() != route) {
                                    backStack.add(route)
                                }
                                if (route is SettingNavKey) {
                                    scope.launch {
                                        navigator.navigateTo(ListDetailPaneScaffoldRole.Detail, route)
                                    }
                                }
                            },
                            isExpanded = true
                        )
                    }
                    if (sidebarScrollState.maxValue > 0) {
                        PlatformVerticalScrollbar(
                            scrollState = sidebarScrollState,
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .fillMaxHeight()
                        )
                    }
                }
            }
        },
        detailPane = { navigator ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = ToolkitTheme.spacing.large)
            ) {
                val titleText = when (currentKey) {
                    SettingNavKey.Appearance -> stringResource(Res.string.setting_appearance)
                    SettingNavKey.SystemSettings -> stringResource(Res.string.section_system)
                    SettingNavKey.Shortcuts -> stringResource(Res.string.shortcuts_title)
                    SettingNavKey.NotificationHistory -> stringResource(Res.string.nav_notification_history)
                    SettingNavKey.PluginRepo -> stringResource(Res.string.section_plugins_repositories)
                    SettingNavKey.PluginManager -> stringResource(Res.string.section_plugins_manager)
                    SettingNavKey.About -> stringResource(Res.string.section_about)
                    SettingNavKey.BroadSearch -> stringResource(Res.string.settings)
                    else -> "Error"
                }

                AdaptivePaneHeader(
                    title = titleText,
                    navigationIcon = if (navigator.canNavigateBack()) {
                        {
                            AdaptiveBackNavigationButton(
                                onClick = { scope.launch { navigator.navigateBack() } }
                            )
                        }
                    } else null,
                    actions = {
                        if (currentKey == SettingNavKey.Shortcuts) {
                            val resetTitle = stringResource(Res.string.shortcuts_reset_all)
                            val resetMsg = stringResource(Res.string.shortcuts_reset_all_confirm)
                            val hasCustomBindings = settings.shortcuts.customBindings.isNotEmpty() ||
                                settings.shortcuts.customRelativePriorities.isNotEmpty()
                            ToolkitAppBarRow(
                                maxItemCount = 1
                            ) {
                                clickableItem(
                                    onClick = {
                                        dialogService.showConfirmation(
                                            title = resetTitle,
                                            message = resetMsg,
                                            onConfirm = { shortcutManager.resetAllToDefaults() }
                                        )
                                    },
                                    enabled = hasCustomBindings,
                                    icon = {
                                        Icon(
                                            imageVector = Icons.Default.Restore,
                                            contentDescription = resetTitle,
                                            modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall)
                                        )
                                    },
                                    label = resetTitle
                                )
                            }
                        }
                    }
                )
                Spacer(modifier = Modifier.height(ToolkitTheme.spacing.medium))

                AdaptiveConstrainedContent(
                    maxWidth = ToolkitTheme.dimensions.settingsContentMaxWidth,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = adaptiveOuterHorizontalPadding())
                ) {
                    CompositionLocalProvider(
                        LocalSettingsSearchQuery provides searchQuery,
                        LocalSettingsRegistry provides allDefinitions,
                        LocalSettingsResolvedStrings provides resolvedStrings
                    ) {
                        val currentSettingKey = currentKey as? SettingNavKey ?: SettingNavKey.BroadSearch
                        val hasLocalMatches = searchViewModel.hasLocalMatches(
                            currentKey = currentSettingKey,
                            definitions = allDefinitions,
                            resolvedStrings = resolvedStrings,
                            resolvedShortcutStrings = resolvedShortcutStrings
                        )

                        if (!hasLocalMatches && currentKey != SettingNavKey.BroadSearch) {
                            Column(
                                modifier = Modifier.fillMaxSize()
                            ) {
                                Surface(
                                    shape = ToolkitTheme.shapes.medium,
                                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(bottom = ToolkitTheme.spacing.medium)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(
                                            horizontal = ToolkitTheme.spacing.medium,
                                            vertical = ToolkitTheme.spacing.small
                                        ),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.small)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Search,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall)
                                        )
                                        Text(
                                            text = stringResource(Res.string.settings_global_search_notice, titleText),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer
                                        )
                                    }
                                }

                                BroadSearchResultsView(
                                    searchQuery = searchQuery,
                                    allDefinitions = allDefinitions,
                                    searchViewModel = searchViewModel,
                                    resolvedStrings = resolvedStrings,
                                    onNavigate = { targetKey ->
                                        if (backStack.lastOrNull() != targetKey) {
                                            backStack.add(targetKey)
                                        }
                                        scope.launch {
                                            navigator.navigateTo(ListDetailPaneScaffoldRole.Detail, targetKey)
                                        }
                                    }
                                )
                            }
                        } else {
                            NavDisplay(
                                backStack = backStack,
                                modifier = Modifier.fillMaxSize(),
                                onBack = { if (backStack.size > 1) backStack.removeLast() },
                                transitionSpec = desktopNavTransitionSpec(),
                                popTransitionSpec = desktopNavTransitionSpec()
                            ) { key ->
                                when (key) {
                                    SettingNavKey.Appearance -> opaqueNavEntry(key, containerColor = detailPaneSurfaceColor) {
                                        AutoSettingsView(key as SettingNavKey, viewModel, registry)
                                    }

                                    SettingNavKey.SystemSettings -> opaqueNavEntry(key, containerColor = detailPaneSurfaceColor) {
                                        AutoSettingsView(key as SettingNavKey, viewModel, registry)
                                    }

                                    SettingNavKey.Shortcuts -> opaqueNavEntry(key, containerColor = detailPaneSurfaceColor) {
                                        ShortcutsSettingsView(
                                            shortcutManager = shortcutManager,
                                            settingsViewModel = viewModel,
                                            dialogService = dialogService
                                        )
                                    }

                                    SettingNavKey.NotificationHistory -> opaqueNavEntry(key, containerColor = detailPaneSurfaceColor) {
                                        NotificationHistoryView()
                                    }

                                    SettingNavKey.About -> opaqueNavEntry(key, containerColor = detailPaneSurfaceColor) {
                                        AboutView()
                                    }

                                    SettingNavKey.BroadSearch -> opaqueNavEntry(key, containerColor = detailPaneSurfaceColor) {
                                        BroadSearchResultsView(
                                            searchQuery = searchQuery,
                                            allDefinitions = allDefinitions,
                                            searchViewModel = searchViewModel,
                                            resolvedStrings = resolvedStrings,
                                            resolvedShortcutStrings = resolvedShortcutStrings,
                                            onNavigate = { targetKey ->
                                                if (backStack.lastOrNull() != targetKey) {
                                                    backStack.add(targetKey)
                                                }
                                                scope.launch {
                                                    navigator.navigateTo(ListDetailPaneScaffoldRole.Detail, targetKey)
                                                }
                                            }
                                        )
                                    }

                                    else -> opaqueNavEntry(key, containerColor = detailPaneSurfaceColor) { PlaceholderView("Error") }
                                }
                            }
                        }
                    }
                }
            }
        }
    )
}


@Composable
fun BroadSearchResultsView(
    searchQuery: String,
    allDefinitions: List<SettingDefinition>,
    searchViewModel: SettingsSearchViewModel,
    resolvedStrings: Map<SettingText, String>,
    resolvedShortcutStrings: Map<org.wip.plugintoolkit.core.model.LocalizedString, String> = emptyMap(),
    onNavigate: (SettingNavKey) -> Unit
) {
    val grouped = searchViewModel.getBroadSearchResults(
        definitions = allDefinitions,
        resolvedStrings = resolvedStrings,
        resolvedShortcutStrings = resolvedShortcutStrings
    )

    if (grouped.isEmpty()) {
        PlaceholderView(stringResource(Res.string.settings_no_global_results, searchQuery))
        return
    }

    val scrollState = rememberScrollState()
    val scrollbarReserve = if (scrollState.maxValue > 0) {
        ToolkitTheme.dimensions.sduiScrollbarEndPadding
    } else {
        ToolkitTheme.spacing.none
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalFadingEdges(
                    scrollState = scrollState,
                    topFadeLength = ToolkitTheme.spacing.medium,
                    bottomFadeLength = ToolkitTheme.spacing.medium
                )
                .verticalScroll(scrollState)
                .padding(end = scrollbarReserve)
        ) {
            grouped.forEach { (sectionName, items) ->
                SettingsGroup(title = sectionName) {
                    items.forEachIndexed { index, definition ->
                        SettingsItem(
                            title = resolvedStrings[definition.title] ?: (definition.title as? SettingText.Raw)?.text ?: "",
                            subtitle = definition.subtitle?.let { resolvedStrings[it] ?: (it as? SettingText.Raw)?.text },
                            icon = definition.icon,
                            shape = getGroupedShape(index, items.size),
                            onClick = {
                                onNavigate(definition.navKey)
                            })
                    }
                }
            }
        }
        if (scrollState.maxValue > 0) {
            PlatformVerticalScrollbar(
                scrollState = scrollState,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
            )
        }
    }
}

@Composable
fun PlaceholderView(text: String) {
    Box(
        modifier = Modifier.fillMaxSize().background(
            color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.medium
        ), contentAlignment = Alignment.Center
    ) {
        Text(
            stringResource(Res.string.settings_feature_placeholder, text),
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center
        )
    }
}

@Preview
@Composable
private fun SettingsScreenPreview() {
    MaterialTheme {
        SettingsScreen()
    }
}
