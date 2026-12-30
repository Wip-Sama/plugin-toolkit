package org.wip.plugintoolkit.cli.commands

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.NoOpCliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.wip.plugintoolkit.cli.core.CliExitCodes
import org.wip.plugintoolkit.cli.core.JobStreamRenderer
import org.wip.plugintoolkit.cli.core.OutputMode
import org.wip.plugintoolkit.cli.core.ToolkitSubcommand
import org.wip.plugintoolkit.control.StandaloneInitProfile
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.features.flows.logic.FlowConflictPolicy

class RepoCommand : NoOpCliktCommand(name = "repo") {
    override fun help(context: Context): String = "Manage remote and local plugin/flow repositories."

    init {
        subcommands(
            RepoListCommand(),
            RepoAddCommand(),
            RepoRemoveCommand(),
            RepoValidateCommand(),
            RepoRefreshCommand(),
            RepoPluginsCommand(),
            RepoFlowsCommand(),
            RepoConflictsCommand(),
            RepoOverrideCommand(),
            RepoInstallPluginCommand(),
            RepoInstallFlowCommand()
        )
    }
}

private val ALLOWED_REPO_TYPES = setOf("all", "remote", "local")
private val ALLOWED_REPO_PLUGIN_FILTERS = setOf("all", "installed", "updates", "not-installed", "incompatible")
private val ALLOWED_REPO_FLOW_FILTERS = setOf("all", "installed", "not-installed", "incompatible")

private class RepoListCommand : ToolkitSubcommand("list", "List configured repositories.") {
    private val type by option("--type", help = "all, remote, or local").default("all")

    override fun run() {
        val normalizedType = type.trim().lowercase()
        if (normalizedType !in ALLOWED_REPO_TYPES) {
            cliCtx.renderer.emitError(
                "Invalid --type '$type'. Allowed: all, remote, local.",
                ToolkitErrorCode.INVALID_PARAMS
            )
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val repos = session.client.listRepos(normalizedType)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(repos)
                OutputMode.QUIET -> repos.forEach { cliCtx.renderer.emitRaw(it.url) }
                OutputMode.HUMAN -> cliCtx.renderer.emitTable(
                    headers = listOf("Name", "Type", "Plugins", "Flows", "Signed", "URL / Path"),
                    rows = repos.map {
                        listOf(it.name, if (it.isLocal) "LOCAL" else "REMOTE", it.pluginCount.toString(), it.flowCount.toString(), it.signed.toString(), it.url)
                    },
                    emptyMessage = "No repositories configured."
                )
            }
        }
    }
}

private class RepoAddCommand : ToolkitSubcommand("add", "Add a remote repository URL or local index.json path.") {
    private val target by argument(name = "urlOrPath", help = "Repository index URL or local path")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val added = session.client.addRepo(target)
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(added)
            else cliCtx.renderer.emitInfo("Added repository '${added.name}' (${added.url}).")
        }
    }
}

private class RepoRemoveCommand : ToolkitSubcommand("remove", "Remove a configured repository by URL or name.") {
    private val target by argument(name = "urlOrName", help = "Repository URL or name")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            session.client.removeRepo(target)
            if (cliCtx.renderer.isMachineOutput) {
                cliCtx.renderer.emitJson(buildJsonObject { put("removed", target) })
            } else {
                cliCtx.renderer.emitInfo("Removed repository '$target'.")
            }
        }
    }
}

private class RepoValidateCommand : ToolkitSubcommand("validate", "Validate a repository index URL or local JSON file.") {
    private val target by argument(name = "urlOrPath", help = "Repository index URL or local path")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val result = session.client.validateRepo(target)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(result)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(result.valid.toString())
                OutputMode.HUMAN -> {
                    if (result.valid) {
                        cliCtx.renderer.emitInfo("Valid repository '${result.name}' (${result.pluginCount} plugins, ${result.flowCount} flows).")
                    } else {
                        cliCtx.renderer.emitError(result.error ?: "Repository validation failed.", ToolkitErrorCode.INVALID_PARAMS)
                    }
                }
            }
            if (!result.valid) throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
    }
}

private class RepoRefreshCommand : ToolkitSubcommand("refresh", "Refresh one repository or all repositories.") {
    private val target by argument(name = "urlOrName", help = "Optional repository URL or name").optional()
    private val all by option("--all", help = "Refresh all repositories").flag()

    override fun run() {
        if (target != null && all) {
            cliCtx.renderer.emitError("Cannot specify both a repository target and --all.", ToolkitErrorCode.INVALID_PARAMS)
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            if (target == null || all) {
                session.client.refreshAllRepos()
                if (cliCtx.renderer.isMachineOutput) {
                    cliCtx.renderer.emitJson(buildJsonObject { put("refreshedAll", true) })
                } else {
                    cliCtx.renderer.emitInfo("Refreshed all repositories.")
                }
            } else {
                session.client.refreshRepo(target!!)
                if (cliCtx.renderer.isMachineOutput) {
                    cliCtx.renderer.emitJson(buildJsonObject { put("refreshed", target!!) })
                } else {
                    cliCtx.renderer.emitInfo("Refreshed repository '$target'.")
                }
            }
        }
    }
}

private class RepoPluginsCommand : ToolkitSubcommand("plugins", "Browse plugins offered by configured repositories.") {
    private val repo by option("--repo", help = "Filter by repository URL")
    private val search by option("--search", "-s", help = "Search term")
    private val filter by option("--filter", help = "all, installed, updates, not-installed, incompatible").default("all")

