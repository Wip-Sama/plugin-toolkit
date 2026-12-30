package org.wip.plugintoolkit.features.plugin.utils

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ParameterConstraints
import org.wip.plugintoolkit.api.ParameterMetadata
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.parseSemanticTypes
import org.wip.plugintoolkit.features.flows.logic.FlowInputDescriptor
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.PortConstraints
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ManifestJsonSchemaConverterTest {

    @Test
    fun testPrimitiveArrayObjectMapAndEnumSchemas() {
        val strSchema = ManifestJsonSchemaConverter.dataTypeToSchema(
            type = DataType.Primitive(PrimitiveType.STRING),
            constraints = ParameterConstraints(minLength = 2, maxLength = 10, regex = "^[a-z]+$"),
            semanticTypes = parseSemanticTypes("path/file"),
            description = "Input file",
            defaultValue = JsonPrimitive("abc")
        )
        assertEquals("string", strSchema["type"]?.jsonPrimitive?.content)
        assertEquals(2, strSchema["minLength"]?.jsonPrimitive?.int)
        assertEquals(10, strSchema["maxLength"]?.jsonPrimitive?.int)
        assertEquals("^[a-z]+$", strSchema["pattern"]?.jsonPrimitive?.content)
        assertEquals("abc", strSchema["default"]?.jsonPrimitive?.content)
        assertTrue(strSchema["x-semantic-types"] is JsonArray)

        val intSchema = ManifestJsonSchemaConverter.dataTypeToSchema(
            type = DataType.Primitive(PrimitiveType.INT),
            constraints = ParameterConstraints(minValue = 1.0, maxValue = 5.0)
        )
        assertEquals("integer", intSchema["type"]?.jsonPrimitive?.content)
        assertEquals(1.0, intSchema["minimum"]?.jsonPrimitive?.double)
        assertEquals(5.0, intSchema["maximum"]?.jsonPrimitive?.double)

        val enumSchema = ManifestJsonSchemaConverter.dataTypeToSchema(
            type = DataType.Enum("Mode", listOf("FAST", "QUALITY"))
        )
        assertEquals("string", enumSchema["type"]?.jsonPrimitive?.content)
        assertEquals(listOf("FAST", "QUALITY"), enumSchema["enum"]?.jsonArray?.map { it.jsonPrimitive.content })

        val multiEnumSchema = ManifestJsonSchemaConverter.dataTypeToSchema(
            type = DataType.Enum("Tag", listOf("A", "B", "C")),
            constraints = ParameterConstraints(multiSelect = true, minChoices = 1, maxChoices = 2)
        )
        assertEquals("array", multiEnumSchema["type"]?.jsonPrimitive?.content)
        assertTrue(multiEnumSchema["uniqueItems"]?.jsonPrimitive?.boolean == true)
        assertEquals(1, multiEnumSchema["minItems"]?.jsonPrimitive?.int)
        assertEquals(2, multiEnumSchema["maxItems"]?.jsonPrimitive?.int)

        val objSchema = ManifestJsonSchemaConverter.dataTypeToSchema(
            type = DataType.Object(
                className = "Config",
                properties = mapOf("retries" to DataType.Primitive(PrimitiveType.INT)),
                requiredProperties = listOf("retries")
            )
        )
        assertEquals("object", objSchema["type"]?.jsonPrimitive?.content)
        assertEquals("integer", objSchema["properties"]?.jsonObject?.get("retries")?.jsonObject?.get("type")?.jsonPrimitive?.content)
        assertEquals(listOf("retries"), objSchema["required"]?.jsonArray?.map { it.jsonPrimitive.content })

        val mapSchema = ManifestJsonSchemaConverter.dataTypeToSchema(
            type = DataType.MapType(DataType.Primitive(PrimitiveType.BOOLEAN))
        )
        assertEquals("boolean", mapSchema["additionalProperties"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
    }

    @Test
    fun testCapabilityAndFlowSchemaGeneration() {
        val capability = Capability(
            name = "convert",
            description = "Converts media",
            returnType = DataType.Primitive(PrimitiveType.STRING),
            parameters = mapOf(
                "input" to ParameterMetadata(
                    type = DataType.Primitive(PrimitiveType.STRING),
                    description = "Source path",
                    required = true
                ),
                "quality" to ParameterMetadata(
                    type = DataType.Primitive(PrimitiveType.INT),
                    description = "Quality level",
                    required = false,
                    defaultValue = JsonPrimitive(80)
                )
            )
        )
        val capSchema = ManifestJsonSchemaConverter.capabilityParametersToSchema(capability)
        assertEquals(ManifestJsonSchemaConverter.JSON_SCHEMA_DRAFT_2020_12, capSchema["\$schema"]?.jsonPrimitive?.content)
        assertEquals("object", capSchema["type"]?.jsonPrimitive?.content)
        assertEquals(listOf("input"), capSchema["required"]?.jsonArray?.map { it.jsonPrimitive.content })
        assertFalse(capSchema["additionalProperties"]?.jsonPrimitive?.boolean == true)

        val flow = Flow(name = "VideoPipe", description = "Transcodes video")
        val inputs = listOf(
            FlowInputDescriptor(
                key = "1_in",
                nodeId = 1L,
                portId = "in",
                portName = "source",
                dataType = DataType.Primitive(PrimitiveType.STRING),
                constraints = PortConstraints(regex = ".*\\.mp4$"),
                isRequired = true
            )
        )
        val flowSchema = ManifestJsonSchemaConverter.flowInputsToSchema(flow, inputs)
        val prop = flowSchema["properties"]?.jsonObject?.get("1_in") as JsonObject
        assertEquals(1, prop["x-node-id"]?.jsonPrimitive?.int)
        assertEquals("in", prop["x-port-id"]?.jsonPrimitive?.content)
        assertEquals("source", prop["x-port-name"]?.jsonPrimitive?.content)
        assertEquals(".*\\.mp4$", prop["pattern"]?.jsonPrimitive?.content)
    }
}
