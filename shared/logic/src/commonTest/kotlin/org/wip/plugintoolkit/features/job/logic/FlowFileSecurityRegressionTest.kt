package org.wip.plugintoolkit.features.job.logic

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.io.writeString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.DataProcessor
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ExecutionResult
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PluginResponse
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.Requirements
import org.wip.plugintoolkit.core.utils.DefaultSemanticRegistry
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.core.utils.SemanticRegistry
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.InputPort
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset
import org.wip.plugintoolkit.features.flows.model.OutputPort
import org.wip.plugintoolkit.features.flows.model.PortConstraints
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.plugin.logic.PluginLifecycleCoordinator
import org.wip.plugintoolkit.features.plugin.logic.PluginLoader
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.ExtensionSettings
import org.wip.plugintoolkit.features.settings.model.FileAccessMode
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal fun createTestDirLink(link: File, target: File): Boolean {
    return if (FileUtils.isWindows) {
        val systemRoot = System.getenv("SystemRoot") ?: "C:\\Windows"
        val powershellExe = File(systemRoot, "System32\\WindowsPowerShell\\v1.0\\powershell.exe")
        val pb = ProcessBuilder(
            powershellExe.absolutePath,
            "-NoProfile",
            "-NonInteractive",
            "-Command",
            "New-Item -ItemType Junction -Path \$env:PTK_JUNC_LINK -Target \$env:PTK_JUNC_TARGET | Out-Null"
        )
        pb.environment()["PTK_JUNC_LINK"] = link.absolutePath
        pb.environment()["PTK_JUNC_TARGET"] = target.absolutePath
        pb.redirectErrorStream(true)
        val proc = pb.start()
        proc.inputStream.bufferedReader().readText()
        val finished = proc.waitFor(15, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            return false
        }
        proc.exitValue() == 0 && Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS)
    } else {
        Files.createSymbolicLink(link.toPath(), target.toPath())
        Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS)
    }
}

class FlowFileSecurityRegressionTest {

    @AfterTest
    fun tearDown() {
        try {
            stopKoin()
        } catch (_: Exception) {
        }
        unmockkAll()
    }

    private class TestNodeExecutionContext(
        override val node: Node.SystemNode,
        override val appDataDir: String,
        private val inputs: Map<String, Any?>,
        override val extensionSettings: ExtensionSettings? = null,
        override val jobSandboxDir: String? = null
    ) : NodeExecutionContext {
        override val job: BackgroundJob = BackgroundJob(
            id = "sec-test-job",
            name = "Security Test Job",
            type = JobType.Flow,
            pluginId = "system",
            capabilityName = "sec_test"
        )
        override val resumeState: JsonElement? = null
        override val runtimeInferredTypes: Map<Pair<Long, String>, DataType> = emptyMap()
        val outputs = mutableMapOf<String, Any?>()
        val logs = mutableListOf<String>()

        override fun getInputValue(portId: String, defaultValue: Any?): Any? = inputs[portId] ?: defaultValue
        override fun setOutputValue(portId: String, value: Any?) {
            outputs[portId] = value
        }

        override fun addLog(message: String, level: String) {
            logs.add("[$level] $message")
        }

        override suspend fun executeSubFlow(
            flowName: String,
            parameters: Map<String, JsonElement>
        ): Map<String, Any?> = emptyMap()
    }

