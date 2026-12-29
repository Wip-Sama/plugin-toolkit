package org.wip.plugintoolkit.cli

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.github.ajalt.clikt.completion.completionOption
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.findOrSetObject
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.versionOption
import com.github.ajalt.clikt.parameters.types.int
import org.wip.plugintoolkit.cli.commands.CapabilityCommand
import org.wip.plugintoolkit.cli.commands.ConfigCommand
import org.wip.plugintoolkit.cli.commands.DevCommand
import org.wip.plugintoolkit.cli.commands.FlowCommand
import org.wip.plugintoolkit.cli.commands.GuiCommand
import org.wip.plugintoolkit.cli.commands.InteractiveCommand
import org.wip.plugintoolkit.cli.commands.JobCommand
import org.wip.plugintoolkit.cli.commands.PluginCommand
import org.wip.plugintoolkit.cli.commands.RepoCommand
import org.wip.plugintoolkit.cli.commands.SystemCommand
import org.wip.plugintoolkit.cli.core.CliExitCodes
import org.wip.plugintoolkit.cli.core.CliGlobalConfig
import org.wip.plugintoolkit.cli.core.CliRuntimeContext
import org.wip.plugintoolkit.cli.core.CliRuntimeContextHolder
import org.wip.plugintoolkit.cli.core.OutputMode
import org.wip.plugintoolkit.cli.core.ToolkitSessionFactory
import org.wip.plugintoolkit.control.ConnectionMode
import org.wip.plugintoolkit.control.ToolkitClientConnector
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode

/**
 * Kermit log writer strictly targeting `stderr` so CLI `stdout` stays pure for
 * `--json`, `--ndjson`, piping, and future MCP `stdio` framing.
 */
private class StderrLogWriter(
    private val minSeverityProvider: () -> Severity,
    private val writer: (String) -> Unit = { System.err.println(it) }
) : LogWriter() {
    override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
        if (severity.ordinal < minSeverityProvider().ordinal) return
        val suffix = throwable?.message?.let { " ($it)" } ?: ""
        writer("[$severity][$tag] $message$suffix")
    }
}

/**
 * Root command for the PluginToolkit CLI (`plugin-toolkit` / `ptk`).
 */
class PluginToolkitCli(
    private val sessionFactory: ToolkitSessionFactory = ToolkitClientConnector::connect,
    private val stdoutWriter: (String) -> Unit = { println(it) },
    private val stderrWriter: (String) -> Unit = { System.err.println(it) },
    private val stdinInteractiveProvider: () -> Boolean = { System.console() != null },
    private val stdinLineReader: () -> String? = { readlnOrNull() }
) : CliktCommand(name = "plugin-toolkit") {

    override fun help(context: Context): String =
        "PluginToolkit CLI — manage plugins, capabilities, flows, jobs, repositories, and settings."

    override fun aliases(): Map<String, List<String>> = mapOf(
        "pl" to listOf("plugin"),
        "capability" to listOf("cap"),
        "settings" to listOf("config")
    )

    private val json by option("--json", help = "Emit machine-readable JSON output on stdout").flag()
    private val ndjson by option("--ndjson", help = "Emit streaming newline-delimited JSON events on stdout").flag()
    private val quiet by option("--quiet", "-q", help = "Emit minimal output (IDs/results only)").flag()
    private val verbose by option("--verbose", "-v", help = "Enable debug logging on stderr").flag()
    private val noColor by option("--no-color", help = "Disable ANSI color styling").flag()
    private val nonInteractive by option("--non-interactive", help = "Disable interactive prompts and fail fast").flag()
    private val yes by option("--yes", "-y", help = "Auto-confirm destructive or warning prompts").flag()
    private val portable by option("--portable", help = "Run in portable mode using the current working directory").flag()
    private val portableDir by option("--portable-dir", help = "Run in portable mode using the specified base directory")
    private val safeMode by option("--safe-mode", help = "Run standalone with transient default settings").flag()
    private val attach by option("--attach", help = "Require attaching to an already-running instance via IPC").flag()
    private val standalone by option("--standalone", help = "Force standalone in-process execution").flag()
    private val forceLock by option("--force-lock", help = "Clear an unresponsive lock file in standalone mode").flag()
    private val lockWait by option("--lock-wait", help = "Seconds to wait when another instance lock is releasing").int().default(3)
    private val timeout by option("--timeout", help = "Optional command timeout in seconds").int()

    init {
        versionOption(CliAppConfig.VERSION)
        completionOption()
        subcommands(
            SystemCommand(),
            ConfigCommand(),
            PluginCommand(),
            CapabilityCommand(),
            FlowCommand(),
            JobCommand(),
            RepoCommand(),
            InteractiveCommand(),
            GuiCommand(),
            DevCommand()
        )
    }

    override fun run() {
        val outputMode = when {
            ndjson -> OutputMode.NDJSON
            json -> OutputMode.JSON
            quiet -> OutputMode.QUIET
            else -> OutputMode.HUMAN
        }
        val connectionMode = when {
            attach -> ConnectionMode.ATTACH_ONLY
            standalone -> ConnectionMode.STANDALONE
            else -> ConnectionMode.AUTO
        }

        val minSeverity = if (verbose) Severity.Debug else Severity.Error
        Logger.setMinSeverity(minSeverity)
        Logger.setLogWriters(StderrLogWriter({ minSeverity }, stderrWriter))

        val runtime = CliRuntimeContext(
            CliGlobalConfig(
                outputMode = outputMode,
                verbose = verbose,
                noColor = noColor,
                nonInteractive = nonInteractive,
                autoYes = yes,
                portable = portable,
                portableDir = portableDir,
                safeMode = safeMode,
                connectionMode = connectionMode,
                forceLock = forceLock,
                lockWaitSeconds = lockWait,
                timeoutSeconds = timeout,
                sessionFactory = sessionFactory,
                stdoutWriter = stdoutWriter,
                stderrWriter = stderrWriter,
                stdinInteractiveProvider = stdinInteractiveProvider,
                stdinLineReader = stdinLineReader
            )
        )
        val holder = currentContext.findOrSetObject { CliRuntimeContextHolder(runtime) }
        holder.runtime = runtime

        if (json && ndjson) {
            runtime.renderer.emitError(
                "Options --json and --ndjson are mutually exclusive.",
                ToolkitErrorCode.INVALID_PARAMS
            )
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        if ((json || ndjson) && quiet) {
            runtime.renderer.emitError(
                "Option --quiet cannot be combined with --json or --ndjson.",
                ToolkitErrorCode.INVALID_PARAMS
            )
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        if (attach && standalone) {
            runtime.renderer.emitError(
                "Options --attach and --standalone are mutually exclusive.",
                ToolkitErrorCode.INVALID_PARAMS
            )
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        if (timeout != null && timeout!! <= 0) {
            runtime.renderer.emitError(
                "Option --timeout must be a positive integer (seconds).",
                ToolkitErrorCode.INVALID_PARAMS
            )
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        if (lockWait < 0) {
            runtime.renderer.emitError(
                "Option --lock-wait must be a non-negative integer (seconds).",
                ToolkitErrorCode.INVALID_PARAMS
            )
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
    }
}

fun main(args: Array<String>) {
    // Route SLF4J SimpleLogger strictly to stderr before any library initializes logging
    System.setProperty("org.slf4j.simpleLogger.logFile", "System.err")
    System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "warn")
    PluginToolkitCli().main(args)
}
