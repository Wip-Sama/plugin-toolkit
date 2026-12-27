package org.wip.plugintoolkit.features.flows.viewmodel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import co.touchlab.kermit.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.CapabilityContext
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.SemanticType
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.notification.NotificationType
import org.wip.plugintoolkit.core.model.localized
import org.wip.plugintoolkit.core.model.resolveNonComposable
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.flow_defaults_cleared
import plugintoolkit.composeapp.generated.resources.flow_defaults_saved
import plugintoolkit.composeapp.generated.resources.flow_error_read_only_save
import org.wip.plugintoolkit.core.utils.PlatformUtils
import org.wip.plugintoolkit.features.flows.logic.FlowConflictResolution
import org.wip.plugintoolkit.features.flows.logic.FlowExecutionService
import org.wip.plugintoolkit.features.flows.logic.FlowReadOnlyViolationException
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.logic.FlowTransferService
import org.wip.plugintoolkit.features.flows.logic.ReactiveCapabilityLockTracker
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.logic.PluginRegistry
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Clock

enum class ConflictResolutionAction {
    RENAME, KEEP_LOCAL, KEEP_IMPORTED
}

data class FlowState(
    val flows: List<Flow> = emptyList(),
    val selectedFlowId: String? = null,
    val importConflicts: List<String> = emptyList(),
    val pendingImportedFlows: List<Flow> = emptyList()
) {
    val currentFlow: Flow? get() = flows.find { it.name == selectedFlowId } ?: flows.firstOrNull()
}

sealed interface FlowEvent {
    data class AddCapabilityNode(
        val pluginInfo: PluginInfo,
        val capability: Capability,
        val position: Offset,
        val density: Float = 1f
    ) : FlowEvent

    data class AddSystemNode(val systemAction: String, val position: Offset, val density: Float = 1f) : FlowEvent
    data class AddFlowInputNode(val position: Offset, val density: Float = 1f) : FlowEvent
    data class AddFlowOutputNode(val position: Offset, val density: Float = 1f) : FlowEvent
    data class AddSubFlowNode(val flowName: String, val position: Offset, val density: Float = 1f) : FlowEvent

    data class MoveNode(val id: Long, val delta: Offset, val snap: Boolean = false, val showGhost: Boolean = false) :
        FlowEvent

    data class EndMoveNode(val id: Long, val density: Float = 1f) : FlowEvent
    data class DeleteNode(val id: Long) : FlowEvent
    data class RefreshNode(val nodeId: Long) : FlowEvent
    data object RefreshBrokenNodes : FlowEvent
    data class ReplaceNode(
        val nodeId: Long,
        val targetNode: Node,
        val inputMappings: Map<String, String?>,
        val outputMappings: Map<String, String?>
    ) : FlowEvent
    data object CopySelectedNodes : FlowEvent
    data class PasteNodes(val position: Offset) : FlowEvent

    data class ConnectPorts(
        val sourceNodeId: Long,
        val sourcePortId: String,
        val targetNodeId: Long,
        val targetPortId: String
    ) : FlowEvent

    data class TryConnectPorts(
        val sourceNodeId: Long,
        val sourcePortId: String,
        val targetNodeId: Long,
        val targetPortId: String,
        val isShiftPressed: Boolean
    ) : FlowEvent

    data object CancelPendingConnection : FlowEvent

    data class AutoConvertAndConnect(
        val sourceNodeId: Long,
        val sourcePortId: String,
        val targetNodeId: Long,
        val targetPortId: String
    ) : FlowEvent

    data class DeleteConnection(val connection: Connection) : FlowEvent

    data class Pan(val delta: Offset) : FlowEvent
    data class Zoom(val delta: Float, val focusPosition: Offset, val isShiftPressed: Boolean = false) : FlowEvent
    data class SetZoom(val scale: Float) : FlowEvent
    data object ResetBoard : FlowEvent

    // Flow Management
    data class SelectFlow(val flowName: String) : FlowEvent
    data class CreateFlow(val name: String) : FlowEvent
    data class RenameFlow(val oldName: String, val newName: String) : FlowEvent
    data class DeleteFlow(val name: String) : FlowEvent
    data class ShareFlowToClipboard(val flowName: String, val onCopyReady: (String) -> Unit) : FlowEvent
    