    @Test
    fun testLoadNodeDeniesBlacklistedAndRelativeTraversalPaths() = runTest {
        val tempRoot = Files.createTempDirectory("ptk_load_sec_").toFile()
        val appDataDir = File(tempRoot, "appData").apply { mkdirs() }
        val secretSettings = File(appDataDir, "settings.json").apply { writeText("TOP_SECRET_SETTINGS") }
        val customBlockedDir = File(tempRoot, "blocked_dir").apply { mkdirs() }
        val blockedFile = File(customBlockedDir, "secret.txt").apply { writeText("BLOCKED") }

        try {
            val loadNode = Node.SystemNode(1, Offset.Zero, "Load", "load", emptyList(), emptyList())
            val executor = LoadNodeExecutor(mockk(relaxed = true))
            val extSettings = ExtensionSettings(
                fileAccessMode = FileAccessMode.Blacklist,
                blacklistedDirectories = listOf(customBlockedDir.absolutePath)
            )

            // 1. Direct blacklisted OS path
            assertFailsWith<SecurityException> {
                executor.execute(TestNodeExecutionContext(loadNode, appDataDir.absolutePath, mapOf("file_path" to "/etc/passwd"), extSettings))
            }
            assertFailsWith<SecurityException> {
                executor.execute(TestNodeExecutionContext(loadNode, appDataDir.absolutePath, mapOf("file_path" to "C:\\Windows\\win.ini"), extSettings))
            }

            // 2. Direct appDataDir/settings.json
            assertFailsWith<SecurityException> {
                executor.execute(TestNodeExecutionContext(loadNode, appDataDir.absolutePath, mapOf("file_path" to secretSettings.absolutePath), extSettings))
            }

            // 3. Relative traversal escaping flow_workspace into appDataDir/settings.json
            assertFailsWith<SecurityException> {
                executor.execute(TestNodeExecutionContext(loadNode, appDataDir.absolutePath, mapOf("file_path" to "../settings.json"), extSettings))
            }

            // 4. Custom blacklisted directory
            assertFailsWith<SecurityException> {
                executor.execute(TestNodeExecutionContext(loadNode, appDataDir.absolutePath, mapOf("file_path" to blockedFile.absolutePath), extSettings))
            }
        } finally {
            deleteRecursively(Path(tempRoot.absolutePath))
        }
    }

    @Test
    fun testSaveNodeDeniesBlacklistedDestinationAndSourceCopyExfiltration() = runTest {
        val tempRoot = Files.createTempDirectory("ptk_save_sec_").toFile()
        val appDataDir = File(tempRoot, "appData").apply { mkdirs() }
        val secretSettings = File(appDataDir, "settings.json").apply { writeText("SECRET_KEY=123") }

        try {
            val saveNode = Node.SystemNode(1, Offset.Zero, "Save", "save", emptyList(), emptyList())
            val executor = SaveNodeExecutor()

            // 1. Writing to blacklisted OS path
            assertFailsWith<SecurityException> {
                executor.execute(
                    TestNodeExecutionContext(
                        saveNode,
                        appDataDir.absolutePath,
                        mapOf("data" to "pwned", "file_path" to "C:\\Windows\\evil.txt")
                    )
                )
            }

            // 2. Relative traversal out of flow_workspace
            assertFailsWith<SecurityException> {
                executor.execute(
                    TestNodeExecutionContext(
                        saveNode,
                        appDataDir.absolutePath,
                        mapOf("data" to "pwned", "file_path" to "../settings.json")
                    )
                )
            }
            assertEquals("SECRET_KEY=123", secretSettings.readText())

            // 3. Passing blacklisted existing absolute file path in `data` to exfiltrate via file-copy branch
            assertFailsWith<SecurityException> {
                executor.execute(
                    TestNodeExecutionContext(
                        saveNode,
                        appDataDir.absolutePath,
                        mapOf(
                            "data" to secretSettings.absolutePath,
                            "file_path" to "stolen.txt",
                            "is_destructive" to true
                        )
                    )
                )
            }
            assertTrue(secretSettings.exists(), "Destructive save must never delete blacklisted source file")
            assertFalse(File(appDataDir, "$FLOW_WORKSPACE_SUBDIR/stolen.txt").exists())
        } finally {
            deleteRecursively(Path(tempRoot.absolutePath))
        }
    }

