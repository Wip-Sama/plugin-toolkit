package org.wip.plugintoolkit.features.flows.logic

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FlowTransferServiceTest {

    @Test
    fun testExportImportZipAndBase64WithTransitiveSubflows() {
        val childFlow = Flow(name = "ChildFlow")
        val parentFlow = Flow(
            name = "ParentFlow",
            nodes = listOf(
                Node.SubFlowNode(
                    id = 1L,
                    position = Offset(0f, 0f),
                    flowName = "ChildFlow",
                    inputs = emptyList(),
                    outputs = emptyList()
                )
            )
        )
        val repo = mockk<FlowRepository>(relaxed = true)
        every { repo.flows } returns MutableStateFlow(listOf(parentFlow, childFlow))

        val service = FlowTransferService(repo)
        val zipBytes = service.exportFlowToZipBytes("ParentFlow", includeSubflows = true).getOrThrow()
        val parsedFromZip = service.parseFlowsFromBytes(zipBytes, "ParentFlow.zip")
        assertEquals(setOf("ParentFlow", "ChildFlow"), parsedFromZip.map { it.name }.toSet())

        val b64 = service.exportFlowToBase64("ParentFlow", includeSubflows = true).getOrThrow()
        val parsedFromB64 = service.parseFlowsFromBase64(b64).getOrThrow()
        assertEquals(setOf("ParentFlow", "ChildFlow"), parsedFromB64.map { it.name }.toSet())
    }

    @Test
    fun testConflictDetectionPoliciesAndSubflowRenameRewrite() {
        val existingChild = Flow(name = "ChildFlow")
        val existingParent = Flow(name = "ParentFlow")
        val incomingChild = Flow(name = "ChildFlow", description = "v2")
        val incomingParent = Flow(
            name = "ParentFlow",
            nodes = listOf(
                Node.SubFlowNode(
                    id = 1L,
                    position = Offset(0f, 0f),
                    flowName = "ChildFlow",
                    inputs = emptyList(),
                    outputs = emptyList()
                )
            )
        )
        val repo = mockk<FlowRepository>(relaxed = true)
        every { repo.flows } returns MutableStateFlow(listOf(existingParent, existingChild))
        val service = FlowTransferService(repo)

        val conflicts = service.detectConflicts(listOf(incomingParent, incomingChild))
        assertEquals(listOf("ParentFlow", "ChildFlow"), conflicts)

        assertTrue(service.importFlows(listOf(incomingParent, incomingChild), FlowConflictPolicy.FAIL).isFailure)

        val result = service.importFlows(listOf(incomingParent, incomingChild), FlowConflictPolicy.RENAME).getOrThrow()
        val newChildName = result.renamedMap.getValue("ChildFlow")
        val newParentName = result.renamedMap.getValue("ParentFlow")
        assertEquals(setOf(newChildName, newParentName), result.importedNames.toSet())

        verify {
            repo.saveFlow(match {
                it.name == newParentName &&
                    (it.nodes.first() as Node.SubFlowNode).flowName == newChildName
            })
        }
    }
}