    data class UpdateFlowMetadata(
        val flowName: String,
        val newVersion: String,
        val newDescription: String?
    ) : FlowEvent
    data class TriggerImportFromClipboard(val base64String: String) : FlowEvent
    data class ExpandSubFlow(val nodeId: Long) : FlowEvent

    data object Save : FlowEvent
    data class SaveAs(val name: String) : FlowEvent
    data object DiscardChanges : FlowEvent
    data class UpdateInputPortValue(val nodeId: Long, val portId: String, val value: Any?) : FlowEvent
    data class UpdateInputPortDefault(val nodeId: Long, val portId: String, val defaultValue: Any?) : FlowEvent
    data class UpdateBoundaryNode(
        val nodeId: Long,
        val portName: String,
        val dataType: DataType,
        val semanticTypes: List<SemanticType>,
        val constraints: org.wip.plugintoolkit.features.flows.model.PortConstraints? = null,
        val isList: Boolean = false,
        val isRequired: Boolean = true,
        val defaultValue: Any? = null
    ) : FlowEvent

    data class UpdateSystemNodeSettings(
        val nodeId: Long,
        val portId: String,
        val semanticTypes: List<SemanticType>,
        val inputPortId: String? = null,
        val extensions: List<String>? = null
    ) : FlowEvent

    data class BringToFront(val nodeId: Long, val isCtrlPressed: Boolean = false) : FlowEvent

    // Selection
    data class SelectNodes(val ids: Set<Long>) : FlowEvent
    data object ClearSelection : FlowEvent
    data object DeleteSelectedNodes : FlowEvent

    // Collapse & Order
    data class ToggleNodeCollapse(val nodeId: Long) : FlowEvent
    data class ToggleNodeInputsCollapse(val nodeId: Long) : FlowEvent
    data class ToggleNodeOutputsCollapse(val nodeId: Long) : FlowEvent
    data class UpdateConnectionOrder(val connection: Connection, val newOrderIndex: Int) : FlowEvent
    data class MoveConnectionFirst(val connection: Connection) : FlowEvent
    data class MoveConnectionLast(val connection: Connection) : FlowEvent

    // Import/Export Flow
    data object TriggerImport : FlowEvent
    data class ResolveImportConflicts(
        val resolutions: Map<String, ConflictResolutionAction>,
        val customNames: Map<String, String> = emptyMap()
    ) : FlowEvent

    data object CancelImport : FlowEvent
    data class ExportFlow(val flowName: String) : FlowEvent

    // Paint Tool
    data object TogglePaintTool : FlowEvent
    data object ToggleWashTool : FlowEvent
    data object ToggleEyedropper : FlowEvent
    data class SampleColor(val color: String) : FlowEvent
    data object ToggleAdvancedConnectionMode : FlowEvent
    data class SetActivePaintColor(val color: String) : FlowEvent
    data class PaintNode(val nodeId: Long, val isForce: Boolean = false) : FlowEvent
    data class PaintConnection(val connection: Connection) : FlowEvent
    data class PaintGroup(val groupId: Long) : FlowEvent
    data class PaintLabel(val labelId: Long) : FlowEvent
    data class PaintJunction(val junctionId: Long) : FlowEvent
    data class WashNode(val nodeId: Long) : FlowEvent
    data class WashConnection(val connection: Connection) : FlowEvent
    data class WashGroup(val groupId: Long) : FlowEvent
    data class WashLabel(val labelId: Long) : FlowEvent
    data class WashJunction(val junctionId: Long) : FlowEvent
    data object PaintSelection : FlowEvent
    data object WashSelection : FlowEvent

    // Selection
    data class SelectLabels(val ids: Set<Long>) : FlowEvent
    data class SelectGroups(val ids: Set<Long>) : FlowEvent
    data class SelectPoints(val ids: Set<Long>) : FlowEvent
    data class ToggleGroupSelection(val groupId: Long) : FlowEvent
    data class ToggleLabelSelection(val labelId: Long) : FlowEvent
    data class TogglePointSelection(val pointId: Long) : FlowEvent

