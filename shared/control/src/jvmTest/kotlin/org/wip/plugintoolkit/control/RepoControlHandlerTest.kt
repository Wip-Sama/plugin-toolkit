package org.wip.plugintoolkit.control

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.wip.plugintoolkit.control.local.RepoControlHandler
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.features.flows.logic.FlowConflictPolicy
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import org.wip.plugintoolkit.features.repository.logic.AddRepoOutcome
import org.wip.plugintoolkit.features.repository.logic.RepoInstallService
import org.wip.plugintoolkit.features.repository.logic.RepoManager
import org.wip.plugintoolkit.features.repository.model.ExtensionFlow
import org.wip.plugintoolkit.features.repository.model.ExtensionPlugin
import org.wip.plugintoolkit.features.repository.model.ExtensionRepo
import org.wip.plugintoolkit.features.repository.model.RepoIndex
import org.wip.plugintoolkit.features.repository.model.RepoValidationResult
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.ExtensionSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RepoControlHandlerTest {

    @Test
    fun testAddRepoUsesDirectReturnedRepoAndMapsOutcomes() = runTest {
        val addedRepo = ExtensionRepo(name = "Direct Repo", url = "https://example.com/index.json", signPublicKey = "pk")
        val unrelatedRepo = ExtensionRepo(name = "Other Repo", url = "https://other.example/index.json")

        val settingsRepo = mockk<SettingsRepository>(relaxed = true) {
            every { settings } returns MutableStateFlow(AppSettings())
            coEvery { flush() } returns Unit
        }
        val repoManager = mockk<RepoManager>(relaxed = true) {
            // Repositories list deliberately ends with unrelatedRepo so any .last() bug is caught immediately.
            every { repositories } returns MutableStateFlow(listOf(addedRepo, unrelatedRepo))
            every { plugins } returns MutableStateFlow(emptyMap())
            every { flows } returns MutableStateFlow(emptyMap())
            coEvery { addRepositoryWithResult("https://example.com/index.json") } returns AddRepoOutcome.Success(addedRepo)
            coEvery { addRepositoryWithResult("https://dup.example/index.json") } returns AddRepoOutcome.AlreadyAdded
            coEvery { addRepositoryWithResult("bad-url") } returns AddRepoOutcome.Error("Invalid URL")
        }
        val handler = RepoControlHandler(
            settingsRepository = settingsRepo,
            pluginManager = mockk(relaxed = true) { every { installedPlugins } returns MutableStateFlow(emptyList()) },
            flowRepository = mockk(relaxed = true) { every { flows } returns MutableStateFlow(emptyList()) },
            repoManager = repoManager,
            repoInstallService = mockk(relaxed = true)
        )

        val summary = handler.addRepo("https://example.com/index.json")
        assertEquals("Direct Repo", summary.name)
        assertEquals("https://example.com/index.json", summary.url)
        assertTrue(summary.signed)
        coVerify(exactly = 1) { settingsRepo.flush() }

        assertEquals(
            ToolkitErrorCode.CONFLICT,
            assertFailsWith<ToolkitException> { handler.addRepo("https://dup.example/index.json") }.code
        )
        assertEquals(
            ToolkitErrorCode.INVALID_PARAMS,
            assertFailsWith<ToolkitException> { handler.addRepo("bad-url") }.code
        )
    }

    @Test
    fun testRepoListingValidationRefreshConflictsAndRemoteFlowInstall() = runTest {
        val remoteRepo = ExtensionRepo(name = "Remote", url = "https://remote.example/index.json")
        val localRepo = ExtensionRepo(name = "Local", url = "/repos/local/index.json")
        val extPlugin = ExtensionPlugin(
            name = "SamplePlugin",
            fileName = "sample.jar",
            pkg = "org.sample",
            version = "2.0.0",
            description = "desc",
            repoUrl = remoteRepo.url
        )
        val extFlow = ExtensionFlow(
            name = "SampleFlow",
            fileName = "sample.flow.zip",
            version = "2.0.0",
            description = "flow desc",
            repoUrl = remoteRepo.url
        )

        val settingsRepo = mockk<SettingsRepository>(relaxed = true) {
            every { settings } returns MutableStateFlow(
                AppSettings(extensions = ExtensionSettings(packageSourceOverrides = mapOf("org.sample" to remoteRepo.url)))
            )
            coEvery { flush() } returns Unit
        }
        val pluginManager = mockk<PluginManager>(relaxed = true) {
            every { installedPlugins } returns MutableStateFlow(
                listOf(InstalledPlugin("org.sample", "Sample", "1.0.0", "/plugins/org.sample"))
            )
        }
        val flowRepo = mockk<FlowRepository>(relaxed = true) {
            every { flows } returns MutableStateFlow(listOf(Flow(name = "SampleFlow", version = "1.0.0")))
        }
        val repoManager = mockk<RepoManager>(relaxed = true) {
            every { repositories } returns MutableStateFlow(listOf(remoteRepo, localRepo))
            every { plugins } returns MutableStateFlow(mapOf(remoteRepo.url to listOf(extPlugin)))
            every { flows } returns MutableStateFlow(mapOf(remoteRepo.url to listOf(extFlow)))
            coEvery { validateRepository("good") } returns RepoValidationResult.Valid("Good", 1, 2, RepoIndex(), isLocal = false)
            coEvery { validateRepository("bad") } returns RepoValidationResult.Invalid("Broken")
            coEvery { validateRepository("idle") } returns RepoValidationResult.Idle
        }
        val repoInstallService = mockk<RepoInstallService>(relaxed = true) {
            every { detectPackageConflicts(any(), any()) } returns mapOf("org.sample" to listOf(remoteRepo, localRepo))
            coEvery { installRemoteFlow(extFlow, FlowConflictPolicy.KEEP_IMPORTED) } returns
                Result.success(listOf(Flow(name = "SampleFlow", version = "2.0.0")))
        }

        val handler = RepoControlHandler(settingsRepo, pluginManager, flowRepo, repoManager, repoInstallService)

        assertEquals(2, handler.listRepos("all").size)
        assertEquals(listOf("Remote"), handler.listRepos("remote").map { it.name })
        assertEquals(listOf("Local"), handler.listRepos("local").map { it.name })

        assertTrue(handler.validateRepo("good").valid)
        assertFalse(handler.validateRepo("bad").valid)
        assertFalse(handler.validateRepo("idle").valid)

        handler.refreshRepo("remote")
        handler.refreshAllRepos()
        handler.removeRepo("local")
        assertEquals(ToolkitErrorCode.NOT_FOUND, assertFailsWith<ToolkitException> { handler.removeRepo("unknown") }.code)

        assertEquals(listOf("org.sample"), handler.listRemotePlugins(null, "sample", "updates").map { it.pkg })
        assertEquals(emptyList(), handler.listRemotePlugins(null, null, "not-installed"))
        assertEquals(listOf("SampleFlow"), handler.listRemoteFlows(remoteRepo.url, "flow", "installed").map { it.name })
        assertEquals(remoteRepo.url, handler.listRepoConflicts().single().selectedRepoUrl)

        handler.setPackageSourceOverride("org.sample", localRepo.url)
        val installedFlows = handler.installRemoteFlow("SampleFlow", remoteRepo.url, FlowConflictPolicy.KEEP_IMPORTED)
        assertEquals(listOf("SampleFlow"), installedFlows.importedNames)
        assertEquals(
            ToolkitErrorCode.NOT_FOUND,
            assertFailsWith<ToolkitException> { handler.installRemoteFlow("Missing", null, FlowConflictPolicy.FAIL) }.code
        )
    }
}
