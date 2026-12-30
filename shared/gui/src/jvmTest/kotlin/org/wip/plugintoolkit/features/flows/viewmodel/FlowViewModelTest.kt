package org.wip.plugintoolkit.features.flows.viewmodel

import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.CapabilityContext
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.Requirements
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.notification.NotificationType
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FlowViewModelTest {

    @Test
    fun activeCapabilitiesFiltersOutInteractiveAndReactsToLoadedPluginsWithoutKoin() = runBlocking {
        val flowRepository = mockk<FlowRepository>(relaxed = true)
        val pluginManager = mockk<PluginManager>(relaxed = true)
        val flowsFlow = MutableStateFlow(emptyList<Flow>())
        val installedFlow = MutableStateFlow<List<InstalledPlugin>>(emptyList())
        val loadedFlow = MutableStateFlow<Set<String>>(emptySet())
        val manifest = PluginManifest(
            manifestVersion = "1.0",
            plugin = PluginInfo(id = "p1", name = "P1", version = "1.0.0", description = "Test plugin"),
            requirements = Requirements(minMemoryMb = 0, minExecutionTimeMs = 0, targetAppVersion = "5.0.0"),
            capabilities = listOf(
                Capability(name = "standard_cap", description = "Standard", returnType = DataType.Primitive(PrimitiveType.STRING)),
                Capability(name = "interactive_flag", description = "Interactive", returnType = DataType.Primitive(PrimitiveType.STRING), isInteractive = true),
                Capability(name = "interactive_ctx", description = "InteractiveOnly", returnType = DataType.Primitive(PrimitiveType.STRING), context = CapabilityContext.INTERACTIVE_ONLY)
            )
        )

        every { flowRepository.flows } returns flowsFlow
        every { pluginManager.installedPlugins } returns installedFlow
        every { pluginManager.loadedPlugins } returns loadedFlow
        every { pluginManager.getManifest("p1") } returns manifest

        val vm = FlowViewModel(
            flowRepository = flowRepository,
            pluginManager = pluginManager
        )
        assertTrue(vm.activeCapabilities.value.isEmpty())

        loadedFlow.value = setOf("p1")
        for (i in 1..50) {
            if (vm.activeCapabilities.value.isNotEmpty()) break
            delay(10)
        }
        assertEquals(setOf("standard_cap"), vm.activeCapabilities.value)
    }

    @Test
    fun deleteFlowCancelsRelatedJobsWhenInjectedAndBlocksLockedFlows() = runBlocking {
        val flowRepository = mockk<FlowRepository>(relaxed = true)
        val notificationService = mockk<NotificationService>(relaxed = true)
        val jobManager = mockk<JobManager>(relaxed = true)
        val job = BackgroundJob(
            id = "j1",
            name = "Flow: Demo",
            type = JobType.Flow,
            status = JobStatus.Queued,
            pluginId = "system",
            capabilityName = "Demo"
        )
        every { flowRepository.flows } returns MutableStateFlow(listOf(Flow("Demo")))
        every { flowRepository.isFlowLocked("Locked") } returns true
        every { flowRepository.isFlowLocked("Demo") } returns false
        every { jobManager.jobs } returns MutableStateFlow(listOf(job))

        val vm = FlowViewModel(
            flowRepository = flowRepository,
            notificationService = notificationService,
            jobManager = jobManager
        )

        vm.onEvent(FlowEvent.DeleteFlow("Locked"))
        verify(exactly = 0) { flowRepository.deleteFlow("Locked") }
        verify { notificationService.toast(match<String> { it.contains("Cannot delete flow 'Locked'") }) }

        vm.onEvent(FlowEvent.DeleteFlow("Demo"))
        delay(50)
        coVerify { jobManager.cancelJob("j1", force = true) }
        verify { flowRepository.deleteFlow("Demo") }
    }

    @Test
    fun executeRestartAndResumeFailGracefullyWithoutJobManager() = runBlocking {
        val flowRepository = mockk<FlowRepository>(relaxed = true)
        val notificationService = mockk<NotificationService>(relaxed = true)
        every { flowRepository.flows } returns MutableStateFlow(emptyList())

        val vm = FlowViewModel(
            flowRepository = flowRepository,
            notificationService = notificationService,
            jobManager = null
        )

        vm.resumeFlow("job-missing")
        vm.executeFlow(Flow("RunMe"), emptyMap())
        vm.restartFlow(Flow("RunMe"), emptyMap())
        delay(50)

        verify {
            notificationService.notify(
                title = "Flow Execution Failed",
                message = match { it.contains("JobManager is not configured") },
                type = NotificationType.Error
            )
        }
    }

    @Test
    fun basicCrudEventsDelegateToFlowRepository() {
        val flowRepository = mockk<FlowRepository>(relaxed = true)
        every { flowRepository.flows } returns MutableStateFlow(emptyList())
        val vm = FlowViewModel(flowRepository = flowRepository)

        vm.onEvent(FlowEvent.SelectFlow("F1"))
        assertEquals("F1", vm.state.value.selectedFlowId)

        vm.onEvent(FlowEvent.CreateFlow("F2"))
        verify { flowRepository.saveFlow(Flow("F2")) }

        vm.onEvent(FlowEvent.RenameFlow("F2", "F3"))
        verify { flowRepository.renameFlow("F2", "F3") }

        vm.onEvent(FlowEvent.UpdateFlowMetadata("F3", "2.0.0", "Desc"))
        verify { flowRepository.updateFlowMetadata("F3", "2.0.0", "Desc") }

        vm.updateFlowMaxConcurrency("F3", 4)
        verify { flowRepository.updateFlowMaxConcurrency("F3", 4) }
    }
}
