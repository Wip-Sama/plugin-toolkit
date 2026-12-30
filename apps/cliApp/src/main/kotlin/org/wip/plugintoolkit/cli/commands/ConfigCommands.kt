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
import com.github.ajalt.clikt.parameters.types.int
import org.wip.plugintoolkit.cli.core.CliExitCodes
import org.wip.plugintoolkit.cli.core.CliRuntimeContext
import org.wip.plugintoolkit.cli.core.OutputMode
import org.wip.plugintoolkit.cli.core.ToolkitSubcommand
import org.wip.plugintoolkit.control.StandaloneInitProfile
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.features.settings.model.FileAccessMode
import org.wip.plugintoolkit.features.settings.model.ScratchDiskConfig
import java.util.UUID

class ConfigCommand : NoOpCliktCommand(name = "config") {
    override fun help(context: Context): String = "Manage application settings, file access security, scratch disks, and startup."

    init {
        subcommands(
            ConfigListCommand(),
            ConfigGetCommand(),
            ConfigSetCommand(),
            ConfigResetCommand(),
            ConfigFileAccessCommand(),
            ConfigScratchDisksCommand(),
            ConfigStartupCommand()
        )
    }
}

private class ConfigListCommand : ToolkitSubcommand("list", "List all settings, optionally filtered by section.") {
    private val section by argument(name = "section", help = "Optional section filter").optional()

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val items = session.client.listSettings(section)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(items)
                OutputMode.QUIET -> items.forEach { cliCtx.renderer.emitRaw("${it.path}=${it.value}") }
                OutputMode.HUMAN -> cliCtx.renderer.emitTable(
                    headers = listOf("Path", "Value", "Default", "Type"),
                    rows = items.map { listOf(it.path, it.value, it.defaultValue, it.type) },
                    emptyMessage = "No settings found for section '${section ?: "all"}'."
                )
            }
        }
    }
}

private class ConfigGetCommand : ToolkitSubcommand("get", "Get the current value and metadata of a setting path.") {
    private val path by argument(name = "path", help = "Dot-path setting key (e.g. jobs.maxConcurrentJobs)")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val item = session.client.getSetting(path)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(item)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(item.value)
                OutputMode.HUMAN -> cliCtx.renderer.emitKeyValues(
                    title = item.path,
                    entries = buildList {
                        add("Value" to item.value)
                        add("Default" to item.defaultValue)
                        add("Type" to item.type)
                        add("Description" to item.description)
                        item.range?.let { add("Range" to it) }
                        item.allowedValues?.let { add("Allowed" to it.joinToString(", ")) }
                    }
                )
            }
        }
    }
}

private class ConfigSetCommand : ToolkitSubcommand("set", "Set and validate a configuration setting.") {
    private val path by argument(name = "path", help = "Dot-path setting key")
    private val value by argument(name = "value", help = "New value")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val updated = session.client.setSetting(path, value)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(updated)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(updated.value)
                OutputMode.HUMAN -> cliCtx.renderer.emitInfo("Set ${updated.path} = ${updated.value}")
            }
        }
    }
}

private class ConfigResetCommand : ToolkitSubcommand("reset", "Reset a single setting or all settings to defaults.") {
    private val path by argument(name = "path", help = "Optional dot-path setting key").optional()
    private val all by option("--all", help = "Reset all settings to defaults").flag()

    override fun run() {
        if (path == null && !all) {
            cliCtx.renderer.emitError("Specify a setting path or pass --all.", ToolkitErrorCode.INVALID_PARAMS)
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        if (path != null && all) {
            cliCtx.renderer.emitError("Cannot specify both a setting path and --all.", ToolkitErrorCode.INVALID_PARAMS)
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        val targetLabel = if (all) "ALL settings" else "setting '$path'"
        if (!cliCtx.confirmAction("Reset $targetLabel to defaults?")) {
            cliCtx.renderer.emitInfo("Aborted.")
            return
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val items = session.client.resetSettings(if (all) null else path)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(items)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw("OK")
                OutputMode.HUMAN -> cliCtx.renderer.emitInfo("Reset $targetLabel to default values.")
            }
        }
    }
}

private class ConfigFileAccessCommand : NoOpCliktCommand(name = "file-access") {
    override fun help(context: Context): String = "Manage plugin filesystem access mode and directory lists."
    init {
        subcommands(
            FileAccessStatusCommand(),
            FileAccessModeCommand(),
            FileAccessAddCommand(),
            FileAccessRemoveCommand()
        )
    }
}

private class FileAccessStatusCommand : ToolkitSubcommand("status", "Show file access policy and configured directories.") {
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val cfg = session.client.getFileAccessConfig()
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(cfg)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(cfg.mode.name)
                OutputMode.HUMAN -> cliCtx.renderer.emitKeyValues(
                    title = "File Access Policy",
                    entries = listOf(
                        "Mode" to cfg.mode.name,
                        "Allowed Directories" to if (cfg.allowedDirectories.isEmpty()) "(none)" else cfg.allowedDirectories.joinToString(", "),
                        "Blacklisted Directories" to if (cfg.blacklistedDirectories.isEmpty()) "(none)" else cfg.blacklistedDirectories.joinToString(", ")
                    )
                )
            }
        }
    }
}

