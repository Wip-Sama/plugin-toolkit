package org.wip.plugintoolkit.features.settings.definitions

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.automirrored.filled.AltRoute
import androidx.compose.material.icons.automirrored.filled.Launch
import androidx.compose.material.icons.filled.Minimize
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Window
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.NearMe
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material.icons.filled.RoundedCorner
import org.jetbrains.compose.resources.stringResource
import org.wip.plugintoolkit.core.SystemConfig
import org.wip.plugintoolkit.core.model.localized
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.ui.DialogService
import org.wip.plugintoolkit.core.utils.MemoryUtils
import org.wip.plugintoolkit.core.utils.StartupManager
import org.wip.plugintoolkit.features.job.logic.ScratchDiskManager
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.AutoUpdateSettings
import org.wip.plugintoolkit.features.settings.model.CacheManagementMode
import org.wip.plugintoolkit.features.settings.model.ConnectionCurveStyle
import org.wip.plugintoolkit.features.settings.model.DebugSettings
import org.wip.plugintoolkit.features.settings.model.FlowSettings
import org.wip.plugintoolkit.features.settings.model.GeneralSettings
import org.wip.plugintoolkit.features.settings.model.OrthogonalStepMode
import org.wip.plugintoolkit.features.settings.model.WindowStartMode
import org.wip.plugintoolkit.features.settings.ui.ConfigureScratchDisksControl
import org.wip.plugintoolkit.features.settings.ui.MaxMemoryControl
import org.wip.plugintoolkit.features.settings.ui.SettingNavKey
import org.wip.plugintoolkit.features.settings.utils.SettingText
import org.wip.plugintoolkit.features.settings.utils.SettingsRegistryBuilder
import org.wip.plugintoolkit.features.settings.utils.bindGroup
import org.wip.plugintoolkit.features.settings.viewmodel.SettingsViewModel
import plugintoolkit.composeapp.generated.resources.*

/**
 * Registers system startup, window management, flow editing, and software update settings.
 */
