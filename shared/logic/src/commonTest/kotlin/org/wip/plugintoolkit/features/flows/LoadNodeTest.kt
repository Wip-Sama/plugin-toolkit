package org.wip.plugintoolkit.features.flows

import org.wip.plugintoolkit.features.flows.model.Offset
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.job.logic.FLOW_WORKSPACE_SUBDIR
import org.wip.plugintoolkit.features.job.logic.LoadNodeExecutor
import org.wip.plugintoolkit.features.job.logic.NodeExecutionContext
import org.wip.plugintoolkit.features.job.logic.SaveNodeExecutor
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LoadNodeTest {

    private class MockNodeExecutionContext(
        override val node: Node.SystemNode,
        override val appDataDir: String,
        private val inputs: Map<String, Any?>,
    ) : NodeExecutionContext {
        override val job: BackgroundJob = BackgroundJob(
            id = "test",
            name = "test",
            type = JobType.Flow,
            pluginId = "system",
            capabilityName = "test"
        )
        override val resumeState: kotlinx.serialization.json.JsonElement? = null
        override val runtimeInferredTypes: Map<Pair<Long, String>, DataType> = emptyMap()
        val outputs = mutableMapOf<String, Any?>()
        val logs = mutableListOf<String>()

        override fun getInputValue(portId: String, defaultValue: Any?): Any? = inputs[portId] ?: defaultValue
        override fun setOutputValue(portId: String, value: Any?) {
            outputs[portId] = value
        }

        override fun addLog(message: String, level: String) {
            logs.add(message)
        }

        override suspend fun executeSubFlow(
            flowName: String,
            parameters: Map<String, kotlinx.serialization.json.JsonElement>
        ): Map<String, Any?> = emptyMap()
    }

    @Test
    fun testLoadSaveRelativePath() = runTest {
        val tempDir = "build/tmp/load_node_test_rel"
        SystemFileSystem.createDirectories(Path(tempDir))

        try {
            val fileName = "test_relative.txt"
            val content = "Hello Relative Path"

            // Save
            val saveNode = Node.SystemNode(1, Offset.Zero, "Save", "save", emptyList(), emptyList())
            val saveContext =
                MockNodeExecutionContext(saveNode, tempDir, mapOf("data" to content, "file_path" to fileName))
            SaveNodeExecutor().execute(saveContext)

            val expectedPath = Path(tempDir, FLOW_WORKSPACE_SUBDIR, fileName)
            assertTrue(SystemFileSystem.exists(expectedPath), "File should exist inside flow workspace at $expectedPath")
            assertFalse(
                SystemFileSystem.exists(Path(tempDir, fileName)),
                "Relative save must be confined inside $FLOW_WORKSPACE_SUBDIR, not appDataDir root"
            )

            // Load
            val loadNode = Node.SystemNode(2, Offset.Zero, "Load", "load", emptyList(), emptyList())
            val loadContext = MockNodeExecutionContext(loadNode, tempDir, mapOf("file_path" to fileName))
            LoadNodeExecutor(io.mockk.mockk(relaxed = true)).execute(loadContext)

            assertEquals(content, loadContext.outputs["data"])
        } finally {
            deleteRecursively(Path(tempDir))
        }
    }

    @Test
    fun testLoadSaveAbsolutePath() = runTest {
        // Use a path that is likely to be absolute and writable in the test environment
        val baseDirName = "load_node_test_abs"
        val currentDir = SystemFileSystem.resolve(Path("."))
        val absoluteBase = Path(currentDir, "build/tmp/$baseDirName")

        // Ensure directory exists BEFORE testing absolute paths
        SystemFileSystem.createDirectories(absoluteBase)

        try {
            val fileName = "test_absolute.txt"
            val absoluteFilePath = Path(absoluteBase, fileName).toString()
            val content = "Hello Absolute Path"

            // Save
            val saveNode = Node.SystemNode(1, Offset.Zero, "Save", "save", emptyList(), emptyList())
            // Pass absolute path as file_path. We use a dummy appDataDir.
            val saveContext =
                MockNodeExecutionContext(saveNode, "dummy", mapOf("data" to content, "file_path" to absoluteFilePath))
            SaveNodeExecutor().execute(saveContext)

            val savedPath = Path(absoluteFilePath)
            assertTrue(SystemFileSystem.exists(savedPath), "File should exist at absolute path: $absoluteFilePath")

            // Load
            val loadNode = Node.SystemNode(2, Offset.Zero, "Load", "load", emptyList(), emptyList())
            // Pass absolute path as file_path
            val loadContext = MockNodeExecutionContext(loadNode, "dummy", mapOf("file_path" to absoluteFilePath))
            LoadNodeExecutor(io.mockk.mockk(relaxed = true)).execute(loadContext)

            assertEquals(content, loadContext.outputs["data"], "Content should match for absolute path")
        } finally {
            deleteRecursively(absoluteBase)
        }
    }

    @Test
    fun testLoadCustomExtensionsValidation() = runTest {
        val tempDir = "build/tmp/load_node_test_ext"
        SystemFileSystem.createDirectories(Path(tempDir))

        try {
            val validFile = "valid.txt"
            val invalidFile = "invalid.png"
            val content = "Some text"

            // Save valid and invalid files
            val saveNode = Node.SystemNode(1, Offset.Zero, "Save", "save", emptyList(), emptyList())
            SaveNodeExecutor().execute(
                MockNodeExecutionContext(saveNode, tempDir, mapOf("data" to content, "file_path" to validFile))
            )
            SaveNodeExecutor().execute(
                MockNodeExecutionContext(saveNode, tempDir, mapOf("data" to content, "file_path" to invalidFile))
            )

            val inPort = org.wip.plugintoolkit.features.flows.model.InputPort(
                id = "file_path",
                name = "File Path",
                dataType = DataType.Primitive(org.wip.plugintoolkit.api.PrimitiveType.STRING),
                constraints = org.wip.plugintoolkit.features.flows.model.PortConstraints(
                    extensions = listOf("txt", "json")
                )
            )
            val loadNode = Node.SystemNode(2, Offset.Zero, "Load", "load", listOf(inPort), emptyList())

            // Valid extension loads successfully
            val validContext = MockNodeExecutionContext(loadNode, tempDir, mapOf("file_path" to validFile))
            LoadNodeExecutor(io.mockk.mockk(relaxed = true)).execute(validContext)
            assertEquals(content, validContext.outputs["data"])

            // Invalid extension throws exception
            val invalidContext = MockNodeExecutionContext(loadNode, tempDir, mapOf("file_path" to invalidFile))
            val ex = kotlin.test.assertFailsWith<Exception> {
                LoadNodeExecutor(io.mockk.mockk(relaxed = true)).execute(invalidContext)
            }
            assertTrue(ex.message!!.contains("unsupported extension 'png'"))
        } finally {
            deleteRecursively(Path(tempDir))
        }
    }

    @Test
    fun testLoadNegatedExtensionValidation() = runTest {
        val tempDir = "build/tmp/load_node_test_neg_ext"
        SystemFileSystem.createDirectories(Path(tempDir))

        try {
            val allowedFile = "allowed.txt"
            val rejectedFile = "rejected.csv"
            val content = "Data"

            val saveNode = Node.SystemNode(1, Offset.Zero, "Save", "save", emptyList(), emptyList())
            SaveNodeExecutor().execute(
                MockNodeExecutionContext(saveNode, tempDir, mapOf("data" to content, "file_path" to allowedFile))
            )
            SaveNodeExecutor().execute(
                MockNodeExecutionContext(saveNode, tempDir, mapOf("data" to content, "file_path" to rejectedFile))
            )

            val inPort = org.wip.plugintoolkit.features.flows.model.InputPort(
                id = "file_path",
                name = "File Path",
                dataType = DataType.Primitive(org.wip.plugintoolkit.api.PrimitiveType.STRING),
                constraints = org.wip.plugintoolkit.features.flows.model.PortConstraints(
                    extensions = listOf("!csv")
                )
            )
            val loadNode = Node.SystemNode(2, Offset.Zero, "Load", "load", listOf(inPort), emptyList())

            // Allowed file loads
            val allowedContext = MockNodeExecutionContext(loadNode, tempDir, mapOf("file_path" to allowedFile))
            LoadNodeExecutor(io.mockk.mockk(relaxed = true)).execute(allowedContext)
            assertEquals(content, allowedContext.outputs["data"])

            // Negated extension throws
            val rejectedContext = MockNodeExecutionContext(loadNode, tempDir, mapOf("file_path" to rejectedFile))
            val ex = kotlin.test.assertFailsWith<Exception> {
                LoadNodeExecutor(io.mockk.mockk(relaxed = true)).execute(rejectedContext)
            }
            assertTrue(ex.message!!.contains("rejected extension 'csv'"))
        } finally {
            deleteRecursively(Path(tempDir))
        }
    }

    private fun deleteRecursively(path: Path) {
        if (SystemFileSystem.exists(path)) {
            val metadata = SystemFileSystem.metadataOrNull(path)
            if (metadata?.isDirectory == true) {
                SystemFileSystem.list(path).forEach { child ->
                    deleteRecursively(child)
                }
            }
            SystemFileSystem.delete(path)
        }
    }
}
