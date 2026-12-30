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
import com.github.ajalt.clikt.parameters.types.int
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.wip.plugintoolkit.api.CapabilityContext
import org.wip.plugintoolkit.cli.core.CliExitCodes
import org.wip.plugintoolkit.cli.core.JobStreamRenderer
import org.wip.plugintoolkit.cli.core.OutputMode
import org.wip.plugintoolkit.cli.core.ParameterInputParser
import org.wip.plugintoolkit.cli.core.TimeEstimateFormatter
import org.wip.plugintoolkit.cli.core.ToolkitSubcommand
import org.wip.plugintoolkit.control.StandaloneInitProfile
import org.wip.plugintoolkit.control.model.CapabilityRunRequest
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode

class CapabilityCommand : NoOpCliktCommand(name = "cap") {
    override fun help(context: Context): String = "Discover, inspect, execute, and configure plugin capabilities."

    init {
        subcommands(
            CapListCommand(),
            CapInfoCommand(),
            CapEstimateCommand(),
            CapRunCommand(),
            CapDefaultsCommand(),
            CapConcurrencyCommand()
        )
    }
}

private class CapListCommand : ToolkitSubcommand("list", "List capabilities exposed by installed/loaded plugins.") {
    private val plugin by option("--plugin", help = "Filter by plugin package ID")
    private val context by option("--context", help = "Filter by context: standard, flow, interactive, all")
    private val search by option("--search", "-s", help = "Search by capability name or description")

    override fun run() {
        val rawContext = context?.trim()
        val parsedContext = when (rawContext?.lowercase()) {
            null, "", "all" -> null
            "standard", "standalone" -> CapabilityContext.STANDALONE_ONLY
            "flow" -> CapabilityContext.FLOW_ONLY
            "interactive" -> CapabilityContext.INTERACTIVE_ONLY
            else -> CapabilityContext.entries.firstOrNull { it.name.equals(rawContext, ignoreCase = true) }
                ?: run {
                    val allowed = CapabilityContext.entries.joinToString(", ") { it.name }
                    cliCtx.renderer.emitError(
                        "Invalid --context '$rawContext'. Allowed: standard, flow, interactive, all ($allowed).",
                        ToolkitErrorCode.INVALID_PARAMS
                    )
                    throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
                }
        }
        val profile = if (plugin != null) StandaloneInitProfile.FULL_RUNTIME else StandaloneInitProfile.FULL_RUNTIME
        cliCtx.withClient(initProfile = profile, targetPluginIds = setOfNotNull(plugin)) { session ->
            val caps = session.client.listCapabilities(plugin, parsedContext, search)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(caps)
                OutputMode.QUIET -> caps.forEach { cliCtx.renderer.emitRaw("${it.pluginId}:${it.name}") }
                OutputMode.HUMAN -> cliCtx.renderer.emitTable(
                    headers = listOf("Plugin", "Capability", "Context", "Params", "Description"),
                    rows = caps.map {
                        listOf(it.pluginId, it.name, it.context.name, it.parameterCount.toString(), it.description ?: "—")
                    },
                    emptyMessage = "No capabilities matched."
                )
            }
        }
    }
}

