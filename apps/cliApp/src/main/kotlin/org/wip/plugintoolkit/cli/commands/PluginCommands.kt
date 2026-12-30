package org.wip.plugintoolkit.cli.commands

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.NoOpCliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.mordant.terminal.prompt
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.wip.plugintoolkit.cli.core.CliExitCodes
import org.wip.plugintoolkit.cli.core.JobStreamRenderer
import org.wip.plugintoolkit.cli.core.OutputMode
import org.wip.plugintoolkit.cli.core.ParameterInputParser
import org.wip.plugintoolkit.cli.core.ToolkitSubcommand
import org.wip.plugintoolkit.control.StandaloneInitProfile
import org.wip.plugintoolkit.control.model.GuiNavigationTarget
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode

class PluginCommand : NoOpCliktCommand(name = "plugin") {
    override fun help(context: Context): String = "Manage installed plugins, lifecycle, actions, folders, and settings."

    init {
        subcommands(
            PluginListCommand(),
            PluginInfoCommand(),
            PluginInstallCommand(),
            PluginUninstallCommand(),
            PluginUpdateCommand(),
            PluginEnableCommand(),
            PluginDisableCommand(),
            PluginLoadCommand(),
            PluginUnloadCommand(),
            PluginReloadCommand(),
            PluginValidateCommand(),
            PluginSetupCommand(),
            PluginLocksCommand(),
            PluginRescanCommand(),
            PluginChangelogCommand(),
            PluginActionsCommand(),
            PluginActionRunCommand(),
            PluginFoldersCommand(),
            PluginSettingsCommand()
        )
    }
}

private class PluginListCommand : ToolkitSubcommand("list", "List installed plugins and their lifecycle states.") {
    private val enabled by option("--enabled", help = "Show enabled plugins only").flag()
    private val disabled by option("--disabled", help = "Show disabled plugins only").flag()
    private val loaded by option("--loaded", help = "Show loaded plugins only").flag()
    private val broken by option("--broken", help = "Show plugins with errors or required actions").flag()
    private val updates by option("--updates", help = "Show plugins with available updates").flag()
    private val search by option("--search", "-s", help = "Filter by name, package ID, or description")

    override fun run() {
        if (enabled && disabled) {
            cliCtx.renderer.emitError("Options --enabled and --disabled are mutually exclusive.", ToolkitErrorCode.INVALID_PARAMS)
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        val enabledFilter = when {
            enabled -> true
            disabled -> false
            else -> null
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val plugins = session.client.listPlugins(enabledFilter, loaded, broken, updates, search)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(plugins)
                OutputMode.QUIET -> plugins.forEach { cliCtx.renderer.emitRaw(it.pkg) }
                OutputMode.HUMAN -> cliCtx.renderer.emitTable(
                    headers = listOf("Package", "Name", "Version", "Enabled", "Loaded", "Status", "Update"),
                    rows = plugins.map {
                        listOf(
                            it.pkg,
                            it.name,
                            it.version,
                            it.isEnabled.toString(),
                            it.isLoaded.toString(),
                            if (it.isLockedInUse) "${it.status} (LOCKED)" else it.status,
                            it.availableUpdateVersion ?: "—"
                        )
                    },
                    emptyMessage = "No plugins matched."
                )
            }
        }
    }
}

private class PluginInfoCommand : ToolkitSubcommand("info", "Inspect plugin details, locks, and manifest.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    private val manifest by option("--manifest", help = "Include full manifest JSON").flag()

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME, targetPluginIds = setOf(pkg)) { session ->
            val info = session.client.getPluginInfo(pkg, includeManifest = manifest)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(info)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(info.summary.version)
                OutputMode.HUMAN -> cliCtx.renderer.emitKeyValues(
                    title = "${info.summary.name} (${info.summary.pkg})",
                    entries = listOf(
                        "Version" to info.summary.version,
                        "Status" to info.summary.status,
                        "Enabled / Loaded" to "${info.summary.isEnabled} / ${info.summary.isLoaded}",
                        "Compatible" to info.summary.isCompatible.toString(),
                        "Capabilities" to info.capabilitiesCount.toString(),
                        "Actions" to info.actionsCount.toString(),
                        "Settings" to info.settingsCount.toString(),
                        "Install Path" to info.summary.installPath,
                        "Required Action" to (info.summary.requiredAction ?: "—"),
                        "Load Error" to (info.summary.loadError ?: "—")
                    )
                )
            }
        }
    }
}

