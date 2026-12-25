package org.wip.plugintoolkit.control.protocol

import kotlinx.serialization.Serializable

/**
 * Standardized domain error codes shared across the control plane, CLI exit codes,
 * JSON-RPC responses, and future MCP server tool error payloads.
 */
@Serializable
enum class ToolkitErrorCode {
    INTERNAL_ERROR,
    INVALID_PARAMS,
    NOT_FOUND,
    CONFLICT,
    LOCKED,
    SECURITY_BLOCKED,
    JOB_FAILED,
    JOB_CANCELLED,
    GUI_UNAVAILABLE,
    IPC_ERROR,
    UNAUTHORIZED,
    UNSUPPORTED
}

/**
 * Structured exception carrying a [ToolkitErrorCode] and optional machine-readable details.
 */
class ToolkitException(
    val code: ToolkitErrorCode,
    override val message: String,
    val details: String? = null,
    cause: Throwable? = null
) : RuntimeException(message, cause) {

    companion object {
        /**
         * Maps common domain exceptions thrown by `shared/logic` into structured [ToolkitException] instances.
         */
        fun fromThrowable(throwable: Throwable, fallbackCode: ToolkitErrorCode = ToolkitErrorCode.INTERNAL_ERROR): ToolkitException {
            if (throwable is ToolkitException) return throwable
            val code = when (throwable) {
                is NoSuchElementException -> ToolkitErrorCode.NOT_FOUND
                is IllegalArgumentException -> ToolkitErrorCode.INVALID_PARAMS
                is UnsupportedOperationException -> ToolkitErrorCode.UNSUPPORTED
                is IllegalStateException -> {
                    val msg = throwable.message.orEmpty().lowercase()
                    when {
                        "lock" in msg || "read-only" in msg || "executing" in msg -> ToolkitErrorCode.LOCKED
                        "conflict" in msg || "already" in msg -> ToolkitErrorCode.CONFLICT
                        "signature" in msg || "permission" in msg -> ToolkitErrorCode.SECURITY_BLOCKED
                        else -> fallbackCode
                    }
                }
                else -> fallbackCode
            }
            return ToolkitException(
                code = code,
                message = throwable.message ?: code.name,
                details = throwable::class.simpleName,
                cause = throwable
            )
        }
    }
}
