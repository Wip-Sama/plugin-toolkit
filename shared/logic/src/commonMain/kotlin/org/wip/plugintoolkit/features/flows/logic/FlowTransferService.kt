package org.wip.plugintoolkit.features.flows.logic

import co.touchlab.kermit.Logger
import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.Node
import java.io.IOException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Per-flow conflict resolution action when importing flows that collide with existing local names.
 */
enum class FlowConflictResolution {
    RENAME,
    KEEP_LOCAL,
    KEEP_IMPORTED
}

/**
 * Bulk conflict policy used by non-interactive importers (CLI, repo installer, future MCP).
 */
enum class FlowConflictPolicy {
    FAIL,
    KEEP_LOCAL,
    KEEP_IMPORTED,
    RENAME
}

/**
 * Summary of a completed flow import operation.
 */
data class FlowImportResult(
    val importedNames: List<String>,
    val skippedNames: List<String>,
    val renamedMap: Map<String, String>
)

/**
 * Headless service handling flow export, sharing (Base64 zip), import parsing,
 * transitive subflow dependency resolution, and name-conflict handling.
 */
class FlowTransferService(
    private val flowRepository: FlowRepository,
    private val json: Json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
) {
    companion object {
        /** Maximum total decompressed bytes allowed when importing untrusted flow ZIP/JSON payloads (10 MiB). */
        const val MAX_FLOW_IMPORT_UNZIPPED_BYTES: Long = 10L * 1024L * 1024L

        /** Maximum number of ZIP entries allowed in an imported flow archive. */
        const val MAX_FLOW_IMPORT_ENTRIES: Int = 256

        /** Maximum Base64 character length allowed before decoding a shared flow string. */
        const val MAX_BASE64_IMPORT_CHARS: Int = 16 * 1024 * 1024
    }

    /**
     * Traverses [allFlows] recursively to collect every subflow referenced by [flow].
     */
    fun getTransitiveSubflowDependencies(flow: Flow, allFlows: List<Flow>): List<Flow> {
        val dependencies = mutableSetOf<Flow>()
        val toVisit = mutableListOf(flow)
        val visited = mutableSetOf<String>()

        while (toVisit.isNotEmpty()) {
            val current = toVisit.removeAt(0)
            if (current.name in visited) continue
            visited.add(current.name)
            if (current != flow) {
                dependencies.add(current)
            }

            current.nodes
                .filterIsInstance<Node.SubFlowNode>()
                .map { it.flowName }
                .forEach { subflowName ->
                    val depFlow = allFlows.find { it.name == subflowName }
                    if (depFlow != null && depFlow.name !in visited) {
                        toVisit.add(depFlow)
                    }
                }
        }
        return dependencies.toList()
    }

    /**
     * Exports [flowName] (and optionally its transitive subflows) as an in-memory ZIP archive.
     */
    fun exportFlowToZipBytes(flowName: String, includeSubflows: Boolean = true): Result<ByteArray> {
        val allFlows = flowRepository.flows.value
        val flow = allFlows.find { it.name == flowName }
            ?: return Result.failure(NoSuchElementException("Flow '$flowName' not found."))

        val exported = if (includeSubflows) {
            listOf(flow) + getTransitiveSubflowDependencies(flow, allFlows)
        } else {
            listOf(flow)
        }

        val entries = exported.associate {
            "${it.name}.json" to json.encodeToString(Flow.serializer(), it).encodeToByteArray()
        }
        return Result.success(FileUtils.zipEntries(entries))
    }

    /**
     * Exports [flowName] as a pretty-printed JSON string.
     */
    fun exportFlowToJson(flowName: String): Result<String> {
        val flow = flowRepository.flows.value.find { it.name == flowName }
            ?: return Result.failure(NoSuchElementException("Flow '$flowName' not found."))
        return Result.success(json.encodeToString(Flow.serializer(), flow))
    }

    /**
     * Exports [flowName] (and optionally its transitive subflows) as a Base64-encoded ZIP string.
     */
    @OptIn(ExperimentalEncodingApi::class)
    fun exportFlowToBase64(flowName: String, includeSubflows: Boolean = true): Result<String> {
        return exportFlowToZipBytes(flowName, includeSubflows).map { Base64.encode(it) }
    }

    /**
     * Parses flow definitions from either a `.zip` archive or single `.json` byte payload,
     * enforcing [maxDecompressedSize] and [maxEntries] limits against zip bombs and oversized imports.
     *
     * Throws [IllegalArgumentException] if the archive exceeds configured size or entry limits.
     */
    fun parseFlowsFromBytes(
        bytes: ByteArray,
        fileName: String,
        maxDecompressedSize: Long = MAX_FLOW_IMPORT_UNZIPPED_BYTES,
        maxEntries: Int = MAX_FLOW_IMPORT_ENTRIES
    ): List<Flow> {
        require(maxDecompressedSize >= 0L) { "maxDecompressedSize must be non-negative" }
        require(maxEntries >= 0) { "maxEntries must be non-negative" }

        val importedFlows = mutableListOf<Flow>()
        when {
            fileName.endsWith(".zip", ignoreCase = true) -> {
                val entries = try {
                    FileUtils.unzipEntries(
                        zipBytes = bytes,
                        maxDecompressedSize = maxDecompressedSize,
                        maxEntries = maxEntries
                    )
                } catch (e: IOException) {
                    Logger.w(e) { "FlowTransferService: Rejected untrusted flow ZIP '$fileName': ${e.message}" }
                    throw IllegalArgumentException("Flow ZIP archive rejected: ${e.message}", e)
                }
                entries.forEach { (name, content) ->
                    if (name.endsWith(".json", ignoreCase = true)) {
                        try {
                            importedFlows.add(json.decodeFromString<Flow>(content))
                        } catch (e: Exception) {
                            Logger.e(e) { "FlowTransferService: Failed to parse imported flow entry '$name'" }
                        }
                    }
                }
            }

            fileName.endsWith(".json", ignoreCase = true) -> {
                if (bytes.size.toLong() > maxDecompressedSize) {
                    Logger.w {
                        "FlowTransferService: Rejected oversized flow JSON '$fileName' " +
                            "(${bytes.size} bytes > limit $maxDecompressedSize bytes)"
                    }
                    throw IllegalArgumentException(
                        "Flow JSON '$fileName' exceeds maximum allowed size ($maxDecompressedSize bytes)"
                    )
                }
                try {
                    importedFlows.add(json.decodeFromString<Flow>(bytes.decodeToString()))
                } catch (e: Exception) {
                    Logger.e(e) { "FlowTransferService: Failed to parse imported flow '$fileName'" }
                }
            }
        }
        return importedFlows
    }

    /**
     * Decodes a Base64-encoded flow ZIP share string and parses the contained flows
     * while enforcing [maxDecompressedSize] and [maxEntries] limits.
     */
    @OptIn(ExperimentalEncodingApi::class)
    fun parseFlowsFromBase64(
        base64String: String,
        maxDecompressedSize: Long = MAX_FLOW_IMPORT_UNZIPPED_BYTES,
        maxEntries: Int = MAX_FLOW_IMPORT_ENTRIES
    ): Result<List<Flow>> {
        return try {
            val trimmed = base64String.trim()
            if (trimmed.length > MAX_BASE64_IMPORT_CHARS) {
                return Result.failure(
                    IllegalArgumentException(
                        "Base64 flow payload exceeds maximum allowed length ($MAX_BASE64_IMPORT_CHARS characters)"
                    )
                )
            }
            val bytes = Base64.decode(trimmed)
            val flows = parseFlowsFromBytes(
                bytes = bytes,
                fileName = "clipboard.zip",
                maxDecompressedSize = maxDecompressedSize,
                maxEntries = maxEntries
            )
            if (flows.isEmpty()) {
                Result.failure(IllegalArgumentException("No valid flows found in Base64 data."))
            } else {
                Result.success(flows)
            }
        } catch (e: Exception) {
            Logger.e(e) { "FlowTransferService: Failed to decode Base64 flow payload" }
            Result.failure(IllegalArgumentException("Invalid Base64 flow data: ${e.message}", e))
        }
    }

    /**
     * Returns names of [importedFlows] that clash with flows already present in [existingFlows].
     */
    fun detectConflicts(
        importedFlows: List<Flow>,
        existingFlows: List<Flow> = flowRepository.flows.value
    ): List<String> {
        val existingNames = existingFlows.map { it.name }.toSet()
        return importedFlows.map { it.name }.filter { it in existingNames }
    }

    /**
     * Applies per-flow conflict [resolutions], rewrites [Node.SubFlowNode] references for any renamed flows,
     * and saves the resulting flows to [flowRepository].
     */
    fun resolveConflicts(
        importedFlows: List<Flow>,
        existingFlows: List<Flow>,
        resolutions: Map<String, FlowConflictResolution>,
        customNames: Map<String, String> = emptyMap()
    ): FlowImportResult {
        val localFlowNames = existingFlows.map { it.name }.toMutableSet()
        var pending = importedFlows.toMutableList()
        val renamedFlows = mutableMapOf<String, String>()
        val skippedNames = mutableListOf<String>()

        resolutions.forEach { (clashingName, action) ->
            val flowIndex = pending.indexOfFirst { it.name == clashingName }
            if (flowIndex != -1) {
                val flow = pending[flowIndex]
                when (action) {
                    FlowConflictResolution.KEEP_LOCAL -> {
                        pending.removeAt(flowIndex)
                        skippedNames.add(clashingName)
                    }

                    FlowConflictResolution.KEEP_IMPORTED -> Unit

                    FlowConflictResolution.RENAME -> {
                        val customName = customNames[clashingName]
                        val baseRename = if (!customName.isNullOrBlank()) customName else flow.name
                        val existingNames = localFlowNames + pending.map { it.name }.toSet()
                        val newName = generateUniqueFlowName(baseRename, existingNames)

                        pending[flowIndex] = flow.copy(name = newName)
                        renamedFlows[flow.name] = newName
                        localFlowNames.add(newName)
                    }
                }
            }
        }

        if (renamedFlows.isNotEmpty()) {
            pending = pending.map { flow ->
                val updatedNodes = flow.nodes.map { node ->
                    if (node is Node.SubFlowNode && renamedFlows.containsKey(node.flowName)) {
                        node.copy(flowName = renamedFlows.getValue(node.flowName))
                    } else {
                        node
                    }
                }
                flow.copy(nodes = updatedNodes)
            }.toMutableList()
        }

        pending.forEach { flowRepository.saveFlow(it) }
        Logger.i {
            "FlowTransferService: Imported ${pending.size} flow(s), skipped ${skippedNames.size}, renamed ${renamedFlows.size}"
        }
        return FlowImportResult(
            importedNames = pending.map { it.name },
            skippedNames = skippedNames,
            renamedMap = renamedFlows
        )
    }

    /**
     * Imports [importedFlows] using a uniform conflict [policy].
     */
    fun importFlows(
        importedFlows: List<Flow>,
        policy: FlowConflictPolicy = FlowConflictPolicy.FAIL
    ): Result<FlowImportResult> {
        if (importedFlows.isEmpty()) {
            return Result.failure(IllegalArgumentException("No valid flows to import."))
        }
        val existingFlows = flowRepository.flows.value
        val conflicts = detectConflicts(importedFlows, existingFlows)

        if (conflicts.isEmpty()) {
            importedFlows.forEach { flowRepository.saveFlow(it) }
            return Result.success(
                FlowImportResult(
                    importedNames = importedFlows.map { it.name },
                    skippedNames = emptyList(),
                    renamedMap = emptyMap()
                )
            )
        }

        if (policy == FlowConflictPolicy.FAIL) {
            return Result.failure(
                IllegalStateException("Import conflicts detected for flow(s): ${conflicts.joinToString(", ")}")
            )
        }

        val resolution = when (policy) {
            FlowConflictPolicy.KEEP_LOCAL -> FlowConflictResolution.KEEP_LOCAL
            FlowConflictPolicy.KEEP_IMPORTED -> FlowConflictResolution.KEEP_IMPORTED
            FlowConflictPolicy.RENAME -> FlowConflictResolution.RENAME
            FlowConflictPolicy.FAIL -> error("Unreachable")
        }
        val resolutionMap = conflicts.associateWith { resolution }
        return Result.success(resolveConflicts(importedFlows, existingFlows, resolutionMap))
    }

    private fun generateUniqueFlowName(baseName: String, existingNames: Set<String>): String {
        if (baseName !in existingNames) return baseName
        var candidate = "$baseName (Imported)"
        if (candidate !in existingNames) return candidate
        var counter = 2
        while (candidate in existingNames) {
            candidate = "$baseName (Imported $counter)"
            counter++
        }
        return candidate
    }
}
