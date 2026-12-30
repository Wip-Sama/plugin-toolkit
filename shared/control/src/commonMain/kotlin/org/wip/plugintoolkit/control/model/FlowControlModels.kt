package org.wip.plugintoolkit.control.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.wip.plugintoolkit.features.flows.logic.FlowConflictPolicy
import org.wip.plugintoolkit.features.flows.logic.FlowInputDescriptor

@Serializable
data class FlowSummaryDto(
    val name: String,
    val version: String,
    val description: String? = null,
    val nodeCount: Int,
    val connectionCount: Int,
    val isBroken: Boolean,
    val isLocked: Boolean,
    val isRunning: Boolean,
    val isPaused: Boolean,
    val maxConcurrentExecutions: Int? = null
)

@Serializable
data class FlowDetailDto(
    val summary: FlowSummaryDto,
    val inputs: List<FlowInputDescriptor>,
    val referencedPlugins: List<String>,
    val subflowDependencies: List<String>,
    val defaultValues: Map<String, JsonElement>,
    val schema: JsonObject,
    val baselineEstimate: TimeEstimateDto? = null
)

@Serializable
data class FlowValidationDto(
    val flowName: String,
    val isValid: Boolean,
    val isBroken: Boolean,
    val issues: List<String> = emptyList()
)

@Serializable
data class FlowRunRequest(
    val flowName: String,
    val parameters: Map<String, String> = emptyMap(),
    val saveResults: Boolean = true
)

@Serializable
data class FlowExportDto(
    val flowName: String,
    val format: String,
    val contentBase64: String? = null,
    val jsonContent: String? = null
)

@Serializable
data class FlowImportRequest(
    val fileName: String,
    val contentBase64: String? = null,
    val jsonContent: String? = null,
    val conflictPolicy: FlowConflictPolicy = FlowConflictPolicy.FAIL
)

@Serializable
data class FlowImportResultDto(
    val importedNames: List<String>,
    val skippedNames: List<String>,
    val renamedMap: Map<String, String>
)
