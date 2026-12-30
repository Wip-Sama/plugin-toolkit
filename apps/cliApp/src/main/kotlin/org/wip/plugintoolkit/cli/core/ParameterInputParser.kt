package org.wip.plugintoolkit.cli.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import java.io.File

/**
 * Parses and merges CLI parameter inputs from `-p key=value`, `@file`, `--params-json`,
 * `--params-file`, and `--stdin-params`.
 */
object ParameterInputParser {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Parses repeatable `key=value` CLI options. If a value starts with `@`, reads UTF-8 text
     * from the specified file path.
     */
    fun parseKeyValuePairs(pairs: List<String>): Map<String, String> {
        val result = linkedMapOf<String, String>()
        for (entry in pairs) {
            val eqIndex = entry.indexOf('=')
            if (eqIndex <= 0) {
                throw ToolkitException(
                    ToolkitErrorCode.INVALID_PARAMS,
                    "Invalid parameter '$entry'. Expected 'key=value' format."
                )
            }
            val key = entry.substring(0, eqIndex).trim()
            if (key.isEmpty()) {
                throw ToolkitException(
                    ToolkitErrorCode.INVALID_PARAMS,
                    "Invalid parameter '$entry'. Parameter key must not be blank."
                )
            }
            val rawValue = entry.substring(eqIndex + 1)
            val resolvedValue = if (rawValue.startsWith("@") && rawValue.length > 1) {
                val file = File(rawValue.substring(1))
                if (!file.exists() || !file.isFile) {
                    throw ToolkitException(
                        ToolkitErrorCode.INVALID_PARAMS,
                        "Parameter value file not found: '${file.path}' for key '$key'."
                    )
                }
                file.readText(Charsets.UTF_8)
            } else {
                rawValue
            }
            result[key] = resolvedValue
        }
        return result
    }

    /**
     * Parses a JSON object string into a map of parameter names to [JsonElement] values.
     */
    fun parseJsonParamsObject(rawJson: String): Map<String, JsonElement> {
        if (rawJson.isBlank()) return emptyMap()
        return try {
            val element = json.parseToJsonElement(rawJson)
            if (element !is JsonObject) {
                throw ToolkitException(ToolkitErrorCode.INVALID_PARAMS, "Parameters JSON must be a JSON object.")
            }
            element.jsonObject
        } catch (ex: ToolkitException) {
            throw ex
        } catch (e: Exception) {
            throw ToolkitException(ToolkitErrorCode.INVALID_PARAMS, "Invalid JSON parameters: ${e.message}", cause = e)
        }
    }

    /**
     * Reads and parses a JSON parameter object file.
     */
    fun parseParamsFile(filePath: String): Map<String, JsonElement> {
        val file = File(filePath)
        if (!file.exists() || !file.isFile) {
            throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Parameters file not found: '$filePath'.")
        }
        return parseJsonParamsObject(file.readText(Charsets.UTF_8))
    }

    /**
     * Converts a [JsonElement] parameter value to its CLI string representation.
     */
    fun jsonElementToCliString(element: JsonElement): String = when (element) {
        is JsonPrimitive -> element.content
        else -> element.toString()
    }

    /**
     * Merges string parameters in precedence order: `stdin < --params-file < --params-json < -p k=v`.
     */
    fun mergeParams(
        paramsFile: String? = null,
        paramsJson: String? = null,
        stdinParams: Boolean = false,
        kvPairs: List<String> = emptyList(),
        stdinReader: () -> String = { System.`in`.bufferedReader(Charsets.UTF_8).readText() }
    ): Map<String, String> {
        val merged = linkedMapOf<String, String>()
        if (stdinParams) {
            parseJsonParamsObject(stdinReader()).forEach { (k, v) ->
                merged[k] = jsonElementToCliString(v)
            }
        }
        if (!paramsFile.isNullOrBlank()) {
            parseParamsFile(paramsFile).forEach { (k, v) ->
                merged[k] = jsonElementToCliString(v)
            }
        }
        if (!paramsJson.isNullOrBlank()) {
            parseJsonParamsObject(paramsJson).forEach { (k, v) ->
                merged[k] = jsonElementToCliString(v)
            }
        }
        merged.putAll(parseKeyValuePairs(kvPairs))
        return merged
    }

    /**
     * Merges typed JSON parameters (used by plugin actions and global defaults).
     */
    fun mergeJsonParams(
        paramsFile: String? = null,
        paramsJson: String? = null,
        kvPairs: List<String> = emptyList()
    ): Map<String, JsonElement> {
        val merged = linkedMapOf<String, JsonElement>()
        if (!paramsFile.isNullOrBlank()) {
            merged.putAll(parseParamsFile(paramsFile))
        }
        if (!paramsJson.isNullOrBlank()) {
            merged.putAll(parseJsonParamsObject(paramsJson))
        }
        parseKeyValuePairs(kvPairs).forEach { (k, v) ->
            merged[k] = runCatching { json.parseToJsonElement(v) }.getOrElse { JsonPrimitive(v) }
        }
        return merged
    }
}
