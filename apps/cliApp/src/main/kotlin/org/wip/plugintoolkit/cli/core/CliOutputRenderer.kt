package org.wip.plugintoolkit.cli.core

import com.github.ajalt.mordant.rendering.BorderType
import com.github.ajalt.mordant.rendering.TextColors
import com.github.ajalt.mordant.rendering.TextStyles
import com.github.ajalt.mordant.table.table
import com.github.ajalt.mordant.terminal.Terminal
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.core.utils.FormatUtils

/**
 * Central output formatter enforcing strict `stdout` purity:
 * - Machine payloads (`--json` / `--ndjson`), tables, and raw command results go to `stdout`.
 * - Informational messages, warnings, progress, and human errors always go to `stderr`.
 */
class CliOutputRenderer(
    val config: CliGlobalConfig,
    val terminal: Terminal
) {
    val prettyJson: Json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    val compactJson: Json = Json {
        prettyPrint = false
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    /**
     * Serializes [value] as JSON to `stdout` (pretty in [OutputMode.JSON], single-line in [OutputMode.NDJSON]).
     */
    inline fun <reified T> emitJson(value: T) {
        val serializer = if (config.outputMode == OutputMode.NDJSON) compactJson else prettyJson
        config.stdoutWriter(serializer.encodeToString(value))
    }

    /**
     * Writes raw text directly to `stdout`.
     */
    fun emitRaw(text: String) {
        config.stdoutWriter(text)
    }

    /**
     * Writes an informational status message to `stderr` (suppressed in [OutputMode.QUIET]).
     */
    fun emitInfo(message: String) {
        if (config.outputMode != OutputMode.QUIET) {
            config.stderrWriter(message)
        }
    }

    /**
     * Writes a structured error either as JSON (to `stdout` in JSON/NDJSON mode) or as styled text to `stderr`.
     */
    fun emitError(
        message: String,
        code: ToolkitErrorCode = ToolkitErrorCode.INTERNAL_ERROR,
        details: String? = null
    ) {
        if (config.outputMode == OutputMode.JSON || config.outputMode == OutputMode.NDJSON) {
            emitJson(CliErrorPayload(error = message, code = code.name, details = details))
        } else {
            val prefix = terminal.render(TextColors.red("Error [${code.name}]:"))
            val suffix = details?.takeIf { it.isNotBlank() && config.verbose }?.let { " ($it)" } ?: ""
            config.stderrWriter("$prefix $message$suffix")
        }
    }

    /**
     * Renders a formatted Mordant table to `stdout`, or prints [emptyMessage] to `stderr` if [rows] is empty.
     */
    fun emitTable(
        headers: List<String>,
        rows: List<List<String>>,
        emptyMessage: String = "No items found."
    ) {
        if (rows.isEmpty()) {
            emitInfo(emptyMessage)
            return
        }
        val rendered = table {
            borderType = BorderType.SQUARE_DOUBLE_SECTION_SEPARATOR
            header {
                style(bold = true)
                row(*headers.toTypedArray())
            }
            body {
                rows.forEach { cells ->
                    row(*cells.toTypedArray())
                }
            }
        }
        config.stdoutWriter(terminal.render(rendered))
    }

    /**
     * Renders aligned key-value pairs to `stdout`.
     */
    fun emitKeyValues(title: String? = null, entries: List<Pair<String, String>>) {
        val sb = StringBuilder()
        if (!title.isNullOrBlank()) {
            sb.appendLine(terminal.render(TextStyles.bold(title)))
        }
        val maxKeyWidth = entries.maxOfOrNull { it.first.length } ?: 0
        entries.forEach { (key, value) ->
            sb.appendLine("  ${key.padEnd(maxKeyWidth)}  $value")
        }
        config.stdoutWriter(sb.toString().trimEnd())
    }

    /**
     * Formats byte counts into human-readable units.
     */
    fun formatBytes(bytes: Long): String = FormatUtils.formatFileSize(bytes)
}
