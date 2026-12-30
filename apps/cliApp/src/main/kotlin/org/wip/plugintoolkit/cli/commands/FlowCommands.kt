package org.wip.plugintoolkit.cli.commands

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.NoOpCliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.int
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.wip.plugintoolkit.cli.core.CliExitCodes
import org.wip.plugintoolkit.cli.core.JobStreamRenderer
import org.wip.plugintoolkit.cli.core.OutputMode
import org.wip.plugintoolkit.cli.core.ParameterInputParser
import org.wip.plugintoolkit.cli.core.TimeEstimateFormatter
import org.wip.plugintoolkit.cli.core.ToolkitSubcommand
import org.wip.plugintoolkit.control.StandaloneInitProfile
import org.wip.plugintoolkit.control.model.FlowImportRequest
import org.wip.plugintoolkit.control.model.FlowRunRequest
import org.wip.plugintoolkit.control.model.GuiNavigationTarget
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.features.flows.logic.FlowConflictPolicy
import java.io.File
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

class FlowCommand : NoOpCliktCommand(name = "flow") {
    override fun help(context: Context): String = "List, inspect, run, manage, import/export, and validate flows."

    init {
        subcommands(
            FlowListCommand(),
            FlowInfoCommand(),
            FlowEstimateCommand(),
            FlowRunCommand(),
            FlowRestartCommand(),
            FlowCreateCommand(),
            FlowRenameCommand(),
            FlowDeleteCommand(),
            FlowMetaCommand(),
            FlowConcurrencyCommand(),
            FlowValidateCommand(),
            FlowHealCommand(),
            FlowMigrateCommand(),
            FlowExportCommand(),
            FlowShareCommand(),
            FlowImportCommand(),
            FlowDefaultsCommand(),
            FlowEditCommand()
        )
    }
}

private class FlowListCommand : ToolkitSubcommand("list", "List available flows and their execution states.") {
    private val broken by option("--broken", help = "Show broken flows only").flag()
    private val running by option("--running", help = "Show running flows only").flag()
    private val paused by option("--paused", help = "Show paused flows only").flag()
    private val search by option("--search", "-s", help = "Search by name or description")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME) { session ->
            val flows = session.client.listFlows(broken, running, paused, search)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(flows)
                OutputMode.QUIET -> flows.forEach { cliCtx.renderer.emitRaw(it.name) }
                OutputMode.HUMAN -> cliCtx.renderer.emitTable(
                    headers = listOf("Name", "Version", "Nodes", "Broken", "Running", "Paused", "Locked"),
                    rows = flows.map {
                        listOf(
                            it.name,
                            it.version,
                            it.nodeCount.toString(),
                            it.isBroken.toString(),
                            it.isRunning.toString(),
                            it.isPaused.toString(),
                            it.isLocked.toString()
                        )
                    },
                    emptyMessage = "No flows found."
                )
            }
        }
    }
}

