package org.wip.plugintoolkit.features.job.logic

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import java.nio.channels.FileChannel
import java.nio.file.OpenOption
import java.nio.file.StandardOpenOption
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.core.DefaultSystemConfig
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset
import org.wip.plugintoolkit.features.flows.model.OutputPort
import org.wip.plugintoolkit.features.job.model.ComputedPortValue
import org.wip.plugintoolkit.features.job.model.ComputedValuePayload
import org.wip.plugintoolkit.features.job.model.DurableFlowRun
import org.wip.plugintoolkit.features.job.model.FlowNodeRunState
import org.wip.plugintoolkit.features.job.model.FlowNodeStatus
import org.wip.plugintoolkit.features.job.model.FlowRunCheckpoint
import org.wip.plugintoolkit.features.job.model.LoopCheckpointState
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.JobSettings
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class FlowRunRepositoryTest {

    private lateinit var tempRoot: File

    private class TestSettingsPersistence(
        private val rootDir: File,
        override val isTransient: Boolean = false,
        var storedSettings: AppSettings = AppSettings()
    ) : SettingsPersistence {
        override suspend fun load(): AppSettings = storedSettings
        override suspend fun save(settings: AppSettings) {
            storedSettings = settings
        }
        override fun getSettingsDir(): String = rootDir.absolutePath
        override fun getJobsDir(): String = File(rootDir, "jobs").apply { mkdirs() }.absolutePath
        override fun openLogFolder() {}
        override fun openLatestLog() {}
    }

    @BeforeTest
    fun setUp() {
        tempRoot = Files.createTempDirectory("ptk_flow_run_repo_test").toFile()
    }

    @AfterTest
    fun tearDown() {
        FileUtils.deleteDirectory(tempRoot.absolutePath)
    }

    private fun sampleFlow(name: String = "DemoFlow"): Flow = Flow(
        name = name,
        nodes = listOf(
            Node.FlowInputNode(
                id = 1L,
                position = Offset.Zero,
                outputs = listOf(OutputPort("out", "out", DataType.Primitive(PrimitiveType.STRING)))
            ),
            Node.SystemNode(
                id = 2L,
                position = Offset(100f, 0f),
                title = "Logger",
                systemAction = "log",
                inputs = emptyList(),
                outputs = listOf(OutputPort("output", "output", DataType.Primitive(PrimitiveType.STRING)))
            )
        )
    )

    private fun createSampleRun(
        runId: String,
        jobId: String = "job-$runId",
        updatedEpochMs: Long = 1_750_000_000_000L,
        pinned: Boolean = false,
        checkpoint: FlowRunCheckpoint? = FlowRunCheckpoint(
            executedNodeIds = setOf(1L),
            activeNodes = setOf(1L, 2L),
            computedValues = listOf(
                ComputedPortValue(1L, "out", ComputedValuePayload.Inline(JsonPrimitive("small-payload")))
            ),
            capabilityResumeStates = mapOf(2L to JsonPrimitive("cap-state")),
            loopCheckpoints = mapOf(2L to LoopCheckpointState(loopNodeId = 2L, currentIteration = 1, totalIterations = 4)),
            nodeActiveElapsedMs = mapOf(1L to 120L)
        ),
        nodeStates: Map<Long, FlowNodeRunState> = mapOf(
            1L to FlowNodeRunState(1L, "Input", "flow_input", FlowNodeStatus.COMPLETED, attempt = 1),
            2L to FlowNodeRunState(2L, "Logger", "system:log", FlowNodeStatus.RUNNING, attempt = 2)
        )
    ): DurableFlowRun = DurableFlowRun(
        runId = runId,
        jobId = jobId,
        flowName = "DemoFlow",
        flowVersion = "1.2.3",
        flowSnapshot = sampleFlow("DemoFlow"),
        subflowSnapshots = mapOf("ChildFlow" to sampleFlow("ChildFlow")),
        scratchRoot = tempRoot.absolutePath,
        nodeStates = nodeStates,
        checkpoint = checkpoint,
        createdAt = Instant.fromEpochMilliseconds(updatedEpochMs - 1000L),
        updatedAt = Instant.fromEpochMilliseconds(updatedEpochMs),
        pinned = pinned
    )

    private fun createDirectoryLinkOrJunction(linkPath: File, targetDir: File): Boolean {
        return try {
            Files.createSymbolicLink(linkPath.toPath(), targetDir.toPath())
            true
        } catch (_: Exception) {
            if (FileUtils.isWindows) {
                try {
                    val process = ProcessBuilder(
                        "powershell",
                        "-NoProfile",
                        "-Command",
                        "New-Item -ItemType Junction -Path '${linkPath.absolutePath}' -Target '${targetDir.absolutePath}' | Out-Null"
                    ).redirectErrorStream(true).start()
                    process.waitFor() == 0 && Files.exists(linkPath.toPath(), LinkOption.NOFOLLOW_LINKS)
                } catch (_: Exception) {
                    false
                }
            } else {
                false
            }
        }
    }

    @Test
    fun testSaveAndLoadRoundTripWithOver64KiBSpillAndTransparentHydration() = runTest {
        val persistence = TestSettingsPersistence(tempRoot)
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val scratchManager = ScratchDiskManager(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            customFallbackDirProvider = { tempRoot.absolutePath }
        )
        val cleanupManager = SandboxCleanupManager()
        val repo = FlowRunRepository(
            settingsRepository = settingsRepo,
            scratchDiskManager = scratchManager,
            sandboxCleanupManager = cleanupManager,
            systemConfig = DefaultSystemConfig(),
            settingsPersistence = persistence,
            scope = backgroundScope,
            saveDebounceMs = 0L
        )

        val largeText = "A".repeat(70 * 1024) // > 64 KiB
        val run = createSampleRun(
            runId = "run_spill_001",
            checkpoint = FlowRunCheckpoint(
                executedNodeIds = setOf(1L, 2L),
                activeNodes = setOf(1L, 2L),
                computedValues = listOf(
                    ComputedPortValue(1L, "out", ComputedValuePayload.Inline(JsonPrimitive("tiny"))),
                    ComputedPortValue(2L, "big_out", ComputedValuePayload.Inline(JsonPrimitive(largeText))),
                    ComputedPortValue(2L, "weird/port:name", ComputedValuePayload.Inline(JsonPrimitive(largeText)))
                ),
                loopCheckpoints = mapOf(2L to LoopCheckpointState(loopNodeId = 2L, currentIteration = 2, totalIterations = 5)),
                nodeActiveElapsedMs = mapOf(1L to 15L, 2L to 250L)
            )
        )

        repo.saveRun(run)

        val runDir = repo.resolveRunDir(tempRoot.absolutePath, "run_spill_001")
        assertTrue(File(runDir, FlowRunRepository.RUN_METADATA_FILE_NAME).exists())
        assertTrue(File(runDir, FlowRunRepository.FLOW_SNAPSHOT_FILE_NAME).exists())
        val checkpointFile = File(runDir, FlowRunRepository.CHECKPOINT_FILE_NAME)
        assertTrue(checkpointFile.exists())

        // Verify on-disk checkpoint.json spilled >64 KiB payloads to attempt-versioned artifact dir
        val rawCheckpointJson = checkpointFile.readText()
        assertTrue(rawCheckpointJson.contains("spill_ref"), "checkpoint.json must contain typed spill_ref")
        assertTrue(rawCheckpointJson.contains("artifacts/node_2_a2/output_big_out.json"))
        assertFalse(rawCheckpointJson.contains(largeText), "checkpoint.json must not inline >64 KiB payload")
        assertTrue(File(runDir, "artifacts/node_2_a2/output_big_out.json").exists())

        // Load back and verify transparent hydration
        val loaded = assertNotNull(repo.loadRun("run_spill_001"))
        assertEquals(run.runId, loaded.runId)
        assertEquals(run.jobId, loaded.jobId)
        assertEquals(run.flowName, loaded.flowName)
        assertEquals(setOf("ChildFlow"), loaded.subflowSnapshots.keys)
        val loadedCp = assertNotNull(loaded.checkpoint)
        assertEquals(JsonPrimitive("tiny"), loadedCp.getComputedInlineValue(1L, "out"))
        assertEquals(JsonPrimitive(largeText), loadedCp.getComputedInlineValue(2L, "big_out"))
        assertEquals(JsonPrimitive(largeText), loadedCp.getComputedInlineValue(2L, "weird/port:name"))
        assertEquals(2, loadedCp.loopCheckpoints[2L]?.currentIteration)

        // Verify loadRunByJobId works
        val byJob = assertNotNull(repo.loadRunByJobId(run.jobId))
        assertEquals("run_spill_001", byJob.runId)
    }

    @Test
    fun testAttemptVersionedArtifactDirsAndDebouncedFlushWithExplicitSave() = runTest {
        val persistence = TestSettingsPersistence(tempRoot)
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val scratchManager = ScratchDiskManager(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            customFallbackDirProvider = { tempRoot.absolutePath }
        )
        val repo = FlowRunRepository(
            settingsRepository = settingsRepo,
            scratchDiskManager = scratchManager,
            sandboxCleanupManager = SandboxCleanupManager(),
            scope = backgroundScope,
            saveDebounceMs = 5_000L // long debounce to prove explicit saveCheckpointNow & flush work immediately
        )

        val attempt1Dir = repo.createNodeArtifactDir(tempRoot.absolutePath, "run_attempts", nodeId = 7L, attempt = 1)
        val attempt2Dir = repo.createNodeArtifactDir(tempRoot.absolutePath, "run_attempts", nodeId = 7L, attempt = 2)
        assertTrue(attempt1Dir.exists())
        assertTrue(attempt2Dir.exists())
        assertTrue(attempt1Dir.path.replace('\\', '/').endsWith("/flow_runs/run_attempts/artifacts/node_7_a1"))
        assertTrue(attempt2Dir.path.replace('\\', '/').endsWith("/flow_runs/run_attempts/artifacts/node_7_a2"))

        val v1 = createSampleRun("run_debounce", updatedEpochMs = 1_750_000_001_000L)
        val v2 = v1.copy(
            updatedAt = Instant.fromEpochMilliseconds(1_750_000_002_000L),
            checkpoint = v1.checkpoint!!.copy(executedNodeIds = setOf(1L, 2L))
        )
        repo.scheduleCheckpointSave(v1)
        repo.saveCheckpointNow(v2)
        repo.flush()

        val loaded = assertNotNull(repo.loadRun("run_debounce"))
        assertEquals(setOf(1L, 2L), loaded.checkpoint?.executedNodeIds, "Stale debounced save must not overwrite saveCheckpointNow")

        val v3 = v2.copy(
            updatedAt = Instant.fromEpochMilliseconds(1_750_000_003_000L),
            pinned = true
        )
        repo.scheduleCheckpointSave(v3)
        repo.flush()
        assertEquals(true, repo.loadRun("run_debounce")?.pinned)
    }

    @Test
    fun testSecurityValidationSymlinkSafeCleanupAndFailedDeletionRouting() = runTest {
        val persistence = TestSettingsPersistence(tempRoot)
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val scratchManager = ScratchDiskManager(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            customFallbackDirProvider = { tempRoot.absolutePath }
        )
        val cleanupManager = SandboxCleanupManager()
        val repo = FlowRunRepository(
            settingsRepository = settingsRepo,
            scratchDiskManager = scratchManager,
            sandboxCleanupManager = cleanupManager,
            scope = backgroundScope,
            saveDebounceMs = 0L
        )

        // 1. Unsafe runIds & artifact segments must be rejected
        assertFailsWith<IllegalArgumentException> { repo.resolveRunDir(tempRoot.absolutePath, "../escape") }
        assertFailsWith<IllegalArgumentException> { repo.resolveRunDir(tempRoot.absolutePath, "a/b") }
        assertFailsWith<IllegalArgumentException> { repo.resolveRunDir(tempRoot.absolutePath, "..") }
        assertFailsWith<IllegalArgumentException> { repo.resolveRunDir(tempRoot.absolutePath, "bad name") }
        assertFailsWith<IllegalArgumentException> {
            repo.deleteArtifactPath(tempRoot.absolutePath, "valid_run", "../outside.txt")
        }
        assertFailsWith<IllegalArgumentException> {
            repo.deleteArtifactPath(tempRoot.absolutePath, "valid_run", "run.json")
        }

        // 2. Symlink / NTFS junction pointing to external directory must be unlinked without harming target
        val externalDir = File(tempRoot, "external_precious_data").apply { mkdirs() }
        val sentinelFile = File(externalDir, "keep_me.txt").apply { writeText("DO NOT DELETE") }

        val run = createSampleRun("run_link_test")
        repo.saveRun(run)
        val artifactsDir = File(repo.resolveRunDir(tempRoot.absolutePath, "run_link_test"), "artifacts").apply { mkdirs() }
        val linkArtifact = File(artifactsDir, "node_99_a1")
        if (createDirectoryLinkOrJunction(linkArtifact, externalDir)) {
            val deleted = repo.deleteArtifactPath(tempRoot.absolutePath, "run_link_test", "artifacts/node_99_a1")
            assertTrue(deleted)
            assertFalse(Files.exists(linkArtifact.toPath(), LinkOption.NOFOLLOW_LINKS), "Link itself should be removed")
            assertTrue(sentinelFile.exists(), "External target file must NEVER be deleted through symlink/junction")
            assertEquals("DO NOT DELETE", sentinelFile.readText())
        }

        // 3. Simulated Windows file lock deletion failure routes to SandboxCleanupManager.registerFailedDeletion
        val failingRepo = FlowRunRepository(
            settingsRepository = settingsRepo,
            scratchDiskManager = scratchManager,
            sandboxCleanupManager = cleanupManager,
            scope = backgroundScope,
            saveDebounceMs = 0L,
            deleteRecursivelyFn = { path -> throw IOException("Simulated Windows file lock on $path") }
        )
        val lockedRun = createSampleRun("run_locked")
        failingRepo.saveRun(lockedRun)
        val deletedLocked = failingRepo.deleteRun("run_locked")
        assertFalse(deletedLocked)

        val pendingField = SandboxCleanupManager::class.java.getDeclaredField("pendingDeletions").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        val pendingSet = pendingField.get(cleanupManager) as Set<String>
        val lockedDirPath = failingRepo.resolveRunDir(tempRoot.absolutePath, "run_locked").path
        assertTrue(pendingSet.contains(lockedDirPath), "Failed deletion must be registered in SandboxCleanupManager")
    }

    @Test
    fun testCorruptJsonQuarantineWithoutCrashingStartup() = runTest {
        val persistence = TestSettingsPersistence(tempRoot)
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val scratchManager = ScratchDiskManager(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            customFallbackDirProvider = { tempRoot.absolutePath }
        )
        val fixedEpoch = 1_750_000_123_456L
        val repo = FlowRunRepository(
            settingsRepository = settingsRepo,
            scratchDiskManager = scratchManager,
            sandboxCleanupManager = SandboxCleanupManager(),
            scope = backgroundScope,
            saveDebounceMs = 0L,
            clockEpochMs = { fixedEpoch }
        )

        // 1. Corrupt run.json
        val corruptMetaRun = createSampleRun("run_corrupt_meta")
        repo.saveRun(corruptMetaRun)
        val metaDir = repo.resolveRunDir(tempRoot.absolutePath, "run_corrupt_meta")
        File(metaDir, FlowRunRepository.RUN_METADATA_FILE_NAME).writeText("{ truncated json")

        // 2. Corrupt checkpoint.json (run metadata + snapshot stay intact!)
        val corruptCpRun = createSampleRun("run_corrupt_cp")
        repo.saveRun(corruptCpRun)
        val cpDir = repo.resolveRunDir(tempRoot.absolutePath, "run_corrupt_cp")
        File(cpDir, FlowRunRepository.CHECKPOINT_FILE_NAME).writeText("<<<not json>>>")

        // 3. Healthy run alongside corrupt ones
        val healthyRun = createSampleRun("run_healthy")
        repo.saveRun(healthyRun)

        // listRunSummaries must NOT crash and must quarantine corrupt run.json
        val summaries = repo.listRunSummaries()
        assertEquals(setOf("run_corrupt_cp", "run_healthy"), summaries.map { it.runId }.toSet())
        assertTrue(File(metaDir, "run.corrupt.$fixedEpoch.bak").exists())
        assertFalse(File(metaDir, FlowRunRepository.RUN_METADATA_FILE_NAME).exists())

        // loadRun on corrupt checkpoint must quarantine checkpoint.json and still return run with checkpoint == null
        val recovered = assertNotNull(repo.loadRun("run_corrupt_cp"))
        assertEquals("run_corrupt_cp", recovered.runId)
        assertNull(recovered.checkpoint)
        assertTrue(File(cpDir, "checkpoint.corrupt.$fixedEpoch.bak").exists())
        assertFalse(File(cpDir, FlowRunRepository.CHECKPOINT_FILE_NAME).exists())

        // 4. Tampered SpillRef escaping artifacts/ must be rejected and checkpoint quarantined
        val tamperedRun = createSampleRun("run_tampered_spill")
        repo.saveRun(tamperedRun)
        val tamperedDir = repo.resolveRunDir(tempRoot.absolutePath, "run_tampered_spill")
        File(tamperedDir, FlowRunRepository.CHECKPOINT_FILE_NAME).writeText(
            """{"executedNodeIds":[1],"activeNodes":[1],"computedValues":[{"nodeId":1,"portId":"out","payload":{"type":"spill_ref","relativePath":"../escape.json","byteSize":10}}]}"""
        )
        val tamperedRecovered = assertNotNull(repo.loadRun("run_tampered_spill"))
        assertNull(tamperedRecovered.checkpoint)
        assertTrue(File(tamperedDir, "checkpoint.corrupt.$fixedEpoch.bak").exists())
    }

    @Test
    fun testRetentionGcEnforcesCountAndSizeLimitsWhileProtectingActiveAndPinnedRuns() = runTest {
        val persistence = TestSettingsPersistence(
            tempRoot,
            storedSettings = AppSettings(
                jobs = JobSettings(maxRetainedFlowRuns = 2, maxFlowRunsTotalSizeMb = 64)
            )
        )
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        settingsRepo.updateSettings { persistence.storedSettings }
        val scratchManager = ScratchDiskManager(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            customFallbackDirProvider = { tempRoot.absolutePath }
        )
        val repo = FlowRunRepository(
            settingsRepository = settingsRepo,
            scratchDiskManager = scratchManager,
            sandboxCleanupManager = SandboxCleanupManager(),
            scope = backgroundScope,
            saveDebounceMs = 0L
        )

        // Create 5 runs ordered oldest -> newest:
        // run_1 (oldest, pinned) -> MUST SURVIVE
        // run_2 (active job)     -> MUST SURVIVE
        // run_3 (unpinned)       -> PRUNED by count limit
        // run_4 (unpinned)       -> PRUNED by count limit
        // run_5 (newest)         -> PRUNED only if over count after active+pinned occupy 2 slots?
        // With maxRetainedFlowRuns = 2 and 2 protected runs (run_1, run_2), all 3 unprotected runs (run_3, run_4, run_5)
        // are pruned until remaining == 2, while run_1 and run_2 survive!
        repo.saveRun(createSampleRun("run_1", jobId = "j1", updatedEpochMs = 1_000L, pinned = true))
        repo.saveRun(createSampleRun("run_2", jobId = "j2", updatedEpochMs = 2_000L, pinned = false))
        repo.saveRun(createSampleRun("run_3", jobId = "j3", updatedEpochMs = 3_000L, pinned = false))
        repo.saveRun(createSampleRun("run_4", jobId = "j4", updatedEpochMs = 4_000L, pinned = false))
        repo.saveRun(createSampleRun("run_5", jobId = "j5", updatedEpochMs = 5_000L, pinned = false))

        val countReport = repo.enforceRetentionPolicy(activeJobIds = setOf("j2"))
        assertEquals(listOf("run_3", "run_4", "run_5"), countReport.deletedRunIds)
        assertEquals(2, countReport.remainingRunCount)
        assertNotNull(repo.loadRun("run_1"), "Pinned run must never be pruned")
        assertNotNull(repo.loadRun("run_2"), "Active job run must never be pruned")
        assertNull(repo.loadRun("run_3"))

        // Now test size-based GC with generous count limit (10) and tight byte cap
        val runA = createSampleRun("run_size_a", jobId = "ja", updatedEpochMs = 10_000L)
        val runB = createSampleRun("run_size_b", jobId = "jb", updatedEpochMs = 20_000L)
        repo.saveRun(runA)
        repo.saveRun(runB)
        File(repo.createNodeArtifactDir(tempRoot.absolutePath, "run_size_a", 1L, 1), "blob.bin")
            .writeBytes(ByteArray(40_000) { 1 })
        File(repo.createNodeArtifactDir(tempRoot.absolutePath, "run_size_b", 1L, 1), "blob.bin")
            .writeBytes(ByteArray(40_000) { 2 })

        // Unpin run_1 via setPinned API to test pinning toggle (preserves original oldest updatedAt!)
        val unpinned = assertNotNull(repo.setPinned("run_1", pinned = false))
        assertFalse(unpinned.pinned)
        assertEquals(Instant.fromEpochMilliseconds(1_000L), unpinned.updatedAt)

        // Remaining runs before size GC:
        //   run_1 (~7.2 KB, t=1000, unpinned) + run_2 (~7.2 KB, t=2000, active)
        //   + run_size_a (~47.2 KB, t=10000) + run_size_b (~47.2 KB, t=20000)
        // With 60_000 byte budget, run_1 and run_size_a are pruned, leaving run_2 + run_size_b (~54.4 KB <= 60 KB).
        val sizeReport = repo.enforceRetentionPolicy(
            activeRunIds = setOf("run_2"),
            maxRetainedRunsOverride = 10,
            maxTotalBytesOverride = 60_000L
        )
        assertEquals(listOf("run_1", "run_size_a"), sizeReport.deletedRunIds)
        assertNotNull(repo.loadRun("run_2"), "Active runId must never be pruned even under size budget")
        assertNotNull(repo.loadRun("run_size_b"), "Newest run fitting within remaining budget should survive")
        assertNull(repo.loadRun("run_1"))
        assertNull(repo.loadRun("run_size_a"))
    }

    @Test
    fun testTransientModeSuppressesDiskWritesAndReads() = runTest {
        val persistence = TestSettingsPersistence(tempRoot, isTransient = true)
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val scratchManager = ScratchDiskManager(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            customFallbackDirProvider = { tempRoot.absolutePath }
        )
        val repo = FlowRunRepository(
            settingsRepository = settingsRepo,
            scratchDiskManager = scratchManager,
            sandboxCleanupManager = SandboxCleanupManager(),
            settingsPersistence = persistence,
            scope = backgroundScope,
            saveDebounceMs = 0L
        )

        val run = createSampleRun("run_transient")
        repo.saveRun(run)
        repo.saveCheckpointNow(run)
        repo.scheduleCheckpointSave(run)
        repo.flush()

        assertFalse(File(tempRoot, "flow_runs/run_transient").exists())
        assertNull(repo.loadRun("run_transient"))
        assertTrue(repo.listRunSummaries().isEmpty())

        // Pre-existing run on disk must NOT be deleted when repository is in transient mode
        val existingRunDir = File(tempRoot, "flow_runs/preexisting_run").apply { mkdirs() }
        val existingArtifact = File(existingRunDir, "artifacts/node_1_a1/out.txt").apply {
            parentFile.mkdirs()
            writeText("keep-in-transient-mode")
        }
        assertTrue(repo.deleteArtifactPath(tempRoot.absolutePath, "preexisting_run", "artifacts/node_1_a1/out.txt"))
        assertTrue(repo.deleteRun("preexisting_run"))
        assertTrue(existingArtifact.exists(), "Transient mode must suppress deleteArtifactPath and deleteRun")
    }

    @Test
    fun testRealOsFileLockRoutesToSandboxCleanupManagerAndCleansAfterUnlock() = runTest {
        if (!FileUtils.isWindows) return@runTest

        val persistence = TestSettingsPersistence(tempRoot)
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val scratchManager = ScratchDiskManager(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            customFallbackDirProvider = { tempRoot.absolutePath }
        )
        val cleanupManager = SandboxCleanupManager()
        val repo = FlowRunRepository(
            settingsRepository = settingsRepo,
            scratchDiskManager = scratchManager,
            sandboxCleanupManager = cleanupManager,
            scope = backgroundScope,
            saveDebounceMs = 0L
        )

        val run = createSampleRun("run_real_os_lock")
        repo.saveRun(run)
        val artifactDir = repo.createNodeArtifactDir(tempRoot.absolutePath, "run_real_os_lock", 1L, 1)
        val lockedFile = File(artifactDir, "locked.bin").apply { writeBytes(ByteArray(128) { 7 }) }
        val runDir = repo.resolveRunDir(tempRoot.absolutePath, "run_real_os_lock")

        val noShareDelete = runCatching {
            val enumClass = Class.forName("com.sun.nio.file.ExtendedOpenOption")
            @Suppress("UNCHECKED_CAST")
            java.lang.Enum.valueOf(enumClass as Class<out Enum<*>>, "NOSHARE_DELETE") as OpenOption
        }.getOrNull() ?: return@runTest

        FileChannel.open(
            lockedFile.toPath(),
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
            noShareDelete
        ).use { channel ->
            channel.lock().use {
                val deletedWhileLocked = repo.deleteRun("run_real_os_lock")
                assertFalse(deletedWhileLocked, "Windows OS-locked file must cause deleteRun to fail and defer cleanup")
                assertTrue(runDir.exists())
            }
        }

        // After releasing the real OS lock, SandboxCleanupManager must clean the deferred run directory
        cleanupManager.cleanOrphanSandboxes(scratchManager, activeJobIds = emptySet())
        assertFalse(runDir.exists(), "Deferred run directory must be cleaned once OS lock is released")
    }

    @Test
    fun testEdgeCasesTamperedRunIdNullCheckpointCleanupDuplicateSpillsPoisonPillIsolationAndConcurrency() = runTest {
        val persistence = TestSettingsPersistence(tempRoot)
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val scratchManager = ScratchDiskManager(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            customFallbackDirProvider = { tempRoot.absolutePath }
        )
        val fixedEpoch = 1_750_000_999_000L
        val repo = FlowRunRepository(
            settingsRepository = settingsRepo,
            scratchDiskManager = scratchManager,
            sandboxCleanupManager = SandboxCleanupManager(),
            scope = backgroundScope,
            saveDebounceMs = 50L,
            clockEpochMs = { fixedEpoch }
        )

        // 1. Tampered run.json with mismatched/traversal runId is quarantined without breaking list/GC
        val victimRun = createSampleRun("run_victim")
        val tamperedDirRun = createSampleRun("run_dir_tampered")
        repo.saveRun(victimRun)
        repo.saveRun(tamperedDirRun)
        val tamperedDir = repo.resolveRunDir(tempRoot.absolutePath, "run_dir_tampered")
        val tamperedMetaFile = File(tamperedDir, FlowRunRepository.RUN_METADATA_FILE_NAME)
        tamperedMetaFile.writeText(tamperedMetaFile.readText().replace("run_dir_tampered", "run_victim"))

        val summaries = repo.listRunSummaries()
        assertEquals(listOf("run_victim"), summaries.map { it.runId })
        assertTrue(File(tamperedDir, "run.corrupt.$fixedEpoch.bak").exists())

        // 2. Saving checkpoint = null deletes stale checkpoint.json
        repo.saveRun(victimRun.copy(checkpoint = null))
        assertNull(repo.loadRun("run_victim")?.checkpoint)
        assertFalse(File(repo.resolveRunDir(tempRoot.absolutePath, "run_victim"), FlowRunRepository.CHECKPOINT_FILE_NAME).exists())

        // 3. Duplicate >64 KiB computedValues for same port & 150-char portId round-trip cleanly; escaping SpillRef rejected
        val largeA = "A".repeat(70 * 1024)
        val largeB = "B".repeat(70 * 1024)
        val longPortId = "port_" + "x".repeat(150)
        val dupRun = createSampleRun(
            runId = "run_dup_spill",
            checkpoint = FlowRunCheckpoint(
                executedNodeIds = setOf(1L, 2L),
                activeNodes = setOf(1L, 2L),
                computedValues = listOf(
                    ComputedPortValue(2L, "dup_port", ComputedValuePayload.Inline(JsonPrimitive(largeA))),
                    ComputedPortValue(2L, "dup_port", ComputedValuePayload.Inline(JsonPrimitive(largeB))),
                    ComputedPortValue(2L, longPortId, ComputedValuePayload.Inline(JsonPrimitive(largeA)))
                )
            )
        )
        repo.saveRun(dupRun)
        val loadedDup = assertNotNull(repo.loadRun("run_dup_spill"))
        assertEquals(JsonPrimitive(largeB), loadedDup.checkpoint?.getComputedInlineValue(2L, "dup_port"))
        assertEquals(JsonPrimitive(largeA), loadedDup.checkpoint?.getComputedInlineValue(2L, longPortId))

        assertFailsWith<SecurityException> {
            repo.saveRun(
                createSampleRun(
                    runId = "run_bad_spill_ref",
                    checkpoint = FlowRunCheckpoint(
                        computedValues = listOf(
                            ComputedPortValue(1L, "out", ComputedValuePayload.SpillRef("run.json", 12L))
                        )
                    )
                )
            )
        }

        // 4. scheduleCheckpointSave eagerly validates runId; failing queued entry does NOT starve healthy runs
        assertFailsWith<IllegalArgumentException> {
            repo.scheduleCheckpointSave(createSampleRun("../bad_id"))
        }
        val badScratchRun = createSampleRun("run_bad_scratch").copy(
            scratchRoot = File(tempRoot, "file_not_dir").apply { writeText("not a dir") }.absolutePath
        )
        val healthyQueuedRun = createSampleRun("run_healthy_after_bad")
        repo.scheduleCheckpointSave(badScratchRun)
        repo.scheduleCheckpointSave(healthyQueuedRun)
        repo.flush()
        assertNotNull(repo.loadRun("run_healthy_after_bad"), "Healthy queued run must persist even if another queued run failed")

        // 5. setPinned stays consistent with pending debounced save + parallel stress across coroutines
        val stressRun = createSampleRun("run_concurrent_stress")
        repo.saveRun(stressRun)
        repo.scheduleCheckpointSave(stressRun.copy(updatedAt = Instant.fromEpochMilliseconds(1_750_000_050_000L)))
        val pinned = assertNotNull(repo.setPinned("run_concurrent_stress", pinned = true))
        assertTrue(pinned.pinned)
        repo.flush()
        assertEquals(true, repo.loadRun("run_concurrent_stress")?.pinned, "Pending debounced flush must not revert setPinned")

        (1..8).map { idx ->
            async {
                val updated = stressRun.copy(
                    pinned = true,
                    updatedAt = Instant.fromEpochMilliseconds(1_750_000_100_000L + idx)
                )
                if (idx % 2 == 0) {
                    repo.scheduleCheckpointSave(updated)
                } else {
                    repo.saveCheckpointNow(updated)
                }
            }
        }.awaitAll()
        repo.flush()
        assertNotNull(repo.loadRun("run_concurrent_stress"))
    }
}