private class CapInfoCommand : ToolkitSubcommand("info", "Inspect capability parameters, defaults, locks, or JSON Schema.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    private val capability by argument(name = "capability", help = "Capability name")
    private val schema by option("--schema", help = "Emit Draft 2020-12 JSON Schema only").flag()

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME, targetPluginIds = setOf(pkg)) { session ->
            if (schema) {
                val jsonSchema = session.client.getCapabilitySchema(pkg, capability)
                cliCtx.renderer.emitJson(jsonSchema)
            } else {
                val info = session.client.getCapabilityInfo(pkg, capability)
                when (cliCtx.config.outputMode) {
                    OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(info)
                    OutputMode.QUIET -> cliCtx.renderer.emitRaw(info.summary.name)
                    OutputMode.HUMAN -> {
                        cliCtx.renderer.emitKeyValues(
                            title = "${info.summary.pluginName}: ${info.summary.name}",
                            entries = listOf(
                                "Plugin ID" to info.summary.pluginId,
                                "Context" to info.summary.context.name,
                                "Description" to TimeEstimateFormatter.toAsciiSafe(info.summary.description ?: "-"),
                                "Pausable / Cancellable" to "${info.summary.isPausable} / ${info.summary.isCancellable}",
                                "Max Concurrency" to (info.effectiveMaxConcurrent?.toString() ?: "unlimited"),
                                "Baseline Estimate" to TimeEstimateFormatter.formatEstimateSummary(info.baselineEstimate),
                                "Required Locks" to info.summary.requiredLocks.ifEmpty { listOf("-") }.joinToString(", "),
                                "Required Settings" to info.summary.requiresSettings.ifEmpty { listOf("-") }.joinToString(", ")
                            )
                        )
                        val params = info.capability.parameters.orEmpty()
                        if (params.isNotEmpty()) {
                            cliCtx.renderer.emitTable(
                                headers = listOf("Parameter", "Type", "Required", "Default", "Description"),
                                rows = params.map { (k, meta) ->
                                    listOf(
                                        k,
                                        meta.type::class.simpleName ?: "Any",
                                        meta.required.toString(),
                                        info.resolvedDefaults[k] ?: "—",
                                        meta.description
                                    )
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

private class CapEstimateCommand : ToolkitSubcommand("estimate", "Estimate execution time for a plugin capability from timing history.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    private val capability by argument(name = "capability", help = "Capability name")
    private val params by option("-p", "--param", help = "Parameter key=value (prefix value with @ to read file)").multiple()
    private val paramsFile by option("--params-file", help = "JSON file containing parameters object")
    private val paramsJson by option("--params-json", help = "Inline JSON object of parameters")
    private val stdinParams by option("--stdin-params", help = "Read JSON parameters object from stdin").flag()

    override fun run() {
        val merged = cliCtx.runHandled {
            ParameterInputParser.mergeParams(paramsFile, paramsJson, stdinParams, params)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME, targetPluginIds = setOf(pkg)) { session ->
            val estimate = session.client.estimateCapability(pkg, capability, merged)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(estimate)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(estimate.expectedMs?.toString() ?: "")
                OutputMode.HUMAN -> cliCtx.renderer.emitKeyValues(
                    title = TimeEstimateFormatter.toAsciiSafe("Time Estimate: $pkg:$capability"),
                    entries = TimeEstimateFormatter.buildEstimateEntries(estimate)
                )
            }
        }
    }
}

private class CapRunCommand : ToolkitSubcommand("run", "Execute a plugin capability and stream progress/logs by default.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    private val capability by argument(name = "capability", help = "Capability name")
    private val params by option("-p", "--param", help = "Parameter key=value (prefix value with @ to read file)").multiple()
    private val paramsFile by option("--params-file", help = "JSON file containing parameters object")
    private val paramsJson by option("--params-json", help = "Inline JSON object of parameters")
    private val stdinParams by option("--stdin-params", help = "Read JSON parameters object from stdin").flag()
    private val noSaveResult by option("--no-save-result", help = "Do not retain job result in history").flag()
    private val async by option("--async", help = "Print job ID and return immediately").flag()
    private val detachOnInterrupt by option("--detach-on-interrupt", help = "On Ctrl+C keep job running in host instead of cancelling").flag()
    private val out by option("--out", help = "Write job result output to file")

    override fun run() {
        val merged = cliCtx.runHandled {
            ParameterInputParser.mergeParams(paramsFile, paramsJson, stdinParams, params)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME, targetPluginIds = setOf(pkg)) { session ->
            val job = session.client.runCapability(
                CapabilityRunRequest(
                    pkg = pkg,
                    capabilityName = capability,
                    parameters = merged,
                    saveResults = !noSaveResult,
                    validate = true
                )
            )
            if (async) {
                when (cliCtx.config.outputMode) {
                    OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(job)
                    OutputMode.QUIET -> cliCtx.renderer.emitRaw(job.summary.id)
                    OutputMode.HUMAN -> cliCtx.renderer.emitInfo("Enqueued capability job: ${job.summary.id}")
                }
            } else {
                val exitCode = JobStreamRenderer.watchAndRender(
                    ctx = cliCtx,
                    client = session.client,
                    jobId = job.summary.id,
                    cancelOnInterrupt = true,
                    detachOnInterrupt = detachOnInterrupt,
                    outFile = out
                )
                if (exitCode != CliExitCodes.SUCCESS) throw ProgramResult(exitCode)
            }
        }
    }
}

private class CapDefaultsCommand : NoOpCliktCommand(name = "defaults") {
    override fun help(context: Context): String = "Manage global and per-capability default parameter values."
    init {
        subcommands(
            CapDefaultsListCommand(),
            CapDefaultsSetCommand(),
            CapDefaultsSetGlobalCommand(),
            CapDefaultsClearCommand()
        )
    }
}

private class CapDefaultsListCommand : ToolkitSubcommand("list", "List saved defaults for a plugin or capability.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    private val capability by argument(name = "capability", help = "Optional capability name").optional()

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val defaults = session.client.getCapabilityDefaults(pkg, capability)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(defaults)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(defaults.capabilityDefaults.size.toString())
                OutputMode.HUMAN -> {
                    val entries = buildList {
                        defaults.globalDefaults.forEach { (k, v) -> add("global.$k" to v.toString()) }
                        defaults.capabilityDefaults.forEach { (capName, map) ->
                            map.forEach { (k, v) -> add("$capName.$k" to v.toString()) }
                        }
                    }
                    if (entries.isEmpty()) cliCtx.renderer.emitInfo("No saved defaults for '$pkg'.")
                    else cliCtx.renderer.emitKeyValues("Saved Defaults ($pkg)", entries)
                }
            }
        }
    }
}

private class CapDefaultsSetCommand : ToolkitSubcommand("set", "Save default parameter values for a capability.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    private val capability by argument(name = "capability", help = "Capability name")
    private val params by option("-p", "--param", help = "Parameter key=value (repeatable)").multiple()

    override fun run() {
        val parsed = cliCtx.runHandled {
            ParameterInputParser.parseKeyValuePairs(params)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME, targetPluginIds = setOf(pkg)) { session ->
            val updated = session.client.setCapabilityDefaults(pkg, capability, parsed)
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(updated)
            else cliCtx.renderer.emitInfo("Saved ${parsed.size} default(s) for $pkg:$capability.")
        }
    }
}

private class CapDefaultsSetGlobalCommand : ToolkitSubcommand("set-global", "Save global default parameter values for a plugin.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    private val params by option("-p", "--param", help = "Parameter key=value (repeatable)").multiple()

    override fun run() {
        val parsed: Map<String, JsonElement> = cliCtx.runHandled {
            ParameterInputParser.mergeJsonParams(kvPairs = params)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val updated = session.client.setGlobalCapabilityDefaults(pkg, parsed)
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(updated)
            else cliCtx.renderer.emitInfo("Saved ${parsed.size} global default(s) for $pkg.")
        }
    }
}

private class CapDefaultsClearCommand : ToolkitSubcommand("clear", "Clear saved default parameters for a capability.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    private val capability by argument(name = "capability", help = "Capability name")
    private val key by argument(name = "key", help = "Optional parameter key to clear").optional()

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val updated = session.client.clearCapabilityDefaults(pkg, capability, key)
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(updated)
            else cliCtx.renderer.emitInfo("Cleared defaults for $pkg:$capability${key?.let { " ($it)" } ?: ""}.")
        }
    }
}

private class CapConcurrencyCommand : ToolkitSubcommand("concurrency", "Get, set, or reset per-capability max concurrency.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    private val capability by argument(name = "capability", help = "Capability name")
    private val max by argument(name = "max", help = "Maximum concurrent executions").int().optional()
    private val reset by option("--reset", help = "Reset to developer/unlimited default").flag()

    override fun run() {
        if (max == null && !reset) {
            cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
                val defaults = session.client.getCapabilityDefaults(pkg, capability)
                if (cliCtx.renderer.isMachineOutput) {
                    cliCtx.renderer.emitJson(
                        buildJsonObject {
                            put("pkg", pkg)
                            put("capability", capability)
                            put("maxConcurrency", defaults.maxConcurrency)
                        }
                    )
                } else {
                    cliCtx.renderer.emitRaw(defaults.maxConcurrency?.toString() ?: "default")
                }
            }
            return
        }
        if (max != null && reset) {
            cliCtx.renderer.emitError("Cannot specify both a concurrency limit and --reset.", ToolkitErrorCode.INVALID_PARAMS)
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        val value = if (reset) null else max
        if (!reset && (value == null || value <= 0)) {
            cliCtx.renderer.emitError("Concurrency limit must be a positive integer.", ToolkitErrorCode.INVALID_PARAMS)
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME, targetPluginIds = setOf(pkg)) { session ->
            val updated = session.client.setCapabilityMaxConcurrency(pkg, capability, value)
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(updated)
            else cliCtx.renderer.emitInfo("Max concurrency for $pkg:$capability set to ${updated.maxConcurrency ?: "default"}.")
        }
    }
}
