package org.wip.plugintoolkit.features.plugin.logic

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.wip.plugintoolkit.api.DataProcessor
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.Requirements
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PluginManagerTest {

    private fun fakeEntry(id: String): PluginEntry {
        val manifest = PluginManifest(
            manifestVersion = "1.0",
            plugin = PluginInfo(id = id, name = "Plugin $id", version = "1.0.0", description = "Test"),
            requirements = Requirements(minMemoryMb = 64, minExecutionTimeMs = 1000),
            capabilities = emptyList()
        )
        return object : PluginEntry {
            override fun getManifest(): Result<PluginManifest> = Result.success(manifest)
            override fun getProcessor(): Result<DataProcessor> = Result.failure(UnsupportedOperationException())
            override fun setDebug(isDebug: Boolean) {}
        }
    }

    private fun failingManifestEntry(): PluginEntry = object : PluginEntry {
        override fun getManifest(): Result<PluginManifest> = Result.failure(IllegalStateException("broken manifest"))
        override fun getProcessor(): Result<DataProcessor> = Result.failure(UnsupportedOperationException())
        override fun setDebug(isDebug: Boolean) {}
    }

    @Test
    fun testLoadedPluginEntriesInitializesAndSyncsReactively() = runTest {
        val entryInit = fakeEntry("org.test.init")
        val entryA = fakeEntry("org.test.a")
        val entryB = fakeEntry("org.test.b")
        val catalog = mutableMapOf(
            "org.test.init" to entryInit,
            "org.test.a" to entryA,
            "org.test.b" to entryB
        )

        val loadedIdsFlow = MutableStateFlow(setOf("org.test.init"))
        val registry = mockk<PluginRegistry>(relaxed = true)
        val lifecycleManager = mockk<PluginLifecycleManager>(relaxed = true)
        val coordinator = mockk<PluginLifecycleCoordinator>(relaxed = true)
        every { lifecycleManager.loadedPlugins } returns loadedIdsFlow

        val manager = PluginManager(
            registry = registry,
            lifecycleManager = lifecycleManager,
            coordinator = coordinator,
            scope = backgroundScope,
            entryResolver = { ids -> ids.mapNotNull { catalog[it] } }
        )

        assertEquals(listOf(entryInit), manager.loadedPluginEntries.value)
        assertSame(entryInit, manager.getLoadedPluginEntry("org.test.init"))
        assertNull(manager.getLoadedPluginEntry("org.test.missing"))

        loadedIdsFlow.value = setOf("org.test.a", "org.test.b")
        runCurrent()
        assertEquals(setOf("org.test.a", "org.test.b"), manager.loadedPluginEntries.value.map { it.getManifest().getOrThrow().plugin.id }.toSet())
        assertSame(entryA, manager.getLoadedPluginEntry("org.test.a"))
        assertNull(manager.getLoadedPluginEntry("org.test.init"))

        loadedIdsFlow.value = setOf("org.test.b")
        runCurrent()
        assertEquals(listOf(entryB), manager.loadedPluginEntries.value)

        loadedIdsFlow.value = emptySet()
        runCurrent()
        assertTrue(manager.loadedPluginEntries.value.isEmpty())
    }

    @Test
    fun testLifecycleOperationsRefreshLoadedPluginEntriesWithoutDispatcherRace() = runTest(StandardTestDispatcher()) {
        val entryV1 = fakeEntry("org.test.live")
        val entryV2 = fakeEntry("org.test.live")
        var currentEntry = entryV1
        val loadedIdsFlow = MutableStateFlow<Set<String>>(emptySet())

        val registry = mockk<PluginRegistry>(relaxed = true)
        val lifecycleManager = mockk<PluginLifecycleManager>(relaxed = true)
        val coordinator = mockk<PluginLifecycleCoordinator>(relaxed = true)
        every { lifecycleManager.loadedPlugins } returns loadedIdsFlow

        coEvery { coordinator.loadPlugin("org.test.live") } answers {
            loadedIdsFlow.value = setOf("org.test.live")
            Result.success(Unit)
        }
        coEvery { coordinator.reloadPlugin("org.test.live") } answers {
            currentEntry = entryV2
            loadedIdsFlow.value = setOf("org.test.live")
        }
        coEvery { coordinator.unloadPlugin("org.test.live") } answers {
            loadedIdsFlow.value = emptySet()
        }

        val manager = PluginManager(
            registry = registry,
            lifecycleManager = lifecycleManager,
            coordinator = coordinator,
            scope = backgroundScope,
            entryResolver = { ids -> if ("org.test.live" in ids) listOf(currentEntry) else emptyList() }
        )

        assertTrue(manager.loadedPluginEntries.value.isEmpty())

        assertTrue(manager.loadPlugin("org.test.live").isSuccess)
        assertEquals(listOf(entryV1), manager.loadedPluginEntries.value)

        manager.reloadPluginAwait("org.test.live")
        assertSame(entryV2, manager.getLoadedPluginEntry("org.test.live"))

        manager.unloadPlugin("org.test.live")
        assertTrue(manager.loadedPluginEntries.value.isEmpty())
        assertNull(manager.getLoadedPluginEntry("org.test.live"))
    }

    @Test
    fun testShutdownClearsEntriesAndStopsSyncJob() = runTest {
        val entry = fakeEntry("org.test.shutdown")
        val loadedIdsFlow = MutableStateFlow(setOf("org.test.shutdown"))
        val registry = mockk<PluginRegistry>(relaxed = true)
        val lifecycleManager = mockk<PluginLifecycleManager>(relaxed = true)
        val coordinator = mockk<PluginLifecycleCoordinator>(relaxed = true)
        every { lifecycleManager.loadedPlugins } returns loadedIdsFlow

        val manager = PluginManager(
            registry = registry,
            lifecycleManager = lifecycleManager,
            coordinator = coordinator,
            scope = backgroundScope,
            entryResolver = { ids -> if ("org.test.shutdown" in ids) listOf(entry) else emptyList() }
        )

        assertEquals(listOf(entry), manager.loadedPluginEntries.value)

        manager.shutdown()
        verify(exactly = 1) { coordinator.shutdown() }
        assertTrue(manager.loadedPluginEntries.value.isEmpty())

        // Subsequent emissions after shutdown must not repopulate entries
        loadedIdsFlow.value = setOf("org.test.after")
        runCurrent()
        assertTrue(manager.loadedPluginEntries.value.isEmpty())
    }

    @Test
    fun testBrokenManifestInLoadedEntriesDoesNotCrashLookup() = runTest {
        val broken = failingManifestEntry()
        val valid = fakeEntry("org.test.valid")
        val loadedIdsFlow = MutableStateFlow(setOf("org.test.broken", "org.test.valid"))
        val registry = mockk<PluginRegistry>(relaxed = true)
        val lifecycleManager = mockk<PluginLifecycleManager>(relaxed = true)
        val coordinator = mockk<PluginLifecycleCoordinator>(relaxed = true)
        every { lifecycleManager.loadedPlugins } returns loadedIdsFlow

        val manager = PluginManager(
            registry = registry,
            lifecycleManager = lifecycleManager,
            coordinator = coordinator,
            scope = backgroundScope,
            entryResolver = { listOf(broken, valid) }
        )

        assertEquals(2, manager.loadedPluginEntries.value.size)
        assertSame(valid, manager.getLoadedPluginEntry("org.test.valid"))
        assertNull(manager.getLoadedPluginEntry("org.test.broken"))
    }
}
