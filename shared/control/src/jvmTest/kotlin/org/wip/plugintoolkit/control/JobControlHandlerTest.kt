package org.wip.plugintoolkit.control

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.wip.plugintoolkit.control.local.JobControlHandler
import org.wip.plugintoolkit.control.model.JobStreamEvent
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.SandboxCleanupManager
import org.wip.plugintoolkit.features.job.logic.ScratchDiskManager
import org.wip.plugintoolkit.features.job.logic.TimingHistoryRepository
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.EstimateConfidence
import org.wip.plugintoolkit.features.job.model.JobExecutionMetrics
import org.wip.plugintoolkit.features.job.model.JobHistoryEntry
import org.wip.plugintoolkit.features.job.model.JobProgress
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JobControlHandlerTest {

    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("ptk_job_ctrl_test").toFile()
    }

    @AfterTest
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun job(
        id: String,
        status: JobStatus = JobStatus.Queued,
        type: JobType = JobType.Capability,
        result: String? = null,
        error: String? = null,
        metrics: JobExecutionMetrics? = null
    ) = BackgroundJob(
        id = id,
        name = "Job $id",
        type = type,
        status = status,
        pluginId = "org.test",
        capabilityName = "cap",
        result = result,
        errorMessage = error,
        executionMetrics = metrics
    )

    @Test
    fun testCleanOrphanSandboxesDelegatesOnceToUnifiedCleanupManager() = runTest {
        val activeIds = setOf("active-job")
        val jobManager = mockk<JobManager>(relaxed = true)
        every { jobManager.activeJobIds } returns MutableStateFlow(activeIds)

        val sandboxCleanupManager = mockk<SandboxCleanupManager>(relaxed = true)
        val scratchDiskManager = mockk<ScratchDiskManager>(relaxed = true)
        every { scratchDiskManager.getAllCandidateRoots() } returns listOf(tempDir.absolutePath)

        val handler = JobControlHandler(jobManager, sandboxCleanupManager, scratchDiskManager)
        handler.cleanOrphanSandboxes()

        coVerify(exactly = 1) { sandboxCleanupManager.cleanOrphanSandboxes(scratchDiskManager, activeIds) }
        verify(exactly = 0) { scratchDiskManager.cleanOrphanSandboxes(any()) }
        verify(exactly = 0) { scratchDiskManager.cleanOrphanSandboxes(any(), any()) }
    }

    @Test
    fun testCleanOrphanSandboxesRemovesOnlySandboxDirsAndReportsAccurateCount() = runTest {
        val jobsDir = File(tempDir, "jobs").apply { mkdirs() }
        val activeSandbox = File(jobsDir, "active-1/sandbox").apply { mkdirs() }
        File(activeSandbox, "keep.bin").writeText("active")

        val orphan1Dir = File(jobsDir, "orphan-1").apply { mkdirs() }
        val orphan1Sandbox = File(orphan1Dir, "sandbox").apply { mkdirs() }
        File(orphan1Sandbox, "tmp.bin").writeText("delete")
        val orphan1Meta = File(orphan1Dir, "job.json").apply { writeText("{\"id\":\"orphan-1\"}") }

        val orphan2Sandbox = File(jobsDir, "orphan-2/sandbox").apply { mkdirs() }
        File(orphan2Sandbox, "tmp2.bin").writeText("delete")

        val metaOnlyDir = File(jobsDir, "meta-only").apply { mkdirs() }
        val metaOnlyFile = File(metaOnlyDir, "metadata.txt").apply { writeText("keep") }

        val jobManager = mockk<JobManager>(relaxed = true)
        every { jobManager.activeJobIds } returns MutableStateFlow(setOf("active-1"))

        val realScratch = ScratchDiskManager(customFallbackDirProvider = { tempDir.absolutePath })
        val realCleanup = SandboxCleanupManager()
        val handler = JobControlHandler(jobManager, realCleanup, realScratch)

        val removed = handler.cleanOrphanSandboxes()
        assertEquals(2, removed)
        assertTrue(activeSandbox.exists())
        assertFalse(orphan1Sandbox.exists())
        assertTrue(orphan1Meta.exists(), "Non-sandbox metadata file must be preserved")
        assertFalse(orphan2Sandbox.exists())
        assertTrue(metaOnlyFile.exists())
    }

    @Test
    fun testWatchJobNotFoundAndTerminalWithoutExistingLogs() = runTest {
        val jobManager = mockk<JobManager>(relaxed = true)
        every { jobManager.jobs } returns MutableStateFlow(emptyList())
        every { jobManager.endedJobs } returns MutableStateFlow(listOf(job("done", JobStatus.Completed, result = "OK")))
        every { jobManager.jobLogs } returns MutableStateFlow(mapOf("done" to listOf("[INFO] old")))
        every { jobManager.jobProgress } returns MutableStateFlow(emptyMap())

        val handler = JobControlHandler(jobManager, mockk(relaxed = true), mockk(relaxed = true))
        val ex = assertFailsWith<ToolkitException> {
            handler.watchJob("missing", includeExistingLogs = true).toList()
        }
        assertEquals(ToolkitErrorCode.NOT_FOUND, ex.code)

        val events = handler.watchJob("done", includeExistingLogs = false).toList()
        assertEquals(2, events.size)
        assertTrue(events[0] is JobStreamEvent.StatusChanged)
        assertTrue(events[1] is JobStreamEvent.Finished)
    }

    @Test
    fun testWatchJobFlushesRemainingLogsOnTerminalStatusTransitionInJobsFlow() = runTest {
        val jobsFlow = MutableStateFlow(listOf(job("j1", JobStatus.Running)))
        val endedFlow = MutableStateFlow<List<BackgroundJob>>(emptyList())
        val logsFlow = MutableStateFlow(mapOf("j1" to listOf("[INFO] line-0")))
        val progressFlow = MutableStateFlow(mapOf("j1" to JobProgress(0.2f)))

        val jobManager = mockk<JobManager>(relaxed = true)
        every { jobManager.jobs } returns jobsFlow
        every { jobManager.endedJobs } returns endedFlow
        every { jobManager.jobLogs } returns logsFlow
        every { jobManager.jobProgress } returns progressFlow

        val handler = JobControlHandler(jobManager, mockk(relaxed = true), mockk(relaxed = true))
        val events = withContext(Dispatchers.Default) {
            withTimeout(5_000L) {
                val emitter = launch {
                    delay(40L)
                    logsFlow.value = mapOf("j1" to listOf("[INFO] line-0", "[INFO] line-1", "[INFO] line-2"))
                    jobsFlow.value = listOf(job("j1", JobStatus.Completed, result = "DONE"))
                }
                val collected = handler.watchJob("j1", includeExistingLogs = true).toList()
                emitter.join()
                collected
            }
        }

        val logLines = events.filterIsInstance<JobStreamEvent.LogAppended>().map { it.line }
        assertEquals(listOf("[INFO] line-0", "[INFO] line-1", "[INFO] line-2"), logLines)
        assertEquals(1, events.count { it is JobStreamEvent.Finished })
        assertTrue(events.last() is JobStreamEvent.Finished)
    }

    @Test
    fun testWatchJobSynchronizesConcurrentMultiThreadedCollectors() = runTest {
        val jobsFlow = MutableStateFlow(listOf(job("race", JobStatus.Running)))
        val endedFlow = MutableStateFlow<List<BackgroundJob>>(emptyList())
        val logsFlow = MutableStateFlow(mapOf("race" to emptyList<String>()))
        val progressFlow = MutableStateFlow(mapOf("race" to JobProgress(0f)))

        val jobManager = mockk<JobManager>(relaxed = true)
        every { jobManager.jobs } returns jobsFlow
        every { jobManager.endedJobs } returns endedFlow
        every { jobManager.jobLogs } returns logsFlow
        every { jobManager.jobProgress } returns progressFlow

        val handler = JobControlHandler(jobManager, mockk(relaxed = true), mockk(relaxed = true))
        val totalLines = 200

        val events = withContext(Dispatchers.IO) {
            withTimeout(10_000L) {
                val logWriter = launch {
                    val acc = mutableListOf<String>()
                    for (i in 0 until totalLines) {
                        acc.add("log-$i")
                        logsFlow.value = mapOf("race" to acc.toList())
                    }
                }
                val progressWriter = launch {
                    for (i in 1..50) {
                        progressFlow.value = mapOf("race" to JobProgress(i / 50f))
                    }
                }
                val statusFlipper = launch {
                    delay(10L)
                    jobsFlow.value = listOf(job("race", JobStatus.PauseRequested))
                    delay(10L)
                    jobsFlow.value = listOf(job("race", JobStatus.Running))
                    logWriter.join()
                    progressWriter.join()
                    val finished = job("race", JobStatus.Completed, result = "ALL_DONE")
                    endedFlow.value = listOf(finished)
                    jobsFlow.value = listOf(finished)
                }

                val collected = handler.watchJob("race", includeExistingLogs = true).toList()
                statusFlipper.join()
                collected
            }
        }

        val emittedLogs = events.filterIsInstance<JobStreamEvent.LogAppended>().map { it.line }
        assertEquals(emittedLogs.distinct(), emittedLogs, "Log lines must never be duplicated")
        assertEquals((0 until totalLines).map { "log-$it" }, emittedLogs, "Log lines must arrive strictly in order")
        assertEquals(1, events.count { it is JobStreamEvent.Finished }, "Exactly one Finished event must be emitted")
        assertTrue(events.last() is JobStreamEvent.Finished)
    }

    @Test
    fun testListFiltersLogsMetricsReportAndLifecycleControls() = runTest {
        val jRun = job("r1", JobStatus.Running, JobType.Capability)
        val jQueue = job("q1", JobStatus.Queued, JobType.PluginInstallation)
        val jPause = job("p1", JobStatus.Paused, JobType.Flow)
        val jDone = job(
            "d1",
            JobStatus.Completed,
            JobType.Capability,
            result = "OK",
            metrics = JobExecutionMetrics(totalDurationMs = 42L)
        )

        val jobManager = mockk<JobManager>(relaxed = true)
        every { jobManager.jobs } returns MutableStateFlow(listOf(jRun, jQueue, jPause))
        every { jobManager.endedJobs } returns MutableStateFlow(listOf(jDone))
        every { jobManager.jobLogs } returns MutableStateFlow(
            mapOf("d1" to listOf("[INFO] start", "[ERROR] boom", "[INFO] end"))
        )
        every { jobManager.jobProgress } returns MutableStateFlow(mapOf("r1" to JobProgress(0.5f, "Working")))
        every { jobManager.history } returns MutableStateFlow(
            listOf(
                JobHistoryEntry("d1", "Job d1", event = "Completed"),
                JobHistoryEntry("r1", "Job r1", event = "Started")
            )
        )
        coEvery { jobManager.restartJob("d1") } returns "r1"
        coEvery { jobManager.restartJob("missing") } returns null

        val handler = JobControlHandler(jobManager, mockk(relaxed = true), mockk(relaxed = true))

        assertEquals(4, handler.listJobs("all", "all").size)
        assertEquals(listOf("r1", "q1", "p1"), handler.listJobs("active", null).map { it.id })
        assertEquals(listOf("r1"), handler.listJobs("running", null).map { it.id })
        assertEquals(listOf("q1"), handler.listJobs("queued", "install").map { it.id })
        assertEquals(listOf("p1"), handler.listJobs("paused", "flow").map { it.id })
        assertEquals(listOf("d1"), handler.listJobs("ended", null).map { it.id })
        assertEquals(listOf("d1"), handler.listJobs("completed", null).map { it.id })

        val errorLogs = handler.getJobLogs("d1", tail = 1, level = "ERROR")
        assertEquals(listOf("[ERROR] boom"), errorLogs.lines)
        assertEquals(42L, handler.getJobMetrics("d1").metrics?.totalDurationMs)
        assertTrue(handler.getJobReport("d1").contains("d1"))

        handler.cancelJob("r1", force = true)
        handler.pauseJob("r1")
        handler.resumeJob("p1")
        assertEquals("r1", handler.restartJob("d1").summary.id)
        assertFailsWith<ToolkitException> { handler.restartJob("missing") }
        handler.reorderJob("q1", 10)
        assertFailsWith<ToolkitException> { handler.reorderJob("d1", 0) }
        handler.clearEndedJob("d1")
        handler.clearAllEndedJobs()
        assertEquals(1, handler.getJobHistory(limit = 1).entries.size)

        coVerify { jobManager.cancelJob("r1", force = true) }
        coVerify { jobManager.pauseJob("r1") }
        coVerify { jobManager.resumeJob("p1") }
        verify { jobManager.reorderQueue(1, 2) }
        verify { jobManager.clearEndedJob("d1") }
        verify { jobManager.clearAllEndedJobs() }
    }

    @Test
    fun testJobSummaryCarriesEtaFieldsAndClearTimeEstimatesDelegates() = runTest {
        val jRun = job("eta-1", JobStatus.Running)
        val jobManager = mockk<JobManager>(relaxed = true) {
            every { jobs } returns MutableStateFlow(listOf(jRun))
            every { endedJobs } returns MutableStateFlow(emptyList())
            every { jobProgress } returns MutableStateFlow(
                mapOf(
                    "eta-1" to JobProgress(
                        mainProgress = 0.4f,
                        estimatedRemainingMs = 6_000L,
                        estimatedTotalMs = 10_000L,
                        estimateConfidence = EstimateConfidence.HIGH
                    )
                )
            )
        }
        val timingRepo = mockk<TimingHistoryRepository>(relaxed = true)
        coEvery { timingRepo.clearAll() } returns Unit

        val handler = JobControlHandler(
            jobManager = jobManager,
            sandboxCleanupManager = mockk(relaxed = true),
            scratchDiskManager = mockk(relaxed = true),
            timingHistoryRepository = timingRepo
        )

        val listed = handler.listJobs("running", null).single()
        assertEquals(6_000L, listed.estimatedRemainingMs)
        assertEquals(10_000L, listed.estimatedTotalMs)
        assertEquals(EstimateConfidence.HIGH, listed.estimateConfidence)

        val detail = handler.getJob("eta-1")
        assertEquals(6_000L, detail.summary.estimatedRemainingMs)
        assertEquals(10_000L, detail.summary.estimatedTotalMs)
        assertEquals(EstimateConfidence.HIGH, detail.summary.estimateConfidence)

        handler.clearTimeEstimates()
        coVerify(exactly = 1) { timingRepo.clearAll() }

        val withoutRepo = JobControlHandler(jobManager, mockk(relaxed = true), mockk(relaxed = true))
        val ex = assertFailsWith<ToolkitException> { withoutRepo.clearTimeEstimates() }
        assertEquals(ToolkitErrorCode.UNSUPPORTED, ex.code)
    }
}
