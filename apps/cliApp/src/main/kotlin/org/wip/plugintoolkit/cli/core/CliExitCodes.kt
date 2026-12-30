package org.wip.plugintoolkit.cli.core

import kotlinx.serialization.Serializable
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode

/**
 * Standardized POSIX exit codes emitted by the PluginToolkit CLI.
 */
object CliExitCodes {
    const val SUCCESS = 0
    const val GENERAL_ERROR = 1
    const val USAGE_OR_VALIDATION = 2
    const val NOT_FOUND = 3
    const val CONFLICT_OR_LOCKED = 4
    const val SECURITY_BLOCKED = 5
    const val JOB_FAILED = 6
    const val JOB_CANCELLED = 7
    const val IPC_ERROR = 8
    const val INTERRUPTED = 130

    /**
     * Maps a domain [ToolkitErrorCode] to its corresponding CLI exit code.
     */
    fun fromErrorCode(code: ToolkitErrorCode): Int = when (code) {
        ToolkitErrorCode.INVALID_PARAMS -> USAGE_OR_VALIDATION
        ToolkitErrorCode.NOT_FOUND -> NOT_FOUND
        ToolkitErrorCode.CONFLICT, ToolkitErrorCode.LOCKED -> CONFLICT_OR_LOCKED
        ToolkitErrorCode.SECURITY_BLOCKED, ToolkitErrorCode.UNAUTHORIZED -> SECURITY_BLOCKED
        ToolkitErrorCode.JOB_FAILED -> JOB_FAILED
        ToolkitErrorCode.JOB_CANCELLED -> JOB_CANCELLED
        ToolkitErrorCode.IPC_ERROR, ToolkitErrorCode.GUI_UNAVAILABLE -> IPC_ERROR
        ToolkitErrorCode.UNSUPPORTED, ToolkitErrorCode.INTERNAL_ERROR -> GENERAL_ERROR
    }
}

/**
 * Machine-readable error envelope written to `stdout` when `--json` or `--ndjson` is active.
 */
@Serializable
data class CliErrorPayload(
    val error: String,
    val code: String,
    val details: String? = null
)
