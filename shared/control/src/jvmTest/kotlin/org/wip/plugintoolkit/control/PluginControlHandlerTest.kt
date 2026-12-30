package org.wip.plugintoolkit.control

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.CapabilityContext
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.PluginAction
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.Requirements
import org.wip.plugintoolkit.control.local.JobControlHandler
import org.wip.plugintoolkit.control.local.PluginControlHandler
import org.wip.plugintoolkit.control.model.CapabilityRunRequest
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.TimeEstimationService
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.EstimateConfidence
import org.wip.plugintoolkit.features.job.model.EstimateSource
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.job.model.TimeEstimate
import org.wip.plugintoolkit.features.plugin.logic.CapabilityExecutionService
import org.wip.plugintoolkit.features.plugin.logic.InstalledPluginResult
import org.wip.plugintoolkit.features.plugin.logic.PluginInstaller
import org.wip.plugintoolkit.features.plugin.logic.PluginLifecycleCoordinator
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.logic.PluginRegistry
import org.wip.plugintoolkit.features.plugin.logic.PluginSettingsService
import org.wip.plugintoolkit.features.plugin.logic.PluginSettingsSnapshot
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import org.wip.plugintoolkit.features.plugin.model.PluginSettingsStore
import org.wip.plugintoolkit.features.repository.logic.RepoInstallService
import org.wip.plugintoolkit.features.repository.logic.RepoManager
import org.wip.plugintoolkit.features.repository.model.ExtensionPlugin
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginControlHandlerTest {

    private fun manifest(pkg: String): PluginManifest {
        val cap = Capability(
            name = "runCap",
            description = "Runs work",
            returnType = DataType.Primitive(PrimitiveType.STRING),
            context = CapabilityContext.ANY
        )
        val action = PluginAction(
            name = "Sync",
            description = "Syncs plugin",
            functionName = "syncFn"
        )
        return PluginManifest(
            manifestVersion = "1.0",
            plugin = PluginInfo(id = pkg, name = "Plugin $pkg", version = "1.0.0", description = "desc"),
            requirements = Requirements(minMemoryMb = 128, minExecutionTimeMs = 100),
            capabilities = listOf(cap),
            actions = listOf(action),
            hasSetupHandler = true
        )
    }

    private fun installed(pkg: String, enabled: Boolean = true, compatible: Boolean = true, jarName: String? = "$pkg.jar") =
        InstalledPlugin(
            pkg = pkg,
            name = "Name $pkg",
            version = "1.0.0",
            installPath = "/plugins/$pkg",
            isEnabled = enabled,
            isCompatible = compatible,
            jarFileName = jarName,
            description = "Description for $pkg"
        )

    private class Harness(
        val settingsFlow: MutableStateFlow<AppSettings> = MutableStateFlow(AppSettings()),
        val installedFlow: MutableStateFlow<List<InstalledPlugin>> = MutableStateFlow(emptyList()),
        val loadedFlow: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet()),
        val loadingFlow: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet()),
        val locksFlow: MutableStateFlow<Map<String, Map<String, Boolean>>> = MutableStateFlow(emptyMap()),
        val jobsFlow: MutableStateFlow<List<BackgroundJob>> = MutableStateFlow(emptyList()),
        val endedJobsFlow: MutableStateFlow<List<BackgroundJob>> = MutableStateFlow(emptyList()),
        val remotePluginsFlow: MutableStateFlow<Map<String, List<ExtensionPlugin>>> = MutableStateFlow(emptyMap()),
        val pluginInstaller: PluginInstaller? = null,
        val coordinator: PluginLifecycleCoordinator? = null,
        val timeEstimationService: TimeEstimationService? = null
    ) {
        val settingsRepo: SettingsRepository = mockk(relaxed = true) {
            every { settings } returns settingsFlow
            every { updateSettings(any()) } answers {
                settingsFlow.value = firstArg<(AppSettings) -> AppSettings>()(settingsFlow.value)
            }
            coEvery { flush() } returns Unit
        }
        val pluginManager: PluginManager = mockk(relaxed = true) {
            every { installedPlugins } returns installedFlow
            every { loadedPlugins } returns loadedFlow
            every { loadingPlugins } returns loadingFlow
            every { pluginLocksState } returns locksFlow
            every { getUpdate(any()) } returns null
            every { loadPluginSettings(any()) } returns PluginSettingsStore()
        }
        val pluginRegistry: PluginRegistry = mockk(relaxed = true) {
            every { getDefaultPluginFolder() } returns "/default/plugins"
        }
        val jobManager: JobManager = mockk(relaxed = true) {
            every { jobs } returns jobsFlow
            every { endedJobs } returns endedJobsFlow
            every { jobProgress } returns MutableStateFlow(emptyMap())
        }
        val flowRepo: FlowRepository = mockk(relaxed = true) {
            every { flows } returns MutableStateFlow(emptyList())
        }
        val repoManager: RepoManager = mockk(relaxed = true) {
            every { plugins } returns remotePluginsFlow
        }
        val capabilityService: CapabilityExecutionService = mockk(relaxed = true)
        val pluginSettingsService: PluginSettingsService = mockk(relaxed = true)
        val repoInstallService: RepoInstallService = mockk(relaxed = true) {
            every { computeLockedPlugins(any(), any()) } returns emptySet()
        }
        val jobHandler = JobControlHandler(jobManager, mockk(relaxed = true), mockk(relaxed = true))
        val handler = PluginControlHandler(
            settingsRepository = settingsRepo,
            pluginManager = pluginManager,
            pluginRegistry = pluginRegistry,
            jobManager = jobManager,
            flowRepository = flowRepo,
            repoManager = repoManager,
            capabilityExecutionService = capabilityService,
            pluginSettingsService = pluginSettingsService,
            repoInstallService = repoInstallService,
            jobHandler = jobHandler,
            pluginInstaller = pluginInstaller,
            pluginLifecycleCoordinator = coordinator,
            timeEstimationService = timeEstimationService
        )
    }

    @Test
    fun testInstallLocalPluginUsesDirectIdFromPluginInstaller() = runTest {
        val installer = mockk<PluginInstaller>()
        val coordinator = mockk<PluginLifecycleCoordinator>(relaxed = true)
        val alpha = installed("org.alpha")
        val target = installed("org.target")
        val zebra = installed("org.zebra")
        val targetManifest = manifest("org.target")

        coEvery { installer.installLocalWithResult("/drop/completely-unrelated.jar", "/default/plugins") } returns
            Result.success(InstalledPluginResult("org.target", target, targetManifest))

        val h = Harness(
            installedFlow = MutableStateFlow(listOf(alpha, target, zebra)),
            pluginInstaller = installer,
            coordinator = coordinator
        )

        val summary = h.handler.installLocalPlugin("/drop/completely-unrelated.jar", null)
        assertEquals("org.target", summary.pkg)
        coVerify(exactly = 1) { coordinator.handlePostInstall("org.target", targetManifest) }
        coVerify(exactly = 0) { h.pluginManager.installLocal(any(), any()) }
    }

    @Test
    fun testInstallLocalPluginFallbackAvoidsLastOrNullGuessing() = runTest {
        val alpha = installed("org.alpha")
        val zebra = installed("org.zebra")
        val h = Harness(installedFlow = MutableStateFlow(listOf(alpha, zebra)))
        coEvery { h.pluginManager.installLocal("/tmp/mystery.jar", "/default/plugins") } returns Result.success(Unit)

        // When no new plugin appears and filename matches nothing, fallback must fail instead of returning zebra.
        val ex = assertFailsWith<ToolkitException> {
            h.handler.installLocalPlugin("/tmp/mystery.jar", null)
        }
        assertEquals(ToolkitErrorCode.INTERNAL_ERROR, ex.code)

        // When a single new plugin appears, fallback resolves that exact newly-added entry.
        val added = installed("org.newly.added")
        coEvery { h.pluginManager.installLocal("/tmp/newpkg.jar", "/default/plugins") } coAnswers {
            h.installedFlow.value = listOf(alpha, added, zebra)
            Result.success(Unit)
        }
        val resolved = h.handler.installLocalPlugin("/tmp/newpkg.jar", null)
        assertEquals("org.newly.added", resolved.pkg)
    }

    @Test
    fun testInstallRemotePluginUsesDirectJobId() = runTest {
        val installer = mockk<PluginInstaller>()
        val remote = ExtensionPlugin(name = "Target", fileName = "target.jar", pkg = "org.target", version = "1.0.0", repoUrl = "https://repo")
        val wrongJob = BackgroundJob("install-other", "Other", JobType.PluginInstallation, JobStatus.Queued, pluginId = "org.target", capabilityName = "install")
        val exactJob = BackgroundJob("install-exact", "Exact", JobType.PluginInstallation, JobStatus.Queued, pluginId = "org.target", capabilityName = "install")
        val laterJob = BackgroundJob("install-later", "Later", JobType.PluginInstallation, JobStatus.Queued, pluginId = "org.target", capabilityName = "install")

        coEvery { installer.enqueueRemoteInstallReturningJobId(remote, "/custom") } returns "install-exact"

        val h = Harness(
            remotePluginsFlow = MutableStateFlow(mapOf("https://repo" to listOf(remote))),
            jobsFlow = MutableStateFlow(listOf(wrongJob, exactJob, laterJob)),
            pluginInstaller = installer
        )

        val jobDetail = h.handler.installRemotePlugin("org.target", "https://repo", "/custom")
        assertEquals("install-exact", jobDetail.summary.id)

        val notFound = assertFailsWith<ToolkitException> {
            h.handler.installRemotePlugin("org.missing", null, null)
        }
        assertEquals(ToolkitErrorCode.NOT_FOUND, notFound.code)
    }

    @Test
    fun testReloadAndRescanWireAwaitMethodsOnly() = runTest {
        val p = installed("org.demo")
        val h = Harness(installedFlow = MutableStateFlow(listOf(p)))
        coEvery { h.pluginManager.reloadPluginAwait("org.demo") } returns Unit
        coEvery { h.pluginManager.reloadAllAwait() } returns Unit
        coEvery { h.pluginManager.refreshInstalledPlugins() } returns Unit
        coEvery { h.pluginManager.rescanManagedFoldersAwait() } returns Unit

        val reloaded = h.handler.reloadPlugin("org.demo")
        assertEquals("org.demo", reloaded.pkg)
        assertEquals(1, h.handler.reloadAllPlugins().size)
        assertEquals(1, h.handler.rescanPlugins().size)

        coVerify(exactly = 1) { h.pluginManager.reloadPluginAwait("org.demo") }
        verify(exactly = 0) { h.pluginManager.reloadPlugin(any()) }
        coVerify(exactly = 1) { h.pluginManager.reloadAllAwait() }
        verify(exactly = 0) { h.pluginManager.reloadAll() }
        coVerify(exactly = 1) { h.pluginManager.refreshInstalledPlugins() }
        coVerify(exactly = 1) { h.pluginManager.rescanManagedFoldersAwait() }
        verify(exactly = 0) { h.pluginManager.rescanManagedFolders() }
    }

    @Test
    fun testSetupPluginMatchesDeterministicSetupJobId() = runTest {
        val p = installed("org.demo")
        val targetSetup = BackgroundJob("setup_org.demo", "Setup demo", JobType.Setup, JobStatus.Queued, pluginId = "org.demo", capabilityName = "setup")
        val otherSetup = BackgroundJob("setup_org.other", "Setup other", JobType.Setup, JobStatus.Queued, pluginId = "org.demo", capabilityName = "setup")

        val h = Harness(
            installedFlow = MutableStateFlow(listOf(p)),
            jobsFlow = MutableStateFlow(listOf(targetSetup, otherSetup))
        )
        coEvery { h.pluginManager.enqueueSetupJob("org.demo") } returns Unit
        coEvery { h.pluginManager.rerunSetup("org.demo") } returns Unit

        val enqueued = h.handler.setupPlugin("org.demo", rerun = false)
        assertNotNull(enqueued)
        assertEquals("setup_org.demo", enqueued.summary.id)

        h.jobsFlow.value = emptyList()
        assertNull(h.handler.setupPlugin("org.demo", rerun = true))
        coVerify(exactly = 1) { h.pluginManager.rerunSetup("org.demo") }
    }

    @Test
    fun testPluginQueriesMutationsFoldersSettingsAndCapabilities() = runTest {
        val p1 = installed("org.one", enabled = true, compatible = true)
        val p2 = installed("org.two", enabled = false, compatible = false)
        val m1 = manifest("org.one")
        val cap = m1.capabilities.single()
        val capJob = BackgroundJob("j-cap", "Run", JobType.Capability, JobStatus.Queued, pluginId = "org.one", capabilityName = "runCap")

        val h = Harness(
            installedFlow = MutableStateFlow(listOf(p1, p2)),
            loadedFlow = MutableStateFlow(setOf("org.one")),
            locksFlow = MutableStateFlow(mapOf("org.one" to mapOf("gpu" to true)))
        )
        every { h.pluginManager.getManifest("org.one") } returns m1
        every { h.pluginManager.getManifest("org.two") } returns null
        coEvery { h.pluginManager.uninstall("org.two") } returns Result.success(Unit)
        coEvery { h.pluginManager.updateLocal("org.one", "/tmp/new.jar") } returns Result.success(Unit)
        coEvery { h.pluginManager.setEnabled("org.one", false) } returns Result.success(Unit)
        coEvery { h.pluginManager.loadPlugin("org.one") } returns Result.success(Unit)
        coEvery { h.pluginManager.unloadPlugin("org.one") } returns Unit
        coEvery { h.pluginManager.validatePlugin("org.one") } returns Result.success(Unit)
        coEvery { h.pluginManager.refreshLocks("org.one") } returns mapOf("gpu" to false)
        coEvery { h.pluginManager.refreshAllLocks() } returns mapOf("org.one" to mapOf("gpu" to true))
        coEvery { h.pluginManager.removeManagedFolder("/extra") } returns Result.success(Unit)
        coEvery { h.repoInstallService.readPluginChangelog("org.one") } returns "# Changelog"
        every { h.pluginSettingsService.getSettingsSnapshot("org.one", false) } returns
            PluginSettingsSnapshot("org.one", emptyList(), emptyMap(), PluginSettingsStore())
        coEvery { h.pluginSettingsService.setSetting("org.one", "k", "v", true) } returns Result.success(Unit)
        coEvery { h.pluginSettingsService.clearSetting("org.one", "k") } returns Result.success(Unit)
        every { h.capabilityService.resolveInitialParameters("org.one", cap) } returns emptyMap()
        every { h.capabilityService.recomputeAutogeneratedParameters(cap, any(), any()) } returns emptyMap()
        coEvery { h.capabilityService.enqueueCapability("org.one", cap, any(), any(), any(), any()) } returns
            Result.success(capJob)

        assertEquals(listOf("org.one"), h.handler.listPlugins(true, true, false, false, "one").map { it.pkg })
        assertEquals(listOf("org.two"), h.handler.listPlugins(false, false, true, false, null).map { it.pkg })
        assertEquals(1, h.handler.getPluginInfo("org.one", includeManifest = true).capabilitiesCount)
        assertEquals("org.one", h.handler.getPluginManifest("org.one").plugin.id)
        h.handler.uninstallPlugin("org.two")
        h.handler.updatePlugin("org.one", "/tmp/new.jar", "https://alt")
        h.handler.setPluginEnabled("org.one", false)
        h.handler.loadPlugin("org.one")
        h.handler.unloadPlugin("org.one")
        h.handler.validatePlugin("org.one")
        assertEquals(false, h.handler.getPluginLocks("org.one", refresh = true).single().locks["gpu"])
        assertEquals(1, h.handler.getPluginLocks(null, refresh = true).size)
        assertEquals("# Changelog", h.handler.getPluginChangelog("org.one"))
        assertEquals(1, h.handler.listPluginActions("org.one").size)
        h.handler.runPluginAction("org.one", "Sync", emptyMap())
        assertFailsWith<ToolkitException> { h.handler.runPluginAction("org.one", "Missing", emptyMap()) }

        assertFailsWith<ToolkitException> { h.handler.addPluginFolder("   ") }
        assertTrue(h.handler.addPluginFolder("/extra").contains("/extra"))
        h.handler.removePluginFolder("/extra")
        assertEquals("org.one", h.handler.getPluginSettings("org.one", false).pkg)
        assertTrue(h.handler.setPluginSetting("org.one", "k", "v", true).success)
        assertTrue(h.handler.clearPluginSetting("org.one", "k").success)

        assertEquals(1, h.handler.listCapabilities("org.one", CapabilityContext.ANY, "run").size)
        assertEquals("runCap", h.handler.getCapabilityInfo("org.one", "runCap").summary.name)
        assertNotNull(h.handler.getCapabilitySchema("org.one", "runCap"))
        assertEquals("j-cap", h.handler.runCapability(CapabilityRunRequest("org.one", "runCap")).summary.id)
        assertEquals("org.one", h.handler.getCapabilityDefaults("org.one", "runCap").pkg)
        h.handler.setCapabilityDefaults("org.one", "runCap", mapOf("a" to "1"))
        h.handler.setGlobalCapabilityDefaults("org.one", mapOf("g" to JsonPrimitive("x")))
        h.handler.clearCapabilityDefaults("org.one", "runCap", "a")
        h.handler.setCapabilityMaxConcurrency("org.one", "runCap", 2)
    }

    @Test
    fun testCapabilityInfoBaselineEstimateAndEstimateCapability() = runTest {
        val p1 = installed("org.est")
        val m1 = manifest("org.est")
        val cap = m1.capabilities.single()

        val estimator = mockk<TimeEstimationService>()
        every { estimator.estimateCapabilityFromKey("org.est", "runCap") } returns TimeEstimate(
            expectedMs = 1_500L,
            lowerBoundMs = 1_000L,
            upperBoundMs = 2_000L,
            confidence = EstimateConfidence.MEDIUM,
            source = EstimateSource.EXACT_MEDIAN,
            sampleCount = 6
        )
        coEvery {
            estimator.estimateCapability(
                pluginId = "org.est",
                capability = cap,
                parameters = match { it["quality"] == JsonPrimitive("high") },
                manifest = m1
            )
        } returns TimeEstimate(
            expectedMs = 3_200L,
            lowerBoundMs = 2_800L,
            upperBoundMs = 3_600L,
            confidence = EstimateConfidence.HIGH,
            source = EstimateSource.EXACT_REGRESSION,
            sampleCount = 12,
            inputBytesTotal = 2_048L,
            inputItemCount = 2
        )

        val h = Harness(
            installedFlow = MutableStateFlow(listOf(p1)),
            timeEstimationService = estimator
        )
        every { h.pluginManager.getManifest("org.est") } returns m1
        every { h.capabilityService.resolveInitialParameters("org.est", cap) } returns mapOf("quality" to "low")
        every { h.capabilityService.recomputeAutogeneratedParameters(cap, any(), any()) } answers { secondArg() }
        every { h.capabilityService.coerceParameters(cap, any()) } answers {
            secondArg<Map<String, String>>().mapValues { JsonPrimitive(it.value) }
        }

        val info = h.handler.getCapabilityInfo("org.est", "runCap")
        assertEquals(1_500L, info.baselineEstimate?.expectedMs)
        assertEquals(EstimateConfidence.MEDIUM, info.baselineEstimate?.confidence)

        val estimate = h.handler.estimateCapability("org.est", "runCap", mapOf("quality" to "high"))
        assertEquals(3_200L, estimate.expectedMs)
        assertEquals(EstimateConfidence.HIGH, estimate.confidence)
        assertEquals(EstimateSource.EXACT_REGRESSION, estimate.source)
        assertEquals(12, estimate.sampleCount)
        assertEquals(2_048L, estimate.inputBytesTotal)

        // When no estimator is configured, info leaves baselineEstimate null and estimate throws UNSUPPORTED.
        val noEstimatorHarness = Harness(installedFlow = MutableStateFlow(listOf(p1)))
        every { noEstimatorHarness.pluginManager.getManifest("org.est") } returns m1
        assertNull(noEstimatorHarness.handler.getCapabilityInfo("org.est", "runCap").baselineEstimate)
        val unsupported = assertFailsWith<ToolkitException> {
            noEstimatorHarness.handler.estimateCapability("org.est", "runCap")
        }
        assertEquals(ToolkitErrorCode.UNSUPPORTED, unsupported.code)
    }
}