    override fun run() {
        val normalizedFilter = filter.trim().lowercase()
        if (normalizedFilter !in ALLOWED_REPO_PLUGIN_FILTERS) {
            cliCtx.renderer.emitError(
                "Invalid --filter '$filter'. Allowed: all, installed, updates, not-installed, incompatible.",
                ToolkitErrorCode.INVALID_PARAMS
            )
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val items = session.client.listRemotePlugins(repo, search, normalizedFilter)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(items)
                OutputMode.QUIET -> items.forEach { cliCtx.renderer.emitRaw(it.pkg) }
                OutputMode.HUMAN -> cliCtx.renderer.emitTable(
                    headers = listOf("Package", "Name", "Version", "Installed", "Update", "Compatible"),
                    rows = items.map {
                        listOf(it.pkg, it.name, it.version, it.installedVersion ?: "no", it.hasUpdate.toString(), it.isCompatible.toString())
                    },
                    emptyMessage = "No matching repository plugins."
                )
            }
        }
    }
}

private class RepoFlowsCommand : ToolkitSubcommand("flows", "Browse flows offered by configured repositories.") {
    private val repo by option("--repo", help = "Filter by repository URL")
    private val search by option("--search", "-s", help = "Search term")
    private val filter by option("--filter", help = "all, installed, not-installed, incompatible").default("all")

    override fun run() {
        val normalizedFilter = filter.trim().lowercase()
        if (normalizedFilter !in ALLOWED_REPO_FLOW_FILTERS) {
            cliCtx.renderer.emitError(
                "Invalid --filter '$filter'. Allowed: all, installed, not-installed, incompatible.",
                ToolkitErrorCode.INVALID_PARAMS
            )
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val items = session.client.listRemoteFlows(repo, search, normalizedFilter)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(items)
                OutputMode.QUIET -> items.forEach { cliCtx.renderer.emitRaw(it.name) }
                OutputMode.HUMAN -> cliCtx.renderer.emitTable(
                    headers = listOf("Name", "Version", "Installed", "Compatible", "File"),
                    rows = items.map {
                        listOf(it.name, it.version, it.installedVersion ?: "no", it.isCompatible.toString(), it.fileName)
                    },
                    emptyMessage = "No matching repository flows."
                )
            }
        }
    }
}

private class RepoConflictsCommand : ToolkitSubcommand("conflicts", "List plugin package IDs offered by multiple repositories.") {
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val conflicts = session.client.listRepoConflicts()
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(conflicts)
                OutputMode.QUIET -> conflicts.forEach { cliCtx.renderer.emitRaw(it.pkg) }
                OutputMode.HUMAN -> cliCtx.renderer.emitTable(
                    headers = listOf("Package", "Override", "Repositories"),
                    rows = conflicts.map { c ->
                        listOf(c.pkg, c.selectedRepoUrl ?: "—", c.repositories.joinToString(", ") { it.name })
                    },
                    emptyMessage = "No multi-repository conflicts detected."
                )
            }
        }
    }
}

private class RepoOverrideCommand : ToolkitSubcommand("override", "Pin a package to a specific repository URL.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    private val repoUrl by argument(name = "repoUrl", help = "Preferred repository URL")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            session.client.setPackageSourceOverride(pkg, repoUrl)
            if (cliCtx.renderer.isMachineOutput) {
                cliCtx.renderer.emitJson(
                    buildJsonObject {
                        put("pkg", pkg)
                        put("repoUrl", repoUrl)
                    }
                )
            } else {
                cliCtx.renderer.emitInfo("Set repository source override for '$pkg' -> $repoUrl")
            }
        }
    }
}

private class RepoInstallPluginCommand : ToolkitSubcommand("install-plugin", "Install a plugin from configured repositories.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    private val repo by option("--repo", help = "Optional repository URL")
    private val folder by option("--folder", help = "Target managed plugin folder")
    private val async by option("--async", help = "Return immediately after enqueueing").flag()

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val job = session.client.installRemotePlugin(pkg, repo, folder)
            if (async) {
                if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(job)
                else cliCtx.renderer.emitInfo("Enqueued install job: ${job.summary.id}")
            } else {
                val exitCode = JobStreamRenderer.watchAndRender(cliCtx, session.client, job.summary.id)
                if (exitCode != CliExitCodes.SUCCESS) throw ProgramResult(exitCode)
            }
        }
    }
}

private class RepoInstallFlowCommand : ToolkitSubcommand("install-flow", "Install a remote flow and its missing subflow dependencies.") {
    private val flowName by argument(name = "flowName", help = "Remote flow name")
    private val repo by option("--repo", help = "Optional repository URL")
    private val onConflict by option("--on-conflict", help = "fail, keep, overwrite, or rename").default("overwrite")

    override fun run() {
        val policy = when (onConflict.lowercase()) {
            "fail" -> FlowConflictPolicy.FAIL
            "keep", "keep-local" -> FlowConflictPolicy.KEEP_LOCAL
            "overwrite", "keep-imported" -> FlowConflictPolicy.KEEP_IMPORTED
            "rename" -> FlowConflictPolicy.RENAME
            else -> {
                cliCtx.renderer.emitError("Invalid --on-conflict '$onConflict'.", ToolkitErrorCode.INVALID_PARAMS)
                throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
            }
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val result = session.client.installRemoteFlow(flowName, repo, policy)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(result)
                OutputMode.QUIET -> result.importedNames.forEach { cliCtx.renderer.emitRaw(it) }
                OutputMode.HUMAN -> cliCtx.renderer.emitInfo("Installed flow(s): ${result.importedNames.joinToString(", ")}")
            }
        }
    }
}