private class PluginInstallCommand : ToolkitSubcommand("install", "Install a plugin from a local .jar path or configured repository package ID.") {
    private val target by argument(name = "jarOrPkg", help = "Path to .jar file or remote package ID")
    private val repo by option("--repo", help = "Repository URL for remote install")
    private val folder by option("--folder", help = "Target managed plugin folder")
    private val async by option("--async", help = "Detach immediately without waiting for remote install job").flag()

    override fun run() {
        val isLocal = target.endsWith(".jar", ignoreCase = true)
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            if (isLocal) {
                val installed = session.client.installLocalPlugin(target, folder)
                when (cliCtx.config.outputMode) {
                    OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(installed)
                    OutputMode.QUIET -> cliCtx.renderer.emitRaw(installed.pkg)
                    OutputMode.HUMAN -> cliCtx.renderer.emitInfo("Installed ${installed.pkg} v${installed.version}")
                }
            } else {
                val job = session.client.installRemotePlugin(target, repo, folder)
                if (async) {
                    when (cliCtx.config.outputMode) {
                        OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(job)
                        OutputMode.QUIET -> cliCtx.renderer.emitRaw(job.summary.id)
                        OutputMode.HUMAN -> cliCtx.renderer.emitInfo("Enqueued install job: ${job.summary.id}")
                    }
                } else {
                    val code = JobStreamRenderer.watchAndRender(cliCtx, session.client, job.summary.id)
                    if (code != CliExitCodes.SUCCESS) throw ProgramResult(code)
                }
            }
        }
    }
}

private class PluginUninstallCommand : ToolkitSubcommand("uninstall", "Uninstall a plugin by package ID.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")

    override fun run() {
        if (!cliCtx.confirmAction("Uninstall plugin '$pkg'?")) {
            cliCtx.renderer.emitInfo("Aborted.")
            return
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            session.client.uninstallPlugin(pkg)
            if (cliCtx.renderer.isMachineOutput) {
                cliCtx.renderer.emitJson(mapOf("uninstalled" to pkg))
            } else {
                cliCtx.renderer.emitInfo("Uninstalled plugin '$pkg'.")
            }
        }
    }
}

private class PluginUpdateCommand : ToolkitSubcommand("update", "Update an installed plugin from remote repository or a local .jar file.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    private val file by option("--file", help = "Local .jar path for offline update")
    private val switchRepo by option("--switch-repo", help = "Switch package source override before updating")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val updated = session.client.updatePlugin(pkg, localJarPath = file, switchRepoUrl = switchRepo)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(updated)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(updated.version)
                OutputMode.HUMAN -> cliCtx.renderer.emitInfo("Updated ${updated.pkg} to v${updated.version}")
            }
        }
    }
}

private class PluginEnableCommand : ToolkitSubcommand("enable", "Enable an installed plugin.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val summary = session.client.setPluginEnabled(pkg, true)
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(summary)
            else cliCtx.renderer.emitInfo("Enabled plugin '${summary.pkg}'.")
        }
    }
}

private class PluginDisableCommand : ToolkitSubcommand("disable", "Disable an installed plugin.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val summary = session.client.setPluginEnabled(pkg, false)
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(summary)
            else cliCtx.renderer.emitInfo("Disabled plugin '${summary.pkg}'.")
        }
    }
}

private class PluginLoadCommand : ToolkitSubcommand("load", "Load a plugin into memory.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val summary = session.client.loadPlugin(pkg)
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(summary)
            else cliCtx.renderer.emitInfo("Loaded plugin '${summary.pkg}'.")
        }
    }
}

private class PluginUnloadCommand : ToolkitSubcommand("unload", "Unload a plugin from memory.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val summary = session.client.unloadPlugin(pkg)
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(summary)
            else cliCtx.renderer.emitInfo("Unloaded plugin '${summary.pkg}'.")
        }
    }
}