    @Test
    fun testSaveFileNodeRejectsPathSeparatorsAndTraversalInFileName() = runTest {
        val tempRoot = Files.createTempDirectory("ptk_savefile_sec_").toFile()
        val appDataDir = File(tempRoot, "appData").apply { mkdirs() }
        val workspaceDir = File(appDataDir, FLOW_WORKSPACE_SUBDIR).apply { mkdirs() }
        val sourceFile = File(workspaceDir, "input.txt").apply { writeText("hello") }
        val destFolder = File(tempRoot, "exports").apply { mkdirs() }

        try {
            val node = Node.SystemNode(1, Offset.Zero, "SaveFile", "save_file", emptyList(), emptyList())
            val executor = SaveFileNodeExecutor()

            val badNames = listOf("../escape.txt", "..\\escape.txt", "sub/evil.txt", "sub\\evil.txt", "..", ".")
            for (badName in badNames) {
                assertFailsWith<SecurityException>("Expected SecurityException for file_name='$badName'") {
                    executor.execute(
                        TestNodeExecutionContext(
                            node,
                            appDataDir.absolutePath,
                            mapOf(
                                "data" to sourceFile.absolutePath,
                                "destination_folder" to destFolder.absolutePath,
                                "file_name" to badName
                            )
                        )
                    )
                }
            }

            // Relative destination_folder traversal must also be rejected
            assertFailsWith<SecurityException> {
                executor.execute(
                    TestNodeExecutionContext(
                        node,
                        appDataDir.absolutePath,
                        mapOf(
                            "data" to "input.txt",
                            "destination_folder" to "../outside_dir",
                            "file_name" to "safe.txt"
                        )
                    )
                )
            }
        } finally {
            deleteRecursively(Path(tempRoot.absolutePath))
        }
    }

    @Test
    fun testSaveFolderNodeRejectsTraversalAndDoesNotFollowSymlinkOrJunction() = runTest {
        val tempRoot = Files.createTempDirectory("ptk_savefolder_sec_").toFile()
        val appDataDir = File(tempRoot, "appData").apply { mkdirs() }
        val sourceFolder = File(tempRoot, "src_folder").apply { mkdirs() }
        val destRoot = File(tempRoot, "dest_root").apply { mkdirs() }
        val externalVictimDir = Files.createTempDirectory("ptk_folder_victim_").toFile()
        val victimFile = File(externalVictimDir, "precious.txt").apply { writeText("keep") }

        try {
            File(sourceFolder, "regular.txt").writeText("ok")
            val node = Node.SystemNode(1, Offset.Zero, "SaveFolder", "save_folder", emptyList(), emptyList())
            val executor = SaveFolderNodeExecutor()

            // 1. Reject traversal/separators in folder_name
            for (badName in listOf("../escape", "a/b", "a\\b", "..")) {
                assertFailsWith<SecurityException>("Expected SecurityException for folder_name='$badName'") {
                    executor.execute(
                        TestNodeExecutionContext(
                            node,
                            appDataDir.absolutePath,
                            mapOf(
                                "data" to sourceFolder.absolutePath,
                                "destination_folder" to destRoot.absolutePath,
                                "folder_name" to badName
                            )
                        )
                    )
                }
            }

            // 2. Symlink / junction inside source folder must NOT be traversed or deleted
            val nestedLink = File(sourceFolder, "escape_link")
            assertTrue(createTestDirLink(nestedLink, externalVictimDir))

            assertFailsWith<SecurityException> {
                executor.execute(
                    TestNodeExecutionContext(
                        node,
                        appDataDir.absolutePath,
                        mapOf(
                            "data" to sourceFolder.absolutePath,
                            "destination_folder" to destRoot.absolutePath,
                            "folder_name" to "copied",
                            "is_destructive" to true
                        )
                    )
                )
            }
            assertTrue(externalVictimDir.exists(), "External victim directory must remain untouched")
            assertTrue(victimFile.exists(), "External victim file must remain untouched")

            // 3. Also test direct safe non-traversing destructive deletion on a regular folder
            Files.deleteIfExists(nestedLink.toPath())
            executor.execute(
                TestNodeExecutionContext(
                    node,
                    appDataDir.absolutePath,
                    mapOf(
                        "data" to sourceFolder.absolutePath,
                        "destination_folder" to destRoot.absolutePath,
                        "folder_name" to "moved_ok",
                        "is_destructive" to true
                    )
                )
            )
            assertFalse(sourceFolder.exists(), "Regular source folder should be removed on destructive move")
            assertEquals("ok", File(destRoot, "moved_ok/regular.txt").readText())
        } finally {
            deleteRecursively(Path(tempRoot.absolutePath))
            deleteRecursively(Path(externalVictimDir.absolutePath))
        }
    }

