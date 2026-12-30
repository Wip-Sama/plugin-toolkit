package org.wip.plugintoolkit.cli.commands

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.NoOpCliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import org.wip.plugintoolkit.cli.core.CliExitCodes
import org.wip.plugintoolkit.cli.core.CliPathInstaller
import org.wip.plugintoolkit.cli.core.OutputMode
import org.wip.plugintoolkit.cli.core.ToolkitSubcommand
import org.wip.plugintoolkit.control.StandaloneInitProfile
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode

class SystemCommand : NoOpCliktCommand(name = "system") {
    override fun help(context: Context): String = "Inspect status, paths, logs, cache, diagnostics, and updates."

    init {
        subcommands(
            SystemStatusCommand(),
            SystemPathsCommand(),
            SystemLogsCommand(),
            SystemCacheCommand(),
            SystemDoctorCommand(),
            SystemUpdateCommand(),
            SystemCompletionsCommand(),
            SystemInstallCliCommand()
        )
    }
}

private class SystemStatusCommand : ToolkitSubcommand("status", "Show runtime status of the active PluginToolkit instance.") {
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val status = session.client.getSystemStatus()
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(status)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(status.appVersion)
                OutputMode.HUMAN -> cliCtx.renderer.emitKeyValues(
                    title = "PluginToolkit Status",
                    entries = listOf(
                        "Version" to status.appVersion,
                        "Mode" to if (session.isAttached) "ATTACHED (${session.hostOwnerType})" else "STANDALONE (${session.hostOwnerType})",
                        "PID" to (status.pid?.toString() ?: "—"),
                        "Portable" to status.isPortable.toString(),
                        "GUI Available" to status.guiAvailable.toString(),
                        "Plugins" to "${status.loadedPluginsCount} loaded / ${status.installedPluginsCount} installed",
                        "Flows" to status.flowsCount.toString(),
                        "Jobs" to "${status.activeJobsCount} running, ${status.queuedJobsCount} queued, ${status.pausedJobsCount} paused",
                        "Repositories" to status.reposCount.toString(),
                        "Memory" to "${cliCtx.renderer.formatBytes(status.usedMemoryBytes)} / ${cliCtx.renderer.formatBytes(status.maxMemoryBytes)}"
                    )
                )
            }
        }
    }
}

private class SystemPathsCommand : ToolkitSubcommand("paths", "Show canonical data, plugin, flow, log, and cache paths.") {
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val paths = session.client.getSystemPaths()
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(paths)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(paths.appDataDir)
                OutputMode.HUMAN -> cliCtx.renderer.emitKeyValues(
                    title = "System Paths",
                    entries = listOf(
                        "App Data" to paths.appDataDir,
                        "Settings" to paths.settingsFile,
                        "Plugins" to paths.pluginsDir,
                        "Flows" to paths.flowsDir,
                        "Jobs" to paths.jobsDir,
                        "Logs" to paths.logsDir,
                        "Cache" to paths.cacheDir,
                        "Scratch Disks" to if (paths.scratchDisks.isEmpty()) "(none)" else paths.scratchDisks.joinToString(", ")
                    )
                )
            }
        }
    }
}

private class SystemLogsCommand : ToolkitSubcommand("logs", "List or tail application log files.") {
    private val tail by option("--tail", "-n", help = "Number of trailing lines to display").int().default(100)
    private val file by option("--file", help = "Specific log file name")
    private val list by option("--list", help = "List available log files").flag()

    override fun run() {
        if (tail <= 0) {
            cliCtx.renderer.emitError("Option --tail must be a positive integer.", ToolkitErrorCode.INVALID_PARAMS)
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            if (list) {
                val files = session.client.listLogFiles()
                when (cliCtx.config.outputMode) {
                    OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(files)
                    OutputMode.QUIET -> files.forEach { cliCtx.renderer.emitRaw(it.path) }
                    OutputMode.HUMAN -> cliCtx.renderer.emitTable(
                        headers = listOf("File", "Size", "Path"),
                        rows = files.map { listOf(it.name, cliCtx.renderer.formatBytes(it.sizeBytes), it.path) },
                        emptyMessage = "No log files found."
                    )
                }
            } else {
                val result = session.client.tailLogs(lines = tail, fileName = file)
                when (cliCtx.config.outputMode) {
                    OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(result)
                    OutputMode.QUIET, OutputMode.HUMAN -> result.lines.forEach { cliCtx.renderer.emitRaw(it) }
                }
            }
        }
    }
}