private class FlowInfoCommand : ToolkitSubcommand("info", "Inspect flow metadata, inputs, dependencies, or JSON Schema.") {
    private val name by argument(name = "name", help = "Flow name")
    private val schema by option("--schema", help = "Emit Draft 2020-12 JSON Schema only").flag()

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME) { session ->
            if (schema) {
                cliCtx.renderer.emitJson(session.client.getFlowSchema(name))
            } else {
                val info = session.client.getFlowInfo(name)
                when (cliCtx.config.outputMode) {
                    OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(info)
                    OutputMode.QUIET -> cliCtx.renderer.emitRaw(info.summary.name)
                    OutputMode.HUMAN -> {
                        cliCtx.renderer.emitKeyValues(
                            title = "Flow: ${info.summary.name} (v${info.summary.version})",
                            entries = listOf(
                                "Description" to TimeEstimateFormatter.toAsciiSafe(info.summary.description ?: "-"),
                                "Nodes / Connections" to "${info.summary.nodeCount} / ${info.summary.connectionCount}",
                                "Broken / Locked" to "${info.summary.isBroken} / ${info.summary.isLocked}",
                                "Running / Paused" to "${info.summary.isRunning} / ${info.summary.isPaused}",
                                "Baseline Estimate" to TimeEstimateFormatter.formatEstimateSummary(info.baselineEstimate),
                                "Referenced Plugins" to info.referencedPlugins.ifEmpty { listOf("-") }.joinToString(", "),
                                "Subflows" to info.subflowDependencies.ifEmpty { listOf("-") }.joinToString(", ")
                            )
                        )
                        if (info.inputs.isNotEmpty()) {
                            cliCtx.renderer.emitTable(
                                headers = listOf("Key", "Port Name", "Type", "Required", "Default"),
                                rows = info.inputs.map {
                                    listOf(it.key, it.portName, it.dataType::class.simpleName ?: "Any", it.isRequired.toString(), it.defaultValue?.toString() ?: "—")
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

private class FlowEstimateCommand : ToolkitSubcommand("estimate", "Estimate execution time for a flow from node and flow timing history.") {
    private val name by argument(name = "name", help = "Flow name")
    private val params by option("-p", "--param", help = "Parameter portOrNodeKey=value (repeatable)").multiple()
    private val paramsFile by option("--params-file", help = "JSON file containing parameters")
    private val paramsJson by option("--params-json", help = "Inline JSON object of parameters")
    private val stdinParams by option("--stdin-params", help = "Read JSON parameters object from stdin").flag()

    override fun run() {
        val merged = cliCtx.runHandled {
            ParameterInputParser.mergeParams(paramsFile, paramsJson, stdinParams, params)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME) { session ->
            val estimate = session.client.estimateFlow(name, merged)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(estimate)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(estimate.expectedMs?.toString() ?: "")
                OutputMode.HUMAN -> {
                    cliCtx.renderer.emitKeyValues(
                        title = TimeEstimateFormatter.toAsciiSafe("Time Estimate: flow '$name'"),
                        entries = TimeEstimateFormatter.buildEstimateEntries(estimate)
                    )
                    if (estimate.nodeEstimates.isNotEmpty()) {
                        cliCtx.renderer.emitTable(
                            headers = listOf("Node ID", "Title", "Kind", "Expected", "Range", "Confidence", "Source", "Samples"),
                            rows = estimate.nodeEstimates.map { node ->
                                listOf(
                                    node.nodeId.toString(),
                                    TimeEstimateFormatter.toAsciiSafe(node.nodeTitle.ifBlank { "-" }),
                                    TimeEstimateFormatter.toAsciiSafe(node.nodeKind.ifBlank { "-" }),
                                    TimeEstimateFormatter.formatExpectedDuration(node.expectedMs, node.confidence),
                                    TimeEstimateFormatter.formatRange(node.expectedMs, node.lowerBoundMs, node.upperBoundMs),
                                    node.confidence.name,
                                    node.source.name,
                                    node.sampleCount.toString()
                                )
                            },
                            asciiOnly = true
                        )
                    }
                }
            }
        }
    }
}

private class FlowRunCommand : ToolkitSubcommand("run", "Execute a flow and stream progress/logs by default.") {
    private val name by argument(name = "name", help = "Flow name")
    private val params by option("-p", "--param", help = "Parameter portOrNodeKey=value (repeatable)").multiple()
    private val paramsFile by option("--params-file", help = "JSON file containing parameters")
    private val paramsJson by option("--params-json", help = "Inline JSON object of parameters")
    private val stdinParams by option("--stdin-params", help = "Read JSON parameters object from stdin").flag()
    private val noSaveResult by option("--no-save-result", help = "Do not retain job result").flag()
    private val async by option("--async", help = "Detach immediately without waiting").flag()
    private val detachOnInterrupt by option("--detach-on-interrupt", help = "On Ctrl+C leave flow running in host").flag()
    private val out by option("--out", help = "Write job result output to file")

    override fun run() {
        val merged = cliCtx.runHandled {
            ParameterInputParser.mergeParams(paramsFile, paramsJson, stdinParams, params)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME) { session ->
            val job = session.client.runFlow(FlowRunRequest(flowName = name, parameters = merged, saveResults = !noSaveResult))
            if (async) {
                when (cliCtx.config.outputMode) {
                    OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(job)
                    OutputMode.QUIET -> cliCtx.renderer.emitRaw(job.summary.id)
                    OutputMode.HUMAN -> cliCtx.renderer.emitInfo("Enqueued flow job: ${job.summary.id}")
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

private class FlowRestartCommand : ToolkitSubcommand("restart", "Cancel any paused runs of a flow and start a fresh execution.") {
    private val name by argument(name = "name", help = "Flow name")
    private val params by option("-p", "--param", help = "Parameter key=value (repeatable)").multiple()
    private val async by option("--async", help = "Detach immediately").flag()

    override fun run() {
        val parsed = cliCtx.runHandled {
            ParameterInputParser.parseKeyValuePairs(params)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME) { session ->
            val job = session.client.restartFlow(FlowRunRequest(flowName = name, parameters = parsed))
            if (async) {
                if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(job)
                else cliCtx.renderer.emitInfo("Restarted flow as job: ${job.summary.id}")
            } else {
                val exitCode = JobStreamRenderer.watchAndRender(cliCtx, session.client, job.summary.id)
                if (exitCode != CliExitCodes.SUCCESS) throw ProgramResult(exitCode)
            }
        }
    }
}

private class FlowCreateCommand : ToolkitSubcommand("create", "Create a new empty flow.") {
    private val name by argument(name = "name", help = "Flow name")
    private val version by option("--version", help = "Initial version").default("1.0.0")
    private val description by option("--description", help = "Optional flow description")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val summary = session.client.createFlow(name, version, description)
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(summary)
            else cliCtx.renderer.emitInfo("Created flow '${summary.name}'.")
        }
    }
}

private class FlowRenameCommand : ToolkitSubcommand("rename", "Rename an existing flow.") {
    private val oldName by argument(name = "oldName", help = "Current flow name")
    private val newName by argument(name = "newName", help = "New flow name")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val summary = session.client.renameFlow(oldName, newName)
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(summary)
            else cliCtx.renderer.emitInfo("Renamed flow '$oldName' -> '${summary.name}'.")
        }
    }
}

private class FlowDeleteCommand : ToolkitSubcommand("delete", "Delete a flow and cancel any active runs.") {
    private val name by argument(name = "name", help = "Flow name")

    override fun run() {
        if (!cliCtx.confirmAction("Delete flow '$name'?")) {
            cliCtx.renderer.emitInfo("Aborted.")
            return
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            session.client.deleteFlow(name)
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(mapOf("deleted" to name))
            else cliCtx.renderer.emitInfo("Deleted flow '$name'.")
        }
    }
}

private class FlowMetaCommand : ToolkitSubcommand("meta", "Update flow version and description metadata.") {
    private val name by argument(name = "name", help = "Flow name")
    private val version by option("--version", help = "New version string").required()
    private val description by option("--description", help = "New description")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val summary = session.client.updateFlowMetadata(name, version, description)
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(summary)
            else cliCtx.renderer.emitInfo("Updated metadata for flow '${summary.name}'.")
        }
    }
}

private class FlowConcurrencyCommand : ToolkitSubcommand("concurrency", "Set or reset maximum concurrent executions for a flow.") {
    private val name by argument(name = "name", help = "Flow name")
    private val max by argument(name = "max", help = "Max concurrent runs").int().optional()
    private val reset by option("--reset", help = "Remove concurrency limit").flag()

    override fun run() {
        if (max == null && !reset) {
            cliCtx.renderer.emitError("Specify a positive concurrency limit or pass --reset.", ToolkitErrorCode.INVALID_PARAMS)
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        if (max != null && reset) {
            cliCtx.renderer.emitError("Cannot specify both a concurrency limit and --reset.", ToolkitErrorCode.INVALID_PARAMS)
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        if (!reset && max != null && max!! <= 0) {
            cliCtx.renderer.emitError("Concurrency limit must be a positive integer.", ToolkitErrorCode.INVALID_PARAMS)
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val summary = session.client.setFlowMaxConcurrency(name, if (reset) null else max)
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(summary)
            else cliCtx.renderer.emitInfo("Flow '${summary.name}' max concurrency: ${summary.maxConcurrentExecutions ?: "unlimited"}.")
        }
    }
}

private class FlowValidateCommand : ToolkitSubcommand("validate", "Validate one flow or all flows.") {
    private val name by argument(name = "name", help = "Optional flow name").optional()

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME) { session ->
            val results = session.client.validateFlow(name)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(results)
                OutputMode.QUIET -> results.forEach { cliCtx.renderer.emitRaw("${it.flowName}:${if (it.isValid) "OK" else "BROKEN"}") }
                OutputMode.HUMAN -> cliCtx.renderer.emitTable(
                    headers = listOf("Flow", "Valid", "Issues"),
                    rows = results.map { listOf(it.flowName, it.isValid.toString(), it.issues.joinToString("; ").ifBlank { "—" }) },
                    emptyMessage = "No flows found."
                )
            }
            if (results.any { !it.isValid }) throw ProgramResult(CliExitCodes.GENERAL_ERROR)
        }
    }
}

private class FlowHealCommand : ToolkitSubcommand("heal", "Refresh broken capability nodes inside a flow.") {
    private val name by argument(name = "name", help = "Flow name")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME) { session ->
            val count = session.client.healBrokenNodes(name)
            if (cliCtx.renderer.isMachineOutput) {
                cliCtx.renderer.emitJson(
                    buildJsonObject {
                        put("flow", name)
                        put("healedNodes", count)
                    }
                )
            } else {
                cliCtx.renderer.emitInfo("Healed $count node(s) in flow '$name'.")
            }
        }
    }
}

private class FlowMigrateCommand : ToolkitSubcommand("migrate", "Trigger flow migrations for an updated plugin.") {
    private val plugin by option("--plugin", help = "Plugin package ID").required()

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME) { session ->
            session.client.migrateFlowsForPlugin(plugin)
            if (cliCtx.renderer.isMachineOutput) {
                cliCtx.renderer.emitJson(
                    buildJsonObject {
                        put("plugin", plugin)
                        put("status", "OK")
                    }
                )
            } else {
                cliCtx.renderer.emitInfo("Migration pass triggered for plugin '$plugin'.")
            }
        }
    }
}