    // Groups & Labels
    data class AddGroup(val position: org.wip.plugintoolkit.features.flows.model.Offset) : FlowEvent
    data class UpdateGroup(val group: org.wip.plugintoolkit.features.flows.model.FlowGroup) : FlowEvent
    data class DeleteGroup(val group: org.wip.plugintoolkit.features.flows.model.FlowGroup) : FlowEvent
    data class MoveGroup(val groupId: Long, val delta: org.wip.plugintoolkit.features.flows.model.Offset, val snap: Boolean = false) : FlowEvent
    data class ResizeGroup(val groupId: Long, val positionDelta: org.wip.plugintoolkit.features.flows.model.Offset, val sizeDelta: org.wip.plugintoolkit.features.flows.model.Offset, val snap: Boolean = false) : FlowEvent

    data class AddLabel(val position: org.wip.plugintoolkit.features.flows.model.Offset) : FlowEvent
    data class UpdateLabel(val label: org.wip.plugintoolkit.features.flows.model.FlowLabel) : FlowEvent
    data class DeleteLabel(val label: org.wip.plugintoolkit.features.flows.model.FlowLabel) : FlowEvent
    data class MoveLabel(val labelId: Long, val delta: org.wip.plugintoolkit.features.flows.model.Offset, val snap: Boolean = false) : FlowEvent

    // Junctions, Waypoints & Splines
    data class AddJunctionAndBranch(
        val connection: Connection,
        val splitPosition: org.wip.plugintoolkit.features.flows.model.Offset,
        val segmentIndex: Int? = null,
        val branchSourceNodeId: Long? = null,
        val branchSourcePortId: String? = null,
        val branchTargetNodeId: Long? = null,
        val branchTargetPortId: String? = null
    ) : FlowEvent
    data class SplitConnectionAndConnect(
        val connection: Connection,
        val splitPosition: org.wip.plugintoolkit.features.flows.model.Offset,
        val sourceNodeId: Long? = null,
        val sourcePortId: String? = null,
        val sourceJunctionId: Long? = null,
        val targetNodeId: Long? = null,
        val targetPortId: String? = null,
        val targetJunctionId: Long? = null,
        val intermediatePoints: List<org.wip.plugintoolkit.features.flows.model.Offset> = emptyList()
    ) : FlowEvent
    data class MoveJunction(
        val junctionId: Long,
        val delta: org.wip.plugintoolkit.features.flows.model.Offset,
        val isTransient: Boolean = false
    ) : FlowEvent
    data class EndMoveJunction(
        val pointMoves: Map<Long, Pair<org.wip.plugintoolkit.features.flows.model.Offset, org.wip.plugintoolkit.features.flows.model.Offset>>,
        val nodeMoves: Map<Long, Pair<org.wip.plugintoolkit.features.flows.model.Offset, org.wip.plugintoolkit.features.flows.model.Offset>> = emptyMap(),
        val groupMoves: Map<Long, Pair<org.wip.plugintoolkit.features.flows.model.Offset, org.wip.plugintoolkit.features.flows.model.Offset>> = emptyMap(),
        val labelMoves: Map<Long, Pair<org.wip.plugintoolkit.features.flows.model.Offset, org.wip.plugintoolkit.features.flows.model.Offset>> = emptyMap()
    ) : FlowEvent
    data class DeleteJunction(val junctionId: Long) : FlowEvent
    data class FinalizeStructuredConnectionWithPoints(
        val sourceNodeId: Long? = null,
        val sourcePortId: String? = null,
        val sourceJunctionId: Long? = null,
        val targetNodeId: Long,
        val targetPortId: String,
        val targetJunctionId: Long? = null,
        val points: List<org.wip.plugintoolkit.features.flows.model.Offset>
    ) : FlowEvent
    data object NormalizeWirePoints : FlowEvent
    data class AddWaypoint(
        val connection: Connection,
        val point: org.wip.plugintoolkit.features.flows.model.Offset,
        val index: Int? = null
    ) : FlowEvent
    data class MoveWaypoint(val connection: Connection, val index: Int, val newPoint: org.wip.plugintoolkit.features.flows.model.Offset) : FlowEvent
    data class MoveSegment(val connection: Connection, val segmentIndex: Int, val delta: org.wip.plugintoolkit.features.flows.model.Offset) : FlowEvent
    data class EndMoveSegment(val connection: Connection, val segmentIndex: Int, val totalDelta: org.wip.plugintoolkit.features.flows.model.Offset) : FlowEvent
    data class DeleteWaypoint(val connection: Connection, val index: Int) : FlowEvent
    data class DeleteConnectionSegment(val connection: Connection, val segmentIndex: Int) : FlowEvent
    data class CreateFloatingConnection(
        val sourceNodeId: Long,
        val sourcePortId: String,
        val floatingTarget: org.wip.plugintoolkit.features.flows.model.Offset,
        val waypoints: List<org.wip.plugintoolkit.features.flows.model.Offset> = emptyList(),
        val sourceJunctionId: Long? = null,
        val isStructured: Boolean = false
    ) : FlowEvent
    data class ConnectPortsWithWaypoints(
        val sourceNodeId: Long,
        val sourcePortId: String,
        val targetNodeId: Long,
        val targetPortId: String,
        val waypoints: List<org.wip.plugintoolkit.features.flows.model.Offset> = emptyList(),
        val sourceJunctionId: Long? = null,
        val targetJunctionId: Long? = null,
        val isStructured: Boolean = false
    ) : FlowEvent
    data class UpdateConnectionCurveStyle(val style: org.wip.plugintoolkit.features.settings.model.ConnectionCurveStyle) : FlowEvent
    data class UpdateConnectionRoundness(val roundness: Float) : FlowEvent
    data class UpdateOrthogonalStepMode(val mode: org.wip.plugintoolkit.features.settings.model.OrthogonalStepMode) : FlowEvent
    data class UpdateOrthogonalPortLead(val enabled: Boolean) : FlowEvent
    data object ToggleStructuredConnectionMode : FlowEvent
    data object ToggleHideConnectionPorts : FlowEvent
}