private class SystemCacheCommand : NoOpCliktCommand(name = "cache") {
    override fun help(context: Context): String = "Inspect or clean the application cache directory."
    init {
        subcommands(SystemCacheStatusCommand(), SystemCacheCleanCommand())
    }
}

private class SystemCacheStatusCommand : ToolkitSubcommand("status", "Display cache size and file count.") {
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val status = session.client.getCacheStatus()
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(status)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(status.totalSizeBytes.toString())
                OutputMode.HUMAN -> cliCtx.renderer.emitKeyValues(
                    title = "Cache Status",
                    entries = listOf(
                        "Directory" to status.cacheDir,
                        "Files" to status.fileCount.toString(),
                        "Size" to cliCtx.renderer.formatBytes(status.totalSizeBytes)
                    )
                )
            }
        }
    }
}

private class SystemCacheCleanCommand : ToolkitSubcommand("clean", "Delete all cached files.") {
    override fun run() {
        if (!cliCtx.confirmAction("Delete all files in the PluginToolkit cache directory?")) {
            cliCtx.renderer.emitInfo("Aborted.")
            return
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val status = session.client.cleanCache()
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(status)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(status.cacheDir)
                OutputMode.HUMAN -> cliCtx.renderer.emitInfo("Cache cleaned (${status.cacheDir}).")
            }
        }
    }
}

private class SystemDoctorCommand : ToolkitSubcommand("doctor", "Run diagnostic checks on data directory, scratch disks, plugins, and flows.") {
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val report = session.client.runDoctor()
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(report)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(if (report.healthy) "OK" else "UNHEALTHY")
                OutputMode.HUMAN -> cliCtx.renderer.emitTable(
                    headers = listOf("Check", "Status", "Message"),
                    rows = report.checks.map { listOf(it.label, it.severity, it.message) }
                )
            }
            if (!report.healthy) {
                throw ProgramResult(CliExitCodes.GENERAL_ERROR)
            }
        }
    }
}

private class SystemUpdateCommand : NoOpCliktCommand(name = "update") {
    override fun help(context: Context): String = "Check for and download application updates."
    init {
        subcommands(SystemUpdateCheckCommand(), SystemUpdateInstallCommand())
    }
}

private class SystemUpdateCheckCommand : ToolkitSubcommand("check", "Check GitHub releases for a newer PluginToolkit version.") {
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val result = session.client.checkForUpdates()
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(result)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(result.latestVersion ?: result.currentVersion)
                OutputMode.HUMAN -> {
                    if (result.updateAvailable) {
                        cliCtx.renderer.emitKeyValues(
                            title = "Update Available",
                            entries = listOf(
                                "Current" to result.currentVersion,
                                "Latest" to (result.latestVersion ?: "—"),
                                "File" to (result.fileName ?: "—"),
                                "Size" to (result.sizeBytes?.let { cliCtx.renderer.formatBytes(it) } ?: "—")
                            )
                        )
                    } else {
                        cliCtx.renderer.emitInfo("PluginToolkit ${result.currentVersion} is up to date.")
                    }
                }
            }
        }
    }
}

private class SystemUpdateInstallCommand : ToolkitSubcommand("install", "Download and prepare the latest PluginToolkit update.") {
    private val force by option("--force", help = "Stop active jobs before preparing update").flag()

