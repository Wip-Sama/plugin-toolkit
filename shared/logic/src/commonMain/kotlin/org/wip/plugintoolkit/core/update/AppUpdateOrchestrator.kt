package org.wip.plugintoolkit.core.update

import co.touchlab.kermit.Logger
import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository

/**
 * Outcome of preparing and downloading an application update package.
 */
sealed interface UpdateDownloadOutcome {
    data class NeedsConfirmation(val update: UpdateInfo, val runningJobCount: Int) : UpdateDownloadOutcome
    data class ReadyToInstall(val filePath: String, val cached: Boolean) : UpdateDownloadOutcome
    data class Failed(val reason: String) : UpdateDownloadOutcome
}

/**
 * Headless orchestrator coordinating update checks, active-job guards, cached downloads,
 * retry logic, and checksum verification for both GUI (`SettingsViewModel`) and CLI.
 */
class AppUpdateOrchestrator(
    private val updateService: UpdateService,
    private val settingsRepository: SettingsRepository,
    private val jobManager: JobManager,
    private val checksumCalculator: (String) -> String? = { FileUtils.calculateFileChecksum(it) }
) {
    val downloadProgress: StateFlow<Float> = updateService.downloadProgress

    /**
     * Checks GitHub releases for a newer application version.
     */
    suspend fun checkForUpdates(): UpdateInfo? = updateService.checkForUpdates()

    /**
     * Returns the number of currently running background jobs that would be interrupted by an update.
     */
    fun activeRunningJobCount(): Int = jobManager.jobs.value.count { it.status == JobStatus.Running }

    /**
     * Guards against running jobs, reuses a valid cached installer when present, downloads with retries,
     * and validates the installer checksum when provided.
     */
    suspend fun prepareAndDownload(
        update: UpdateInfo,
        forceStopJobs: Boolean = false,
        maxRetries: Int = DEFAULT_MAX_RETRIES
    ): UpdateDownloadOutcome {
        val runningJobs = activeRunningJobCount()
        if (runningJobs > 0 && !forceStopJobs) {
            return UpdateDownloadOutcome.NeedsConfirmation(update, runningJobs)
        }
        if (forceStopJobs && runningJobs > 0) {
            Logger.i { "AppUpdateOrchestrator: Force updating; stopping all active jobs ($runningJobs)" }
            jobManager.stopAll()
        }

        val dest = "${settingsRepository.getSettingsDir()}/${update.fileName}"
        val destPath = Path(dest)
        val partPath = Path("$dest.part")

        val cachedSize = SystemFileSystem.metadataOrNull(destPath)?.size
        if (SystemFileSystem.exists(destPath) && cachedSize == update.size) {
            Logger.i { "AppUpdateOrchestrator: Update already downloaded and cached at '$dest'" }
            return UpdateDownloadOutcome.ReadyToInstall(filePath = dest, cached = true)
        }

        var retries = maxRetries.coerceAtLeast(1)
        var success = false
        var lastError: String? = null

        while (retries > 0 && !success) {
            try {
                val result = updateService.downloadUpdate(update, dest)
                if (result.isSuccess) {
                    success = true
                } else {
                    retries--
                    lastError = result.exceptionOrNull()?.message ?: "Download failed"
                    deleteIfExists(partPath)
                    Logger.w { "AppUpdateOrchestrator: Download failed ($lastError). Retries left: $retries" }
                }
            } catch (e: Exception) {
                retries--
                lastError = e.message ?: "Download error"
                deleteIfExists(partPath)
                Logger.e(e) { "AppUpdateOrchestrator: Exception during download. Retries left: $retries" }
            }
        }

        if (!success) {
            val actualSize = SystemFileSystem.metadataOrNull(destPath)?.size
            if (SystemFileSystem.exists(destPath) && actualSize != update.size) {
                deleteIfExists(destPath)
            }
            return UpdateDownloadOutcome.Failed(lastError ?: "Failed to download update.")
        }

        val expectedChecksum = update.checksum
        if (expectedChecksum != null) {
            val actualChecksum = checksumCalculator(dest)
            if (actualChecksum != null && !actualChecksum.equals(expectedChecksum, ignoreCase = true)) {
                Logger.e {
                    "AppUpdateOrchestrator: Checksum mismatch! Expected=$expectedChecksum, Actual=$actualChecksum"
                }
                deleteIfExists(destPath)
                deleteIfExists(partPath)
                return UpdateDownloadOutcome.Failed("Checksum mismatch for downloaded update.")
            }
            Logger.i { "AppUpdateOrchestrator: Checksum validation passed for '$dest'" }
        }

        return UpdateDownloadOutcome.ReadyToInstall(filePath = dest, cached = false)
    }

    private fun deleteIfExists(path: Path) {
        try {
            if (SystemFileSystem.exists(path)) {
                SystemFileSystem.delete(path)
            }
        } catch (e: Exception) {
            Logger.w(e) { "AppUpdateOrchestrator: Failed to delete temporary file '$path'" }
        }
    }

    companion object {
        const val DEFAULT_MAX_RETRIES: Int = 3
    }
}
