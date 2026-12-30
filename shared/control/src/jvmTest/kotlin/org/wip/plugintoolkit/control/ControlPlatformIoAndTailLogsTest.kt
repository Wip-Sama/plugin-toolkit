package org.wip.plugintoolkit.control

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.wip.plugintoolkit.control.local.SystemControlHandler
import org.wip.plugintoolkit.control.local.countOrphanSandboxesInRoot
import org.wip.plugintoolkit.control.local.readLastLinesBounded
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.core.PortableSystemConfig
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.ScratchDiskManager
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.repository.logic.RepoManager
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ControlPlatformIoAndTailLogsTest {

    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("ptk_ctrl_io_test").toFile()
    }

    @AfterTest
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun buildSystemHandler(dataDir: File): SystemControlHandler {
        val systemConfig = PortableSystemConfig(dataDir.absolutePath)
        val settingsRepo = mockk<SettingsRepository>(relaxed = true)
        every { settingsRepo.settings } returns MutableStateFlow(AppSettings())
        every { settingsRepo.getSettingsDir() } returns dataDir.absolutePath
        every { settingsRepo.getJobsDir() } returns File(dataDir, "jobs").absolutePath

        val pluginManager = mockk<PluginManager>(relaxed = true)
        every { pluginManager.installedPlugins } returns MutableStateFlow(emptyList())
        every { pluginManager.loadedPlugins } returns MutableStateFlow(emptySet())

        val jobManager = mockk<JobManager>(relaxed = true)
        every { jobManager.jobs } returns MutableStateFlow(emptyList())

        val flowRepo = mockk<FlowRepository>(relaxed = true)
        every { flowRepo.flows } returns MutableStateFlow(emptyList())

        val repoManager = mockk<RepoManager>(relaxed = true)
        every { repoManager.repositories } returns MutableStateFlow(emptyList())

        return SystemControlHandler(
            systemConfig = systemConfig,
            settingsRepository = settingsRepo,
            pluginManager = pluginManager,
            jobManager = jobManager,
            flowRepository = flowRepo,
            repoManager = repoManager,
            scratchDiskManager = mockk<ScratchDiskManager>(relaxed = true),
            repoInstallService = mockk(relaxed = true),
            updateOrchestrator = mockk(relaxed = true),
            guiBridge = NoOpGuiBridge,
            ownerTypeProvider = { "CLI" },
            pidProvider = { 1234L },
            activeCapabilitiesProvider = { emptySet() }
        )
    }

    @Test
    fun testReadLastLinesBoundedEmptyAndMixedLineEndings() = runTest {
        val emptyFile = File(tempDir, "empty.log").apply { writeText("") }
        assertEquals(emptyList(), readLastLinesBounded(emptyFile.absolutePath, 10))

        val mixedFile = File(tempDir, "mixed.log").apply {
            writeBytes("line1\r\n\r\nline2\n\nline3\rline4\r\n".toByteArray(Charsets.UTF_8))
        }
        assertEquals(listOf("line3", "line4"), readLastLinesBounded(mixedFile.absolutePath, 2))
        assertEquals(listOf("line1", "line2", "line3", "line4"), readLastLinesBounded(mixedFile.absolutePath, 10))
    }

    @Test
    fun testReadLastLinesBoundedLargeFileAndUtf8ChunkBoundaries() = runTest {
        val largeFile = File(tempDir, "large.log")
        largeFile.bufferedWriter(Charsets.UTF_8).use { writer ->
            repeat(50_000) { idx ->
                // Include multi-byte UTF-8 glyphs so 8 KiB chunk boundaries cut mid-character.
                writer.write("entry-$idx-€-λ-🚀-payload-${"x".repeat(40)}\n")
            }
        }
        assertTrue(largeFile.length() > 3_000_000L)

        val tail = readLastLinesBounded(largeFile.absolutePath, maxLines = 5, maxBytes = 64L * 1024L)
        assertEquals(5, tail.size)
        for (i in 0 until 5) {
            val expectedIdx = 49_995 + i
            assertTrue(tail[i].startsWith("entry-$expectedIdx-€-λ-🚀-payload-"), "Unexpected line: ${tail[i]}")
            assertFalse(tail[i].contains('\uFFFD'), "Found UTF-8 replacement character in '${tail[i]}'")
        }
    }

    @Test
    fun testReadLastLinesBoundedByteCapOnSingleLineAndMidLineCut() = runTest {
        val singleHugeLine = File(tempDir, "huge_line.log").apply {
            writeText("A".repeat(2000), Charsets.UTF_8)
        }
        val capped = readLastLinesBounded(singleHugeLine.absolutePath, maxLines = 10, maxBytes = 128L)
        assertEquals(1, capped.size)
        assertEquals(128, capped.single().length)

        val midLineFile = File(tempDir, "mid_line.log").apply {
            // Two lines where a 25-byte cap cuts into the middle of the first line.
            writeText("0123456789abcdefghij\nLAST_LINE\n", Charsets.UTF_8)
        }
        val midCutLines = readLastLinesBounded(midLineFile.absolutePath, maxLines = 5, maxBytes = 25L)
        assertEquals(listOf("LAST_LINE"), midCutLines)

        val exactBoundaryFile = File(tempDir, "exact.log").apply {
            writeText("FIRST\nSECOND\n", Charsets.UTF_8)
        }
        // "SECOND\n" is 7 bytes, so pos lands right after '\n'.
        val exactLines = readLastLinesBounded(exactBoundaryFile.absolutePath, maxLines = 5, maxBytes = 7L)
        assertEquals(listOf("SECOND"), exactLines)
    }

    @Test
    fun testCountOrphanSandboxesInRootAlignsWithSandboxCleanupRules() {
        val jobsDir = File(tempDir, "jobs").apply { mkdirs() }
        // Orphan with sandbox/ -> counted
        File(jobsDir, "orphan-1/sandbox").mkdirs()
        // Active job with sandbox/ -> excluded
        File(jobsDir, "active-1/sandbox").mkdirs()
        // Inactive job with metadata only (no sandbox/) -> excluded
        File(jobsDir, "meta-only").apply { mkdirs() }
        File(jobsDir, "meta-only/job.json").writeText("{}")
        // Regular file in jobs/ -> excluded
        File(jobsDir, "stray.txt").writeText("ignored")
        // Unsafe segment name with ".." -> excluded
        File(jobsDir, "bad..name/sandbox").mkdirs()

        // Optional symlink test (gracefully skipped if OS forbids unprivileged symlink creation on Windows).
        val externalDir = Files.createTempDirectory("ptk_ext_target").toFile()
        try {
            val symlinkSandboxParent = File(jobsDir, "orphan-link").apply { mkdirs() }
            val linkCreated = runCatching {
                Files.createSymbolicLink(
                    File(symlinkSandboxParent, "sandbox").toPath(),
                    externalDir.toPath()
                )
            }.isSuccess

            val expectedCount = if (linkCreated) 2 else 1
            assertEquals(expectedCount, countOrphanSandboxesInRoot(tempDir.absolutePath, setOf("active-1")))

            // Symlinked jobs root must be ignored and return 0.
            val altRoot = Files.createTempDirectory("ptk_alt_root").toFile()
            try {
                val jobsLinkCreated = runCatching {
                    Files.createSymbolicLink(File(altRoot, "jobs").toPath(), jobsDir.toPath())
                }.isSuccess
                if (jobsLinkCreated) {
                    assertEquals(0, countOrphanSandboxesInRoot(altRoot.absolutePath, emptySet()))
                }
            } finally {
                altRoot.deleteRecursively()
            }
        } finally {
            externalDir.deleteRecursively()
        }
    }

    @Test
    fun testTailLogsResolvesSpecificDefaultAndMissingFiles() = runTest {
        val dataDir = File(tempDir, "appData").apply { mkdirs() }
        val systemConfig = PortableSystemConfig(dataDir.absolutePath)
        val logsDir = File(dataDir, systemConfig.LOGS_DIR_NAME).apply { mkdirs() }
        val handler = buildSystemHandler(dataDir)

        val noLogsEx = assertFailsWith<ToolkitException> { handler.tailLogs(10, null) }
        assertEquals(ToolkitErrorCode.NOT_FOUND, noLogsEx.code)

        val older = File(logsDir, "2026-12-01.log").apply { writeText("old-1\nold-2\nold-3\n") }
        File(logsDir, "2026-12-27.log").apply { writeText("new-1\nnew-2\nnew-3\n") }
        File(logsDir, "2026-12-28.txt").apply { writeText("non-log\n") }

        val defaultTail = handler.tailLogs(lines = 2, fileName = null)
        assertTrue(defaultTail.filePath.endsWith("2026-12-27.log"))
        assertEquals(listOf("new-2", "new-3"), defaultTail.lines)

        val specificTail = handler.tailLogs(lines = 1, fileName = older.name)
        assertTrue(specificTail.filePath.endsWith("2026-12-01.log"))
        assertEquals(listOf("old-3"), specificTail.lines)

        val missingEx = assertFailsWith<ToolkitException> { handler.tailLogs(10, "missing.log") }
        assertEquals(ToolkitErrorCode.NOT_FOUND, missingEx.code)
    }
}