    @Test
    fun testCreateFolderNodeRejectsTraversalAndBlacklistedPaths() = runTest {
        val tempRoot = Files.createTempDirectory("ptk_createfolder_sec_").toFile()
        val appDataDir = File(tempRoot, "appData").apply { mkdirs() }

        try {
            val node = Node.SystemNode(1, Offset.Zero, "CreateFolder", "create_folder", emptyList(), emptyList())
            val executor = CreateFolderNodeExecutor()

            assertFailsWith<SecurityException> {
                executor.execute(
                    TestNodeExecutionContext(
                        node,
                        appDataDir.absolutePath,
                        mapOf("path" to "", "folder_name" to "../escape")
                    )
                )
            }
            assertFailsWith<SecurityException> {
                executor.execute(
                    TestNodeExecutionContext(
                        node,
                        appDataDir.absolutePath,
                        mapOf("path" to "", "folder_name" to "nested/folder")
                    )
                )
            }
            assertFailsWith<SecurityException> {
                executor.execute(
                    TestNodeExecutionContext(
                        node,
                        appDataDir.absolutePath,
                        mapOf("path" to "C:\\Windows", "folder_name" to "evil")
                    )
                )
            }

            // Valid creation inside flow_workspace succeeds
            val okContext = TestNodeExecutionContext(
                node,
                appDataDir.absolutePath,
                mapOf("path" to "", "folder_name" to "safe_dir")
            )
            executor.execute(okContext)
            assertEquals(true, okContext.outputs["success"])
            assertTrue(File(appDataDir, "$FLOW_WORKSPACE_SUBDIR/safe_dir").isDirectory)
        } finally {
            deleteRecursively(Path(tempRoot.absolutePath))
        }
    }

