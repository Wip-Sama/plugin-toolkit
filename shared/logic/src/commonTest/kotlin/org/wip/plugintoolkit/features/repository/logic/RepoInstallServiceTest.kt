package org.wip.plugintoolkit.features.repository.logic

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.features.flows.logic.FlowConflictPolicy
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.logic.FlowTransferService
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import org.wip.plugintoolkit.features.repository.model.ExtensionFlow
import org.wip.plugintoolkit.features.repository.model.ExtensionPlugin
import org.wip.plugintoolkit.features.repository.model.ExtensionRepo
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RepoInstallServiceTest {

    @Test
    fun testDetectConflictsAndAlternateRepoUpdates() {
        val repoA = ExtensionRepo(name = "Repo A", url = "https://a.example/index.json")
        val repoB = ExtensionRepo(name = "Repo B", url = "https://b.example/index.json")
        val pluginA = ExtensionPlugin(name = "Demo", fileName = "demo.jar", pkg = "org.test.demo", version = "1.0.0", repoUrl = repoA.url)
        val pluginB = ExtensionPlugin(name = "Demo", fileName = "demo.jar", pkg = "org.test.demo", version = "2.0.0", repoUrl = repoB.url)
        val pluginsMap = mapOf(repoA.url to listOf(pluginA), repoB.url to listOf(pluginB))

        val conflicts = RepoInstallService.detectPackageConflicts(pluginsMap, listOf(repoA, repoB))
        assertEquals(2, conflicts["org.test.demo"]?.size)

        val installed = listOf(
            InstalledPlugin(pkg = "org.test.demo", name = "Demo", version = "1.0.0", installPath = "/tmp", repoUrl = repoA.url)
        )
        val altUpdates = RepoInstallService.detectAlternateRepoUpdates(
            installed = installed,
            pluginsMap = pluginsMap,
            repos = listOf(repoA, repoB),
            overrides = emptyMap()
        )
        assertEquals("2.0.0", altUpdates["org.test.demo"]?.newerVersion)
        assertEquals(repoB.url, altUpdates["org.test.demo"]?.repo?.url)

        val overriddenUpdates = RepoInstallService.detectAlternateRepoUpdates(
            installed = installed,
            pluginsMap = pluginsMap,
            repos = listOf(repoA, repoB),
            overrides = mapOf("org.test.demo" to repoB.url)
        )
        assertTrue(overriddenUpdates.isEmpty())
    }

    @Test
    fun testComputeLockedPluginsAcrossCapabilityAndSubflowJobs() {
        val childFlow = Flow(
            name = "Child",
            nodes = listOf(
                Node.CapabilityNode(
                    id = 2L,
                    position = Offset(0f, 0f),
                    pluginInfo = org.wip.plugintoolkit.api.PluginInfo("org.test.child", "C", "1.0", ""),
                    capability = org.wip.plugintoolkit.api.Capability(
                        name = "doWork",
                        description = "",
                        returnType = org.wip.plugintoolkit.api.DataType.Primitive(org.wip.plugintoolkit.api.PrimitiveType.UNIT)
                    ),
                    inputs = emptyList(),
                    outputs = emptyList()
                )
            )
        )
        val rootFlow = Flow(
            name = "Root",
            nodes = listOf(
                Node.SubFlowNode(
                    id = 1L,
                    position = Offset(0f, 0f),
                    flowName = "Child",
                    inputs = emptyList(),
                    outputs = emptyList()
                )
            )
        )
        val jobs = listOf(
            BackgroundJob(id = "j1", name = "Cap", type = JobType.Capability, status = JobStatus.Running, pluginId = "org.test.direct", capabilityName = "c", parameters = emptyMap()),
            BackgroundJob(id = "j2", name = "Flow", type = JobType.Flow, status = JobStatus.Queued, pluginId = "system", capabilityName = "Root", parameters = emptyMap())
        )
        val locked = RepoInstallService.computeLockedPlugins(jobs, listOf(rootFlow, childFlow))
        assertEquals(setOf("org.test.direct", "org.test.child"), locked)
    }

    @Test
    fun testInstallRemoteFlowResolvesSubflowsWithCycleGuard() = runTest {
        val json = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }
        val repoUrl = "https://repo.example/index.json"
        val repo = ExtensionRepo(name = "R", url = repoUrl, flowsFolder = "flows")

        val extParent = ExtensionFlow(name = "Parent", fileName = "parent.json", version = "1.0", repoUrl = repoUrl)
        val extChild = ExtensionFlow(name = "Child", fileName = "child.json", version = "1.0", repoUrl = repoUrl)

        val parentFlow = Flow(
            name = "Parent",
            nodes = listOf(
                Node.SubFlowNode(
                    id = 1L,
                    position = Offset(0f, 0f),
                    flowName = "Child",
                    inputs = emptyList(),
                    outputs = emptyList()
                )
            )
        )
        val childFlow = Flow(
            name = "Child",
            nodes = listOf(
                Node.SubFlowNode(
                    id = 2L,
                    position = Offset(0f, 0f),
                    flowName = "Parent",
                    inputs = emptyList(),
                    outputs = emptyList()
                )
            )
        )

        val repoManager = mockk<RepoManager>(relaxed = true)
        every { repoManager.repositories } returns MutableStateFlow(listOf(repo))
        every { repoManager.flows } returns MutableStateFlow(mapOf(repoUrl to listOf(extParent, extChild)))
        coEvery { repoManager.fetchBytes("https://repo.example/flows/parent.json") } returns json.encodeToString(Flow.serializer(), parentFlow).encodeToByteArray()
        coEvery { repoManager.fetchBytes("https://repo.example/flows/child.json") } returns json.encodeToString(Flow.serializer(), childFlow).encodeToByteArray()

        val flowRepo = mockk<FlowRepository>(relaxed = true)
        every { flowRepo.flows } returns MutableStateFlow(emptyList())
        val transferService = FlowTransferService(flowRepo, json)
        val pluginManager = mockk<PluginManager>(relaxed = true)
        val settingsRepo = mockk<SettingsRepository>(relaxed = true)

        val service = RepoInstallService(repoManager, pluginManager, flowRepo, transferService, settingsRepo, json)
        val installed = service.installRemoteFlow(extParent, FlowConflictPolicy.KEEP_IMPORTED).getOrThrow()
        assertEquals(setOf("Parent", "Child"), installed.map { it.name }.toSet())
    }
}
