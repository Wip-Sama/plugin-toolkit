package org.wip.plugintoolkit.features.navigation.viewmodel

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Inventory
import androidx.compose.material.icons.filled.PendingActions
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.TouchApp
import androidx.lifecycle.ViewModel
import org.wip.plugintoolkit.core.model.localized
import org.wip.plugintoolkit.features.navigation.model.Screen
import org.wip.plugintoolkit.shared.components.sidebar.SidebarElement
import org.wip.plugintoolkit.shared.components.sidebar.SidebarSectionData
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.nav_flow_manager
import plugintoolkit.composeapp.generated.resources.nav_flows
import plugintoolkit.composeapp.generated.resources.nav_jobs
import plugintoolkit.composeapp.generated.resources.nav_main
import plugintoolkit.composeapp.generated.resources.nav_section_management
import plugintoolkit.composeapp.generated.resources.plugin_capabilities
import plugintoolkit.composeapp.generated.resources.section_plugins_repositories
import plugintoolkit.composeapp.generated.resources.section_runner
import plugintoolkit.composeapp.generated.resources.settings
import plugintoolkit.composeapp.generated.resources.tab_interactive_tools
import plugintoolkit.composeapp.generated.resources.tab_plugin_manager

/**
 * Provides the localized top-level sidebar navigation structure for the desktop shell.
 */
class AppViewModel : ViewModel() {

    val sections = listOf(
        SidebarSectionData(
            title = null,
            elements = listOf(
                SidebarElement(
                    id = Screen.Main,
                    icon = Icons.Default.Home,
                    title = Res.string.nav_main.localized
                )
            )
        ),
        SidebarSectionData(
            title = Res.string.section_runner.localized,
            elements = listOf(
                SidebarElement(
                    id = Screen.Plugins,
                    icon = Icons.Default.PlayCircle,
                    title = Res.string.plugin_capabilities.localized
                ),
                SidebarElement(
                    id = Screen.FlowRunner(),
                    icon = Icons.Default.PlayCircle,
                    title = Res.string.nav_flows.localized
                ),
                SidebarElement(
                    id = Screen.InteractiveTools(),
                    icon = Icons.Default.TouchApp,
                    title = Res.string.tab_interactive_tools.localized
                )
            )
        ),
        SidebarSectionData(
            title = Res.string.nav_section_management.localized,
            elements = listOf(
                SidebarElement(
                    id = Screen.PluginManager(),
                    icon = Icons.Default.Inventory,
                    title = Res.string.tab_plugin_manager.localized
                ),
                SidebarElement(
                    id = Screen.FlowManager,
                    icon = Icons.Default.Dashboard,
                    title = Res.string.nav_flow_manager.localized
                ),
                SidebarElement(
                    id = Screen.PluginRepo,
                    icon = Icons.Default.CloudDownload,
                    title = Res.string.section_plugins_repositories.localized
                )
            )
        )
    )

    val bottomSections = listOf(
        SidebarSectionData(
            title = null,
            elements = listOf(
                SidebarElement(
                    id = Screen.JobDashboard,
                    icon = Icons.Default.PendingActions,
                    title = Res.string.nav_jobs.localized
                ),
                SidebarElement(
                    id = Screen.Settings,
                    icon = Icons.Default.Settings,
                    title = Res.string.settings.localized
                )
            )
        )
    )
}