private class FlowExportCommand : ToolkitSubcommand("export", "Export a flow as .zip (with subflows) or .json.") {
    private val name by argument(name = "name", help = "Flow name")
    private val out by option("--out", "-o", help = "Destination file path (.zip or .json)").required()
    private val noSubflows by option("--no-subflows", help = "Exclude transitive subflows").flag()

    @OptIn(ExperimentalEncodingApi::class)
    override fun run() {
        val asZip = out.endsWith(".zip", ignoreCase = true)
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val exported = session.client.exportFlow(name, asZipBase64 = asZip, includeSubflows = !noSubflows)
            val file = File(out)
            if (asZip) {
                val encoded = exported.contentBase64?.takeIf { it.isNotBlank() }
                    ?: throw ToolkitException(
                        ToolkitErrorCode.INTERNAL_ERROR,
                        "Failed to export flow '$name' as ZIP: empty archive payload returned."
                    )
                val decodedBytes = try {
                    Base64.decode(encoded)
                } catch (e: IllegalArgumentException) {
                    throw ToolkitException(
                        ToolkitErrorCode.INTERNAL_ERROR,
                        "Failed to decode exported ZIP payload for flow '$name': ${e.message}",
                        cause = e
                    )
                }
                if (decodedBytes.isEmpty()) {
                    throw ToolkitException(
                        ToolkitErrorCode.INTERNAL_ERROR,
                        "Failed to export flow '$name' as ZIP: decoded archive payload is empty."
                    )
                }
                file.parentFile?.mkdirs()
                file.writeBytes(decodedBytes)
            } else {
                val jsonContent = exported.jsonContent?.takeIf { it.isNotBlank() }
                    ?: throw ToolkitException(
                        ToolkitErrorCode.INTERNAL_ERROR,
                        "Failed to export flow '$name' as JSON: empty JSON payload returned."
                    )
                file.parentFile?.mkdirs()
                file.writeText(jsonContent, Charsets.UTF_8)
            }
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(mapOf("flow" to name, "out" to file.path, "format" to exported.format))
            else cliCtx.renderer.emitInfo("Exported flow '$name' to '${file.path}'.")
        }
    }
}

