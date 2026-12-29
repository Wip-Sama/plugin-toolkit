package org.wip.plugintoolkit.cli.core

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.findOrSetObject
import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.wip.plugintoolkit.cli.CliAppConfig
import org.wip.plugintoolkit.control.ConnectedToolkitSession
import org.wip.plugintoolkit.control.ConnectionMode
import org.wip.plugintoolkit.control.ConnectionOptions
import org.wip.plugintoolkit.control.StandaloneInitProfile
import org.wip.plugintoolkit.control.ToolkitClientConnector
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.core.SystemConfigDetector

/**
 * Rendering mode for primary CLI command output on `stdout`.
 */
enum class OutputMode {
    HUMAN,
    JSON,
    NDJSON,
    QUIET
}

/**
 * Factory hook allowing unit tests to inject fake [ConnectedToolkitSession] instances.
 */
typealias ToolkitSessionFactory = suspend (ConnectionOptions) -> ConnectedToolkitSession

/**
 * Parsed global CLI options shared across all subcommands.
 */
data class CliGlobalConfig(
    val outputMode: OutputMode = OutputMode.HUMAN,
    val verbose: Boolean = false,
    val noColor: Boolean = false,
    val nonInteractive: Boolean = false,
    val autoYes: Boolean = false,
    val portable: Boolean = false,
    val portableDir: String? = null,
    val safeMode: Boolean = false,
    val connectionMode: ConnectionMode = ConnectionMode.AUTO,
    val forceLock: Boolean = false,
    val lockWaitSeconds: Int = 3,
    val timeoutSeconds: Int? = null,
    val sessionFactory: ToolkitSessionFactory = ToolkitClientConnector::connect,
    val stdoutWriter: (String) -> Unit = { println(it) },
    val stderrWriter: (String) -> Unit = { System.err.println(it) },
    val stdinInteractiveProvider: () -> Boolean = { System.console() != null },
    val stdinLineReader: () -> String? = { readlnOrNull() }
)

/**
 * Runtime execution context propagated through Clikt's `currentContext` to every subcommand.
 */
class CliRuntimeContext(val config: CliGlobalConfig) {
    private val envNoColor = !System.getenv("NO_COLOR").isNullOrEmpty()
    private val ansiLevel = if (config.noColor || envNoColor || config.outputMode != OutputMode.HUMAN) {
        AnsiLevel.NONE
    } else {
        null
    }

    val terminal: Terminal = Terminal(
        ansiLevel = ansiLevel,
        width = if (System.console() == null) 180 else null
    )
    val renderer: CliOutputRenderer = CliOutputRenderer(config, terminal)

    fun isInteractive(): Boolean = !config.nonInteractive && config.stdinInteractiveProvider()

    /**
     * Prompts the user for confirmation on `stderr` unless `--yes` is set.
     * In non-interactive mode without `--yes`, fails fast with exit code [CliExitCodes.USAGE_OR_VALIDATION].
     */
    fun confirmAction(prompt: String): Boolean {
        if (config.autoYes) return true
        if (!isInteractive()) {
            renderer.emitError(
                message = "Confirmation required for '$prompt'. Re-run with --yes in non-interactive mode.",
                code = ToolkitErrorCode.INVALID_PARAMS
            )
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        config.stderrWriter("$prompt [y/N]: ")
        val answer = config.stdinLineReader()?.trim()?.lowercase()
        return answer == "y" || answer == "yes"
    }

    /**
     * Executes a local synchronous operation (such as CLI argument/file parsing) with unified
     * structured error rendering and POSIX exit-code translation before opening a toolkit session.
     */
    fun <T> runHandled(block: () -> T): T = try {
        block()
    } catch (pr: ProgramResult) {
        throw pr
    } catch (ex: ToolkitException) {
        renderer.emitError(ex.message, ex.code, ex.details)
        throw ProgramResult(CliExitCodes.fromErrorCode(ex.code))
    } catch (_: TimeoutCancellationException) {
        val detail = config.timeoutSeconds?.let { " after ${it}s" } ?: ""
        renderer.emitError("Operation timed out$detail.", ToolkitErrorCode.JOB_CANCELLED)
        throw ProgramResult(CliExitCodes.JOB_CANCELLED)
    } catch (_: CancellationException) {
        renderer.emitError("Operation interrupted.", ToolkitErrorCode.JOB_CANCELLED)
        throw ProgramResult(CliExitCodes.INTERRUPTED)
    } catch (_: InterruptedException) {
        renderer.emitError("Operation interrupted.", ToolkitErrorCode.JOB_CANCELLED)
        throw ProgramResult(CliExitCodes.INTERRUPTED)
    } catch (t: Throwable) {
        renderer.emitError(t.message ?: t::class.simpleName ?: "Unexpected error", ToolkitErrorCode.INTERNAL_ERROR)
        throw ProgramResult(CliExitCodes.GENERAL_ERROR)
    }

    /**
     * Connects to PluginToolkit (attaching to a running instance or starting standalone),
     * invokes [block], always releases resources cleanly, and translates exceptions to exit codes.
     */
    fun <T> withClient(
        initProfile: StandaloneInitProfile = StandaloneInitProfile.PLUGINS_METADATA,
        targetPluginIds: Set<String> = emptySet(),
        block: suspend (ConnectedToolkitSession) -> T
    ): T = runHandled {
        runBlocking {
            val timeoutSec = config.timeoutSeconds
            if (timeoutSec != null && timeoutSec <= 0) {
                throw ToolkitException(
                    ToolkitErrorCode.INVALID_PARAMS,
                    "Command timeout must be a positive integer (seconds), got $timeoutSec."
                )
            }
            var session: ConnectedToolkitSession? = null
            try {
                val systemConfig = SystemConfigDetector.detect(
                    explicitPortable = config.portable,
                    explicitPortableDir = config.portableDir
                )
                val options = ConnectionOptions(
                    systemConfig = systemConfig,
                    mode = config.connectionMode,
                    initProfile = initProfile,
                    safeMode = config.safeMode,
                    forceLock = config.forceLock,
                    lockWaitSeconds = config.lockWaitSeconds,
                    clientName = "ptk-cli",
                    clientVersion = CliAppConfig.VERSION,
                    targetPluginIds = targetPluginIds,
                    notificationSink = { msg -> renderer.emitInfo(msg) }
                )
                session = config.sessionFactory(options)
                val activeSession = session
                if (timeoutSec != null) {
                    withTimeout(timeoutSec * 1000L) { block(activeSession) }
                } else {
                    block(activeSession)
                }
            } finally {
                session?.let { activeSession ->
                    withContext(NonCancellable) {
                        runCatching { activeSession.closeAsync() }
                    }
                }
            }
        }
    }
}

/**
 * Mutable holder stored in Clikt's context so the root command can configure the shared [CliRuntimeContext].
 */
class CliRuntimeContextHolder(var runtime: CliRuntimeContext)

/**
 * Base class for all PluginToolkit CLI subcommands providing Clikt 5 help wiring and [cliCtx].
 */
abstract class ToolkitSubcommand(
    name: String,
    private val helpText: String
) : CliktCommand(name = name) {

    protected val cliCtx: CliRuntimeContext
        get() = currentContext.findOrSetObject { CliRuntimeContextHolder(CliRuntimeContext(CliGlobalConfig())) }.runtime

    override fun help(context: Context): String = helpText
}
