package org.wip.plugintoolkit.features.settings.logic

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.wip.plugintoolkit.features.repository.model.ExtensionRepo
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.ExtensionSettings
import org.wip.plugintoolkit.features.settings.model.GeneralSettings
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SettingsRepositoryTest {

    private class FakeDelayedSettingsPersistence(
        var settings: AppSettings = AppSettings()
    ) : SettingsPersistence {
        var loadDelayAction: (suspend () -> Unit)? = null
        var saveCallCount = 0

        override suspend fun load(): AppSettings {
            loadDelayAction?.invoke()
            return settings
        }

        override suspend fun save(settings: AppSettings) {
            this.settings = settings
            saveCallCount++
        }

        override fun getSettingsDir(): String = ""
        override fun getJobsDir(): String = ""
        override fun openLogFolder() {}
        override fun openLatestLog() {}
    }

    @Test
    fun testInitialLoad() = runTest {
        val initialSettings = AppSettings(
            extensions = ExtensionSettings(
                repositories = listOf(ExtensionRepo(name = "Initial", url = "https://initial.com"))
            )
        )
        val persistence = FakeDelayedSettingsPersistence(initialSettings)
        val repository = SettingsRepository(persistence, backgroundScope)

        assertFalse(repository.isLoaded.value)
        repository.isLoaded.first { it }
        assertTrue(repository.isLoaded.value)

        assertEquals(1, repository.settings.value.extensions.repositories.size)
        assertEquals("Initial", repository.settings.value.extensions.repositories[0].name)
    }

    @Test
    fun testUpdateSettingsBeforeLoadCompletesPreservesUpdates() = runTest {
        val initialSettings = AppSettings(
            extensions = ExtensionSettings(
                repositories = listOf(ExtensionRepo(name = "Disk Repo", url = "https://disk.com"))
            )
        )
        val persistence = FakeDelayedSettingsPersistence(initialSettings)

        val repository = SettingsRepository(persistence, backgroundScope)

        // Immediately update settings before persistence has loaded
        repository.updateSettings { current ->
            current.copy(
                extensions = current.extensions.copy(
                    repositories = current.extensions.repositories + ExtensionRepo(
                        name = "New Repo",
                        url = "https://new.com"
                    )
                )
            )
        }

        repository.isLoaded.first { it }

        // Both the disk repo and new repo should be present because the update was applied onto loaded settings
        val repos = repository.settings.value.extensions.repositories
        assertEquals(2, repos.size)
        assertEquals("Disk Repo", repos[0].name)
        assertEquals("New Repo", repos[1].name)
    }

    @Test
    fun testMultipleUpdatesBeforeLoadCompletes() = runTest {
        val persistence = FakeDelayedSettingsPersistence(AppSettings())
        val repository = SettingsRepository(persistence, backgroundScope)

        repository.updateSettings { current ->
            current.copy(
                extensions = current.extensions.copy(
                    repositories = listOf(ExtensionRepo(name = "Repo 1", url = "https://1.com"))
                )
            )
        }

        repository.updateSettings { current ->
            current.copy(
                extensions = current.extensions.copy(
                    repositories = current.extensions.repositories + ExtensionRepo(
                        name = "Repo 2",
                        url = "https://2.com"
                    )
                )
            )
        }

        repository.isLoaded.first { it }

        val repos = repository.settings.value.extensions.repositories
        assertEquals(2, repos.size)
        assertEquals("Repo 1", repos[0].name)
        assertEquals("Repo 2", repos[1].name)
    }

    @Test
    fun testLoadFailureStillSetsIsLoadedTrue() = runTest {
        val failingPersistence = object : SettingsPersistence {
            override suspend fun load(): AppSettings = throw IllegalStateException("Simulated disk read corruption")
            override suspend fun save(settings: AppSettings) {}
            override fun getSettingsDir(): String = ""
            override fun getJobsDir(): String = ""
            override fun openLogFolder() {}
            override fun openLatestLog() {}
        }
        val repository = SettingsRepository(failingPersistence, backgroundScope)

        // isLoaded must still become true to prevent startup deadlock
        val loaded = repository.isLoaded.first { it }
        assertTrue(loaded, "isLoaded must become true even when load() fails")
    }

    @Test
    fun testFlushPersistsPendingUpdatesImmediately() = runTest {
        val persistence = FakeDelayedSettingsPersistence(AppSettings())
        val repository = SettingsRepository(persistence, backgroundScope)
        repository.isLoaded.first { it }

        repository.updateSettings { current ->
            current.copy(jobs = current.jobs.copy(maxConcurrentJobs = 6))
        }
        // Without advancing virtual time past the 500ms debounce, flush must persist immediately
        assertEquals(0, persistence.saveCallCount)
        repository.flush()
        assertEquals(1, persistence.saveCallCount)
        assertEquals(6, persistence.settings.jobs.maxConcurrentJobs)
    }

    @Test
    fun testFlushWithNoChangesIsNoOp() = runTest {
        val persistence = FakeDelayedSettingsPersistence(AppSettings())
        val repository = SettingsRepository(persistence, backgroundScope)
        repository.isLoaded.first { it }

        repository.flush()
        assertEquals(0, persistence.saveCallCount)
    }

    @Test
    fun testFlushWhileInitialLoadPendingPersistsQueuedUpdate() = runTest {
        val initial = AppSettings(
            general = GeneralSettings(maxMemoryMb = 4096)
        )
        val persistence = FakeDelayedSettingsPersistence(initial)
        val repository = SettingsRepository(persistence, backgroundScope)

        repository.updateSettings { current ->
            current.copy(general = current.general.copy(singleInstanceLock = false))
        }
        repository.flush()

        assertTrue(repository.isLoaded.value)
        assertEquals(1, persistence.saveCallCount)
        assertEquals(4096, persistence.settings.general.maxMemoryMb)
        assertFalse(persistence.settings.general.singleInstanceLock)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testTransientSaveErrorDoesNotKillAutoSaveCollector() = runTest {
        var failNextSave = true
        var successfulSaves = 0
        var lastSaved = AppSettings()

        val flakyPersistence = object : SettingsPersistence {
            override suspend fun load(): AppSettings = AppSettings()
            override suspend fun save(settings: AppSettings) {
                if (failNextSave) {
                    failNextSave = false
                    throw IOException("Simulated transient disk lock")
                }
                lastSaved = settings
                successfulSaves++
            }
            override fun getSettingsDir(): String = ""
            override fun getJobsDir(): String = ""
            override fun openLogFolder() {}
            override fun openLatestLog() {}
        }

        val repository = SettingsRepository(flakyPersistence, backgroundScope)
        repository.isLoaded.first { it }

        // First update triggers debounced save which fails transiently
        repository.updateSettings { it.copy(jobs = it.jobs.copy(maxConcurrentJobs = 4)) }
        advanceTimeBy(600)
        advanceUntilIdle()
        assertEquals(0, successfulSaves)

        // Second update must still be auto-saved because the collector survived the error
        repository.updateSettings { it.copy(jobs = it.jobs.copy(maxConcurrentJobs = 8)) }
        advanceTimeBy(600)
        advanceUntilIdle()
        assertEquals(1, successfulSaves)
        assertEquals(8, lastSaved.jobs.maxConcurrentJobs)
    }

    @Test
    fun testConcurrentUpdateSettingsPreservesAllUpdatesAtomically() = runBlocking {
        val persistence = FakeDelayedSettingsPersistence(AppSettings())
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repository = SettingsRepository(persistence, repoScope)
            repository.isLoaded.first { it }

            val workers = 8
            val updatesPerWorker = 50
            val jobs = (0 until workers).map { worker ->
                launch(Dispatchers.Default) {
                    repeat(updatesPerWorker) { idx ->
                        val repoName = "repo-$worker-$idx"
                        repository.updateSettings { current ->
                            current.copy(
                                extensions = current.extensions.copy(
                                    repositories = current.extensions.repositories + ExtensionRepo(
                                        name = repoName,
                                        url = "https://example.com/$repoName"
                                    )
                                )
                            )
                        }
                    }
                }
            }
            jobs.joinAll()
            repository.flush()

            val expectedCount = workers * updatesPerWorker
            assertEquals(expectedCount, repository.settings.value.extensions.repositories.size)
            assertEquals(expectedCount, persistence.settings.extensions.repositories.size)
        } finally {
            repoScope.coroutineContext[Job]?.cancel()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testThrowingUpdateDuringLoadingDoesNotPoisonReplayOrAutoSave() = runTest {
        val loadGate = CompletableDeferred<Unit>()
        val persistence = FakeDelayedSettingsPersistence(
            AppSettings(general = GeneralSettings(maxMemoryMb = 2048))
        ).apply {
            loadDelayAction = { loadGate.await() }
        }

        val repository = SettingsRepository(persistence, backgroundScope)
        assertFailsWith<IllegalStateException> {
            repository.updateSettings { throw IllegalStateException("Bad caller lambda") }
        }
        repository.updateSettings { it.copy(jobs = it.jobs.copy(maxConcurrentJobs = 5)) }

        loadGate.complete(Unit)
        repository.isLoaded.first { it }
        advanceTimeBy(600)
        advanceUntilIdle()

        assertEquals(2048, repository.settings.value.general.maxMemoryMb)
        assertEquals(5, repository.settings.value.jobs.maxConcurrentJobs)
        assertEquals(5, persistence.settings.jobs.maxConcurrentJobs)
    }

    @Test
    fun testConcurrentUpdatesRacingWithLoadingToReadyTransitionLoseZeroUpdates() = runBlocking {
        val loadGate = CompletableDeferred<Unit>()
        val persistence = FakeDelayedSettingsPersistence(
            AppSettings(
                extensions = ExtensionSettings(
                    repositories = listOf(ExtensionRepo(name = "disk-0", url = "https://example.com/disk-0"))
                )
            )
        ).apply {
            loadDelayAction = { loadGate.await() }
        }
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repository = SettingsRepository(persistence, repoScope)
            val workers = 6
            val updatesPerWorker = 30

            val writerJobs = (0 until workers).map { worker ->
                launch(Dispatchers.Default) {
                    repeat(updatesPerWorker) { idx ->
                        if (worker == 0 && idx == 5) {
                            loadGate.complete(Unit)
                        }
                        val repoName = "race-$worker-$idx"
                        repository.updateSettings { current ->
                            current.copy(
                                extensions = current.extensions.copy(
                                    repositories = current.extensions.repositories + ExtensionRepo(
                                        name = repoName,
                                        url = "https://example.com/$repoName"
                                    )
                                )
                            )
                        }
                    }
                }
            }
            writerJobs.joinAll()
            loadGate.complete(Unit)
            repository.flush()

            val expectedTotal = 1 + workers * updatesPerWorker
            assertEquals(expectedTotal, repository.settings.value.extensions.repositories.size)
            assertEquals(expectedTotal, persistence.settings.extensions.repositories.size)
            assertTrue(repository.settings.value.extensions.repositories.any { it.name == "disk-0" })
        } finally {
            repoScope.coroutineContext[Job]?.cancel()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testPendingReplayFailureOnLoadedStateDoesNotDiscardDiskSettingsOrOtherPendingUpdates() = runTest {
        val loadGate = CompletableDeferred<Unit>()
        val persistence = FakeDelayedSettingsPersistence(
            AppSettings(general = GeneralSettings(maxMemoryMb = 8192))
        ).apply {
            loadDelayAction = { loadGate.await() }
        }

        val repository = SettingsRepository(persistence, backgroundScope)

        // First lambda succeeds against default AppSettings (maxMemoryMb != 8192), but throws on replay against loaded
        repository.updateSettings { current ->
            if (current.general.maxMemoryMb == 8192) {
                throw IllegalStateException("Replay mismatch")
            }
            current.copy(general = current.general.copy(singleInstanceLock = false))
        }
        // Second lambda is valid on both default and loaded settings
        repository.updateSettings { current ->
            current.copy(jobs = current.jobs.copy(maxConcurrentJobs = 9))
        }

        loadGate.complete(Unit)
        repository.isLoaded.first { it }
        advanceTimeBy(600)
        advanceUntilIdle()

        assertEquals(8192, repository.settings.value.general.maxMemoryMb, "Loaded disk settings must be preserved")
        assertEquals(9, repository.settings.value.jobs.maxConcurrentJobs, "Subsequent pending update must still apply")
        assertEquals(9, persistence.settings.jobs.maxConcurrentJobs)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testNoOpUpdateDoesNotIncrementDirtyVersionOrWriteDisk() = runTest {
        val persistence = FakeDelayedSettingsPersistence(
            AppSettings(general = GeneralSettings(maxMemoryMb = 4096))
        )
        val repository = SettingsRepository(persistence, backgroundScope)
        repository.isLoaded.first { it }

        // Returning the same reference or an equal copy must be a no-op
        repository.updateSettings { it }
        repository.updateSettings { current ->
            current.copy(general = current.general.copy(maxMemoryMb = 4096))
        }
        advanceTimeBy(700)
        advanceUntilIdle()
        assertEquals(0, persistence.saveCallCount, "No-op updates after load must not trigger debounced disk writes")

        repository.flush()
        assertEquals(0, persistence.saveCallCount, "No-op updates must not trigger writes on flush()")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testNoOpUpdateDuringLoadingDoesNotWriteDiskAfterReplay() = runTest {
        val loadGate = CompletableDeferred<Unit>()
        val persistence = FakeDelayedSettingsPersistence(
            AppSettings(general = GeneralSettings(maxMemoryMb = 4096))
        ).apply {
            loadDelayAction = { loadGate.await() }
        }
        val repository = SettingsRepository(persistence, backgroundScope)

        repository.updateSettings { it }
        loadGate.complete(Unit)
        repository.isLoaded.first { it }
        advanceTimeBy(700)
        advanceUntilIdle()
        assertEquals(0, persistence.saveCallCount, "No-op pending replay must not trigger disk writes")
    }

    @Test
    fun testWriteTextAtomicallyReplacesFileCreatesParentsAndRejectsDirectory() {
        val tempRoot = Files.createTempDirectory("write_atomically_test").toFile()
        try {
            val target = File(tempRoot, "nested/dir/data.json")
            writeTextAtomically(target, """{"v":1}""")
            assertTrue(target.isFile)
            assertEquals("""{"v":1}""", target.readText(Charsets.UTF_8))

            writeTextAtomically(target, """{"v":2}""")
            assertEquals("""{"v":2}""", target.readText(Charsets.UTF_8))
            val leftoverTmps = target.parentFile.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
            assertTrue(leftoverTmps.isEmpty(), "Expected no leftover .tmp files, found: $leftoverTmps")

            val directoryTarget = File(tempRoot, "existing_dir").apply { mkdirs() }
            assertFailsWith<IOException> {
                writeTextAtomically(directoryTarget, """{"bad":true}""")
            }
            val dirTmps = tempRoot.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
            assertTrue(dirTmps.isEmpty(), "Expected no leftover .tmp files after directory failure, found: $dirTmps")
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