private class FlowShareCommand : ToolkitSubcommand("share", "Print a Base64-encoded ZIP share string for a flow.") {
    private val name by argument(name = "name", help = "Flow name")
    private val noSubflows by option("--no-subflows", help = "Exclude transitive subflows").flag()

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val exported = session.client.exportFlow(name, asZipBase64 = true, includeSubflows = !noSubflows)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(exported)
                OutputMode.QUIET, OutputMode.HUMAN -> cliCtx.renderer.emitRaw(exported.contentBase64 ?: "")
            }
        }
    }
}

private class FlowImportCommand : ToolkitSubcommand("import", "Import flow(s) from a .zip, .json file, or Base64 share string.") {
    private val source by argument(name = "pathOrBase64", help = "File path or Base64 string")
    private val fromBase64 by option("--from-base64", help = "Treat argument as raw Base64 ZIP payload").flag()
    private val onConflict by option("--on-conflict", help = "fail, keep, overwrite, or rename").default("fail")

    @OptIn(ExperimentalEncodingApi::class)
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
        val req = cliCtx.runHandled {
            if (fromBase64) {
                FlowImportRequest(fileName = "clipboard.zip", contentBase64 = source, conflictPolicy = policy)
            } else {
                val file = File(source)
                if (!file.exists() || !file.isFile) {
                    throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "File not found: '$source'.")
                }
                if (file.name.endsWith(".zip", ignoreCase = true)) {
                    FlowImportRequest(fileName = file.name, contentBase64 = Base64.encode(file.readBytes()), conflictPolicy = policy)
                } else {
                    FlowImportRequest(fileName = file.name, jsonContent = file.readText(Charsets.UTF_8), conflictPolicy = policy)
                }
            }
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val result = session.client.importFlow(req)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(result)
                OutputMode.QUIET -> result.importedNames.forEach { cliCtx.renderer.emitRaw(it) }
                OutputMode.HUMAN -> cliCtx.renderer.emitInfo("Imported ${result.importedNames.size} flow(s), skipped ${result.skippedNames.size}.")
            }
        }
    }
}