fun SettingsRegistryBuilder.systemDefinitions(
    viewModel: SettingsViewModel,
    appConfig: SystemConfig,
    dialogService: DialogService? = null,
    notificationService: NotificationService? = null,
    scratchDiskManager: ScratchDiskManager? = null
) {
    nav(SettingNavKey.SystemSettings) {
        // ── System ───────────────────────────────────────────────────
        section(Res.string.section_system) {
            bindGroup(AppSettings::general, { copy(general = it) }) {
                switch(
                    GeneralSettings::launchAtStartup,
                    Res.string.setting_launch_at_startup,
                    Icons.AutoMirrored.Filled.Launch,
                    subtitle = if (appConfig.isPortable) {
                        SettingText.Resource(Res.string.setting_launch_at_startup_disabled_portable_subtitle)
                    } else {
                        SettingText.Resource(Res.string.setting_launch_at_startup_subtitle)
                    },
                    enabled = { !appConfig.isPortable },
                    sideEffect = { s ->
                        StartupManager.setLaunchAtStartup(
                            appConfig,
                            s.general.launchAtStartup,
                            s.general.launchMinimizedAtStartup
                        )
                    }
                ) { copy(launchAtStartup = it) }

                switch(
                    GeneralSettings::launchMinimizedAtStartup,
                    Res.string.setting_launch_minimized_at_startup,
                    Icons.Default.Minimize,
                    subtitle = SettingText.Resource(Res.string.setting_launch_minimized_at_startup_subtitle),
                    enabled = { !appConfig.isPortable && it.general.launchAtStartup },
                    sideEffect = { s ->
                        StartupManager.setLaunchAtStartup(
                            appConfig,
                            s.general.launchAtStartup,
                            s.general.launchMinimizedAtStartup
                        )
                    }
                ) { copy(launchMinimizedAtStartup = it) }

                dropdown(
                    GeneralSettings::windowStartMode,
                    Res.string.setting_window_start_mode,
                    Icons.Default.Window,
                    options = WindowStartMode.entries,
                    subtitle = SettingText.Resource(Res.string.setting_window_start_mode_subtitle),
                    labelProvider = { it.name }
                ) { copy(windowStartMode = it) }

                switch(
                    GeneralSettings::closeToTray,
                    Res.string.setting_close_to_tray,
                    Icons.Default.Close,
                    subtitle = SettingText.Resource(Res.string.setting_close_to_tray_subtitle)
                ) { copy(closeToTray = it) }

                dropdown(
                    GeneralSettings::cacheManagement,
                    Res.string.setting_cache_management,
                    Icons.Default.Storage,
                    options = CacheManagementMode.entries,
                    subtitle = SettingText.Resource(Res.string.setting_cache_management_subtitle),
                    labelProvider = { mode ->
                        when (mode) {
                            CacheManagementMode.SystemManaged -> stringResource(Res.string.cache_mode_system)
                            CacheManagementMode.ApplicationManaged -> stringResource(Res.string.cache_mode_application)
                        }
                    }
                ) { copy(cacheManagement = it) }

                switch(
                    GeneralSettings::singleInstanceLock,
                    Res.string.setting_single_instance_lock,
                    Icons.Default.Lock,
                    subtitle = SettingText.Resource(Res.string.setting_single_instance_lock_subtitle),
                    onBeforeChange = { targetValue, proceed ->
                        if (!targetValue) {
                            dialogService?.showConfirmation(
                                title = Res.string.setting_single_instance_lock_warning_title.localized,
                                message = Res.string.setting_single_instance_lock_warning_message.localized,
                                onConfirm = proceed
                            ) ?: proceed()
                        } else {
                            proceed()
                        }
                    }
                ) { copy(singleInstanceLock = it) }

                custom(
                    id = "general.maxMemoryMb",
                    title = Res.string.setting_max_memory,
                    icon = Icons.Default.Memory,
                    subtitle = SettingText.Resource(Res.string.setting_max_memory_subtitle),
                    control = { settings, onUpdate ->
                        val maxMemoryRestartWarning = stringResource(Res.string.setting_max_memory_restart_warning)
                        MaxMemoryControl(
                            currentMaxMemoryMb = settings.general.maxMemoryMb,
                            onMaxMemoryChanged = { newMb ->
                                val coerced = newMb.coerceAtLeast(GeneralSettings.MIN_MAX_MEMORY_MB)
                                if (coerced != settings.general.maxMemoryMb) {
                                    onUpdate(settings.copy(general = settings.general.copy(maxMemoryMb = coerced)))
                                    notificationService?.toast(maxMemoryRestartWarning)
                                }
                            }
                        )
                    }
                )

                custom(
                    id = "general.scratchDisks",
                    title = Res.string.setting_scratch_disks,
                    icon = Icons.Default.Storage,
                    subtitle = SettingText.Resource(Res.string.setting_scratch_disks_subtitle),
                    control = { settings, onUpdate ->
                        ConfigureScratchDisksControl(
                            settings = settings,
                            onUpdate = onUpdate,
                            notificationService = notificationService,
                            scratchDiskManager = scratchDiskManager
                        )
                    }
                )
            }
        }

        // ── Flows ────────────────────────────────────────────────────
        section(Res.string.section_flows_header) {
            bindGroup(AppSettings::flows, { copy(flows = it) }) {
                switch(
                    FlowSettings::autosave,
                    Res.string.setting_flow_autosave,
                    Icons.Default.Save,
                    subtitle = SettingText.Resource(Res.string.setting_flow_autosave_subtitle)
                ) { copy(autosave = it) }

                switch(
                    FlowSettings::hideConnectionPointsUnlessHovered,
                    Res.string.setting_flow_hide_connection_points,
                    Icons.Default.NearMe,
                    subtitle = SettingText.Resource(Res.string.setting_flow_hide_connection_points_subtitle)
                ) { copy(hideConnectionPointsUnlessHovered = it) }

                dropdown(
                    prop = FlowSettings::defaultConnectionStyle,
                    title = Res.string.setting_flow_default_connection_style,
                    icon = Icons.Default.Timeline,
                    options = listOf(
                        ConnectionCurveStyle.CardinalSpline,
                        ConnectionCurveStyle.Straight,
                        ConnectionCurveStyle.Orthogonal
                    ),
                    subtitle = SettingText.Resource(Res.string.setting_flow_default_connection_style_subtitle),
                    labelProvider = {
                        when (it) {
                            ConnectionCurveStyle.CardinalSpline -> stringResource(Res.string.flow_connection_style_cardinal)
                            ConnectionCurveStyle.Straight -> stringResource(Res.string.flow_connection_style_straight)
                            ConnectionCurveStyle.Orthogonal -> stringResource(Res.string.flow_connection_style_orthogonal)
                            else -> it.name
                        }
                    }
                ) { copy(defaultConnectionStyle = it) }

                slider(
                    prop = FlowSettings::defaultConnectionRoundness,
                    title = SettingText.Resource(Res.string.setting_flow_default_connection_roundness),
                    icon = Icons.Default.RoundedCorner,
                    range = 0f..1f,
                    steps = 10,
                    subtitleProvider = { settings -> "${(settings.flows.defaultConnectionRoundness * 100).toInt()}%" }
                ) { copy(defaultConnectionRoundness = it) }

                dropdown(
                    prop = FlowSettings::defaultOrthogonalStepMode,
                    title = Res.string.flow_orthogonal_step_mode,
                    icon = Icons.AutoMirrored.Filled.AltRoute,
                    options = listOf(
                        OrthogonalStepMode.Auto,
                        OrthogonalStepMode.Middle,
                        OrthogonalStepMode.Before,
                        OrthogonalStepMode.After
                    ),
                    subtitle = SettingText.Resource(Res.string.flow_orthogonal_step_mode_subtitle),
                    labelProvider = {
                        when (it) {
                            OrthogonalStepMode.Auto -> stringResource(Res.string.flow_orthogonal_step_auto)
                            OrthogonalStepMode.Middle -> stringResource(Res.string.flow_orthogonal_step_middle)
                            OrthogonalStepMode.Before -> stringResource(Res.string.flow_orthogonal_step_before)
                            OrthogonalStepMode.After -> stringResource(Res.string.flow_orthogonal_step_after)
                        }
                    }
                ) { copy(defaultOrthogonalStepMode = it) }

                switch(
                    FlowSettings::defaultOrthogonalPortLead,
                    Res.string.flow_orthogonal_port_lead,
                    Icons.AutoMirrored.Filled.AltRoute,
                    subtitle = SettingText.Resource(Res.string.flow_orthogonal_port_lead_subtitle)
                ) { copy(defaultOrthogonalPortLead = it) }
            }
        }

        // ── Auto Update ──────────────────────────────────────────────
        if (!appConfig.isPortable) {
            section(SettingText.Raw("Updates")) {
                bindGroup(AppSettings::autoUpdate, { copy(autoUpdate = it) }) {
                    switch(
                        AutoUpdateSettings::enabled,
                        Res.string.setting_enable_auto_update,
                        Icons.Default.SystemUpdate,
                        subtitle = SettingText.Resource(Res.string.setting_enable_auto_update_subtitle)
                    ) { copy(enabled = it) }

                    switch(
                        AutoUpdateSettings::checkOnStartup,
                        Res.string.setting_check_on_startup,
                        Icons.Default.Refresh,
                        subtitle = SettingText.Resource(Res.string.setting_check_on_startup_subtitle),
                        enabled = { it.autoUpdate.enabled }
                    ) { copy(checkOnStartup = it) }
                }

                SettingCustom(
                    id = "system.checkForUpdates",
                    title = Res.string.action_check_for_updates,
                    subtitle = SettingText.Raw("Manually check for available application updates"),
                    icon = Icons.Default.Refresh,
                    control = { _, _ ->
                        org.wip.plugintoolkit.features.settings.ui.CheckForUpdatesControl(viewModel)
                    }
                )
            }
        }

        // ── Debug ─────────────────────────────────────────────────────
        section(Res.string.section_debug) {
            bindGroup(AppSettings::debug, { copy(debug = it) }) {
                switch(
                    DebugSettings::liveShortcutZoning,
                    Res.string.setting_live_shortcut_zoning,
                    Icons.Default.BugReport,
                    subtitle = SettingText.Resource(Res.string.setting_live_shortcut_zoning_subtitle)
                ) { copy(liveShortcutZoning = it) }

                switch(
                    DebugSettings::showPointerZone,
                    Res.string.setting_show_pointer_zone,
                    Icons.Default.NearMe,
                    subtitle = SettingText.Resource(Res.string.setting_show_pointer_zone_subtitle),
                    enabled = { it.debug.liveShortcutZoning }
                ) { copy(showPointerZone = it) }
            }
        }
    }
}
