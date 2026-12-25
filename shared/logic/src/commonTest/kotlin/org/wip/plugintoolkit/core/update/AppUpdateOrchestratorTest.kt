package org.wip.plugintoolkit.core.update

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.writeString
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppUpdateOrchestratorTest {

    private fun sampleUpdate(fileName: String, size: Long, checksum: String? = null): UpdateInfo = UpdateInfo(
        version = "5.0.0",
        changelog = "Release 5.0.0",
        downloadUrl = "https://example.com/$fileName",
        fileName = fileName,
        size = size,
        checksum = checksum
    )

    @Test
    fun testNeedsConfirmationWhenJobsRunningAndForceStops() = runTest {
        val tempDir = createTempDirectory("update-orch-test-").toFile().absolutePath
        val updateService = mockk<UpdateService>(relaxed = true)
        val settingsRepo = mockk<SettingsRepository>(relaxed = true)
        val jobManager = mockk<JobManager>(relaxed = true)
        val runningJob = BackgroundJob(
            id = "j1",
            name = "Run",
            type = JobType.Capability,
            status = JobStatus.Running,
            pluginId = "p",
            capabilityName = "c",
            parameters = emptyMap()
        )
        every { jobManager.jobs } returns MutableStateFlow(listOf(runningJob))
        every { settingsRepo.getSettingsDir() } returns tempDir
        val update = sampleUpdate("PluginToolkit-5.0.0.exe", size = 5L)
        coEvery { updateService.downloadUpdate(update, any()) } returns Result.success(Unit)

        val orchestrator = AppUpdateOrchestrator(updateService, settingsRepo, jobManager)
        val confirm = orchestrator.prepareAndDownload(update, forceStopJobs = false)
        assertTrue(confirm is UpdateDownloadOutcome.NeedsConfirmation)
        assertEquals(1, confirm.runningJobCount)

        val forced = orchestrator.prepareAndDownload(update, forceStopJobs = true)
        assertTrue(forced is UpdateDownloadOutcome.ReadyToInstall)
        assertFalse(forced.cached)
        coVerify { jobManager.stopAll() }
    }

    @Test
    fun testUsesCachedInstallerWhenSizeMatches() = runTest {
        val tempDir = createTempDirectory("update-cache-test-").toFile().absolutePath
        val payload = "hello"
        val filePath = Path("$tempDir/PluginToolkit-5.0.0.exe")
        SystemFileSystem.sink(filePath).buffered().use { it.writeString(payload) }

        val updateService = mockk<UpdateService>(relaxed = true)
        val settingsRepo = mockk<SettingsRepository>(relaxed = true)
        val jobManager = mockk<JobManager>(relaxed = true)
        every { jobManager.jobs } returns MutableStateFlow(emptyList())
        every { settingsRepo.getSettingsDir() } returns tempDir

        val orchestrator = AppUpdateOrchestrator(updateService, settingsRepo, jobManager)
        val outcome = orchestrator.prepareAndDownload(sampleUpdate("PluginToolkit-5.0.0.exe", size = payload.length.toLong()))
        assertTrue(outcome is UpdateDownloadOutcome.ReadyToInstall)
        assertTrue(outcome.cached)
        coVerify(exactly = 0) { updateService.downloadUpdate(any(), any()) }
    }

    @Test
    fun testRetriesAndDetectsChecksumMismatch() = runTest {
        val tempDir = createTempDirectory("update-retry-test-").toFile().absolutePath
        val updateService = mockk<UpdateService>(relaxed = true)
        val settingsRepo = mockk<SettingsRepository>(relaxed = true)
        val jobManager = mockk<JobManager>(relaxed = true)
        every { jobManager.jobs } returns MutableStateFlow(emptyList())
        every { settingsRepo.getSettingsDir() } returns tempDir

        val update = sampleUpdate("PluginToolkit-5.0.0.exe", size = 4L, checksum = "EXPECTED_HASH")
        coEvery { updateService.downloadUpdate(update, any()) } returnsMany listOf(
            Result.failure(RuntimeException("Transient")),
            Result.success(Unit)
        )

        val destPath = Path("$tempDir/PluginToolkit-5.0.0.exe")
        val orchestrator = AppUpdateOrchestrator(
            updateService = updateService,
            settingsRepository = settingsRepo,
            jobManager = jobManager,
            checksumCalculator = { "WRONG_HASH" }
        )

        val outcome = orchestrator.prepareAndDownload(update)
        assertTrue(outcome is UpdateDownloadOutcome.Failed)
        assertTrue(outcome.reason.contains("Checksum", ignoreCase = true))
        assertFalse(SystemFileSystem.exists(destPath))
    }
}