private class PluginReloadCommand : ToolkitSubcommand("reload", "Reload a single plugin or all plugins.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID").optional()
    private val all by option("--all", help = "Reload all installed plugins").flag()

    override fun run() {
        if (pkg == null && !all) {
            cliCtx.renderer.emitError("Provide a plugin package ID or --all.", ToolkitErrorCode.INVALID_PARAMS)
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        if (pkg != null && all) {
            cliCtx.renderer.emitError("Cannot specify both a plugin package ID and --all.", ToolkitErrorCode.INVALID_PARAMS)
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            if (all) {
                val plugins = session.client.reloadAllPlugins()
                if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(plugins)
                else cliCtx.renderer.emitInfo("Reload triggered for ${plugins.size} plugin(s).")
            } else {
                val summary = session.client.reloadPlugin(pkg!!)
                if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(summary)
                else cliCtx.renderer.emitInfo("Reloaded plugin '${summary.pkg}'.")
            }
        }
    }
}

private class PluginValidateCommand : ToolkitSubcommand("validate", "Validate a plugin's load health and capabilities.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val summary = session.client.validatePlugin(pkg)
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(summary)
            else cliCtx.renderer.emitInfo("Validated plugin '${summary.pkg}' (status=${summary.status}).")
        }
    }
}

private class PluginSetupCommand : ToolkitSubcommand("setup", "Run or rerun plugin setup.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    private val rerun by option("--rerun", help = "Rerun setup even if already validated").flag()
    private val async by option("--async", help = "Do not wait for setup job to finish").flag()

    override fun run() {
        if (rerun && !cliCtx.confirmAction("Rerun setup for '$pkg'? Existing plugin data may be wiped.")) {
            cliCtx.renderer.emitInfo("Aborted.")
            return
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val job = session.client.setupPlugin(pkg, rerun = rerun)
            if (job == null || async) {
                if (cliCtx.renderer.isMachineOutput) {
                    if (job != null) {
                        cliCtx.renderer.emitJson(job)
                    } else {
                        cliCtx.renderer.emitJson(
                            buildJsonObject {
                                put("pkg", pkg)
                                put("enqueued", false)
                            }
                        )
                    }
                } else {
                    cliCtx.renderer.emitInfo("Setup job enqueued for '$pkg'${job?.let { ": ${it.summary.id}" } ?: ""}.")
                }
            } else {
                val code = JobStreamRenderer.watchAndRender(cliCtx, session.client, job.summary.id)
                if (code != CliExitCodes.SUCCESS) throw ProgramResult(code)
            }
        }
    }
}

private class PluginLocksCommand : ToolkitSubcommand("locks", "Inspect or refresh plugin custom locks.") {
    private val pkg by argument(name = "pkg", help = "Optional plugin package ID").optional()
    private val refresh by option("--refresh", help = "Refresh locks before returning").flag()

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME, targetPluginIds = setOfNotNull(pkg)) { session ->
            val locks = session.client.getPluginLocks(pkg, refresh)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(locks)
                OutputMode.QUIET -> locks.forEach { p -> p.locks.forEach { (k, v) -> cliCtx.renderer.emitRaw("${p.pkg}:$k=$v") } }
                OutputMode.HUMAN -> cliCtx.renderer.emitTable(
                    headers = listOf("Plugin", "Lock", "Satisfied"),
                    rows = locks.flatMap { p -> p.locks.map { (k, v) -> listOf(p.pkg, k, v.toString()) } },
                    emptyMessage = "No custom locks reported."
                )
            }
        }
    }
}

private class PluginRescanCommand : ToolkitSubcommand("rescan", "Rescan managed plugin folders and refresh registry.") {
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val plugins = session.client.rescanPlugins()
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(plugins)
            else cliCtx.renderer.emitInfo("Rescan complete (${plugins.size} plugin(s) registered).")
        }
    }
}

private class PluginChangelogCommand : ToolkitSubcommand("changelog", "Display the changelog for a plugin.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val text = session.client.getPluginChangelog(pkg)
            if (text == null) {
                if (cliCtx.renderer.isMachineOutput) {
                    cliCtx.renderer.emitJson(
                        buildJsonObject {
                            put("pkg", pkg)
                            put("changelog", JsonNull)
                        }
                    )
                } else {
                    cliCtx.renderer.emitInfo("No changelog found for '$pkg'.")
                }
            } else {
                if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(mapOf("pkg" to pkg, "changelog" to text))
                else cliCtx.renderer.emitRaw(text)
            }
        }
    }
}

