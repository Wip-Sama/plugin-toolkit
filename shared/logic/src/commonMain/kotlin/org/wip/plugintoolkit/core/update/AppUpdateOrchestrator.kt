package org.wip.plugintoolkit.core.update

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import org.wip.plugintoolkit.core.loomDispatcher
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.plugin.logic.assertPathContainedIn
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
 * retry logic, and fail-closed SHA-256 checksum verification for both GUI (`SettingsViewModel`) and CLI.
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
     * Guards against running jobs, validates update metadata and expected SHA-256 checksum,
     * reuses a cryptographically verified cached installer when present, downloads with retries,
     * and fails closed whenever checksum verification cannot prove integrity.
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

        val safeFileName = UpdateSecurity.sanitizeFileName(update.fileName)
            ?: return UpdateDownloadOutcome.Failed("Invalid update file name: '${update.fileName}'.")

        if (!UpdateSecurity.isTrustedReleaseDownloadUrl(update.downloadUrl)) {
            return UpdateDownloadOutcome.Failed(
                "Untrusted update download URL: HTTPS GitHub release URL is required."
            )
        }

        val expectedChecksum = update.checksum?.trim()?.takeIf { UpdateSecurity.isValidSha256Hex(it) }
            ?: return UpdateDownloadOutcome.Failed(
                "Missing or invalid expected SHA-256 checksum for update '$safeFileName'."
            )

        val settingsDir = settingsRepository.getSettingsDir().trim()
        if (settingsDir.isEmpty()) {
            return UpdateDownloadOutcome.Failed("Update target directory is unavailable.")
        }

        val dest = "$settingsDir/$safeFileName"
        try {
            assertPathContainedIn(settingsDir, dest, allowEqual = false)
        } catch (e: Exception) {
            Logger.e(e) { "AppUpdateOrchestrator: Destination path '$dest' failed containment check" }
            return UpdateDownloadOutcome.Failed("Invalid update destination path.")
        }

        val destPath = Path(dest)
        val partPath = Path("$dest.part")

        val cachedMeta = SystemFileSystem.metadataOrNull(destPath)
        val cachedSize = cachedMeta?.size
        if (SystemFileSystem.exists(destPath)) {
            if (cachedMeta?.isRegularFile == true && update.size > 0L && cachedSize == update.size) {
                val cachedChecksum = computeChecksumSafe(dest)
                if (cachedChecksum != null && cachedChecksum.equals(expectedChecksum, ignoreCase = true)) {
                    Logger.i { "AppUpdateOrchestrator: Verified cached update checksum at '$dest'" }
                    return UpdateDownloadOutcome.ReadyToInstall(filePath = dest, cached = true)
                }
                Logger.w {
                    "AppUpdateOrchestrator: Cached file at '$dest' failed checksum verification (actual=$cachedChecksum); deleting and re-downloading"
                }
            } else {
                Logger.w {
                    "AppUpdateOrchestrator: Deleting stale cached entry at '$dest' (isRegularFile=${cachedMeta?.isRegularFile}, cachedSize=$cachedSize, expectedSize=${update.size})"
                }
            }
            deleteIfExists(destPath)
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
            } catch (e: CancellationException) {
                deleteIfExists(partPath)
                throw e
            } catch (e: Exception) {
                retries--
                lastError = e.message ?: "Download error"
                deleteIfExists(partPath)
                Logger.e(e) { "AppUpdateOrchestrator: Exception during download. Retries left: $retries" }
            }
        }

        if (!success) {
            deleteIfExists(destPath)
            deleteIfExists(partPath)
            return UpdateDownloadOutcome.Failed(lastError ?: "Failed to download update.")
        }

        val actualChecksum = computeChecksumSafe(dest)
        if (actualChecksum == null) {
            Logger.e { "AppUpdateOrchestrator: Failed to compute SHA-256 checksum for downloaded update '$dest'" }
            deleteIfExists(destPath)
            deleteIfExists(partPath)
            return UpdateDownloadOutcome.Failed("Failed to compute checksum for downloaded update.")
        }
        if (!actualChecksum.equals(expectedChecksum, ignoreCase = true)) {
            Logger.e {
                "AppUpdateOrchestrator: Checksum mismatch! Expected=$expectedChecksum, Actual=$actualChecksum"
            }
            deleteIfExists(destPath)
            deleteIfExists(partPath)
            return UpdateDownloadOutcome.Failed("Checksum mismatch for downloaded update.")
        }

        Logger.i { "AppUpdateOrchestrator: Checksum validation passed for '$dest'" }
        return UpdateDownloadOutcome.ReadyToInstall(filePath = dest, cached = false)
    }

    private suspend fun computeChecksumSafe(path: String): String? = withContext(loomDispatcher) {
        try {
            checksumCalculator(path)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(e) { "AppUpdateOrchestrator: Exception while computing SHA-256 checksum for '$path'" }
            null
        }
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