private class FileAccessModeCommand : ToolkitSubcommand("mode", "Set file access mode (blacklist, whitelist, unrestricted).") {
    private val mode by argument(name = "mode", help = "blacklist, whitelist, or unrestricted")

    override fun run() {
        val parsed = FileAccessMode.entries.firstOrNull { it.name.equals(mode, ignoreCase = true) }
            ?: run {
                cliCtx.renderer.emitError("Invalid mode '$mode'. Allowed: blacklist, whitelist, unrestricted.", ToolkitErrorCode.INVALID_PARAMS)
                throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
            }
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val current = session.client.getFileAccessConfig()
            val updated = session.client.setFileAccessConfig(current.copy(mode = parsed))
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(updated)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(updated.mode.name)
                OutputMode.HUMAN -> cliCtx.renderer.emitInfo("File access mode set to ${updated.mode.name}")
            }
        }
    }
}

private enum class FileAccessListTarget {
    WHITELIST,
    BLACKLIST
}

private fun parseFileAccessListTarget(raw: String, cliCtx: CliRuntimeContext): FileAccessListTarget =
    when (raw.trim().lowercase()) {
        "whitelist", "allow" -> FileAccessListTarget.WHITELIST
        "blacklist", "deny" -> FileAccessListTarget.BLACKLIST
        else -> {
            cliCtx.renderer.emitError(
                "Invalid --list '$raw'. Allowed: blacklist, whitelist.",
                ToolkitErrorCode.INVALID_PARAMS
            )
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
    }

private class FileAccessAddCommand : ToolkitSubcommand("add", "Add a directory to the blacklist or whitelist.") {
    private val directory by argument(name = "dir", help = "Directory path")
    private val list by option("--list", help = "Target list: blacklist or whitelist").default("blacklist")

    override fun run() {
        val target = parseFileAccessListTarget(list, cliCtx)
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val current = session.client.getFileAccessConfig()
            val next = when (target) {
                FileAccessListTarget.WHITELIST -> current.copy(allowedDirectories = (current.allowedDirectories + directory).distinct())
                FileAccessListTarget.BLACKLIST -> current.copy(blacklistedDirectories = (current.blacklistedDirectories + directory).distinct())
            }
            val updated = session.client.setFileAccessConfig(next)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(updated)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(directory)
                OutputMode.HUMAN -> cliCtx.renderer.emitInfo("Added '$directory' to ${target.name.lowercase()}.")
            }
        }
    }
}

private class FileAccessRemoveCommand : ToolkitSubcommand("remove", "Remove a directory from the blacklist or whitelist.") {
    private val directory by argument(name = "dir", help = "Directory path")
    private val list by option("--list", help = "Target list: blacklist or whitelist").default("blacklist")

    override fun run() {
        val target = parseFileAccessListTarget(list, cliCtx)
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val current = session.client.getFileAccessConfig()
            val next = when (target) {
                FileAccessListTarget.WHITELIST -> current.copy(allowedDirectories = current.allowedDirectories.filterNot { it == directory })
                FileAccessListTarget.BLACKLIST -> current.copy(blacklistedDirectories = current.blacklistedDirectories.filterNot { it == directory })
            }
            val updated = session.client.setFileAccessConfig(next)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(updated)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(directory)
                OutputMode.HUMAN -> cliCtx.renderer.emitInfo("Removed '$directory' from ${target.name.lowercase()}.")
            }
        }
    }
}

private class ConfigScratchDisksCommand : NoOpCliktCommand(name = "scratch-disks") {
    override fun help(context: Context): String = "Manage prioritized scratch disk locations."
    init {
        subcommands(
            ScratchDisksListCommand(),
            ScratchDisksAddCommand(),
            ScratchDisksRemoveCommand(),
            ScratchDisksTestCommand()
        )
    }
}

