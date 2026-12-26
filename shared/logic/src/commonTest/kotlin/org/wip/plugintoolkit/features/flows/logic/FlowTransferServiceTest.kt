package org.wip.plugintoolkit.features.flows.logic

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun testOversizedFlowZipAndBase64RejectedCleanly() {
        val repo = mockk<FlowRepository>(relaxed = true)
        every { repo.flows } returns MutableStateFlow(emptyList())
        val service = FlowTransferService(repo)

        // 11 MiB of highly-compressible ASCII bytes compresses to a few KB in ZIP,
        // exceeding FlowTransferService.MAX_FLOW_IMPORT_UNZIPPED_BYTES (10 MiB).
        val oversizedPayload = ByteArray(11 * 1024 * 1024) { 'A'.code.toByte() }
        val bombZipBytes = FileUtils.zipEntries(mapOf("bomb.json" to oversizedPayload))
        assertTrue(bombZipBytes.size < 100_000, "Bomb ZIP should be small while compressed")

        val zipException = assertFailsWith<IllegalArgumentException> {
            service.parseFlowsFromBytes(bombZipBytes, "bomb.zip")
        }
        assertTrue(
            zipException.message?.contains("exceeds maximum allowed limit", ignoreCase = true) == true,
            "Unexpected error message: ${zipException.message}"
        )

        val b64Bomb = Base64.encode(bombZipBytes)
        val b64Result = service.parseFlowsFromBase64(b64Bomb)
        assertTrue(b64Result.isFailure, "Base64 zip bomb import must fail cleanly")
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun testTooManyEntriesFlowZipRejectedCleanly() {
        val repo = mockk<FlowRepository>(relaxed = true)
        every { repo.flows } returns MutableStateFlow(emptyList())
        val service = FlowTransferService(repo)

        val entries = (1..(FlowTransferService.MAX_FLOW_IMPORT_ENTRIES + 5)).associate { idx ->
            "flow_$idx.json" to """{"name":"flow_$idx"}""".encodeToByteArray()
        }
        val manyEntriesZip = FileUtils.zipEntries(entries)

        val ex = assertFailsWith<IllegalArgumentException> {
            service.parseFlowsFromBytes(manyEntriesZip, "many.zip")
        }
        assertTrue(
            ex.message?.contains("maximum allowed entry count", ignoreCase = true) == true,
            "Unexpected error message: ${ex.message}"
        )

        val b64Result = service.parseFlowsFromBase64(Base64.encode(manyEntriesZip))
        assertTrue(b64Result.isFailure, "Base64 flow ZIP with too many entries must fail cleanly")
    }

    @Test
    fun testOversizedJsonPayloadRejectedCleanly() {
        val repo = mockk<FlowRepository>(relaxed = true)
        every { repo.flows } returns MutableStateFlow(emptyList())
        val service = FlowTransferService(repo)

        val smallLimitBytes = ByteArray(2048) { ' '.code.toByte() }
        assertFailsWith<IllegalArgumentException> {
            service.parseFlowsFromBytes(smallLimitBytes, "huge.json", maxDecompressedSize = 1024L)
        }
    }
}
