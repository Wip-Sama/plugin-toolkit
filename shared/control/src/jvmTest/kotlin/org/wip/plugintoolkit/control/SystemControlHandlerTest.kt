package org.wip.plugintoolkit.control

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.control.local.SystemControlHandler
import org.wip.plugintoolkit.control.model.FileAccessConfigDto
import org.wip.plugintoolkit.control.model.GuiNavigationTarget
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.core.PortableSystemConfig
import org.wip.plugintoolkit.core.update.AppUpdateOrchestrator
import org.wip.plugintoolkit.core.update.UpdateDownloadOutcome
import org.wip.plugintoolkit.core.update.UpdateInfo
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.ScratchDiskManager
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.repository.logic.InteractiveToolDescriptor
import org.wip.plugintoolkit.features.repository.logic.RepoInstallService
import org.wip.plugintoolkit.features.repository.logic.RepoManager
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.CacheManagementMode
import org.wip.plugintoolkit.features.settings.model.FileAccessMode
import org.wip.plugintoolkit.features.settings.model.ScratchDiskConfig
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SystemControlHandlerTest {

    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("ptk_sys_ctrl_test").toFile()
    }

    @AfterTest
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun testStatusPathsCacheDoctorUpdatesConfigAndDevUtilities() = runTest {
        val systemConfig = PortableSystemConfig(tempDir.absolutePath)
        val settingsFlow = MutableStateFlow(
            AppSettings().let {
                it.copy(
                    general = it.general.copy(
                        cacheManagement = CacheManagementMode.ApplicationManaged,
                        scratchDisks = listOf(ScratchDiskConfig(id = "sd1", path = tempDir.absolutePath, priority = 1, enabled = true))
                    )
                )
            }
        )
        val settingsRepo = mockk<SettingsRepository>(relaxed = true) {
            every { settings } returns settingsFlow
            every { getSettingsDir() } returns tempDir.absolutePath
            every { getJobsDir() } returns File(tempDir, "jobs").absolutePath
            every { updateSettings(any()) } answers {
                settingsFlow.value = firstArg<(AppSettings) -> AppSettings>()(settingsFlow.value)
            }
            coEvery { flush() } returns Unit
        }
        val pluginManager = mockk<PluginManager>(relaxed = true) {
            every { installedPlugins } returns MutableStateFlow(emptyList())
            every { loadedPlugins } returns MutableStateFlow(emptySet())
        }
        val jobManager = mockk<JobManager>(relaxed = true) {
            every { jobs } returns MutableStateFlow(emptyList())
        }
        val flowRepo = mockk<FlowRepository>(relaxed = true) {
            every { flows } returns MutableStateFlow(emptyList())
        }
        val repoManager = mockk<RepoManager>(relaxed = true) {
            every { repositories } returns MutableStateFlow(emptyList())
        }
        val scratchDiskManager = mockk<ScratchDiskManager>(relaxed = true) {
            every { isDiskUsable(any()) } returns true
        }
        val cap = Capability("tool", "Interactive tool", returnType = DataType.Primitive(PrimitiveType.STRING), isInteractive = true)
        val repoInstallService = mockk<RepoInstallService>(relaxed = true) {
            every { discoverInteractiveTools() } returns listOf(InteractiveToolDescriptor("org.ui", "UI", cap))
        }
        val updateInfo = UpdateInfo("9.9.9", "notes", "https://example.com/app.msi", "app.msi", 1024L, "abc")
        val orchestrator = mockk<AppUpdateOrchestrator>()
        coEvery { orchestrator.checkForUpdates() } returnsMany listOf(null, updateInfo, null, updateInfo, updateInfo, updateInfo)
        coEvery { orchestrator.prepareAndDownload(updateInfo, forceStopJobs = false) } returns
            UpdateDownloadOutcome.NeedsConfirmation(updateInfo, runningJobCount = 2)
        coEvery { orchestrator.prepareAndDownload(updateInfo, forceStopJobs = true) } returnsMany listOf(
            UpdateDownloadOutcome.ReadyToInstall("/tmp/app.msi", cached = true),
            UpdateDownloadOutcome.Failed("checksum mismatch")
        )
        val guiBridge = mockk<GuiBridge>()
        every { guiBridge.isGuiAvailable } returns true
        coEvery { guiBridge.launchInteractiveTool("org.ui", "tool", any()) } returns true
        coEvery { guiBridge.focusWindow() } returns true
        coEvery { guiBridge.navigate(GuiNavigationTarget.Plugins) } returns true

        val handler = SystemControlHandler(
            systemConfig = systemConfig,
            settingsRepository = settingsRepo,
            pluginManager = pluginManager,
            jobManager = jobManager,
            flowRepository = flowRepo,
            repoManager = repoManager,
            scratchDiskManager = scratchDiskManager,
            repoInstallService = repoInstallService,
            updateOrchestrator = orchestrator,
            guiBridge = guiBridge,
            ownerTypeProvider = { "CLI" },
            pidProvider = { 42L },
            activeCapabilitiesProvider = { emptySet() }
        )

        val status = handler.getSystemStatus()
        assertEquals("CLI", status.ownerType)
        assertEquals(42L, status.pid)
        assertTrue(status.isPortable)
        assertTrue(handler.getSystemPaths().appDataDir.isNotBlank())

        val cacheDir = File(systemConfig.getCacheDir(systemManaged = false)).apply { mkdirs() }
        File(cacheDir, "item.bin").writeBytes(ByteArray(16))
        assertEquals(1, handler.getCacheStatus().fileCount)
        assertEquals(0, handler.cleanCache().fileCount)

        assertTrue(handler.runDoctor().healthy)

        assertFalse(handler.checkForUpdates().updateAvailable)
        assertEquals("9.9.9", handler.checkForUpdates().latestVersion)
        assertEquals("UP_TO_DATE", handler.installUpdate(false).status)
        assertEquals("NEEDS_CONFIRMATION", handler.installUpdate(false).status)
        assertEquals("READY", handler.installUpdate(true).status)
        assertEquals("FAILED", handler.installUpdate(true).status)

        assertEquals(listOf("tool"), handler.listInteractiveTools("org.ui").map { it.capabilityName })
        assertTrue(handler.launchInteractiveTool("org.ui", "tool", emptyMap()))
        assertTrue(handler.focusGui())
        assertTrue(handler.navigateGui(GuiNavigationTarget.Plugins))

        assertTrue(handler.listSettings("logging").isNotEmpty())
        assertEquals("Info", handler.getSetting("logging.level").value)
        assertEquals("Debug", handler.setSetting("logging.level", "Debug").value)
        assertTrue(handler.resetSettings("logging.level").isNotEmpty())

        val access = handler.setFileAccessConfig(FileAccessConfigDto(FileAccessMode.Whitelist, listOf("/a", "/a"), listOf("/b")))
        assertEquals(listOf("/a"), access.blacklistedDirectories)
        assertEquals(FileAccessMode.Whitelist, handler.getFileAccessConfig().mode)

        assertEquals(1, handler.testScratchDisks().size)
        assertEquals(1, handler.setScratchDisks(settingsFlow.value.general.scratchDisks).size)

        assertFalse(handler.getStartupConfig().supported)
        assertEquals(
            ToolkitErrorCode.UNSUPPORTED,
            assertFailsWith<ToolkitException> { handler.setStartupConfig(true, true) }.code
        )

        assertTrue(handler.generateKeyPair().publicKeyBase64.isNotBlank())
        assertEquals(
            ToolkitErrorCode.NOT_FOUND,
            assertFailsWith<ToolkitException> { handler.verifyJar(File(tempDir, "missing.jar").absolutePath, "key") }.code
        )
    }

    @Test
    fun testListLogFilesAndTailLogsPickActiveLogBeforeRotatedArchives() = runTest {
        val systemConfig = PortableSystemConfig(tempDir.absolutePath)
        val settingsFlow = MutableStateFlow(AppSettings())
        val settingsRepo = mockk<SettingsRepository>(relaxed = true) {
            every { settings } returns settingsFlow
            every { getSettingsDir() } returns tempDir.absolutePath
            every { getJobsDir() } returns File(tempDir, "jobs").absolutePath
        }
        val handler = SystemControlHandler(
            systemConfig = systemConfig,
            settingsRepository = settingsRepo,
            pluginManager = mockk(relaxed = true),
            jobManager = mockk(relaxed = true),
            flowRepository = mockk(relaxed = true),
            repoManager = mockk(relaxed = true),
            scratchDiskManager = mockk(relaxed = true),
            repoInstallService = mockk(relaxed = true),
            updateOrchestrator = mockk(relaxed = true),
            guiBridge = mockk(relaxed = true),
            ownerTypeProvider = { "CLI" },
            pidProvider = { 1L },
            activeCapabilitiesProvider = { emptySet() }
        )

        val logsDir = File(tempDir, systemConfig.LOGS_DIR_NAME).apply { mkdirs() }
        File(logsDir, "2026_05_08.log.gz").writeBytes(byteArrayOf(1, 2, 3))
        File(logsDir, "2026_05_09.1.log.gz").writeBytes(byteArrayOf(1, 2, 3))
        File(logsDir, "2026_05_09.log").writeText("yesterday active\n")
        File(logsDir, "2026_05_10.1.log").writeText("rotated 1\n")
        File(logsDir, "2026_05_10.2.log").writeText("rotated 2\n")
        File(logsDir, "2026_05_10.10.log").writeText("rotated 10\n")
        File(logsDir, "2026_05_10.log").writeText("active line 1\nactive line 2\n")

        val listedNames = handler.listLogFiles().map { it.name }
        assertEquals(
            listOf(
                "2026_05_10.log",
                "2026_05_10.10.log",
                "2026_05_10.2.log",
                "2026_05_10.1.log",
                "2026_05_09.log",
                "2026_05_09.1.log.gz",
                "2026_05_08.log.gz"
            ),
            listedNames,
            "Active yyyy_MM_dd.log must sort ahead of rotated files and older days"
        )

        val tail = handler.tailLogs(lines = 5, fileName = null)
        assertTrue(
            tail.filePath.endsWith("/2026_05_10.log"),
            "tailLogs(fileName=null) must always pick the active yyyy_MM_dd.log, got: ${tail.filePath}"
        )
        assertEquals(listOf("active line 1", "active line 2"), tail.lines)
    }
}