private class FlowDefaultsCommand : NoOpCliktCommand(name = "defaults") {
    override fun help(context: Context): String = "Manage default input values saved on a flow."
    init {
        subcommands(FlowDefaultsListCommand(), FlowDefaultsSetCommand(), FlowDefaultsClearCommand())
    }
}

private class FlowDefaultsListCommand : ToolkitSubcommand("list", "List saved default values for a flow.") {
    private val name by argument(name = "name", help = "Flow name")
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val defaults = session.client.getFlowDefaults(name)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(defaults)
                OutputMode.QUIET -> defaults.forEach { (k, v) -> cliCtx.renderer.emitRaw("$k=$v") }
                OutputMode.HUMAN -> if (defaults.isEmpty()) cliCtx.renderer.emitInfo("No defaults saved for '$name'.")
                else cliCtx.renderer.emitKeyValues("Flow Defaults ($name)", defaults.map { (k, v) -> k to v.toString() })
            }
        }
    }
}

private class FlowDefaultsSetCommand : ToolkitSubcommand("set", "Save default input values on a flow.") {
    private val name by argument(name = "name", help = "Flow name")
    private val params by option("-p", "--param", help = "Parameter key=value (repeatable)").multiple()
    override fun run() {
        val parsed = cliCtx.runHandled {
            ParameterInputParser.parseKeyValuePairs(params)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val updated = session.client.setFlowDefaults(name, parsed)
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(updated)
            else cliCtx.renderer.emitInfo("Saved ${parsed.size} default(s) on flow '$name'.")
        }
    }
}

private class FlowDefaultsClearCommand : ToolkitSubcommand("clear", "Clear all saved default values from a flow.") {
    private val name by argument(name = "name", help = "Flow name")
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            session.client.clearFlowDefaults(name)
            if (cliCtx.renderer.isMachineOutput) {
                cliCtx.renderer.emitJson(
                    buildJsonObject {
                        put("flow", name)
                        put("cleared", true)
                    }
                )
            } else {
                cliCtx.renderer.emitInfo("Cleared default values for flow '$name'.")
            }
        }
    }
}

private class FlowEditCommand : ToolkitSubcommand("edit", "Open a flow in the running Desktop GUI Flow Editor.") {
    private val name by argument(name = "name", help = "Flow name")
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            session.client.navigateGui(GuiNavigationTarget.FlowEditor(name))
            if (cliCtx.renderer.isMachineOutput) {
                cliCtx.renderer.emitJson(
                    buildJsonObject {
                        put("flow", name)
                        put("opened", true)
                    }
                )
            } else {
                cliCtx.renderer.emitInfo("Opened flow '$name' in Desktop Flow Editor.")
            }
        }
    }
}
