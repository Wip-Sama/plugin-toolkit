package org.wip.plugintoolkit.core.utils

import org.wip.plugintoolkit.core.SystemConfig

expect object StartupManager {
    suspend fun setLaunchAtStartup(appConfig: SystemConfig, enabled: Boolean, minimized: Boolean = true)
    suspend fun isLaunchAtStartupEnabled(appConfig: SystemConfig): Boolean
}