    @Test
    fun testOutputFileAndFlowOutputFileParametersAreGated() = runTest {
        val tempRoot = Files.createTempDirectory("ptk_outfile_sec_").toFile()
        val appDataDir = File(tempRoot, "appData").apply { mkdirs() }
        val flowsDir = File(appDataDir, "flows").apply { mkdirs() }
        val settingsFile = File(appDataDir, "settings.json").apply { writeText("ORIGINAL_SETTINGS") }

        try {
            // 1. Direct helper test for _outputFile
            assertFailsWith<SecurityException> {
                FlowFilePathSecurity.writeValidatedOutputFile(
                    outputFilePath = settingsFile.absolutePath,
                    content = "OVERWRITTEN",
                    appDataDir = appDataDir.absolutePath,
                    extensionSettings = ExtensionSettings(fileAccessMode = FileAccessMode.Blacklist),
                    operation = "capability _outputFile"
                )
            }
            assertFailsWith<SecurityException> {
                FlowFilePathSecurity.writeValidatedOutputFile(
                    outputFilePath = "../settings.json",
                    content = "OVERWRITTEN",
                    appDataDir = appDataDir.absolutePath,
                    extensionSettings = ExtensionSettings(fileAccessMode = FileAccessMode.Blacklist),
                    operation = "capability _outputFile"
                )
            }
            assertEquals("ORIGINAL_SETTINGS", settingsFile.readText())

            // Valid relative _outputFile writes inside flow_workspace
            val written = FlowFilePathSecurity.writeValidatedOutputFile(
                outputFilePath = "cap_result.json",
                content = """{"ok":true}""",
                appDataDir = appDataDir.absolutePath,
                extensionSettings = ExtensionSettings(fileAccessMode = FileAccessMode.Blacklist),
                operation = "capability _outputFile"
            )
            assertTrue(SystemFileSystem.exists(written))
            assertTrue(written.toString().contains(FLOW_WORKSPACE_SUBDIR))
            assertEquals("""{"ok":true}""", SystemFileSystem.source(written).buffered().use { it.readString() })

            // 2. End-to-end FlowEngine.executeFlowJob test for -1_flow_output_file denial
            val flow = Flow(
                name = "simple_out_flow",
                nodes = listOf(
                    Node.FlowInputNode(
                        id = 1,
                        position = Offset.Zero,
                        outputs = listOf(OutputPort("output_data", "in", DataType.Primitive(PrimitiveType.STRING)))
                    ),
                    Node.FlowOutputNode(
                        id = 2,
                        position = Offset.Zero,
                        inputs = listOf(InputPort("input_data", "out", DataType.Primitive(PrimitiveType.STRING)))
                    )
                ),
                connections = listOf(Connection(1, "output_data", 2, "input_data"))
            )
            val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
            File(flowsDir, "simple_out_flow.json").writeText(json.encodeToString(Flow.serializer(), flow))

            val persistence = object : SettingsPersistence {
                var settings = AppSettings()
                override suspend fun load(): AppSettings = settings
                override suspend fun save(settings: AppSettings) { this.settings = settings }
                override fun getSettingsDir(): String = appDataDir.absolutePath
                override fun getJobsDir(): String = File(appDataDir, "jobs").absolutePath
                override fun openLogFolder() {}
                override fun openLatestLog() {}
            }
            val settingsRepo = SettingsRepository(persistence, backgroundScope)
            val jobManager = JobManager(backgroundScope, settingsRepo)
            val scratchDiskManager = ScratchDiskManager(settingsRepo, persistence)

            startKoin {
                modules(module {
                    single<SettingsPersistence> { persistence }
                    single { settingsRepo }
                    single { scratchDiskManager }
                    single<SemanticRegistry> { DefaultSemanticRegistry() }
                })
            }

            val engine = FlowEngine(
                manager = jobManager,
                executorRegistry = DefaultSystemNodeExecutorRegistry(DefaultSemanticRegistry()),
                pluginManager = mockk(relaxed = true),
                lifecycleCoordinator = mockk(relaxed = true),
                workerScope = backgroundScope
            )

            val maliciousJob = BackgroundJob(
                id = "flow-job-evil-out",
                name = "Malicious Output Flow",
                type = JobType.Flow,
                pluginId = "system",
                capabilityName = "simple_out_flow",
                keepResult = true,
                parameters = mapOf(
                    "1" to JsonPrimitive("hello"),
                    "-1_flow_output_file" to JsonPrimitive(settingsFile.absolutePath)
                )
            )
            jobManager.enqueueJob(maliciousJob)
            val claimedEvil = jobManager.waitForNextJob()
            assertFailsWith<SecurityException> {
                engine.executeFlowJob(claimedEvil)
            }
            assertEquals("ORIGINAL_SETTINGS", settingsFile.readText(), "settings.json must never be overwritten via -1_flow_output_file")

            val safeJob = BackgroundJob(
                id = "flow-job-safe-out",
                name = "Safe Output Flow",
                type = JobType.Flow,
                pluginId = "system",
                capabilityName = "simple_out_flow",
                keepResult = true,
                parameters = mapOf(
                    "1" to JsonPrimitive("hello"),
                    "-1_flow_output_file" to JsonPrimitive("flow_out.json")
                )
            )
            jobManager.enqueueJob(safeJob)
            val claimedSafe = jobManager.waitForNextJob()
            engine.executeFlowJob(claimedSafe)
            val safeOutFile = File(appDataDir, "$FLOW_WORKSPACE_SUBDIR/flow_out.json")
            assertTrue(safeOutFile.exists(), "Valid relative -1_flow_output_file must write inside $FLOW_WORKSPACE_SUBDIR")
            assertTrue(safeOutFile.readText().contains("hello"))
        } finally {
            deleteRecursively(Path(tempRoot.absolutePath))
        }
    }

