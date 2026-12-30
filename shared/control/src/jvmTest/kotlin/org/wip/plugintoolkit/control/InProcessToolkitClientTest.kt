package org.wip.plugintoolkit.control

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.Requirements
import org.wip.plugintoolkit.control.local.InProcessToolkitClient
import org.wip.plugintoolkit.control.model.GuiNavigationTarget
import org.wip.plugintoolkit.control.model.JobStreamEvent
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.core.DefaultSystemConfig
import org.wip.plugintoolkit.features.flows.logic.FlowExecutionService
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.logic.FlowTransferService
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.SandboxCleanupManager
import org.wip.plugintoolkit.features.job.logic.ScratchDiskManager
import org.wip.plugintoolkit.features.job.logic.TimeEstimationService
import org.wip.plugintoolkit.features.job.logic.TimingHistoryRepository
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.EstimateConfidence
import org.wip.plugintoolkit.features.job.model.EstimateSource
import org.wip.plugintoolkit.features.job.model.JobProgress
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.job.model.TimeEstimate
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
        guiBridge: GuiBridge = NoOpGuiBridge,
        pluginManager: PluginManager = mockk(relaxed = true),
        flowRepo: FlowRepository = mockk<FlowRepository>(relaxed = true) {
            every { flows } returns MutableStateFlow(emptyList())
        },
        capabilityExecutionService: CapabilityExecutionService = mockk(relaxed = true),
        flowExecutionService: FlowExecutionService = mockk(relaxed = true),
        timeEstimationService: TimeEstimationService? = null,
        timingHistoryRepository: TimingHistoryRepository? = null
    ): InProcessToolkitClient {
        every { pluginManager.installedPlugins } returns MutableStateFlow(emptyList())
        every { pluginManager.loadedPlugins } returns MutableStateFlow(emptySet())
        every { pluginManager.loadingPlugins } returns MutableStateFlow(emptySet())
        every { pluginManager.pluginLocksState } returns MutableStateFlow(emptyMap())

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
            capabilityExecutionService = capabilityExecutionService,
            flowExecutionService = flowExecutionService,
            flowTransferService = mockk<FlowTransferService>(relaxed = true),
            pluginSettingsService = mockk<PluginSettingsService>(relaxed = true),
            repoInstallService = mockk<RepoInstallService>(relaxed = true),
            updateOrchestrator = mockk(relaxed = true),
            guiBridge = guiBridge,
            ownerTypeProvider = { "CLI" },
            pidProvider = { 999L },
            timeEstimationService = timeEstimationService,
            timingHistoryRepository = timingHistoryRepository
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

    @Test
    fun testEstimateAndClearTimeEstimatesDelegation() = runTest {
        val cap = Capability(
            name = "encode",
            description = "Encodes media",
            returnType = DataType.Primitive(PrimitiveType.STRING)
        )
        val manifest = PluginManifest(
            manifestVersion = "1.0",
            plugin = PluginInfo(id = "org.media", name = "Media", version = "1.0.0", description = "Media"),
            requirements = Requirements(minMemoryMb = 128, minExecutionTimeMs = 100),
            capabilities = listOf(cap)
        )
        val flow = Flow(name = "pipe")
        val pluginManager = mockk<PluginManager>(relaxed = true) {
            every { getManifest("org.media") } returns manifest
        }
        val flowRepo = mockk<FlowRepository>(relaxed = true) {
            every { flows } returns MutableStateFlow(listOf(flow))
        }
        val capExec = mockk<CapabilityExecutionService>(relaxed = true) {
            every { resolveInitialParameters("org.media", cap) } returns emptyMap()
            every { recomputeAutogeneratedParameters(cap, any(), any()) } answers { secondArg() }
            every { coerceParameters(cap, any()) } returns emptyMap()
        }
        val flowExec = mockk<FlowExecutionService>(relaxed = true) {
            every { resolveParameterKeys(flow, any()) } returns Result.success(emptyMap())
            every { coerceFlowParameters(flow, any()) } returns emptyMap()
        }
        val estimator = mockk<TimeEstimationService>()
        coEvery { estimator.estimateCapability("org.media", cap, any(), manifest) } returns TimeEstimate(
            expectedMs = 2_400L,
            lowerBoundMs = 2_000L,
            upperBoundMs = 2_800L,
            confidence = EstimateConfidence.HIGH,
            source = EstimateSource.EXACT_MEDIAN,
            sampleCount = 8
        )
        coEvery { estimator.estimateFlow(flow, any()) } returns TimeEstimate(
            expectedMs = 5_100L,
            confidence = EstimateConfidence.MEDIUM,
            source = EstimateSource.FLOW_COMPOSITE,
            sampleCount = 5
        )
        val timingRepo = mockk<TimingHistoryRepository>(relaxed = true)
        coEvery { timingRepo.clearAll() } returns Unit

        val client = buildClient(
            pluginManager = pluginManager,
            flowRepo = flowRepo,
            capabilityExecutionService = capExec,
            flowExecutionService = flowExec,
            timeEstimationService = estimator,
            timingHistoryRepository = timingRepo
        )

        val capEstimate = client.estimateCapability("org.media", "encode")
        assertEquals(2_400L, capEstimate.expectedMs)
        assertEquals(EstimateConfidence.HIGH, capEstimate.confidence)

        val flowEstimate = client.estimateFlow("pipe")
        assertEquals(5_100L, flowEstimate.expectedMs)
        assertEquals(EstimateSource.FLOW_COMPOSITE, flowEstimate.source)

        client.clearTimeEstimates()
        coVerify(exactly = 1) { timingRepo.clearAll() }
    }
}