private class PluginActionsCommand : ToolkitSubcommand("actions", "List actions exposed by a loaded plugin.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME, targetPluginIds = setOf(pkg)) { session ->
            val actions = session.client.listPluginActions(pkg)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(actions)
                OutputMode.QUIET -> actions.forEach { cliCtx.renderer.emitRaw(it.name) }
                OutputMode.HUMAN -> cliCtx.renderer.emitTable(
                    headers = listOf("Name", "Function", "Description"),
                    rows = actions.map { listOf(it.name, it.functionName, it.description ?: "—") },
                    emptyMessage = "No actions declared by '$pkg'."
                )
            }
        }
    }
}

private class PluginActionRunCommand : ToolkitSubcommand("run-action", "Execute a plugin action with optional parameters.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    private val action by argument(name = "action", help = "Action name or function name")
    private val params by option("-p", "--param", help = "Parameter key=value (repeatable)").multiple()
    private val paramsFile by option("--params-file", help = "JSON file containing parameters")
    private val paramsJson by option("--params-json", help = "Inline JSON object of parameters")

    override fun run() {
        val merged = cliCtx.runHandled {
            ParameterInputParser.mergeJsonParams(paramsFile, paramsJson, params)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME, targetPluginIds = setOf(pkg)) { session ->
            session.client.runPluginAction(pkg, action, merged)
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(mapOf("pkg" to pkg, "action" to action, "status" to "OK"))
            else cliCtx.renderer.emitInfo("Action '$action' executed on '$pkg'.")
        }
    }
}

private class PluginFoldersCommand : NoOpCliktCommand(name = "folders") {
    override fun help(context: Context): String = "Manage plugin installation folders."
    init {
        subcommands(PluginFoldersListCommand(), PluginFoldersAddCommand(), PluginFoldersRemoveCommand())
    }
}

private class PluginFoldersListCommand : ToolkitSubcommand("list", "List managed plugin folders.") {
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val folders = session.client.listPluginFolders()
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(folders)
                OutputMode.QUIET, OutputMode.HUMAN -> folders.forEach { cliCtx.renderer.emitRaw(it) }
            }
        }
    }
}

private class PluginFoldersAddCommand : ToolkitSubcommand("add", "Add a managed plugin folder.") {
    private val dir by argument(name = "dir", help = "Directory path")
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val folders = session.client.addPluginFolder(dir)
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(folders)
            else cliCtx.renderer.emitInfo("Added managed plugin folder: $dir")
        }
    }
}

private class PluginFoldersRemoveCommand : ToolkitSubcommand("remove", "Remove a managed plugin folder.") {
    private val dir by argument(name = "dir", help = "Directory path")
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val folders = session.client.removePluginFolder(dir)
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(folders)
            else cliCtx.renderer.emitInfo("Removed managed plugin folder: $dir")
        }
    }
}

private class PluginSettingsCommand : NoOpCliktCommand(name = "settings") {
    override fun help(context: Context): String = "Inspect and modify plugin settings (secrets masked by default)."
    init {
        subcommands(
            PluginSettingsListCommand(),
            PluginSettingsGetCommand(),
            PluginSettingsSetCommand(),
            PluginSettingsClearCommand(),
            PluginSettingsOpenGuiCommand()
        )
    }
}

private class PluginSettingsListCommand : ToolkitSubcommand("list", "List settings for a plugin.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    private val revealSecrets by option("--reveal-secrets", help = "Show secret values unmasked").flag()

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME, targetPluginIds = setOf(pkg)) { session ->
            val snapshot = session.client.getPluginSettings(pkg, revealSecrets)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(snapshot)
                OutputMode.QUIET -> snapshot.entries.forEach { cliCtx.renderer.emitRaw("${it.key}=${it.value}") }
                OutputMode.HUMAN -> cliCtx.renderer.emitTable(
                    headers = listOf("Key", "Value", "Required", "Secret", "Description"),
                    rows = snapshot.entries.map {
                        listOf(it.key, it.value?.toString() ?: "—", it.required.toString(), it.secret.toString(), it.description)
                    },
                    emptyMessage = "No settings defined for '$pkg'."
                )
            }
        }
    }
}

