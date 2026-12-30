package org.wip.plugintoolkit.cli

import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.parse
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.wip.plugintoolkit.cli.core.CliExitCodes
import org.wip.plugintoolkit.cli.core.CliPathInstaller
import org.wip.plugintoolkit.control.ConnectedToolkitSession
import org.wip.plugintoolkit.control.ToolkitClient
import org.wip.plugintoolkit.control.model.DoctorCheckDto
import org.wip.plugintoolkit.control.model.DoctorReportDto
import org.wip.plugintoolkit.control.model.FileAccessConfigDto
import org.wip.plugintoolkit.control.model.ScratchDiskStatusDto
import org.wip.plugintoolkit.control.model.StartupConfigDto
import org.wip.plugintoolkit.control.model.SystemPathsDto
import org.wip.plugintoolkit.control.model.SystemStatusDto
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.core.utils.LockOwnerType
import org.wip.plugintoolkit.features.settings.logic.SettingDescriptor
import org.wip.plugintoolkit.features.settings.model.FileAccessMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SystemAndConfigCommandsTest {

    private data class CliRunResult(val stdout: List<String>, val stderr: List<String>, val exitCode: Int)

    private fun runCli(client: ToolkitClient, vararg args: String, isAttached: Boolean = true): CliRunResult {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val cli = PluginToolkitCli(
            sessionFactory = {
                ConnectedToolkitSession(
                    client = client,
                    isAttached = isAttached,
                    hostPid = 1234L,
                    hostOwnerType = LockOwnerType.DESKTOP,
                    cleanup = {}
                )
            },
            stdoutWriter = { out.add(it) },
            stderrWriter = { err.add(it) },
            stdinInteractiveProvider = { false }
        )
        val exitCode = try {
            cli.parse(args.toList())
            0
        } catch (pr: ProgramResult) {
            pr.statusCode
        }
        return CliRunResult(out, err, exitCode)
    }

    @Test
    fun testSystemStatusPathsAndDoctorJsonPurity() {
        val client = mockk<ToolkitClient>(relaxed = true)
        coEvery { client.getSystemStatus() } returns SystemStatusDto(
            appVersion = "5.0.0",
            ownerType = "DESKTOP",
            isPortable = false,
            guiAvailable = true,
            pid = 1234L,
            installedPluginsCount = 2,
            loadedPluginsCount = 2,
            flowsCount = 1,
            activeJobsCount = 0,
            queuedJobsCount = 0,
            pausedJobsCount = 0,
            reposCount = 1,
            usedMemoryBytes = 100_000L,
            maxMemoryBytes = 2_000_000L
        )
        coEvery { client.getSystemPaths() } returns SystemPathsDto(
            appDataDir = "/data",
            settingsFile = "/data/settings.json",
            pluginsDir = "/data/plugins",
            flowsDir = "/data/flows",
            jobsDir = "/data/jobs",
            logsDir = "/data/logs",
            cacheDir = "/cache"
        )
        coEvery { client.runDoctor() } returns DoctorReportDto(
            healthy = true,
            checks = listOf(DoctorCheckDto("data-dir", "Data Dir", true, "Writable"))
        )

        val statusRes = runCli(client, "--json", "system", "status")
        assertEquals(0, statusRes.exitCode)
        assertTrue(statusRes.stderr.isEmpty(), "No stderr noise expected on success")
        val statusObj = Json.parseToJsonElement(statusRes.stdout.joinToString("\n")).jsonObject
        assertEquals("5.0.0", statusObj["appVersion"]?.jsonPrimitive?.content)
        assertEquals(2, statusObj["loadedPluginsCount"]?.jsonPrimitive?.int)

        val pathsRes = runCli(client, "--json", "system", "paths")
        assertEquals(0, pathsRes.exitCode)
        val pathsObj = Json.parseToJsonElement(pathsRes.stdout.joinToString("\n")).jsonObject
        assertEquals("/data/settings.json", pathsObj["settingsFile"]?.jsonPrimitive?.content)

        val doctorRes = runCli(client, "--json", "system", "doctor")
        assertEquals(0, doctorRes.exitCode)
        val doctorObj = Json.parseToJsonElement(doctorRes.stdout.joinToString("\n")).jsonObject
        assertTrue(doctorObj["healthy"]?.jsonPrimitive?.boolean == true)
    }

    @Test
    fun testConfigCommandsAndSettingsAlias() {
        val client = mockk<ToolkitClient>(relaxed = true)
        val desc = SettingDescriptor("jobs.maxConcurrentJobs", "jobs", "int", "4", "2", "Max concurrent jobs", range = "1..10")
        coEvery { client.getSetting("jobs.maxConcurrentJobs") } returns desc
        coEvery { client.setSetting("jobs.maxConcurrentJobs", "4") } returns desc
        coEvery { client.getFileAccessConfig() } returns FileAccessConfigDto(FileAccessMode.Blacklist, emptyList(), emptyList())
        coEvery { client.setFileAccessConfig(any()) } returns FileAccessConfigDto(FileAccessMode.Whitelist, emptyList(), emptyList())
        coEvery { client.listScratchDisks() } returns listOf(ScratchDiskStatusDto("d1", "/scratch", 1, true, true))
        coEvery { client.getStartupConfig() } returns StartupConfigDto(enabled = false, minimized = true, supported = true)

        val getRes = runCli(client, "--json", "settings", "get", "jobs.maxConcurrentJobs")
        assertEquals(0, getRes.exitCode)
        assertEquals("4", Json.parseToJsonElement(getRes.stdout.joinToString("\n")).jsonObject["value"]?.jsonPrimitive?.content)

        val setRes = runCli(client, "--json", "config", "set", "jobs.maxConcurrentJobs", "4")
        assertEquals(0, setRes.exitCode)

        val faRes = runCli(client, "--json", "config", "file-access", "mode", "whitelist")
        assertEquals(0, faRes.exitCode)

        val sdRes = runCli(client, "--json", "config", "scratch-disks", "list")
        assertEquals(0, sdRes.exitCode)

        val stRes = runCli(client, "--json", "config", "startup", "status")
        assertEquals(0, stRes.exitCode)
    }

    @Test
    fun testErrorExitCodeMapping() {
        val client = mockk<ToolkitClient>(relaxed = true)
        coEvery { client.getSetting("missing.key") } throws ToolkitException(ToolkitErrorCode.NOT_FOUND, "Unknown key")
        coEvery { client.setSetting("jobs.maxConcurrentJobs", "999") } throws ToolkitException(ToolkitErrorCode.INVALID_PARAMS, "Out of range")
        coEvery { client.getSystemStatus() } throws ToolkitException(ToolkitErrorCode.IPC_ERROR, "Unreachable")

        assertEquals(CliExitCodes.NOT_FOUND, runCli(client, "--json", "config", "get", "missing.key").exitCode)
        assertEquals(CliExitCodes.USAGE_OR_VALIDATION, runCli(client, "--json", "config", "set", "jobs.maxConcurrentJobs", "999").exitCode)
        assertEquals(CliExitCodes.IPC_ERROR, runCli(client, "--json", "system", "status").exitCode)
    }

    @Test
    fun testResetRequiresYesInNonInteractiveMode() {
        val client = mockk<ToolkitClient>(relaxed = true)
        val res = runCli(client, "config", "reset", "--all")
        assertEquals(CliExitCodes.USAGE_OR_VALIDATION, res.exitCode)
        assertTrue(res.stderr.any { it.contains("--yes") })
    }

    @Test
    fun testInstallCliPrintAndPathInstallerPlan() {
        val client = mockk<ToolkitClient>(relaxed = true)
        val winPlan = CliPathInstaller.buildInstallPlan(
            binDir = "C:\\Program Files\\PluginToolkit\\cli\\bin",
            osFamily = CliPathInstaller.OsFamily.WINDOWS,
            pathEnv = "C:\\Windows\\System32;c:\\program files\\plugintoolkit\\cli\\bin\\"
        )
        assertTrue(winPlan.alreadyOnPath)

        val linuxPlan = CliPathInstaller.buildInstallPlan(
            binDir = "/opt/plugintoolkit/cli/bin",
            osFamily = CliPathInstaller.OsFamily.LINUX,
            pathEnv = "/usr/bin:/bin"
        )
        assertTrue(!linuxPlan.alreadyOnPath)
        assertTrue(linuxPlan.shellInstruction.contains("export PATH="))

        val res = runCli(client, "--json", "system", "install-cli", "--bin-dir", "/opt/plugintoolkit/cli/bin", "--print")
        assertEquals(0, res.exitCode)
        val obj = Json.parseToJsonElement(res.stdout.joinToString("\n")).jsonObject
        assertTrue(obj["command"]?.jsonPrimitive?.content?.isNotBlank() == true)
    }
}