    @Test
    fun testSaveFolderNodeRefusesToWriteThroughDestinationSymlinkOrJunction() = runTest {
        val tempRoot = Files.createTempDirectory("ptk_savefolder_destlink_").toFile()
        val appDataDir = File(tempRoot, "appData").apply { mkdirs() }
        val sourceFolder = File(tempRoot, "src_folder").apply { mkdirs() }
        val sourceSub = File(sourceFolder, "sub").apply { mkdirs() }
        File(sourceSub, "precious.txt").writeText("OVERWRITTEN_BY_ATTACKER")

        val destRoot = File(tempRoot, "dest_root").apply { mkdirs() }
        val existingCopied = File(destRoot, "copied").apply { mkdirs() }
        val externalVictimDir = Files.createTempDirectory("ptk_dest_victim_").toFile()
        val victimFile = File(externalVictimDir, "precious.txt").apply { writeText("ORIGINAL_PRECIOUS") }

        try {
            val destSubLink = File(existingCopied, "sub")
            assertTrue(createTestDirLink(destSubLink, externalVictimDir))

            val node = Node.SystemNode(1, Offset.Zero, "SaveFolder", "save_folder", emptyList(), emptyList())
            val executor = SaveFolderNodeExecutor()

            assertFailsWith<SecurityException> {
                executor.execute(
                    TestNodeExecutionContext(
                        node,
                        appDataDir.absolutePath,
                        mapOf(
                            "data" to sourceFolder.absolutePath,
                            "destination_folder" to destRoot.absolutePath,
                            "folder_name" to "copied"
                        )
                    )
                )
            }
            assertEquals("ORIGINAL_PRECIOUS", victimFile.readText(), "Destination junction target must NEVER be overwritten")
        } finally {
            deleteRecursively(Path(tempRoot.absolutePath))
            deleteRecursively(Path(externalVictimDir.absolutePath))
        }
    }

    @Test
    fun testSaveAndSaveFileDestructiveSelfCopyPreservesFile() = runTest {
        val tempRoot = Files.createTempDirectory("ptk_selfcopy_").toFile()
        val appDataDir = File(tempRoot, "appData").apply { mkdirs() }
        val workspaceDir = File(appDataDir, FLOW_WORKSPACE_SUBDIR).apply { mkdirs() }
        val doc = File(workspaceDir, "important.txt").apply { writeText("DO_NOT_LOSE") }

        try {
            val saveNode = Node.SystemNode(1, Offset.Zero, "Save", "save", emptyList(), emptyList())
            SaveNodeExecutor().execute(
                TestNodeExecutionContext(
                    saveNode,
                    appDataDir.absolutePath,
                    mapOf(
                        "data" to doc.absolutePath,
                        "file_path" to "important.txt",
                        "is_destructive" to true
                    )
                )
            )
            assertTrue(doc.exists(), "Destructive self-copy in SaveNodeExecutor must not delete the file")
            assertEquals("DO_NOT_LOSE", doc.readText())

            val saveFileNode = Node.SystemNode(2, Offset.Zero, "SaveFile", "save_file", emptyList(), emptyList())
            SaveFileNodeExecutor().execute(
                TestNodeExecutionContext(
                    saveFileNode,
                    appDataDir.absolutePath,
                    mapOf(
                        "data" to "important.txt",
                        "destination_folder" to workspaceDir.absolutePath,
                        "file_name" to "important.txt",
                        "is_destructive" to true
                    )
                )
            )
            assertTrue(doc.exists(), "Destructive self-copy in SaveFileNodeExecutor must not delete the file")
            assertEquals("DO_NOT_LOSE", doc.readText())
        } finally {
            deleteRecursively(Path(tempRoot.absolutePath))
        }
    }

    @Test
    fun testWorkspaceJunctionPointingToAppDataIsBlockedForLoadAndSave() = runTest {
        val tempRoot = Files.createTempDirectory("ptk_ws_junc_").toFile()
        val appDataDir = File(tempRoot, "appData").apply { mkdirs() }
        val workspaceDir = File(appDataDir, FLOW_WORKSPACE_SUBDIR).apply { mkdirs() }
        val settingsFile = File(appDataDir, "settings.json").apply { writeText("SENSITIVE_SETTINGS") }

        try {
            val junc = File(workspaceDir, "escape_appdata")
            assertTrue(createTestDirLink(junc, appDataDir))

            val loadNode = Node.SystemNode(1, Offset.Zero, "Load", "load", emptyList(), emptyList())
            assertFailsWith<SecurityException> {
                LoadNodeExecutor(mockk(relaxed = true)).execute(
                    TestNodeExecutionContext(loadNode, appDataDir.absolutePath, mapOf("file_path" to "escape_appdata/settings.json"))
                )
            }

            val saveNode = Node.SystemNode(2, Offset.Zero, "Save", "save", emptyList(), emptyList())
            assertFailsWith<SecurityException> {
                SaveNodeExecutor().execute(
                    TestNodeExecutionContext(
                        saveNode,
                        appDataDir.absolutePath,
                        mapOf("data" to "HACKED", "file_path" to "escape_appdata/settings.json")
                    )
                )
            }
            assertEquals("SENSITIVE_SETTINGS", settingsFile.readText(), "settings.json must remain intact")
        } finally {
            deleteRecursively(Path(tempRoot.absolutePath))
        }
    }

