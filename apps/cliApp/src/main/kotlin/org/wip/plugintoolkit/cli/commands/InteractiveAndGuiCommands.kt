package org.wip.plugintoolkit.cli.commands

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.NoOpCliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.wip.plugintoolkit.cli.core.CliExitCodes
import org.wip.plugintoolkit.cli.core.OutputMode
import org.wip.plugintoolkit.cli.core.ParameterInputParser
import org.wip.plugintoolkit.cli.core.ToolkitSubcommand
import org.wip.plugintoolkit.control.StandaloneInitProfile
import org.wip.plugintoolkit.control.model.GuiNavigationTarget
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode

class InteractiveCommand : NoOpCliktCommand(name = "interactive") {
    override fun help(context: Context): String = "List and launch interactive SDUI plugin tools in the Desktop GUI."

    init {
        subcommands(InteractiveListCommand(), InteractiveLaunchCommand())
    }
}

private class InteractiveListCommand : ToolkitSubcommand("list", "List interactive SDUI tools across loaded plugins.") {
    private val plugin by option("--plugin", help = "Filter by plugin package ID")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.FULL_RUNTIME, targetPluginIds = setOfNotNull(plugin)) { session ->
            val tools = session.client.listInteractiveTools(plugin)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(tools)
                OutputMode.QUIET -> tools.forEach { cliCtx.renderer.emitRaw("${it.pluginId}:${it.capabilityName}") }
                OutputMode.HUMAN -> cliCtx.renderer.emitTable(
                    headers = listOf("Plugin", "Capability", "Description"),
                    rows = tools.map { listOf(it.pluginId, it.capabilityName, it.description ?: "—") },
                    emptyMessage = "No interactive tools found."
                )
            }
        }
    }
}

private class InteractiveLaunchCommand : ToolkitSubcommand("launch", "Open an interactive SDUI tool inside the running Desktop GUI.") {
    private val pkg by argument(name = "pkg", help = "Plugin package ID")
    private val capability by argument(name = "capability", help = "Optional interactive capability name").optional()
    private val params by option("-p", "--param", help = "Initial parameter key=value").multiple()
    private val paramsJson by option("--params-json", help = "Inline JSON object of initial parameters")

    override fun run() {
        val initParams = cliCtx.runHandled {
            ParameterInputParser.mergeJsonParams(paramsJson = paramsJson, kvPairs = params)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            session.client.launchInteractiveTool(pkg, capability, initParams)
            if (cliCtx.renderer.isMachineOutput) {
                cliCtx.renderer.emitJson(
                    buildJsonObject {
                        put("pkg", pkg)
                        put("capability", capability)
                        put("launched", true)
                    }
                )
            } else {
                cliCtx.renderer.emitInfo("Opened interactive tool '$pkg${capability?.let { ":$it" } ?: ""}' in Desktop GUI.")
            }
        }
    }
}

class GuiCommand : NoOpCliktCommand(name = "gui") {
    override fun help(context: Context): String = "Focus or navigate the running PluginToolkit Desktop GUI."

    init {
        subcommands(GuiStatusCommand(), GuiFocusCommand(), GuiOpenCommand())
    }
}

private class GuiStatusCommand : ToolkitSubcommand("status", "Check whether the Desktop GUI instance is running.") {
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val status = session.client.getSystemStatus()
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(
                    buildJsonObject {
                        put("guiAvailable", status.guiAvailable)
                        put("attached", session.isAttached)
                        put("ownerType", session.hostOwnerType.name)
                    }
                )
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(status.guiAvailable.toString())
                OutputMode.HUMAN -> cliCtx.renderer.emitInfo(
                    if (status.guiAvailable) "Desktop GUI is running (PID=${status.pid ?: "unknown"})."
                    else "Desktop GUI is not running."
                )
            }
        }
    }
}

private class GuiFocusCommand : ToolkitSubcommand("focus", "Restore and bring the running Desktop GUI window to the front.") {
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            session.client.focusGui()
            if (cliCtx.renderer.isMachineOutput) {
                cliCtx.renderer.emitJson(buildJsonObject { put("focused", true) })
            } else {
                cliCtx.renderer.emitInfo("Focused Desktop GUI window.")
            }
        }
    }
}

private class GuiOpenCommand : ToolkitSubcommand("open", "Navigate the running Desktop GUI to a specific screen.") {
    private val screen by argument(
        name = "screen",
        help = "home, flows, flow-runner, flow-editor, settings, jobs, plugins, plugin-manager, repos, interactive"
    ).optional()
    private val plugin by option("--plugin", help = "Plugin ID context")
    private val flow by option("--flow", help = "Flow name context")
    private val setting by option("--setting", help = "Setting key to scroll to")

    override fun run() {
        val target: GuiNavigationTarget = when (screen?.lowercase()) {
            null, "", "home", "main" -> GuiNavigationTarget.Main
            "flows", "flow-manager" -> GuiNavigationTarget.FlowManager
            "flow-runner" -> GuiNavigationTarget.FlowRunner(flow)
            "flow-editor" -> GuiNavigationTarget.FlowEditor(flow ?: "")
            "settings" -> GuiNavigationTarget.Settings
            "jobs", "job-dashboard" -> GuiNavigationTarget.JobDashboard
            "plugins" -> if (plugin != null) GuiNavigationTarget.Plugin(plugin!!, setting) else GuiNavigationTarget.Plugins
            "plugin-manager" -> GuiNavigationTarget.PluginManager(plugin, setting)
            "repos", "repo" -> GuiNavigationTarget.PluginRepo
            "interactive" -> GuiNavigationTarget.InteractiveTools(plugin, null)
            else -> {
                cliCtx.renderer.emitError("Unknown screen '$screen'.", ToolkitErrorCode.INVALID_PARAMS)
                throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
            }
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            session.client.navigateGui(target)
            if (cliCtx.renderer.isMachineOutput) {
                cliCtx.renderer.emitJson(
                    buildJsonObject {
                        put("screen", screen ?: "home")
                        put("navigated", true)
                    }
                )
            } else {
                cliCtx.renderer.emitInfo("Navigated Desktop GUI to ${screen ?: "home"}.")
            }
        }
    }
}
