package org.wip.plugintoolkit.cli.core

import com.github.ajalt.mordant.rendering.BorderType
import com.github.ajalt.mordant.rendering.TextColors
import com.github.ajalt.mordant.rendering.TextStyles
import com.github.ajalt.mordant.table.Borders
import com.github.ajalt.mordant.table.table
import com.github.ajalt.mordant.terminal.Terminal
import com.github.ajalt.mordant.widgets.Padding
import kotlinx.serialization.ExperimentalSerializationApi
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
    val terminal: Terminal,
    private val utf8Output: Boolean = isStdoutUtf8()
) {
    companion object {
        private const val EM_DASH = "\u2014"

        /**
         * Returns true when `System.out` is configured with UTF-8 encoding.
         * Windows consoles (CP850/CP437) and Gradle pipes often use legacy codepages where
         * Unicode box-drawing characters and em-dashes render as `?` or mojibake.
         */
        fun isStdoutUtf8(): Boolean = runCatching {
            System.out.charset().name().equals("UTF-8", ignoreCase = true)
        }.getOrDefault(false)
    }

    private fun sanitizeDisplayText(text: String): String =
        if (utf8Output) text else text.replace(EM_DASH, "-")
    /**
     * Returns true when machine-readable JSON output (`--json` or `--ndjson`) is active.
     */
    val isMachineOutput: Boolean
        get() = config.outputMode == OutputMode.JSON || config.outputMode == OutputMode.NDJSON

    @OptIn(ExperimentalSerializationApi::class)
    val prettyJson: Json = Json {
        prettyPrint = true
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = true
    }

    @OptIn(ExperimentalSerializationApi::class)
    val compactJson: Json = Json {
        prettyPrint = false
        encodeDefaults = true
        explicitNulls = true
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
        if (isMachineOutput) {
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
        emptyMessage: String = "No items found.",
        asciiOnly: Boolean = false
    ) {
        if (rows.isEmpty()) {
            emitInfo(emptyMessage)
            return
        }
        val useAscii = asciiOnly || !utf8Output
        val sanitize: (String) -> String = if (useAscii) {
            TimeEstimateFormatter::toAsciiSafe
        } else {
            ::sanitizeDisplayText
        }
        val rendered = table {
            borderType = if (useAscii) BorderType.ASCII else BorderType.SQUARE
            tableBorders = Borders.NONE
            cellBorders = Borders.NONE
            padding = Padding(top = 0, right = 2, bottom = 0, left = 0)
            header {
                style(bold = true)
                cellBorders = Borders.BOTTOM
                row(*headers.map(sanitize).toTypedArray())
            }
            body {
                rows.forEach { cells ->
                    row(*cells.map(sanitize).toTypedArray())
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
            sb.appendLine(terminal.render(TextStyles.bold(sanitizeDisplayText(title))))
        }
        val maxKeyWidth = entries.maxOfOrNull { it.first.length } ?: 0
        entries.forEach { (key, value) ->
            sb.appendLine("  ${sanitizeDisplayText(key).padEnd(maxKeyWidth)}  ${sanitizeDisplayText(value)}")
        }
        config.stdoutWriter(sb.toString().trimEnd())
    }

    /**
     * Formats byte counts into human-readable units.
     */
    fun formatBytes(bytes: Long): String = FormatUtils.formatFileSize(bytes)
}
