package org.wip.plugintoolkit.features.settings.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.update.AppUpdateOrchestrator
import org.wip.plugintoolkit.core.update.UpdateInfo
import org.wip.plugintoolkit.core.update.UpdateService
import org.wip.plugintoolkit.core.utils.PlatformLocalization
import org.wip.plugintoolkit.core.utils.PlatformUtils
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppLanguage
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.SettingsEvent
import org.wip.plugintoolkit.features.settings.model.UpdateState

class SettingsViewModel(
    private val repository: SettingsRepository,
    updateService: UpdateService,
    @Suppress("unused") private val notificationService: NotificationService,
    jobManager: JobManager,
    updateOrchestrator: AppUpdateOrchestrator = AppUpdateOrchestrator(
        updateService = updateService,
        settingsRepository = repository,
        jobManager = jobManager,
        checksumCalculator = { PlatformUtils.calculateFileChecksum(it) }
    ),
    updateStore: AppUpdateStore? = null
) : ViewModel() {

    private val effectiveUpdateStore: AppUpdateStore = updateStore ?: AppUpdateStore(
        repository = repository,
        updateService = updateService,
        jobManager = jobManager,
        scope = viewModelScope,
        updateOrchestrator = updateOrchestrator
    )

    val updateState: StateFlow<UpdateState> = effectiveUpdateStore.updateState
    val events: SharedFlow<SettingsEvent> = effectiveUpdateStore.events

    val availableUpdate: UpdateInfo?
        get() = effectiveUpdateStore.availableUpdate

    val isDownloadingUpdate: Boolean
        get() = effectiveUpdateStore.isDownloadingUpdate

    val downloadProgress = effectiveUpdateStore.downloadProgress

    fun checkForUpdates(isManual: Boolean = false) = effectiveUpdateStore.checkForUpdates(isManual)

    fun dismissUpdate() = effectiveUpdateStore.dismissUpdate()

    fun downloadAndInstallUpdate() = effectiveUpdateStore.downloadAndInstallUpdate()

    fun confirmUpdate(force: Boolean) = effectiveUpdateStore.confirmUpdate(force)

    val settings: StateFlow<AppSettings> = repository.settings
    val isLoaded: StateFlow<Boolean> = repository.isLoaded

    val currentLanguageCode: StateFlow<String> = settings
        .map { s ->
            if (s.localization.useSystemLanguage) {
                val systemLang = PlatformLocalization.getSystemLanguage()
                if (systemLang == "it") "it" else "en"
            } else {
                when (s.localization.language) {
                    AppLanguage.Italian -> "it"
                    AppLanguage.English -> "en"
                }
            }
        }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            if (PlatformLocalization.getSystemLanguage() == "it") "it" else "en"
        )

    fun updateSettings(update: (AppSettings) -> AppSettings) {
        repository.updateSettings(update)
    }

    fun openLogFolder() {
        repository.openLogFolder()
    }

    fun openLatestLog() {
        repository.openLatestLog()
    }
}
