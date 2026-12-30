package org.wip.plugintoolkit.features.settings.viewmodel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.wip.plugintoolkit.core.update.AppUpdateOrchestrator
import org.wip.plugintoolkit.core.update.UpdateDownloadOutcome
import org.wip.plugintoolkit.core.update.UpdateInfo
import org.wip.plugintoolkit.core.update.UpdateService
import org.wip.plugintoolkit.core.utils.PlatformUtils
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.SettingsEvent
import org.wip.plugintoolkit.features.settings.model.SettingsToast
import org.wip.plugintoolkit.features.settings.model.UpdateState

/**
 * Application-scoped store owning self-update check/download state so [SettingsViewModel]
 * can be lifecycle-scoped via Koin `viewModel` without losing in-flight update state or
 * cancelling coroutines when a `ViewModelStore` clears.
 */
class AppUpdateStore(
    private val repository: SettingsRepository,
    private val updateService: UpdateService,
    private val jobManager: JobManager,
    private val scope: CoroutineScope,
    private val updateOrchestrator: AppUpdateOrchestrator = AppUpdateOrchestrator(
        updateService = updateService,
        settingsRepository = repository,
        jobManager = jobManager,
        checksumCalculator = { PlatformUtils.calculateFileChecksum(it) }
    )
) {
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
        scope.launch {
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
        scope.launch {
            isDownloadingUpdate = true
            when (val outcome = updateOrchestrator.prepareAndDownload(update, forceStopJobs = forceStopJobs)) {
                is UpdateDownloadOutcome.NeedsConfirmation -> {
                    isDownloadingUpdate = false
                    _updateState.value = UpdateState.NeedsConfirmation(outcome.update, outcome.runningJobCount)
                }
                is UpdateDownloadOutcome.ReadyToInstall -> {
                    PlatformUtils.installUpdate(
                        path = outcome.filePath,
                        verifiedUpdateDir = repository.persistence.getSettingsDir()
                    )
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
}
