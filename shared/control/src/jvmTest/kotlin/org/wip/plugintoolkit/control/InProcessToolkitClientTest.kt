package org.wip.plugintoolkit.control

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.control.local.InProcessToolkitClient
import org.wip.plugintoolkit.control.model.GuiNavigationTarget
import org.wip.plugintoolkit.control.model.JobStreamEvent
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.core.DefaultSystemConfig
import org.wip.plugintoolkit.features.flows.logic.FlowExecutionService
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.logic.FlowTransferService
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.SandboxCleanupManager
import org.wip.plugintoolkit.features.job.logic.ScratchDiskManager
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobProgress
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.plugin.logic.CapabilityExecutionService
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.logic.PluginRegistry
import org.wip.plugintoolkit.features.plugin.logic.PluginSettingsService
import org.wip.plugintoolkit.features.repository.logic.RepoInstallService
import org.wip.plugintoolkit.features.repository.logic.RepoManager
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.LogLevel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class InProcessToolkitClientTest {

    private fun buildClient(
        settingsRepo: SettingsRepository = mockk(relaxed = true),
        jobManager: JobManager = mockk(relaxed = true),
        guiBridge: GuiBridge = NoOpGuiBridge
    ): InProcessToolkitClient {
        val pluginManager = mockk<PluginManager>(relaxed = true)
        every { pluginManager.installedPlugins } returns MutableStateFlow(emptyList())
        every { pluginManager.loadedPlugins } returns MutableStateFlow(emptySet())
        every { pluginManager.loadingPlugins } returns MutableStateFlow(emptySet())
        every { pluginManager.pluginLocksState } returns MutableStateFlow(emptyMap())

        val flowRepo = mockk<FlowRepository>(relaxed = true)
        every { flowRepo.flows } returns MutableStateFlow(emptyList())

        val repoManager = mockk<RepoManager>(relaxed = true)
        every { repoManager.repositories } returns MutableStateFlow(emptyList())
        every { repoManager.plugins } returns MutableStateFlow(emptyMap())
        every { repoManager.flows } returns MutableStateFlow(emptyMap())

        val scratchDiskManager = mockk<ScratchDiskManager>(relaxed = true)
        every { scratchDiskManager.isDiskUsable(any()) } returns true
        every { scratchDiskManager.getAllCandidateRoots() } returns emptyList()

        return InProcessToolkitClient(
            systemConfig = DefaultSystemConfig(),
            settingsRepository = settingsRepo,
            pluginManager = pluginManager,
            pluginRegistry = mockk<PluginRegistry>(relaxed = true),
            jobManager = jobManager,
            flowRepository = flowRepo,
            repoManager = repoManager,
            sandboxCleanupManager = mockk<SandboxCleanupManager>(relaxed = true),
            scratchDiskManager = scratchDiskManager,
            capabilityExecutionService = mockk<CapabilityExecutionService>(relaxed = true),
            flowExecutionService = mockk<FlowExecutionService>(relaxed = true),
            flowTransferService = mockk<FlowTransferService>(relaxed = true),
            pluginSettingsService = mockk<PluginSettingsService>(relaxed = true),
            repoInstallService = mockk<RepoInstallService>(relaxed = true),
            updateOrchestrator = mockk(relaxed = true),
            guiBridge = guiBridge,
            ownerTypeProvider = { "CLI" },
            pidProvider = { 999L }
        )
    }

    @Test
    fun testSetSettingFlushesRepository() = runTest {
        val settingsFlow = MutableStateFlow(AppSettings())
        val settingsRepo = mockk<SettingsRepository>(relaxed = true)
        every { settingsRepo.settings } returns settingsFlow
        every { settingsRepo.updateSettings(any()) } answers {
            val updater = firstArg<(AppSettings) -> AppSettings>()
            settingsFlow.value = updater(settingsFlow.value)
        }
        coEvery { settingsRepo.flush() } returns Unit

        val client = buildClient(settingsRepo = settingsRepo)
        val desc = client.setSetting("logging.level", "Debug")
        assertEquals("Debug", desc.value)
        assertEquals(LogLevel.Debug, settingsFlow.value.logging.level)
        coVerify(exactly = 1) { settingsRepo.flush() }
    }

    @Test
    fun testWatchJobEmitsEndedJobLogsAndFinished() = runTest {
        val jobManager = mockk<JobManager>(relaxed = true)
        val finished = BackgroundJob(
            id = "j-end",
            name = "Ended",
            type = JobType.Capability,
            status = JobStatus.Completed,
            pluginId = "org.test",
            capabilityName = "cap",
            parameters = mapOf("k" to JsonPrimitive("v")),
            result = "OK"
        )
        every { jobManager.jobs } returns MutableStateFlow(emptyList())
        every { jobManager.endedJobs } returns MutableStateFlow(listOf(finished))
        every { jobManager.jobLogs } returns MutableStateFlow(mapOf("j-end" to listOf("[INFO] done")))
        every { jobManager.jobProgress } returns MutableStateFlow(mapOf("j-end" to JobProgress(1f)))

        val client = buildClient(jobManager = jobManager)
        val events = client.watchJob("j-end", includeExistingLogs = true).toList()
        assertEquals(3, events.size)
        assertTrue(events[0] is JobStreamEvent.LogAppended)
        assertTrue(events[1] is JobStreamEvent.StatusChanged)
        val done = events[2] as JobStreamEvent.Finished
        assertEquals("OK", done.job.result)
    }

    @Test
    fun testGuiBridgeDelegationAndUnavailableError() = runTest {
        val headless = buildClient(guiBridge = NoOpGuiBridge)
        val ex = assertFailsWith<ToolkitException> { headless.focusGui() }
        assertEquals(ToolkitErrorCode.GUI_UNAVAILABLE, ex.code)

        val guiBridge = mockk<GuiBridge>()
        every { guiBridge.isGuiAvailable } returns true
        coEvery { guiBridge.focusWindow() } returns true
        coEvery { guiBridge.navigate(GuiNavigationTarget.JobDashboard) } returns true
        val connected = buildClient(guiBridge = guiBridge)
        assertTrue(connected.focusGui())
        assertTrue(connected.navigateGui(GuiNavigationTarget.JobDashboard))
    }

    @Test
    fun testGenerateKeyPairAndDoctor() = runTest {
        val settingsRepo = mockk<SettingsRepository>(relaxed = true)
        every { settingsRepo.settings } returns MutableStateFlow(AppSettings())
        every { settingsRepo.getSettingsDir() } returns "/tmp/test"
        every { settingsRepo.getJobsDir() } returns "/tmp/test/jobs"

        val jobManager = mockk<JobManager>(relaxed = true)
        every { jobManager.jobs } returns MutableStateFlow(emptyList())

        val client = buildClient(settingsRepo = settingsRepo, jobManager = jobManager)
        val keyPair = client.generateKeyPair()
        assertTrue(keyPair.privateKeyBase64.isNotBlank())
        assertTrue(keyPair.publicKeyBase64.isNotBlank())

        val report = client.runDoctor()
        assertTrue(report.healthy)
        assertTrue(report.checks.isNotEmpty())
    }
}
