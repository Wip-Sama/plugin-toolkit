package org.wip.plugintoolkit.control.local

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.wip.plugintoolkit.api.CapabilityContext
import org.wip.plugintoolkit.control.model.FlowDetailDto
import org.wip.plugintoolkit.control.model.FlowExportDto
import org.wip.plugintoolkit.control.model.FlowImportRequest
import org.wip.plugintoolkit.control.model.FlowImportResultDto
import org.wip.plugintoolkit.control.model.FlowRunRequest
import org.wip.plugintoolkit.control.model.FlowSummaryDto
import org.wip.plugintoolkit.control.model.FlowValidationDto
import org.wip.plugintoolkit.control.model.JobDetailDto
import org.wip.plugintoolkit.control.model.TimeEstimateDto
import org.wip.plugintoolkit.control.model.toDto
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.features.flows.logic.FlowExecutionService
import org.wip.plugintoolkit.features.flows.logic.FlowReadOnlyViolationException
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.logic.FlowTransferService
import org.wip.plugintoolkit.features.flows.logic.getAllReferencedPluginIds
import org.wip.plugintoolkit.features.flows.model.Flow as FlowModel
import org.wip.plugintoolkit.features.job.logic.TimeEstimationService
import org.wip.plugintoolkit.features.plugin.logic.PluginLoader
import org.wip.plugintoolkit.features.plugin.utils.ManifestJsonSchemaConverter
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Internal controller handler owning flow CRUD, validation, healing, migration, execution,
 * import/export, and default parameter persistence.
 */