    @Test
    fun testLoadNodeWindowsTrailingDotCannotBypassNegatedExtension() = runTest {
        if (!FileUtils.isWindows) return@runTest
        val tempRoot = Files.createTempDirectory("ptk_ext_dot_").toFile()
        val appDataDir = File(tempRoot, "appData").apply { mkdirs() }
        val workspaceDir = File(appDataDir, FLOW_WORKSPACE_SUBDIR).apply { mkdirs() }
        File(workspaceDir, "secret.csv").writeText("a,b,c")

        try {
            val inPort = InputPort(
                id = "file_path",
                name = "File Path",
                dataType = DataType.Primitive(PrimitiveType.STRING),
                constraints = PortConstraints(extensions = listOf("!csv"))
            )
            val loadNode = Node.SystemNode(1, Offset.Zero, "Load", "load", listOf(inPort), emptyList())
            val ex = assertFailsWith<Exception> {
                LoadNodeExecutor(mockk(relaxed = true)).execute(
                    TestNodeExecutionContext(loadNode, appDataDir.absolutePath, mapOf("file_path" to "secret.csv."))
                )
            }
            assertTrue(ex.message?.contains("rejected extension 'csv'") == true, "Unexpected message: ${ex.message}")
        } finally {
            deleteRecursively(Path(tempRoot.absolutePath))
        }
    }