internal fun extractActiveCapabilityNames(manifests: Iterable<PluginManifest>): Set<String> =
    manifests.flatMap { manifest ->
        manifest.capabilities
            .filter { cap -> !cap.isInteractive && cap.context != CapabilityContext.INTERACTIVE_ONLY }
            .map { cap -> cap.name }
    }.toSet()

class FlowViewModel(
    private val flowRepository: FlowRepository,
    private val notificationService: NotificationService? = null,
    private val pluginRegistry: PluginRegistry? = null,
    private val flowTransferService: FlowTransferService = FlowTransferService(flowRepository),
    private val jobManager: JobManager? = null,
    private val lockTracker: ReactiveCapabilityLockTracker? = null,
    private val pluginManager: PluginManager? = null
) : ViewModel() {
    var saveResults by mutableStateOf(true)

    val activeCapabilities: StateFlow<Set<String>> = pluginManager?.let { pm ->
        combine(pm.installedPlugins, pm.loadedPlugins) { _, loaded ->
            extractActiveCapabilityNames(loaded.mapNotNull { pkg -> pm.getManifest(pkg) })
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = extractActiveCapabilityNames(
                pm.loadedPlugins.value.mapNotNull { pkg -> pm.getManifest(pkg) }
            )
        )
    } ?: MutableStateFlow(emptySet())

    private fun resolveExecutionService(): FlowExecutionService? {
        val jm = jobManager ?: return null
        return FlowExecutionService(flowRepository, jm, lockTracker)
    }

    private val _state = MutableStateFlow(FlowState())
    val state: StateFlow<FlowState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            flowRepository.flows.collect { repositoryFlows ->
                _state.update { currentState ->
                    currentState.copy(
                        flows = repositoryFlows,
                        selectedFlowId = currentState.selectedFlowId ?: repositoryFlows.firstOrNull()?.name
                    )
                }
            }
        }
    }

    fun triggerMigrationsForUpdatedPlugin(pluginId: String) {
        flowRepository.triggerMigrationsForUpdatedPlugin(pluginId)
    }

    fun updateFlowMaxConcurrency(flowName: String, maxConcurrent: Int?) {
        try {
            flowRepository.updateFlowMaxConcurrency(flowName, maxConcurrent)
        } catch (e: Exception) {
            Logger.e(e) { "Failed to update max concurrency for flow '$flowName'" }
        }
    }

    fun onEvent(event: FlowEvent) {
        when (event) {
            is FlowEvent.SelectFlow -> _state.update { it.copy(selectedFlowId = event.flowName) }
            is FlowEvent.CreateFlow -> flowRepository.saveFlow(Flow(event.name))
            is FlowEvent.RenameFlow -> flowRepository.renameFlow(event.oldName, event.newName)
            is FlowEvent.DeleteFlow -> handleDeleteFlow(event.name)
            is FlowEvent.UpdateFlowMetadata -> flowRepository.updateFlowMetadata(event.flowName, event.newVersion, event.newDescription)
            is FlowEvent.TriggerImport -> handleTriggerImport()
            is FlowEvent.ResolveImportConflicts -> handleResolveImportConflicts(event.resolutions, event.customNames)
            is FlowEvent.CancelImport -> handleCancelImport()
            is FlowEvent.ExportFlow -> handleExportFlow(event.flowName)
            is FlowEvent.ShareFlowToClipboard -> handleShareFlowToClipboard(event.flowName, event.onCopyReady)
            is FlowEvent.TriggerImportFromClipboard -> handleTriggerImportFromClipboard(event.base64String)
            else -> {}
        }
    }

    private fun handleExportFlow(flowName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val zipBytes = flowTransferService.exportFlowToZipBytes(flowName, includeSubflows = true).getOrElse {
                    return@launch
                }

                withContext(Dispatchers.Main) {
                    val savedPath = PlatformUtils.saveFile(
                        baseName = flowName,
                        extension = "zip",
                        bytes = zipBytes
                    )
                    if (savedPath != null) {
                        notificationService?.toast("Flow exported successfully to $savedPath")
                    }
                }
            } catch (e: Exception) {
                Logger.e(e) { "Failed to export flow: $flowName" }
                withContext(Dispatchers.Main) {
                    notificationService?.toast("Failed to export flow: ${e.message}")
                }
            }
        }
    }

    private fun handleShareFlowToClipboard(flowName: String, onCopyReady: (String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val base64String = flowTransferService.exportFlowToBase64(flowName, includeSubflows = true).getOrElse {
                    return@launch
                }

                withContext(Dispatchers.Main) {
                    onCopyReady(base64String)
                    notificationService?.toast("Flow copied to clipboard successfully!")
                }
            } catch (e: Exception) {
                Logger.e(e) { "Failed to share flow to clipboard $flowName" }
                withContext(Dispatchers.Main) {
                    notificationService?.toast("Failed to copy flow: ${e.message}")
                }
            }
        }
    }

    private fun handleTriggerImport() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val pickedPath = PlatformUtils.pickFile(
                    title = "Import Flow Archive",
                    allowedExtensions = listOf("zip")
                ) ?: return@launch

                val bytes = PlatformUtils.readBytes(pickedPath) ?: return@launch
                val importedFlows = flowTransferService.parseFlowsFromBytes(bytes, "import.zip")

                if (importedFlows.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        notificationService?.toast("No valid flows found in the selected archive.")
                    }
                    return@launch
                }

                val conflicts = flowTransferService.detectConflicts(importedFlows, _state.value.flows)

                if (conflicts.isEmpty()) {
                    importedFlows.forEach { flowRepository.saveFlow(it) }
                    withContext(Dispatchers.Main) {
                        notificationService?.toast("Imported ${importedFlows.size} flow(s) successfully.")
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        _state.update { currentState ->
                            currentState.copy(
                                importConflicts = conflicts,
                                pendingImportedFlows = importedFlows
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                Logger.e(e) { "Failed to import flows" }
                withContext(Dispatchers.Main) {
                    notificationService?.toast("Failed to import flows: ${e.message}")
                }
            }
        }
    }

    private fun handleTriggerImportFromClipboard(base64String: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                @OptIn(ExperimentalEncodingApi::class)
                val bytes = Base64.decode(base64String)
                val importedFlows = importFlowFromBytes(bytes, "clipboard.zip")
                if (importedFlows.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        notificationService?.toast("No valid flows found in clipboard data.")
                    }
                }
            } catch (e: Exception) {
                Logger.e(e) { "Failed to decode clipboard data for flow import" }
                withContext(Dispatchers.Main) {
                    notificationService?.toast("Clipboard does not contain valid flow data.")
                }
            }
        }
    }

    fun importFlowFromBytes(bytes: ByteArray, fileName: String): List<Flow> {
        val importedFlows = try {
            flowTransferService.parseFlowsFromBytes(bytes, fileName)
        } catch (e: Exception) {
            Logger.e(e) { "Failed to import downloaded flow" }
            viewModelScope.launch(Dispatchers.Main) {
                notificationService?.toast("Failed to import downloaded flow: ${e.message}")
            }
            return emptyList()
        }

        if (importedFlows.isEmpty()) {
            viewModelScope.launch(Dispatchers.Main) {
                notificationService?.toast("No valid flows found in the file.")
            }
            return emptyList()
        }

        viewModelScope.launch(Dispatchers.IO) {
            val conflicts = flowTransferService.detectConflicts(importedFlows, _state.value.flows)

            if (conflicts.isEmpty()) {
                importedFlows.forEach { flowRepository.saveFlow(it) }
                withContext(Dispatchers.Main) {
                    notificationService?.toast("Imported ${importedFlows.size} flow(s) successfully.")
                }
            } else {
                withContext(Dispatchers.Main) {
                    _state.update { currentState ->
                        currentState.copy(
                            importConflicts = conflicts,
                            pendingImportedFlows = importedFlows
                        )
                    }
                }
            }
        }
        return importedFlows
    }

    private fun handleResolveImportConflicts(
        resolutions: Map<String, ConflictResolutionAction>,
        customNames: Map<String, String>
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val mappedResolutions = resolutions.mapValues { (_, action) ->
                    when (action) {
                        ConflictResolutionAction.RENAME -> FlowConflictResolution.RENAME
                        ConflictResolutionAction.KEEP_LOCAL -> FlowConflictResolution.KEEP_LOCAL
                        ConflictResolutionAction.KEEP_IMPORTED -> FlowConflictResolution.KEEP_IMPORTED
                    }
                }
                flowTransferService.resolveConflicts(
                    importedFlows = _state.value.pendingImportedFlows,
                    existingFlows = _state.value.flows,
                    resolutions = mappedResolutions,
                    customNames = customNames
                )

                withContext(Dispatchers.Main) {
                    _state.update { currentState ->
                        currentState.copy(
                            importConflicts = emptyList(),
                            pendingImportedFlows = emptyList()
                        )
                    }
                    notificationService?.toast("Imported flow(s) resolved and saved.")
                }
            } catch (e: Exception) {
                Logger.e(e) { "Failed to resolve import conflicts" }
                withContext(Dispatchers.Main) {
                    notificationService?.toast("Failed to resolve conflicts: ${e.message}")
                }
            }
        }
    }

    private fun handleCancelImport() {
        _state.update { currentState ->
            currentState.copy(
                importConflicts = emptyList(),
                pendingImportedFlows = emptyList()
            )
        }
    }

    fun isFlowRunning(flowName: String): Boolean = flowRepository.isFlowRunning(flowName)

    fun isFlowPaused(flowName: String): Boolean = flowRepository.isFlowPaused(flowName)

    fun resumeFlow(jobId: String) {
        viewModelScope.launch {
            val jm = jobManager ?: run {
                Logger.w { "JobManager is not configured; cannot resume flow job $jobId" }
                return@launch
            }
            try {
                jm.resumeJob(jobId)
            } catch (e: Exception) {
                Logger.e(e) { "Failed to resume flow job $jobId" }
            }
        }
    }

    fun restartFlow(flow: Flow, parameterValues: Map<String, String>) {
        viewModelScope.launch {
            val service = resolveExecutionService() ?: run {
                val message = "JobManager is not configured; cannot restart flow '${flow.name}'."
                Logger.e { message }
                withContext(Dispatchers.Main) {
                    notificationService?.toast(message)
                }
                return@launch
            }
            try {
                service.restartFlow(flow, parameterValues, saveResults).onFailure { error ->
                    withContext(Dispatchers.Main) {
                        notificationService?.toast(error.message ?: "Failed to restart flow '${flow.name}'")
                    }
                }
            } catch (e: Exception) {
                Logger.e(e) { "Failed to restart flow '${flow.name}'" }
            }
        }
    }

    private fun handleDeleteFlow(name: String) {
        if (isFlowLocked(name)) {
            viewModelScope.launch(Dispatchers.Main) {
                notificationService?.toast("Cannot delete flow '$name' because it is currently executing or utilized by an active job.")
            }
            return
        }
        try {
            jobManager?.let { jm ->
                val relatedJobs = jm.jobs.value.filter {
                    it.type == JobType.Flow && it.capabilityName == name
                }
                viewModelScope.launch {
                    relatedJobs.forEach { jm.cancelJob(it.id, force = true) }
                }
            }
            flowRepository.deleteFlow(name)
        } catch (e: FlowReadOnlyViolationException) {
            viewModelScope.launch(Dispatchers.Main) {
                notificationService?.toast(e.message ?: "Cannot delete flow '$name': Flow is currently read-only.")
            }
        }
    }

    fun executeFlow(flow: Flow, parameterValues: Map<String, String>) {
        viewModelScope.launch {
            val service = resolveExecutionService() ?: run {
                val message = "JobManager is not configured; cannot execute flow '${flow.name}'."
                Logger.e { message }
                notificationService?.notify(
                    title = "Flow Execution Failed",
                    message = message,
                    type = NotificationType.Error
                )
                return@launch
            }
            try {
                val result = service.enqueueFlow(flow, parameterValues, saveResults)
                result.onSuccess {
                    notificationService?.notify(
                        title = "Flow Execution Started",
                        message = "Flow '${flow.name}' is now queued for execution.",
                        type = NotificationType.Info
                    )
                }.onFailure { error ->
                    val message = error.message ?: "Could not execute flow '${flow.name}'."
                    withContext(Dispatchers.Main) {
                        notificationService?.toast(message)
                    }
                }
            } catch (e: Exception) {
                Logger.e(e) { "Failed to enqueue flow execution" }
                notificationService?.notify(
                    title = "Flow Execution Failed",
                    message = "Could not execute flow: ${e.message}",
                    type = NotificationType.Error
                )
            }
        }
    }

    fun isFlowLocked(flowName: String): Boolean = flowRepository.isFlowLocked(flowName)

    fun saveFlowDefaults(flow: Flow, parameterValues: Map<String, String>) {
        FlowExecutionService.saveFlowDefaults(flowRepository, flow, parameterValues)
            .onSuccess {
                viewModelScope.launch(Dispatchers.Main) {
                    notificationService?.toast(
                        Res.string.flow_defaults_saved.localized.resolveNonComposable(flow.name)
                    )
                }
            }
            .onFailure {
                viewModelScope.launch(Dispatchers.Main) {
                    notificationService?.toast(
                        Res.string.flow_error_read_only_save.localized.resolveNonComposable(flow.name)
                    )
                }
            }
    }

    fun clearFlowDefaults(flow: Flow) {
        FlowExecutionService.clearFlowDefaults(flowRepository, flow)
            .onSuccess {
                viewModelScope.launch(Dispatchers.Main) {
                    notificationService?.toast(
                        Res.string.flow_defaults_cleared.localized.resolveNonComposable(flow.name)
                    )
                }
            }
            .onFailure {
                viewModelScope.launch(Dispatchers.Main) {
                    notificationService?.toast(
                        Res.string.flow_error_read_only_save.localized.resolveNonComposable(flow.name)
                    )
                }
            }
    }
}