    override fun run() {
        if (!cliCtx.confirmAction("Download and prepare the latest PluginToolkit update?")) {
            cliCtx.renderer.emitInfo("Aborted.")
            return
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val outcome = session.client.installUpdate(forceStopJobs = force)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(outcome)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(outcome.filePath ?: outcome.status)
                OutputMode.HUMAN -> cliCtx.renderer.emitInfo("[${outcome.status}] ${outcome.message}")
            }
            if (outcome.status == "FAILED") {
                throw ProgramResult(CliExitCodes.GENERAL_ERROR)
            }
            if (outcome.status == "NEEDS_CONFIRMATION") {
                throw ProgramResult(CliExitCodes.CONFLICT_OR_LOCKED)
            }
        }
    }
}

private class SystemCompletionsCommand : ToolkitSubcommand("completions", "Print shell completion setup instructions for bash, zsh, fish, or powershell.") {
    private val shell by argument(name = "shell", help = "Target shell: bash, zsh, fish, or powershell")

    override fun run() {
        val normalized = shell.trim().lowercase()
        val instruction = when (normalized) {
            "bash" -> "eval \"\$(plugin-toolkit --generate-completion bash)\""
            "zsh" -> "eval \"\$(plugin-toolkit --generate-completion zsh)\""
            "fish" -> "plugin-toolkit --generate-completion fish | source"
            "powershell", "pwsh" -> "plugin-toolkit --generate-completion powershell | Out-String | Invoke-Expression"
            else -> {
                cliCtx.renderer.emitError(
                    "Unsupported shell '$shell'. Choose one of: bash, zsh, fish, powershell.",
                    ToolkitErrorCode.INVALID_PARAMS
                )
                throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
            }
        }
        cliCtx.renderer.emitRaw(instruction)
    }
}

private class SystemInstallCliCommand : ToolkitSubcommand("install-cli", "Add the bundled CLI bin directory to your user PATH (or print instructions).") {
    private val binDir by option("--bin-dir", help = "Explicit CLI bin directory to register")
    private val printOnly by option("--print", help = "Print the PATH registration command without applying changes").flag()

    override fun run() {
        val resolvedDir = binDir ?: CliPathInstaller.detectBinDir()?.absolutePath
        if (resolvedDir.isNullOrBlank()) {
            cliCtx.renderer.emitError(
                "Could not locate the CLI bin directory automatically. Pass --bin-dir <path>.",
                ToolkitErrorCode.NOT_FOUND
            )
            throw ProgramResult(CliExitCodes.NOT_FOUND)
        }
        val plan = try {
            CliPathInstaller.buildInstallPlan(resolvedDir)
        } catch (e: IllegalArgumentException) {
            cliCtx.renderer.emitError(
                e.message ?: "Invalid --bin-dir path.",
                ToolkitErrorCode.INVALID_PARAMS
            )
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        if (printOnly) {
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(
                    mapOf(
                        "binDir" to plan.binDir,
                        "os" to plan.osFamily.name,
                        "alreadyOnPath" to plan.alreadyOnPath.toString(),
                        "command" to plan.shellInstruction
                    )
                )
                OutputMode.QUIET, OutputMode.HUMAN -> cliCtx.renderer.emitRaw(plan.shellInstruction)
            }
            return
        }
        val outcome = CliPathInstaller.applyUserPath(plan)
        outcome.onSuccess { message ->
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(
                    mapOf("binDir" to plan.binDir, "alreadyOnPath" to plan.alreadyOnPath.toString(), "message" to message)
                )
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(plan.binDir)
                OutputMode.HUMAN -> cliCtx.renderer.emitInfo(message)
            }
        }.onFailure { err ->
            if (err is IllegalArgumentException) {
                cliCtx.renderer.emitError(err.message ?: "Invalid --bin-dir path.", ToolkitErrorCode.INVALID_PARAMS)
                throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
            }
            cliCtx.renderer.emitError(err.message ?: "Failed to update user PATH.", ToolkitErrorCode.INTERNAL_ERROR)
            throw ProgramResult(CliExitCodes.GENERAL_ERROR)
        }
    }
}
