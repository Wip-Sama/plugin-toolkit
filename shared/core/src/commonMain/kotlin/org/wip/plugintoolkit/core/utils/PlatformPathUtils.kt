package org.wip.plugintoolkit.core.utils

import org.wip.plugintoolkit.core.SystemConfig

object PlatformPathUtils {
    fun getAppDataDir(appConfig: SystemConfig): String = appConfig.getAppDataDir()

    fun getCacheDir(appConfig: SystemConfig, systemManaged: Boolean = false): String =
        appConfig.getCacheDir(systemManaged)
}
