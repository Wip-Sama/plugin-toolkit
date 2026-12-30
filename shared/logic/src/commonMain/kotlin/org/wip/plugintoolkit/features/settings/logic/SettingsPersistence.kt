package org.wip.plugintoolkit.features.settings.logic

import org.wip.plugintoolkit.features.settings.model.AppSettings

interface SettingsPersistence {
    /**
     * When `true` (e.g., safe-mode or provisional runtimes), disk reads and writes for settings
     * and companion job telemetry stores must be suppressed.
     */
    val isTransient: Boolean get() = false

    suspend fun load(): AppSettings
    suspend fun save(settings: AppSettings)
    fun getSettingsDir(): String
    fun getJobsDir(): String
    fun openLogFolder()
    fun openLatestLog()
}