private class PluginSettingsGetCommand : ToolkitSubcommand("get", "Get a single plugin setting value.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    private val key by argument(name = "key", help = "Setting key")
    private val revealSecrets by option("--reveal-secrets", help = "Show secret value unmasked").flag()

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME, targetPluginIds = setOf(pkg)) { session ->
            val snapshot = session.client.getPluginSettings(pkg, revealSecrets)
            val entry = snapshot.entries.find { it.key == key }
            val value = entry?.value ?: snapshot.store.settings[key]
            if (value == null && entry == null) {
                cliCtx.renderer.emitError("Setting '$key' not found for plugin '$pkg'.", ToolkitErrorCode.NOT_FOUND)
                throw ProgramResult(CliExitCodes.NOT_FOUND)
            }
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> {
                    if (entry != null) {
                        cliCtx.renderer.emitJson(entry)
                    } else {
                        cliCtx.renderer.emitJson(
                            buildJsonObject {
                                put("key", key)
                                put("value", value ?: JsonNull)
                            }
                        )
                    }
                }
                OutputMode.QUIET, OutputMode.HUMAN -> cliCtx.renderer.emitRaw(value?.toString() ?: "")
            }
        }
    }
}

private class PluginSettingsSetCommand : ToolkitSubcommand("set", "Set a plugin setting value.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    private val key by argument(name = "key", help = "Setting key")
    private val value by argument(name = "value", help = "New value").optional()
    private val stdin by option("--stdin", help = "Read value from stdin").flag()
    private val env by option("--env", help = "Read value from environment variable")
    private val noResumeSetup by option("--no-resume-setup", help = "Do not auto-resume plugin setup").flag()

    override fun run() {
        val providedSources = listOf(value != null, stdin, env != null).count { it }
        if (providedSources > 1) {
            cliCtx.renderer.emitError(
                "Specify at most one value source: positional value, --stdin, or --env.",
                ToolkitErrorCode.INVALID_PARAMS
            )
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        val resolved = cliCtx.runHandled {
            when {
                stdin -> System.`in`.bufferedReader(Charsets.UTF_8).readText().trimEnd('\r', '\n')
                env != null -> System.getenv(env)
                    ?: run {
                        cliCtx.renderer.emitError("Environment variable '$env' is not set.", ToolkitErrorCode.INVALID_PARAMS)
                        throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
                    }
                value != null -> value!!
                cliCtx.isInteractive() -> cliCtx.terminal.prompt("Value for $key", hideInput = false) ?: ""
                else -> {
                    cliCtx.renderer.emitError("Provide a value, --stdin, or --env.", ToolkitErrorCode.INVALID_PARAMS)
                    throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
                }
            }
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME, targetPluginIds = setOf(pkg)) { session ->
            val result = session.client.setPluginSetting(pkg, key, resolved, resumeSetup = !noResumeSetup)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(result)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw("OK")
                OutputMode.HUMAN -> cliCtx.renderer.emitInfo(result.message)
            }
        }
    }
}

private class PluginSettingsClearCommand : ToolkitSubcommand("clear", "Clear a plugin setting value.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    private val key by argument(name = "key", help = "Setting key")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME, targetPluginIds = setOf(pkg)) { session ->
            val result = session.client.clearPluginSetting(pkg, key)
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(result)
            else cliCtx.renderer.emitInfo(result.message)
        }
    }
}

private class PluginSettingsOpenGuiCommand : ToolkitSubcommand("open-gui", "Open plugin settings in the running Desktop GUI.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    private val setting by option("--setting", help = "Optional setting key to scroll to")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            session.client.navigateGui(GuiNavigationTarget.PluginManager(pluginId = pkg, scrollToSetting = setting))
            if (cliCtx.renderer.isMachineOutput) {
                cliCtx.renderer.emitJson(
                    buildJsonObject {
                        put("pkg", pkg)
                        put("setting", setting)
                        put("opened", true)
                    }
                )
            } else {
                cliCtx.renderer.emitInfo("Opened settings for '$pkg' in Desktop GUI.")
            }
        }
    }
}
