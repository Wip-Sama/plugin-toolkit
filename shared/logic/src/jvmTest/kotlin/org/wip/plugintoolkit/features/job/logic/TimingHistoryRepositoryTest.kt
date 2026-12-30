package org.wip.plugintoolkit.features.job.logic

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.core.PortableSystemConfig
import org.wip.plugintoolkit.features.job.model.TimingHistoryDocument
import org.wip.plugintoolkit.features.job.model.TimingSample
import org.wip.plugintoolkit.features.settings.logic.JvmSettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.JobSettings
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TimingHistoryRepositoryTest {

    private lateinit var tempDir: File
    private lateinit var repoScope: CoroutineScope
    private val testJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("timing_history_repo_test").toFile()
        repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @AfterTest
    fun tearDown() {
        repoScope.cancel()
        tempDir.deleteRecursively()
    }

    private fun createConfig(): PortableSystemConfig = PortableSystemConfig(tempDir.absolutePath)

    @Test
    fun testAtomicWriteFlushClearAllAndReloadRoundTrip() = runBlocking {
        val config = createConfig()
        val persistence = JvmSettingsPersistence(config)
        val settingsRepo = SettingsRepository(persistence, repoScope)
        val repo = TimingHistoryRepository(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            systemConfig = config,
            scope = repoScope,
            saveDebounceMs = 5_000L // Long debounce to prove flush() persists immediately
        )
        repo.awaitLoaded()

        repo.recordCapabilitySample(
            pluginId = "org.test.p1",
            capabilityName = "resize",
            sample = TimingSample(
                timestampEpochMs = 1_700_000_000_000L,
                durationMs = 1_250L,
                inputBytesTotal = 4_096L,
                inputItemCount = 2,
                optionFingerprint = "fp-abc",
                pluginVersion = "1.2.3"
            )
        )
        repo.recordFlowSample(
            flowName = "ImagePipeline",
            sample = TimingSample(
                timestampEpochMs = 1_700_000_001_000L,
                durationMs = 3_400L,
                inputBytesTotal = 8_192L,
                inputItemCount = 4,
                optionFingerprint = "flow-fp-1",
                nodeDurationsMs = mapOf("2" to 1_250L, "3" to 2_000L)
            )
        )

        repo.flush()

        val historyFile = File(persistence.getJobsDir(), config.TIMING_HISTORY_FILE_NAME)
        assertTrue(historyFile.isFile, "Expected timing_history.json to be written on flush()")
        val raw = Files.readString(historyFile.toPath(), StandardCharsets.UTF_8)
        val decoded = testJson.decodeFromString(TimingHistoryDocument.serializer(), raw)
        assertEquals(TimingHistoryDocument.CURRENT_SCHEMA_VERSION, decoded.schemaVersion)
        assertEquals(1, decoded.capabilities[TimingHistoryRepository.capabilityKey("org.test.p1", "resize")]?.size)
        assertEquals(1, decoded.flows["ImagePipeline"]?.size)

        // Reload in a fresh repository instance
        val reloaded = TimingHistoryRepository(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            systemConfig = config,
            scope = repoScope
        )
        reloaded.awaitLoaded()
        assertEquals(1_250L, reloaded.getCapabilitySamples("org.test.p1", "resize").single().durationMs)
        assertEquals(3_400L, reloaded.getFlowSamples("ImagePipeline").single().durationMs)

        // Clear all persists empty document immediately
        reloaded.clearAll()
        assertTrue(reloaded.getCapabilitySamples("org.test.p1", "resize").isEmpty())
        assertTrue(reloaded.getFlowSamples("ImagePipeline").isEmpty())

        val afterClearRaw = Files.readString(historyFile.toPath(), StandardCharsets.UTF_8)
        val afterClearDoc = testJson.decodeFromString(TimingHistoryDocument.serializer(), afterClearRaw)
        assertTrue(afterClearDoc.capabilities.isEmpty())
        assertTrue(afterClearDoc.flows.isEmpty())
    }

    @Test
    fun testDebounceCoalescesRapidBurstIntoSingleWrite() = runBlocking {
        val config = createConfig()
        val persistence = JvmSettingsPersistence(config)
        val settingsRepo = SettingsRepository(persistence, repoScope)
        val writeCount = AtomicInteger(0)
        val writeCompleted = CompletableDeferred<Unit>()

        val repo = TimingHistoryRepository(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            systemConfig = config,
            scope = repoScope,
            saveDebounceMs = 80L,
            onPersist = {
                writeCount.incrementAndGet()
                writeCompleted.complete(Unit)
            }
        )
        repo.awaitLoaded()

        repeat(20) { idx ->
            repo.recordCapabilitySample(
                pluginId = "org.test.burst",
                capabilityName = "work",
                sample = TimingSample(timestampEpochMs = idx.toLong(), durationMs = 100L + idx)
            )
        }

        writeCompleted.await()
        delay(120L)
        assertEquals(1, writeCount.get(), "Rapid burst of 20 samples should coalesce into a single debounced write")
        assertEquals(20, repo.getCapabilitySamples("org.test.burst", "work").size)
    }

    @Test
    fun testRetentionCapAndDisableSettingAndTransientMode() = runTest {
        val config = createConfig()
        val normalPersistence = JvmSettingsPersistence(config, isTransient = false)
        val settingsRepo = SettingsRepository(normalPersistence, backgroundScope)
        settingsRepo.updateSettings {
            it.copy(
                jobs = JobSettings(
                    enableTimeEstimation = true,
                    maxTimeEstimationSamplesPerTarget = 10
                )
            )
        }

        val repo = TimingHistoryRepository(
            settingsRepository = settingsRepo,
            settingsPersistence = normalPersistence,
            systemConfig = config,
            scope = backgroundScope,
            saveDebounceMs = 10L
        )
        repo.awaitLoaded()

        // Record 15 samples when cap is 10 -> oldest 5 evicted, newest 10 kept
        repeat(15) { i ->
            repo.recordCapabilitySample(
                pluginId = "org.test.cap",
                capabilityName = "op",
                sample = TimingSample(timestampEpochMs = i.toLong(), durationMs = (i + 1) * 10L)
            )
        }
        val samples = repo.getCapabilitySamples("org.test.cap", "op")
        assertEquals(10, samples.size)
        assertEquals(60L, samples.first().durationMs)
        assertEquals(150L, samples.last().durationMs)

        // Disable estimation -> new samples ignored
        settingsRepo.updateSettings { it.copy(jobs = it.jobs.copy(enableTimeEstimation = false)) }
        repo.recordCapabilitySample(
            pluginId = "org.test.cap",
            capabilityName = "op",
            sample = TimingSample(timestampEpochMs = 999L, durationMs = 9_999L)
        )
        assertEquals(10, repo.getCapabilitySamples("org.test.cap", "op").size)
        assertEquals(150L, repo.getCapabilitySamples("org.test.cap", "op").last().durationMs)

        // Transient / safe-mode suppresses all disk reads and writes
        val transientDir = File(tempDir, "transient_sandbox").apply { mkdirs() }
        val transientConfig = PortableSystemConfig(transientDir.absolutePath)
        val transientPersistence = JvmSettingsPersistence(transientConfig, isTransient = true)
        val transientSettingsRepo = SettingsRepository(transientPersistence, backgroundScope)
        val transientRepo = TimingHistoryRepository(
            settingsRepository = transientSettingsRepo,
            settingsPersistence = transientPersistence,
            systemConfig = transientConfig,
            scope = backgroundScope,
            saveDebounceMs = 10L
        )
        transientRepo.awaitLoaded()
        transientRepo.recordCapabilitySample(
            pluginId = "org.test.safe",
            capabilityName = "op",
            sample = TimingSample(timestampEpochMs = 1L, durationMs = 50L)
        )
        transientRepo.flush()
        val transientHistoryFile = File(
            "${transientConfig.getAppDataDir()}/${transientConfig.JOBS_DIR_NAME}/${transientConfig.TIMING_HISTORY_FILE_NAME}"
        )
        assertFalse(transientHistoryFile.exists(), "Transient/safe-mode runtime must never write timing_history.json")
    }

    @Test
    fun testCorruptAndUnsupportedSchemaFilesAreQuarantinedToBak() = runBlocking {
        val config = createConfig()
        val persistence = JvmSettingsPersistence(config)
        val settingsRepo = SettingsRepository(persistence, repoScope)
        val jobsDir = File(persistence.getJobsDir())
        val historyFile = File(jobsDir, config.TIMING_HISTORY_FILE_NAME)

        // 1. Corrupt invalid JSON
        Files.writeString(historyFile.toPath(), "{ not valid json !!!", StandardCharsets.UTF_8)
        val fixedEpoch = 1_712_345_678_901L
        val repo1 = TimingHistoryRepository(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            systemConfig = config,
            scope = repoScope,
            clockEpochMs = { fixedEpoch }
        )
        repo1.awaitLoaded()

        val quarantined1 = File(jobsDir, "timing_history.corrupt.$fixedEpoch.bak")
        assertTrue(quarantined1.isFile, "Expected corrupt timing_history.json to be quarantined to ${quarantined1.name}")
        assertFalse(historyFile.exists(), "Original corrupt timing_history.json should have been moved away")
        assertTrue(repo1.history.value.capabilities.isEmpty())
        assertTrue(repo1.history.value.flows.isEmpty())

        // Subsequent writes succeed cleanly
        repo1.recordFlowSample("RecoveredFlow", TimingSample(timestampEpochMs = 10L, durationMs = 200L))
        repo1.flush()
        assertTrue(historyFile.isFile)

        // 2. Unsupported future schemaVersion
        Files.writeString(historyFile.toPath(), """{"schemaVersion":99,"capabilities":{},"flows":{}}""", StandardCharsets.UTF_8)
        val fixedEpoch2 = 1_712_345_999_999L
        val repo2 = TimingHistoryRepository(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            systemConfig = config,
            scope = repoScope,
            clockEpochMs = { fixedEpoch2 }
        )
        repo2.awaitLoaded()
        val quarantined2 = File(jobsDir, "timing_history.corrupt.$fixedEpoch2.bak")
        assertTrue(quarantined2.isFile, "Expected unsupported schemaVersion file to be quarantined")
        assertTrue(repo2.history.value.flows.isEmpty())
    }

    @Test
    fun testPendingMutationsBeforeInitialLoadAreReplayed() = runBlocking {
        val jobsDir = File(tempDir, "pending_jobs").apply { mkdirs() }
        val releaseLoad = CompletableDeferred<Unit>()
        val slowPersistence = object : SettingsPersistence {
            override suspend fun load(): AppSettings {
                releaseLoad.await()
                return AppSettings()
            }
            override suspend fun save(settings: AppSettings) {}
            override fun getSettingsDir(): String = tempDir.absolutePath
            override fun getJobsDir(): String = jobsDir.absolutePath
            override fun openLogFolder() {}
            override fun openLatestLog() {}
        }
        val config = createConfig()
        val existingFile = File(jobsDir, config.TIMING_HISTORY_FILE_NAME)
        val existingDoc = TimingHistoryDocument(
            capabilities = mapOf(
                TimingHistoryRepository.capabilityKey("org.test", "existing") to listOf(
                    TimingSample(timestampEpochMs = 1L, durationMs = 50L)
                )
            )
        )
        Files.writeString(
            existingFile.toPath(),
            testJson.encodeToString(TimingHistoryDocument.serializer(), existingDoc),
            StandardCharsets.UTF_8
        )

        val settingsRepo = SettingsRepository(slowPersistence, repoScope)
        val repo = TimingHistoryRepository(
            settingsRepository = settingsRepo,
            settingsPersistence = slowPersistence,
            systemConfig = config,
            scope = repoScope,
            saveDebounceMs = 50L
        )
        // Deterministically record while repo is still blocked in TimingLoadState.Loading
        assertFalse(repo.isLoaded.value, "Repo must still be loading before releaseLoad completes")
        repo.recordCapabilitySample(
            pluginId = "org.test",
            capabilityName = "early",
            sample = TimingSample(timestampEpochMs = 2L, durationMs = 75L)
        )
        releaseLoad.complete(Unit)
        withTimeout(5_000L) {
            repo.awaitLoaded()
            repo.flush()
        }

        assertEquals(1, repo.getCapabilitySamples("org.test", "existing").size)
        assertEquals(1, repo.getCapabilitySamples("org.test", "early").size)
    }

    @Test
    fun testInitialLoadWaitsForSettingsAndPreservesConfiguredCapAboveDefault() = runBlocking {
        val jobsDir = File(tempDir, "high_cap_jobs").apply { mkdirs() }
        val releaseSettings = CompletableDeferred<Unit>()
        val persistence = object : SettingsPersistence {
            override suspend fun load(): AppSettings {
                releaseSettings.await()
                return AppSettings(
                    jobs = JobSettings(
                        enableTimeEstimation = true,
                        maxTimeEstimationSamplesPerTarget = 120
                    )
                )
            }
            override suspend fun save(settings: AppSettings) {}
            override fun getSettingsDir(): String = tempDir.absolutePath
            override fun getJobsDir(): String = jobsDir.absolutePath
            override fun openLogFolder() {}
            override fun openLatestLog() {}
        }
        val config = createConfig()
        val historyFile = File(jobsDir, config.TIMING_HISTORY_FILE_NAME)
        val eightySamples = (1..80).map { i ->
            TimingSample(timestampEpochMs = i.toLong(), durationMs = i * 10L)
        }
        Files.writeString(
            historyFile.toPath(),
            testJson.encodeToString(
                TimingHistoryDocument.serializer(),
                TimingHistoryDocument(
                    capabilities = mapOf(
                        TimingHistoryRepository.capabilityKey("org.test", "bigHistory") to eightySamples
                    )
                )
            ),
            StandardCharsets.UTF_8
        )

        val settingsRepo = SettingsRepository(persistence, repoScope)
        val repo = TimingHistoryRepository(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            systemConfig = config,
            scope = repoScope
        )
        delay(30L)
        releaseSettings.complete(Unit)
        withTimeout(5_000L) {
            repo.awaitLoaded()
        }

        assertEquals(
            80,
            repo.getCapabilitySamples("org.test", "bigHistory").size,
            "Initial disk load must await SettingsRepository so samples > default(50) are not truncated"
        )
    }

    @Test
    fun testFlushDrainsConcurrentMutationArrivingDuringInFlightWrite() = runBlocking {
        val config = createConfig()
        val persistence = JvmSettingsPersistence(config)
        val settingsRepo = SettingsRepository(persistence, repoScope)

        val firstWriteStarted = CompletableDeferred<Unit>()
        val allowFirstWriteFinish = CompletableDeferred<Unit>()
        val persistedSnapshots = mutableListOf<TimingHistoryDocument>()
        val writeCalls = AtomicInteger(0)

        val repo = TimingHistoryRepository(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            systemConfig = config,
            scope = repoScope,
            saveDebounceMs = 10_000L,
            onPersist = { doc ->
                val callNum = writeCalls.incrementAndGet()
                if (callNum == 1) {
                    firstWriteStarted.complete(Unit)
                    allowFirstWriteFinish.await()
                }
                persistedSnapshots.add(doc)
            }
        )
        repo.awaitLoaded()

        repo.recordCapabilitySample(
            pluginId = "org.test.race",
            capabilityName = "op",
            sample = TimingSample(timestampEpochMs = 1L, durationMs = 100L)
        )
        val flushDeferred = async { repo.flush() }
        withTimeout(5_000L) { firstWriteStarted.await() }

        // Mutation #2 arrives while flush() is mid-flight persisting mutation #1
        repo.recordCapabilitySample(
            pluginId = "org.test.race",
            capabilityName = "op",
            sample = TimingSample(timestampEpochMs = 2L, durationMs = 200L)
        )
        allowFirstWriteFinish.complete(Unit)
        withTimeout(5_000L) { flushDeferred.await() }

        assertEquals(2, writeCalls.get(), "flush() must loop and persist concurrent mutations before returning")
        val finalPersisted = persistedSnapshots.last()
        assertEquals(
            2,
            finalPersisted.capabilities[TimingHistoryRepository.capabilityKey("org.test.race", "op")]?.size
        )
    }
}