private class ScratchDisksListCommand : ToolkitSubcommand("list", "List configured scratch disks.") {
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val disks = session.client.listScratchDisks()
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(disks)
                OutputMode.QUIET -> disks.forEach { cliCtx.renderer.emitRaw(it.path) }
                OutputMode.HUMAN -> cliCtx.renderer.emitTable(
                    headers = listOf("ID", "Priority", "Enabled", "Usable", "Path"),
                    rows = disks.map { listOf(it.id, it.priority.toString(), it.enabled.toString(), it.usable.toString(), it.path) },
                    emptyMessage = "No custom scratch disks configured."
                )
            }
        }
    }
}

private class ScratchDisksAddCommand : ToolkitSubcommand("add", "Add a scratch disk directory.") {
    private val dir by argument(name = "dir", help = "Scratch disk directory path")
    private val priority by option("--priority", help = "Priority rank (1 = highest)").int().default(1)
    private val disabled by option("--disabled", help = "Add in disabled state").flag()

    override fun run() {
        if (priority <= 0) {
            cliCtx.renderer.emitError("Option --priority must be a positive integer.", ToolkitErrorCode.INVALID_PARAMS)
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val existing = session.client.listScratchDisks().map {
                ScratchDiskConfig(id = it.id, path = it.path, priority = it.priority, enabled = it.enabled)
            }
            val added = ScratchDiskConfig(
                id = UUID.randomUUID().toString().take(8),
                path = dir,
                priority = priority,
                enabled = !disabled
            )
            val updated = session.client.setScratchDisks(existing + added)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(updated)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(added.id)
                OutputMode.HUMAN -> cliCtx.renderer.emitInfo("Added scratch disk '${added.path}' (id=${added.id}, priority=${added.priority}).")
            }
        }
    }
}

private class ScratchDisksRemoveCommand : ToolkitSubcommand("remove", "Remove a scratch disk by ID or path.") {
    private val target by argument(name = "idOrPath", help = "Scratch disk ID or path")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val remaining = session.client.listScratchDisks()
                .filterNot { it.id == target || it.path == target }
                .map { ScratchDiskConfig(id = it.id, path = it.path, priority = it.priority, enabled = it.enabled) }
            val updated = session.client.setScratchDisks(remaining)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(updated)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw("OK")
                OutputMode.HUMAN -> cliCtx.renderer.emitInfo("Removed scratch disk '$target'.")
            }
        }
    }
}

private class ScratchDisksTestCommand : ToolkitSubcommand("test", "Test writability and free space of all configured scratch disks.") {
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val disks = session.client.testScratchDisks()
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(disks)
                OutputMode.QUIET -> disks.forEach { cliCtx.renderer.emitRaw("${it.path}:${it.usable}") }
                OutputMode.HUMAN -> cliCtx.renderer.emitTable(
                    headers = listOf("ID", "Enabled", "Usable", "Path"),
                    rows = disks.map { listOf(it.id, it.enabled.toString(), it.usable.toString(), it.path) },
                    emptyMessage = "No custom scratch disks configured."
                )
            }
        }
    }
}

private class ConfigStartupCommand : NoOpCliktCommand(name = "startup") {
    override fun help(context: Context): String = "Manage OS launch-at-startup registration."
    init {
        subcommands(StartupStatusCommand(), StartupEnableCommand(), StartupDisableCommand())
    }
}

private class StartupStatusCommand : ToolkitSubcommand("status", "Show OS launch-at-startup status.") {
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val cfg = session.client.getStartupConfig()
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(cfg)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(cfg.enabled.toString())
                OutputMode.HUMAN -> cliCtx.renderer.emitKeyValues(
                    title = "Startup Configuration",
                    entries = listOf(
                        "Supported" to cfg.supported.toString(),
                        "Enabled" to cfg.enabled.toString(),
                        "Minimized" to cfg.minimized.toString()
                    )
                )
            }
        }
    }
}

private class StartupEnableCommand : ToolkitSubcommand("enable", "Enable launch-at-startup.") {
    private val minimized by option("--minimized", help = "Start minimized to tray").flag()

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val cfg = session.client.setStartupConfig(enabled = true, minimized = minimized)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(cfg)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw("true")
                OutputMode.HUMAN -> cliCtx.renderer.emitInfo("Launch at startup enabled (minimized=${cfg.minimized}).")
            }
        }
    }
}

private class StartupDisableCommand : ToolkitSubcommand("disable", "Disable launch-at-startup.") {
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val cfg = session.client.setStartupConfig(enabled = false, minimized = false)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(cfg)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw("false")
                OutputMode.HUMAN -> cliCtx.renderer.emitInfo("Launch at startup disabled.")
            }
        }
    }
}
