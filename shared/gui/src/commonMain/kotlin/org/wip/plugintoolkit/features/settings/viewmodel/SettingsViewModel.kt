package org.wip.plugintoolkit.features.settings.viewmodel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import co.touchlab.kermit.Logger
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.update.AppUpdateOrchestrator
import org.wip.plugintoolkit.core.update.UpdateDownloadOutcome
import org.wip.plugintoolkit.core.update.UpdateInfo
import org.wip.plugintoolkit.core.update.UpdateService
import org.wip.plugintoolkit.core.utils.PlatformLocalization
import org.wip.plugintoolkit.core.utils.PlatformUtils
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppLanguage
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.SettingsEvent
import org.wip.plugintoolkit.features.settings.model.SettingsToast
import org.wip.plugintoolkit.features.settings.model.UpdateState

class SettingsViewModel(
    private val repository: SettingsRepository,
    private val updateService: UpdateService,
    private val notificationService: NotificationService,
    private val jobManager: JobManager,
    private val updateOrchestrator: AppUpdateOrchestrator = AppUpdateOrchestrator(
        updateService = updateService,
        settingsRepository = repository,
        jobManager = jobManager,
        checksumCalculator = { PlatformUtils.calculateFileChecksum(it) }
    )
) : ViewModel() {

    private val _updateState = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val updateState: StateFlow<UpdateState> = _updateState.asStateFlow()

    private val _events = MutableSharedFlow<SettingsEvent>()
    val events: SharedFlow<SettingsEvent> = _events.asSharedFlow()

    var availableUpdate by mutableStateOf<UpdateInfo?>(null)
        private set

    var isDownloadingUpdate by mutableStateOf(false)
        private set

    val downloadProgress = updateService.downloadProgress

    fun checkForUpdates(isManual: Boolean = false) {
        viewModelScope.launch {
            Logger.i { "Checking for updates" }
            _updateState.value = UpdateState.Checking
            if (isManual) {
                _events.emit(SettingsEvent.ShowToast(SettingsToast.UpdateCheckStarted))
            }

            val update = updateService.checkForUpdates()
            availableUpdate = update

            if (update != null) {
                _updateState.value = UpdateState.UpdateAvailable(update)
                if (isManual) {
                    _events.emit(SettingsEvent.ShowToast(SettingsToast.UpdateNewVersionFound, listOf(update.version)))
                }
            } else {
                _updateState.value = UpdateState.UpToDate
                if (isManual) {
                    _events.emit(SettingsEvent.ShowToast(SettingsToast.UpdateNoUpdates))
                }
            }
        }
    }

    fun dismissUpdate() {
        availableUpdate = null
        _updateState.value = UpdateState.Idle
    }

    fun downloadAndInstallUpdate() {
        val update = availableUpdate ?: return

        // Check for running jobs first
        val runningCount = updateOrchestrator.activeRunningJobCount()
        if (runningCount > 0) {
            _updateState.value = UpdateState.NeedsConfirmation(update, runningCount)
            return
        }

        performUpdate(update, forceStopJobs = false)
    }

    fun confirmUpdate(force: Boolean) {
        val update = availableUpdate ?: return
        performUpdate(update, forceStopJobs = force)
    }

    private fun performUpdate(update: UpdateInfo, forceStopJobs: Boolean = false) {
        viewModelScope.launch {
            isDownloadingUpdate = true
            when (val outcome = updateOrchestrator.prepareAndDownload(update, forceStopJobs = forceStopJobs)) {
                is UpdateDownloadOutcome.NeedsConfirmation -> {
                    isDownloadingUpdate = false
                    _updateState.value = UpdateState.NeedsConfirmation(outcome.update, outcome.runningJobCount)
                }
                is UpdateDownloadOutcome.ReadyToInstall -> {
                    PlatformUtils.installUpdate(outcome.filePath)
                    isDownloadingUpdate = false
                }
                is UpdateDownloadOutcome.Failed -> {
                    Logger.e { "Update download/verification failed: ${outcome.reason}" }
                    isDownloadingUpdate = false
                    _events.emit(SettingsEvent.ShowToast(SettingsToast.UpdateCheckFailed))
                    _updateState.value = UpdateState.Error
                }
            }
        }
    }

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
