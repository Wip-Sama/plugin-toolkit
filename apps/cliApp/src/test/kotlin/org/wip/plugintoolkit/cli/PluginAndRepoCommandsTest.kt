package org.wip.plugintoolkit.cli

import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.parse
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.wip.plugintoolkit.control.ConnectedToolkitSession
import org.wip.plugintoolkit.control.ToolkitClient
import org.wip.plugintoolkit.control.model.FlowImportResultDto
import org.wip.plugintoolkit.control.model.GuiNavigationTarget
import org.wip.plugintoolkit.control.model.InteractiveToolDto
import org.wip.plugintoolkit.control.model.JarVerifyResultDto
import org.wip.plugintoolkit.control.model.KeyPairDto
import org.wip.plugintoolkit.control.model.PluginSettingsMutationResultDto
import org.wip.plugintoolkit.control.model.PluginSummaryDto
import org.wip.plugintoolkit.control.model.RepoSummaryDto
import org.wip.plugintoolkit.control.model.RepoValidationDto
import org.wip.plugintoolkit.core.utils.LockOwnerType
import org.wip.plugintoolkit.features.plugin.logic.PluginSettingsSnapshot
import org.wip.plugintoolkit.features.plugin.model.PluginSettingsStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PluginAndRepoCommandsTest {

    private fun runCli(client: ToolkitClient, vararg args: String): Pair<Int, List<String>> {
        val out = mutableListOf<String>()
        val cli = PluginToolkitCli(
            sessionFactory = {
                ConnectedToolkitSession(client, true, 100L, LockOwnerType.DESKTOP, cleanup = {})
            },
            stdoutWriter = { out.add(it) },
            stderrWriter = {},
            stdinInteractiveProvider = { false }
        )
        val code = try {
            cli.parse(args.toList())
            0
        } catch (pr: ProgramResult) {
            pr.statusCode
        }
        return code to out
    }

    @Test
    fun testPluginListLifecycleSettingsAndAlias() {
        val client = mockk<ToolkitClient>(relaxed = true)
        val sample = PluginSummaryDto(
            pkg = "org.wip.demo",
            name = "Demo",
            version = "1.0.0",
            isEnabled = true,
            isLoaded = true,
            isLoading = false,
            isValidated = true,
            isLockedInUse = false,
            isCompatible = true,
            status = "VALIDATED",
            installPath = "/plugins/demo"
        )
        coEvery { client.listPlugins(null, false, false, false, null) } returns listOf(sample)
        coEvery { client.setPluginEnabled("org.wip.demo", false) } returns sample.copy(isEnabled = false)
        coEvery { client.loadPlugin("org.wip.demo") } returns sample
        coEvery { client.getPluginSettings("org.wip.demo", false) } returns PluginSettingsSnapshot(
            pkg = "org.wip.demo",
            entries = emptyList(),
            locks = emptyMap(),
            store = PluginSettingsStore(settings = mapOf("token" to JsonPrimitive("********")))
        )
        coEvery { client.setPluginSetting("org.wip.demo", "token", "new-val", true) } returns
            PluginSettingsMutationResultDto("org.wip.demo", "token", true, "Updated")

        val (listCode, listOut) = runCli(client, "--json", "pl", "list")
        assertEquals(0, listCode)
        assertEquals("org.wip.demo", Json.parseToJsonElement(listOut.joinToString("\n")).jsonArray[0].jsonObject["pkg"]?.jsonPrimitive?.content)

        assertEquals(0, runCli(client, "plugin", "disable", "org.wip.demo").first)
        assertEquals(0, runCli(client, "plugin", "load", "org.wip.demo").first)
        assertEquals(0, runCli(client, "--json", "plugin", "settings", "list", "org.wip.demo").first)
        assertEquals(0, runCli(client, "plugin", "settings", "set", "org.wip.demo", "token", "new-val").first)
        coVerify { client.setPluginSetting("org.wip.demo", "token", "new-val", true) }
    }

    @Test
    fun testRepoInteractiveGuiAndDevCommands() {
        val client = mockk<ToolkitClient>(relaxed = true)
        coEvery { client.listRepos("all") } returns listOf(RepoSummaryDto("Local", "/repo/index.json", true))
        coEvery { client.validateRepo("/repo/index.json") } returns RepoValidationDto(true, "Local", 2, 1, true)
        coEvery { client.installRemoteFlow("MyFlow", null, any()) } returns FlowImportResultDto(listOf("MyFlow"), emptyList(), emptyMap())
        coEvery { client.listInteractiveTools(null) } returns listOf(InteractiveToolDto("org.wip.demo", "Demo", "editor", "Interactive UI"))
        coEvery { client.launchInteractiveTool("org.wip.demo", "editor", any()) } returns true
        coEvery { client.focusGui() } returns true
        coEvery { client.navigateGui(GuiNavigationTarget.JobDashboard) } returns true
        coEvery { client.generateKeyPair() } returns KeyPairDto("PRIV", "PUB")
        coEvery { client.verifyJar("/tmp/a.jar", "PUB") } returns JarVerifyResultDto("/tmp/a.jar", true)

        assertEquals(0, runCli(client, "--json", "repo", "list").first)
        assertEquals(0, runCli(client, "--json", "repo", "validate", "/repo/index.json").first)
        assertEquals(0, runCli(client, "--json", "repo", "install-flow", "MyFlow").first)
        assertEquals(0, runCli(client, "--json", "interactive", "list").first)
        assertEquals(0, runCli(client, "interactive", "launch", "org.wip.demo", "editor").first)
        assertEquals(0, runCli(client, "gui", "focus").first)
        assertEquals(0, runCli(client, "gui", "open", "jobs").first)

        val (kgCode, kgOut) = runCli(client, "--json", "dev", "keygen")
        assertEquals(0, kgCode)
        assertTrue(kgOut.joinToString("\n").contains("PUB"))
        assertEquals(0, runCli(client, "dev", "verify", "/tmp/a.jar", "--public-key", "PUB").first)
    }
}