internal class FlowControlHandler(
    private val flowRepository: FlowRepository,
    private val flowExecutionService: FlowExecutionService,
    private val flowTransferService: FlowTransferService,
    private val jobHandler: JobControlHandler,
    private val timeEstimationService: TimeEstimationService? = null,
    private val activeCapabilitiesProvider: () -> Set<String> = ::defaultActiveNonInteractiveCapabilities
) {
    fun listFlows(
        brokenOnly: Boolean,
        runningOnly: Boolean,
        pausedOnly: Boolean,
        search: String?
    ): List<FlowSummaryDto> {
        val activeCaps = getActiveNonInteractiveCapabilities()
        val query = search?.trim()?.takeIf { it.isNotEmpty() }
        return flowRepository.flows.value
            .map { toFlowSummary(it, activeCaps) }
            .filter { summary ->
                val matchesBroken = !brokenOnly || summary.isBroken
                val matchesRunning = !runningOnly || summary.isRunning
                val matchesPaused = !pausedOnly || summary.isPaused
                val matchesSearch = query == null ||
                    summary.name.contains(query, ignoreCase = true) ||
                    (summary.description?.contains(query, ignoreCase = true) == true)
                matchesBroken && matchesRunning && matchesPaused && matchesSearch
            }
    }

    suspend fun getFlowInfo(flowName: String): FlowDetailDto {
        val allFlows = flowRepository.flows.value
        val flow = requireFlow(flowName)
        val inputs = flowExecutionService.discoverFlowInputs(flow)
        val baselineEstimate = timeEstimationService?.let { estimator ->
            try {
                estimator.estimateFlow(flow = flow, parameters = flow.defaultValues).toDto()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Logger.w(t) { "FlowControlHandler: Failed to compute baseline estimate for flow '$flowName'" }
                null
            }
        }
        return FlowDetailDto(
            summary = toFlowSummary(flow, getActiveNonInteractiveCapabilities()),
            inputs = inputs,
            referencedPlugins = flow.getAllReferencedPluginIds(allFlows).toList().sorted(),
            subflowDependencies = flowTransferService.getTransitiveSubflowDependencies(flow, allFlows).map { it.name },
            defaultValues = flow.defaultValues,
            schema = ManifestJsonSchemaConverter.flowInputsToSchema(flow, inputs),
            baselineEstimate = baselineEstimate
        )
    }

    suspend fun estimateFlow(
        flowName: String,
        parameters: Map<String, String> = emptyMap()
    ): TimeEstimateDto {
        val estimator = timeEstimationService
            ?: throw ToolkitException(
                ToolkitErrorCode.UNSUPPORTED,
                "Time estimation service is not configured."
            )
        val flow = requireFlow(flowName)
        val resolvedParams = flowExecutionService.resolveParameterKeys(flow, parameters).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        val coerced = flowExecutionService.coerceFlowParameters(flow, resolvedParams)
        val mergedParams = flow.defaultValues + coerced
        return estimator.estimateFlow(flow = flow, parameters = mergedParams).toDto()
    }

    fun getFlowSchema(flowName: String): JsonObject {
        val flow = requireFlow(flowName)
        val inputs = flowExecutionService.discoverFlowInputs(flow)
        return ManifestJsonSchemaConverter.flowInputsToSchema(flow, inputs)
    }

    suspend fun runFlow(request: FlowRunRequest): JobDetailDto {
        val flow = requireFlow(request.flowName)
        val resolvedParams = flowExecutionService.resolveParameterKeys(flow, request.parameters).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        val job = flowExecutionService.enqueueFlow(flow, resolvedParams, saveResults = request.saveResults).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        return jobHandler.toJobDetail(job)
    }

    suspend fun restartFlow(request: FlowRunRequest): JobDetailDto {
        val flow = requireFlow(request.flowName)
        val resolvedParams = flowExecutionService.resolveParameterKeys(flow, request.parameters).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        val job = flowExecutionService.restartFlow(flow, resolvedParams, saveResults = request.saveResults).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        return jobHandler.toJobDetail(job)
    }

    suspend fun createFlow(name: String, version: String, description: String?): FlowSummaryDto {
        if (name.isBlank()) {
            throw ToolkitException(ToolkitErrorCode.INVALID_PARAMS, "Flow name cannot be blank.")
        }
        if (flowRepository.flows.value.any { it.name == name }) {
            throw ToolkitException(ToolkitErrorCode.CONFLICT, "Flow '$name' already exists.")
        }
        val flow = FlowModel(name = name, version = version, description = description)
        flowRepository.saveFlow(flow)
        return toFlowSummary(flow, getActiveNonInteractiveCapabilities())
    }

    suspend fun renameFlow(oldName: String, newName: String): FlowSummaryDto {
        val flow = requireFlow(oldName)
        try {
            flowRepository.renameFlow(oldName, newName)
        } catch (e: FlowReadOnlyViolationException) {
            throw ToolkitException(ToolkitErrorCode.LOCKED, e.message ?: "Flow '$oldName' is locked.", cause = e)
        }
        return toFlowSummary(flow.copy(name = newName), getActiveNonInteractiveCapabilities())
    }

    suspend fun deleteFlow(flowName: String) {
        requireFlow(flowName)
        flowExecutionService.deleteFlowAndCancelJobs(flowName).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
    }

    suspend fun updateFlowMetadata(flowName: String, version: String, description: String?): FlowSummaryDto {
        val flow = requireFlow(flowName)
        try {
            flowRepository.updateFlowMetadata(flowName, version, description)
        } catch (e: FlowReadOnlyViolationException) {
            throw ToolkitException(ToolkitErrorCode.LOCKED, e.message ?: "Flow '$flowName' is locked.", cause = e)
        }
        return toFlowSummary(flow.copy(version = version, description = description), getActiveNonInteractiveCapabilities())
    }

    suspend fun setFlowMaxConcurrency(flowName: String, maxConcurrent: Int?): FlowSummaryDto {
        val flow = requireFlow(flowName)
        flowRepository.updateFlowMaxConcurrency(flowName, maxConcurrent)
        return toFlowSummary(
            flow.copy(maxConcurrentExecutions = maxConcurrent?.takeIf { it > 0 }),
            getActiveNonInteractiveCapabilities()
        )
    }

    fun validateFlow(flowName: String?): List<FlowValidationDto> {
        val activeCaps = getActiveNonInteractiveCapabilities()
        val targets = if (flowName != null) listOf(requireFlow(flowName)) else flowRepository.flows.value
        return targets.map { flow ->
            val broken = flow.isBroken(activeCaps)
            val issues = if (broken) listOf("Flow contains broken, missing, or unready nodes.") else emptyList()
            FlowValidationDto(
                flowName = flow.name,
                isValid = !broken,
                isBroken = broken,
                issues = issues
            )
        }
    }

    suspend fun healBrokenNodes(flowName: String): Int {
        requireFlow(flowName)
        return try {
            flowRepository.refreshBrokenNodes(flowName)
        } catch (e: FlowReadOnlyViolationException) {
            throw ToolkitException(ToolkitErrorCode.LOCKED, e.message ?: "Flow '$flowName' is locked.", cause = e)
        }
    }

    suspend fun migrateFlowsForPlugin(pluginId: String) {
        flowRepository.triggerMigrationsForUpdatedPlugin(pluginId)
    }

    fun exportFlow(flowName: String, asZipBase64: Boolean, includeSubflows: Boolean): FlowExportDto {
        return if (asZipBase64) {
            val b64 = flowTransferService.exportFlowToBase64(flowName, includeSubflows).getOrElse {
                throw ToolkitException.fromThrowable(it)
            }
            FlowExportDto(flowName = flowName, format = "zip-base64", contentBase64 = b64)
        } else {
            val rawJson = flowTransferService.exportFlowToJson(flowName).getOrElse {
                throw ToolkitException.fromThrowable(it)
            }
            FlowExportDto(flowName = flowName, format = "json", jsonContent = rawJson)
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun importFlow(request: FlowImportRequest): FlowImportResultDto {
        val flows = when {
            !request.contentBase64.isNullOrBlank() -> {
                val bytes = runCatching { Base64.decode(request.contentBase64.trim()) }.getOrElse {
                    throw ToolkitException(
                        ToolkitErrorCode.INVALID_PARAMS,
                        "Invalid Base64 content: ${it.message}",
                        cause = it
                    )
                }
                flowTransferService.parseFlowsFromBytes(bytes, request.fileName)
            }
            !request.jsonContent.isNullOrBlank() -> {
                flowTransferService.parseFlowsFromBytes(request.jsonContent.encodeToByteArray(), request.fileName)
            }
            else -> throw ToolkitException(
                ToolkitErrorCode.INVALID_PARAMS,
                "Either contentBase64 or jsonContent must be provided."
            )
        }
        val result = flowTransferService.importFlows(flows, request.conflictPolicy).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        return FlowImportResultDto(
            importedNames = result.importedNames,
            skippedNames = result.skippedNames,
            renamedMap = result.renamedMap
        )
    }

    fun getFlowDefaults(flowName: String): Map<String, JsonElement> = requireFlow(flowName).defaultValues

    suspend fun setFlowDefaults(flowName: String, parameters: Map<String, String>): Map<String, JsonElement> {
        val flow = requireFlow(flowName)
        val resolved = flowExecutionService.resolveParameterKeys(flow, parameters).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        val updated = flowExecutionService.saveFlowDefaults(flow, resolved).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        return updated.defaultValues
    }

    suspend fun clearFlowDefaults(flowName: String) {
        val flow = requireFlow(flowName)
        flowExecutionService.clearFlowDefaults(flow).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
    }

    internal fun getActiveNonInteractiveCapabilities(): Set<String> = activeCapabilitiesProvider()

    private fun requireFlow(flowName: String): FlowModel =
        flowRepository.flows.value.find { it.name == flowName }
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Flow '$flowName' not found.")

    private fun toFlowSummary(flow: FlowModel, activeCapabilities: Set<String>): FlowSummaryDto =
        FlowSummaryDto(
            name = flow.name,
            version = flow.version,
            description = flow.description,
            nodeCount = flow.nodes.size,
            connectionCount = flow.connections.size,
            isBroken = flow.isBroken(activeCapabilities),
            isLocked = flowRepository.isFlowLocked(flow.name),
            isRunning = flowRepository.isFlowRunning(flow.name),
            isPaused = flowRepository.isFlowPaused(flow.name),
            maxConcurrentExecutions = flow.maxConcurrentExecutions
        )

    private companion object {
        fun defaultActiveNonInteractiveCapabilities(): Set<String> =
            PluginLoader.getPlugins()
                .mapNotNull { it.getManifest().getOrNull() }
                .flatMap { it.capabilities }
                .filter { !it.isInteractive && it.context != CapabilityContext.INTERACTIVE_ONLY }
                .map { it.name }
                .toSet()
    }
}
