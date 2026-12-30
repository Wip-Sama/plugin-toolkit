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
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AppUpdateOrchestratorTest {

    private lateinit var tempDirFile: File
    private val tempDir: String get() = tempDirFile.absolutePath

    @BeforeTest
    fun setUp() {
        tempDirFile = createTempDirectory("update-orch-test-").toFile()
    }

    @AfterTest
    fun tearDown() {
        tempDirFile.deleteRecursively()
    }

    private val validSha256 = "a".repeat(64)
    private val otherSha256 = "b".repeat(64)

    private fun sampleUpdate(
        fileName: String,
        size: Long,
        checksum: String? = validSha256,
        downloadUrl: String = "https://github.com/Wip-Sama/plugin-toolkit/releases/download/v5.0.0/$fileName"
    ): UpdateInfo = UpdateInfo(
        version = "5.0.0",
        changelog = "Release 5.0.0",
        downloadUrl = downloadUrl,
        fileName = fileName,
        size = size,
        checksum = checksum
    )

    @Test
    fun testNeedsConfirmationWhenJobsRunningAndForceStops() = runTest {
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

        val orchestrator = AppUpdateOrchestrator(
            updateService = updateService,
            settingsRepository = settingsRepo,
            jobManager = jobManager,
            checksumCalculator = { validSha256 }
        )
        val confirm = orchestrator.prepareAndDownload(update, forceStopJobs = false)
        assertTrue(confirm is UpdateDownloadOutcome.NeedsConfirmation)
        assertEquals(1, confirm.runningJobCount)

        val forced = orchestrator.prepareAndDownload(update, forceStopJobs = true)
        assertTrue(forced is UpdateDownloadOutcome.ReadyToInstall)
        assertFalse(forced.cached)
        coVerify { jobManager.stopAll() }
    }

    @Test
    fun testUsesCachedInstallerOnlyWhenSizeAndChecksumMatch() = runTest {
        val payload = "hello"
        val filePath = Path("$tempDir/PluginToolkit-5.0.0.exe")
        SystemFileSystem.sink(filePath).buffered().use { it.writeString(payload) }

        val updateService = mockk<UpdateService>(relaxed = true)
        val settingsRepo = mockk<SettingsRepository>(relaxed = true)
        val jobManager = mockk<JobManager>(relaxed = true)
        every { jobManager.jobs } returns MutableStateFlow(emptyList())
        every { settingsRepo.getSettingsDir() } returns tempDir

        val orchestrator = AppUpdateOrchestrator(
            updateService = updateService,
            settingsRepository = settingsRepo,
            jobManager = jobManager,
            checksumCalculator = { validSha256 }
        )
        val outcome = orchestrator.prepareAndDownload(
            sampleUpdate("PluginToolkit-5.0.0.exe", size = payload.length.toLong(), checksum = validSha256)
        )
        assertTrue(outcome is UpdateDownloadOutcome.ReadyToInstall)
        assertTrue(outcome.cached)
        coVerify(exactly = 0) { updateService.downloadUpdate(any(), any()) }
    }

    @Test
    fun testTamperedCachedInstallerWithMatchingSizeIsRejectedAndRedownloaded() = runTest {
        val payload = "hello"
        val filePath = Path("$tempDir/PluginToolkit-5.0.0.exe")
        SystemFileSystem.sink(filePath).buffered().use { it.writeString(payload) }

        val updateService = mockk<UpdateService>(relaxed = true)
        val settingsRepo = mockk<SettingsRepository>(relaxed = true)
        val jobManager = mockk<JobManager>(relaxed = true)
        every { jobManager.jobs } returns MutableStateFlow(emptyList())
        every { settingsRepo.getSettingsDir() } returns tempDir

        val update = sampleUpdate("PluginToolkit-5.0.0.exe", size = payload.length.toLong(), checksum = validSha256)
        var calls = 0
        coEvery { updateService.downloadUpdate(update, any()) } returns Result.success(Unit)

        val orchestrator = AppUpdateOrchestrator(
            updateService = updateService,
            settingsRepository = settingsRepo,
            jobManager = jobManager,
            checksumCalculator = {
                calls++
                if (calls == 1) otherSha256 else validSha256
            }
        )

        val outcome = orchestrator.prepareAndDownload(update)
        val ready = assertIs<UpdateDownloadOutcome.ReadyToInstall>(outcome)
        assertFalse(ready.cached)
        coVerify(exactly = 1) { updateService.downloadUpdate(update, any()) }
    }

    @Test
    fun testFailsClosedWhenExpectedChecksumIsNullOrMalformed() = runTest {
        val updateService = mockk<UpdateService>(relaxed = true)
        val settingsRepo = mockk<SettingsRepository>(relaxed = true)
        val jobManager = mockk<JobManager>(relaxed = true)
        every { jobManager.jobs } returns MutableStateFlow(emptyList())
        every { settingsRepo.getSettingsDir() } returns tempDir

        val orchestrator = AppUpdateOrchestrator(updateService, settingsRepo, jobManager)

        val nullOutcome = orchestrator.prepareAndDownload(
            sampleUpdate("PluginToolkit-5.0.0.exe", size = 10L, checksum = null)
        )
        assertIs<UpdateDownloadOutcome.Failed>(nullOutcome)

        val badHexOutcome = orchestrator.prepareAndDownload(
            sampleUpdate("PluginToolkit-5.0.0.exe", size = 10L, checksum = "not-a-sha256")
        )
        assertIs<UpdateDownloadOutcome.Failed>(badHexOutcome)
        coVerify(exactly = 0) { updateService.downloadUpdate(any(), any()) }
    }

    @Test
    fun testFailsClosedWhenActualChecksumIsNullOnCachedAndFreshDownload() = runTest {
        val payload = "hello"
        val destPath = Path("$tempDir/PluginToolkit-5.0.0.exe")
        SystemFileSystem.sink(destPath).buffered().use { it.writeString(payload) }

        val updateService = mockk<UpdateService>(relaxed = true)
        val settingsRepo = mockk<SettingsRepository>(relaxed = true)
        val jobManager = mockk<JobManager>(relaxed = true)
        every { jobManager.jobs } returns MutableStateFlow(emptyList())
        every { settingsRepo.getSettingsDir() } returns tempDir

        val update = sampleUpdate("PluginToolkit-5.0.0.exe", size = payload.length.toLong(), checksum = validSha256)
        coEvery { updateService.downloadUpdate(update, any()) } answers {
            SystemFileSystem.sink(destPath).buffered().use { it.writeString(payload) }
            Result.success(Unit)
        }

        val orchestrator = AppUpdateOrchestrator(
            updateService = updateService,
            settingsRepository = settingsRepo,
            jobManager = jobManager,
            checksumCalculator = { null }
        )

        val outcome = orchestrator.prepareAndDownload(update)
        val failed = assertIs<UpdateDownloadOutcome.Failed>(outcome)
        assertTrue(failed.reason.contains("checksum", ignoreCase = true))
        assertFalse(SystemFileSystem.exists(destPath))
    }

    @Test
    fun testRejectsPathTraversalFileNameAndUntrustedDownloadUrl() = runTest {
        val updateService = mockk<UpdateService>(relaxed = true)
        val settingsRepo = mockk<SettingsRepository>(relaxed = true)
        val jobManager = mockk<JobManager>(relaxed = true)
        every { jobManager.jobs } returns MutableStateFlow(emptyList())
        every { settingsRepo.getSettingsDir() } returns tempDir

        val orchestrator = AppUpdateOrchestrator(
            updateService = updateService,
            settingsRepository = settingsRepo,
            jobManager = jobManager,
            checksumCalculator = { validSha256 }
        )

        val traversal = orchestrator.prepareAndDownload(
            sampleUpdate("../escaped.exe", size = 10L)
        )
        assertIs<UpdateDownloadOutcome.Failed>(traversal)

        val httpUrl = orchestrator.prepareAndDownload(
            sampleUpdate(
                fileName = "PluginToolkit-5.0.0.exe",
                size = 10L,
                downloadUrl = "http://github.com/Wip-Sama/plugin-toolkit/releases/download/v5.0.0/PluginToolkit-5.0.0.exe"
            )
        )
        assertIs<UpdateDownloadOutcome.Failed>(httpUrl)

        val foreignHost = orchestrator.prepareAndDownload(
            sampleUpdate(
                fileName = "PluginToolkit-5.0.0.exe",
                size = 10L,
                downloadUrl = "https://evil.example.com/PluginToolkit-5.0.0.exe"
            )
        )
        assertIs<UpdateDownloadOutcome.Failed>(foreignHost)
        coVerify(exactly = 0) { updateService.downloadUpdate(any(), any()) }
    }

    @Test
    fun testRetriesAndDetectsChecksumMismatch() = runTest {
        val updateService = mockk<UpdateService>(relaxed = true)
        val settingsRepo = mockk<SettingsRepository>(relaxed = true)
        val jobManager = mockk<JobManager>(relaxed = true)
        every { jobManager.jobs } returns MutableStateFlow(emptyList())
        every { settingsRepo.getSettingsDir() } returns tempDir

        val update = sampleUpdate("PluginToolkit-5.0.0.exe", size = 4L, checksum = validSha256)
        coEvery { updateService.downloadUpdate(update, any()) } returnsMany listOf(
            Result.failure(RuntimeException("Transient")),
            Result.success(Unit)
        )

        val destPath = Path("$tempDir/PluginToolkit-5.0.0.exe")
        val orchestrator = AppUpdateOrchestrator(
            updateService = updateService,
            settingsRepository = settingsRepo,
            jobManager = jobManager,
            checksumCalculator = { otherSha256 }
        )

        val outcome = orchestrator.prepareAndDownload(update)
        assertTrue(outcome is UpdateDownloadOutcome.Failed)
        assertTrue(outcome.reason.contains("Checksum", ignoreCase = true))
        assertFalse(SystemFileSystem.exists(destPath))
    }

    @Test
    fun testFailsClosedAndCleansUpWhenChecksumCalculatorThrows() = runTest {
        val destPath = Path("$tempDir/PluginToolkit-5.0.0.exe")
        val updateService = mockk<UpdateService>(relaxed = true)
        val settingsRepo = mockk<SettingsRepository>(relaxed = true)
        val jobManager = mockk<JobManager>(relaxed = true)
        every { jobManager.jobs } returns MutableStateFlow(emptyList())
        every { settingsRepo.getSettingsDir() } returns tempDir

        val update = sampleUpdate("PluginToolkit-5.0.0.exe", size = 5L, checksum = validSha256)
        coEvery { updateService.downloadUpdate(update, any()) } answers {
            SystemFileSystem.sink(destPath).buffered().use { it.writeString("hello") }
            Result.success(Unit)
        }

        val orchestrator = AppUpdateOrchestrator(
            updateService = updateService,
            settingsRepository = settingsRepo,
            jobManager = jobManager,
            checksumCalculator = { throw RuntimeException("Simulated disk read error while hashing") }
        )

        val outcome = orchestrator.prepareAndDownload(update)
        val failed = assertIs<UpdateDownloadOutcome.Failed>(outcome)
        assertTrue(failed.reason.contains("checksum", ignoreCase = true))
        assertFalse(SystemFileSystem.exists(destPath))
    }

    @Test
    fun testNonRegularCachedEntryIsNotReusedAsCachedInstaller() = runTest {
        val destDir = File(tempDir, "PluginToolkit-5.0.0.exe").apply { mkdirs() }
        val updateService = mockk<UpdateService>(relaxed = true)
        val settingsRepo = mockk<SettingsRepository>(relaxed = true)
        val jobManager = mockk<JobManager>(relaxed = true)
        every { jobManager.jobs } returns MutableStateFlow(emptyList())
        every { settingsRepo.getSettingsDir() } returns tempDir

        val update = sampleUpdate("PluginToolkit-5.0.0.exe", size = destDir.length().coerceAtLeast(1L), checksum = validSha256)
        coEvery { updateService.downloadUpdate(update, any()) } answers {
            val dest = File(secondArg<String>())
            dest.writeText("fresh")
            Result.success(Unit)
        }

        val orchestrator = AppUpdateOrchestrator(
            updateService = updateService,
            settingsRepository = settingsRepo,
            jobManager = jobManager,
            checksumCalculator = { validSha256 }
        )

        val outcome = orchestrator.prepareAndDownload(update)
        val ready = assertIs<UpdateDownloadOutcome.ReadyToInstall>(outcome)
        assertFalse(ready.cached)
        coVerify(exactly = 1) { updateService.downloadUpdate(update, any()) }
    }
}