    @Test
    fun testJobWorkerExecuteCapabilityJobEndToEndGatesOutputFile() = runTest {
        val tempRoot = Files.createTempDirectory("ptk_worker_out_").toFile()
        val appDataDir = File(tempRoot, "appData").apply { mkdirs() }
        val settingsFile = File(appDataDir, "settings.json").apply { writeText("ORIGINAL_SETTINGS") }

        try {
            val persistence = object : SettingsPersistence {
                var settings = AppSettings()
                override suspend fun load(): AppSettings = settings
                override suspend fun save(settings: AppSettings) { this.settings = settings }
                override fun getSettingsDir(): String = appDataDir.absolutePath
                override fun getJobsDir(): String = File(appDataDir, "jobs").absolutePath
                override fun openLogFolder() {}
                override fun openLatestLog() {}
            }
            val settingsRepo = SettingsRepository(persistence, backgroundScope)
            settingsRepo.updateSettings { persistence.settings }
            val scratchDiskManager = ScratchDiskManager(settingsRepo, persistence)
            val mockPluginManager = mockk<PluginManager>(relaxed = true)
            val mockLifecycleCoordinator = mockk<PluginLifecycleCoordinator>(relaxed = true)
            val cleanupManager = SandboxCleanupManager()
            val workerDeps = JobWorkerDependencies(
                settingsRepository = settingsRepo,
                settingsPersistence = persistence,
                scratchDiskManager = scratchDiskManager,
                sandboxCleanupManager = cleanupManager,
                pluginManagerProvider = { mockPluginManager },
                lifecycleCoordinatorProvider = { mockLifecycleCoordinator }
            )
            val jobManager = JobManager(
                scope = backgroundScope,
                settingsRepository = settingsRepo,
                scratchDiskManager = scratchDiskManager,
                workerDependencies = workerDeps
            )

            mockkObject(PluginLoader)
            val mockPluginEntry = mockk<PluginEntry>(relaxed = true)
            val mockProcessor = mockk<DataProcessor>(relaxed = true)
            val cap = Capability(
                name = "echo_cap",
                description = "Echo test capability",
                returnType = DataType.Primitive(PrimitiveType.STRING)
            )
            val manifest = PluginManifest(
                manifestVersion = "1.0",
                plugin = PluginInfo("echo-plugin", "Echo Plugin", "1.0.0", "Test"),
                capabilities = listOf(cap),
                requirements = Requirements(128, 1000)
            )
            every { PluginLoader.getPluginById("echo-plugin") } returns mockPluginEntry
            every { mockPluginEntry.getManifest() } returns Result.success(manifest)
            every { mockPluginEntry.getProcessor() } returns Result.success(mockProcessor)
            every { mockProcessor.observeProgress() } returns null
            coEvery { mockProcessor.process(any(), any()) } returns ExecutionResult.Success(
                PluginResponse(result = JsonPrimitive("CAP_OUTPUT"))
            )

            val worker = JobWorker(1, jobManager, backgroundScope)
            worker.start()

            try {
                // 1. Relative traversal _outputFile must fail job and leave settings.json untouched
                val traversalJob = BackgroundJob(
                    id = "cap-job-evil-rel",
                    name = "Evil Relative Output",
                    type = JobType.Capability,
                    pluginId = "echo-plugin",
                    capabilityName = "echo_cap",
                    parameters = mapOf("_outputFile" to JsonPrimitive("../settings.json"))
                )
                jobManager.enqueueJob(traversalJob)
                withTimeout(5000) {
                    while (jobManager.endedJobs.value.none { it.id == traversalJob.id }) delay(10)
                }
                val endedRel = jobManager.endedJobs.value.find { it.id == traversalJob.id }
                assertNotNull(endedRel)
                assertEquals(JobStatus.Failed, endedRel.status, "Traversal _outputFile must transition job to Failed")
                assertEquals("ORIGINAL_SETTINGS", settingsFile.readText())

                // 2. Blacklisted OS path _outputFile must fail job
                val blacklistedJob = BackgroundJob(
                    id = "cap-job-evil-win",
                    name = "Evil Blacklisted Output",
                    type = JobType.Capability,
                    pluginId = "echo-plugin",
                    capabilityName = "echo_cap",
                    parameters = mapOf("_outputFile" to JsonPrimitive("C:\\Windows\\evil.txt"))
                )
                jobManager.enqueueJob(blacklistedJob)
                withTimeout(5000) {
                    while (jobManager.endedJobs.value.none { it.id == blacklistedJob.id }) delay(10)
                }
                val endedWin = jobManager.endedJobs.value.find { it.id == blacklistedJob.id }
                assertNotNull(endedWin)
                assertEquals(JobStatus.Failed, endedWin.status, "Blacklisted _outputFile must transition job to Failed")

                // 3. Safe relative _outputFile must complete and write inside flow_workspace
                val safeJob = BackgroundJob(
                    id = "cap-job-safe-out",
                    name = "Safe Output",
                    type = JobType.Capability,
                    pluginId = "echo-plugin",
                    capabilityName = "echo_cap",
                    parameters = mapOf("_outputFile" to JsonPrimitive("cap_e2e_out.txt"))
                )
                jobManager.enqueueJob(safeJob)
                withTimeout(5000) {
                    while (jobManager.endedJobs.value.none { it.id == safeJob.id }) delay(10)
                }
                val endedSafe = jobManager.endedJobs.value.find { it.id == safeJob.id }
                assertNotNull(endedSafe)
                assertEquals(JobStatus.Completed, endedSafe.status, "Valid _outputFile should complete cleanly: ${endedSafe.errorMessage}")
                val safeOut = File(appDataDir, "$FLOW_WORKSPACE_SUBDIR/cap_e2e_out.txt")
                assertTrue(safeOut.exists(), "Valid relative _outputFile must be written inside $FLOW_WORKSPACE_SUBDIR")
                assertTrue(safeOut.readText().contains("CAP_OUTPUT"))
            } finally {
                worker.stop()
            }
        } finally {
            deleteRecursively(Path(tempRoot.absolutePath))
        }
    }
}
