package org.wip.plugintoolkit.features.plugin.utils

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ParameterConstraints
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.SemanticType
import org.wip.plugintoolkit.features.flows.logic.FlowInputDescriptor
import org.wip.plugintoolkit.features.flows.model.Flow

/**
 * Converts PluginToolkit manifest [DataType] definitions, capability parameters, and flow inputs
 * into JSON Schema (Draft 2020-12) documents.
 *
 * Used by CLI `--schema` inspection and future MCP server tool `inputSchema` generation.
 */
object ManifestJsonSchemaConverter {
    const val JSON_SCHEMA_DRAFT_2020_12 = "https://json-schema.org/draft/2020-12/schema"

    /**
     * Converts a single [DataType] and optional constraints/metadata into a JSON Schema object.
     */
    fun dataTypeToSchema(
        type: DataType,
        constraints: ParameterConstraints? = null,
        semanticTypes: List<SemanticType> = emptyList(),
        description: String? = null,
        defaultValue: JsonElement? = null
    ): JsonObject = buildJsonObject {
        if (!description.isNullOrBlank()) {
            put("description", description)
        }

        when (type) {
            is DataType.Primitive -> {
                when (type.primitiveType) {
                    PrimitiveType.STRING -> put("type", "string")
                    PrimitiveType.INT, PrimitiveType.LONG, PrimitiveType.SHORT, PrimitiveType.BYTE ->
                        put("type", "integer")
                    PrimitiveType.DOUBLE, PrimitiveType.FLOAT -> put("type", "number")
                    PrimitiveType.BOOLEAN -> put("type", "boolean")
                    PrimitiveType.UNIT -> put("type", "null")
                    PrimitiveType.ANY, PrimitiveType.UNKNOWN -> Unit
                }
                applyNumericAndStringConstraints(constraints, this)
            }

            is DataType.Array -> {
                put("type", "array")
                put("items", dataTypeToSchema(type.items, constraints = constraints))
                constraints?.minChoices?.let { put("minItems", it) }
                constraints?.maxChoices?.let { put("maxItems", it) }
            }

            is DataType.Enum -> {
                val optionsArray = buildJsonArray {
                    type.options.forEach { add(JsonPrimitive(it)) }
                }
                if (constraints?.multiSelect == true) {
                    put("type", "array")
                    put("items", buildJsonObject {
                        put("type", "string")
                        put("enum", optionsArray)
                    })
                    put("uniqueItems", true)
                    constraints.minChoices?.let { put("minItems", it) }
                    constraints.maxChoices?.let { put("maxItems", it) }
                } else {
                    put("type", "string")
                    put("enum", optionsArray)
                }
            }

            is DataType.Object -> {
                put("type", "object")
                put("properties", buildJsonObject {
                    type.properties.forEach { (propName, propType) ->
                        put(propName, dataTypeToSchema(propType))
                    }
                })
                if (type.requiredProperties.isNotEmpty()) {
                    put("required", buildJsonArray {
                        type.requiredProperties.forEach { add(JsonPrimitive(it)) }
                    })
                }
            }

            is DataType.MapType -> {
                put("type", "object")
                put("additionalProperties", dataTypeToSchema(type.valueType))
            }

            is DataType.Unknown -> Unit
        }

        if (semanticTypes.isNotEmpty()) {
            put("x-semantic-types", buildJsonArray {
                semanticTypes.forEach { add(JsonPrimitive(it.canonicalId)) }
            })
        }

        if (defaultValue != null && defaultValue !is JsonNull) {
            put("default", defaultValue)
        }
    }

    /**
     * Generates a Draft 2020-12 JSON Schema object describing all input parameters of [capability].
     */
    fun capabilityParametersToSchema(capability: Capability): JsonObject = buildJsonObject {
        put("\$schema", JSON_SCHEMA_DRAFT_2020_12)
        put("title", capability.name)
        capability.description?.takeIf { it.isNotBlank() }?.let { put("description", it) }
        put("type", "object")

        val params = capability.parameters ?: emptyMap()
        val requiredKeys = mutableListOf<String>()
        put("properties", buildJsonObject {
            params.forEach { (name, meta) ->
                if (meta.required) {
                    requiredKeys.add(name)
                }
                put(
                    name,
                    dataTypeToSchema(
                        type = meta.type,
                        constraints = meta.constraints,
                        semanticTypes = meta.semanticTypes,
                        description = meta.description,
                        defaultValue = meta.defaultValue
                    )
                )
            }
        })

        if (requiredKeys.isNotEmpty()) {
            put("required", buildJsonArray {
                requiredKeys.forEach { add(JsonPrimitive(it)) }
            })
        }
        put("additionalProperties", false)
    }

    /**
     * Generates a Draft 2020-12 JSON Schema object describing all external [inputs] of [flow].
     */
    fun flowInputsToSchema(flow: Flow, inputs: List<FlowInputDescriptor>): JsonObject = buildJsonObject {
        put("\$schema", JSON_SCHEMA_DRAFT_2020_12)
        put("title", flow.name)
        flow.description?.takeIf { it.isNotBlank() }?.let { put("description", it) }
        put("type", "object")

        val requiredKeys = mutableListOf<String>()
        put("properties", buildJsonObject {
            inputs.forEach { input ->
                if (input.isRequired) {
                    requiredKeys.add(input.key)
                }
                val mappedConstraints = input.constraints?.let { c ->
                    ParameterConstraints(
                        minValue = c.min,
                        maxValue = c.max,
                        regex = c.regex
                    )
                }
                val baseSchema = dataTypeToSchema(
                    type = input.dataType,
                    constraints = mappedConstraints,
                    semanticTypes = input.semanticTypes,
                    defaultValue = input.defaultValue
                )
                val enriched = buildJsonObject {
                    baseSchema.forEach { (k, v) -> put(k, v) }
                    put("x-node-id", input.nodeId)
                    put("x-port-id", input.portId)
                    put("x-port-name", input.portName)
                }
                put(input.key, enriched)
            }
        })

        if (requiredKeys.isNotEmpty()) {
            put("required", buildJsonArray {
                requiredKeys.forEach { add(JsonPrimitive(it)) }
            })
        }
        put("additionalProperties", false)
    }

    private fun applyNumericAndStringConstraints(
        constraints: ParameterConstraints?,
        builder: JsonObjectBuilder
    ) {
        if (constraints == null) return
        constraints.minValue?.let { builder.put("minimum", it) }
        constraints.maxValue?.let { builder.put("maximum", it) }
        constraints.minLength?.let { builder.put("minLength", it) }
        constraints.maxLength?.let { builder.put("maxLength", it) }
        constraints.regex?.takeIf { it.isNotBlank() }?.let { builder.put("pattern", it) }
    }
}
