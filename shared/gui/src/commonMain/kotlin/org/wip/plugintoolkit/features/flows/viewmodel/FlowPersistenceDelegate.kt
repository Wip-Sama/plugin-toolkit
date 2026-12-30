package org.wip.plugintoolkit.features.flows.viewmodel

import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.logic.FlowTypeInference
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset as ModelOffset
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.ConnectionCurveStyle
import org.wip.plugintoolkit.features.settings.model.OrthogonalStepMode

internal class FlowPersistenceDelegate(
    private val flowRepository: FlowRepository,
    private val settingsRepository: SettingsRepository?,
    private val elementsDelegate: FlowBoardElementsDelegate
) {
    fun isAutoSaveEnabled(): Boolean = settingsRepository?.let { repo ->
        repo.isLoaded.value && repo.settings.value.flows.autosave
    } ?: false

    fun isModifyingEventBlockedInReadOnly(event: FlowEvent): Boolean = when (event) {
        is FlowEvent.AddCapabilityNode,
        is FlowEvent.AddSystemNode,
        is FlowEvent.AddFlowInputNode,
        is FlowEvent.AddFlowOutputNode,
        is FlowEvent.AddSubFlowNode,
        is FlowEvent.ExpandSubFlow,
        is FlowEvent.MoveNode,
        is FlowEvent.EndMoveNode,
        is FlowEvent.DeleteNode,
        is FlowEvent.ConnectPorts,
        is FlowEvent.AutoConvertAndConnect,
        is FlowEvent.DeleteConnection,
        is FlowEvent.ResetBoard,
        is FlowEvent.Save,
        is FlowEvent.SaveAs,
        is FlowEvent.UpdateInputPortValue,
        is FlowEvent.UpdateInputPortDefault,
        is FlowEvent.UpdateBoundaryNode,
        is FlowEvent.DeleteSelectedNodes,
        is FlowEvent.TryConnectPorts,
        is FlowEvent.PasteNodes,
        is FlowEvent.MoveConnectionFirst,
        is FlowEvent.MoveConnectionLast,
        is FlowEvent.UpdateConnectionOrder,
        is FlowEvent.UpdateSystemNodeSettings,
        is FlowEvent.ToggleNodeCollapse,
        is FlowEvent.ToggleNodeInputsCollapse,
        is FlowEvent.ToggleNodeOutputsCollapse,
        is FlowEvent.BringToFront,
        is FlowEvent.RefreshNode,
        is FlowEvent.RefreshBrokenNodes,
        is FlowEvent.ReplaceNode -> true
        else -> false
    }

    fun computeReadOnlyState(currentState: FlowEditorState): FlowEditorState {
        val currentFlowName = currentState.flow.name
        if (currentFlowName.isBlank()) {
            return currentState.copy(isReadOnly = false, readOnlyReasons = emptyList())
        }

        val isRunning = try {
            flowRepository.isFlowLocked(currentFlowName)
        } catch (_: Exception) {
            false
        }

        val isUsedAsSubflow = currentState.flows.any { otherFlow ->
            otherFlow.name != currentFlowName && otherFlow.nodes.filterIsInstance<Node.SubFlowNode>()
                .any { it.flowName == currentFlowName }
        }

        val reasons = buildList {
            if (isRunning) add(ReadOnlyReason.Running)
            if (isUsedAsSubflow) add(ReadOnlyReason.UsedInOtherFlows)
        }
        return currentState.copy(
            isReadOnly = reasons.isNotEmpty(),
            readOnlyReasons = reasons
        )
    }

    fun buildInitialLoadedState(
        currentState: FlowEditorState,
        activeFlowName: String,
        allFlows: List<Flow>
    ): FlowEditorState {
        val matchingFlow = if (activeFlowName.isBlank()) Flow("") else allFlows.find { it.name == activeFlowName }
        val activeFlow = matchingFlow ?: Flow(activeFlowName)
        val syncedFlow = elementsDelegate.syncSubflowNodes(activeFlow, allFlows).healDuplicateConnections()
        val maxNodeId = syncedFlow.nodes.maxOfOrNull { it.id } ?: -1L
        val maxPointId = syncedFlow.junctions.maxOfOrNull { it.id } ?: -1L
        val maxGroupId = syncedFlow.groups.maxOfOrNull { it.id } ?: -1L
        val maxLabelId = syncedFlow.labels.maxOfOrNull { it.id } ?: -1L
        val maxId = maxOf(maxNodeId, maxPointId, maxGroupId, maxLabelId)

        val flowSettings = settingsRepository?.settings?.value?.flows
        val defaultStyle = flowSettings?.defaultConnectionStyle ?: ConnectionCurveStyle.CardinalSpline
        val defaultRoundness = flowSettings?.defaultConnectionRoundness ?: 0.5f
        val defaultStepMode = flowSettings?.defaultOrthogonalStepMode ?: OrthogonalStepMode.Auto
        val defaultPortLead = flowSettings?.defaultOrthogonalPortLead ?: false
        val defaultHidePorts = flowSettings?.hideConnectionPointsUnlessHovered ?: false

        return currentState.copy(
            flow = syncedFlow,
            connectionCurveStyle = syncedFlow.connectionCurveStyle ?: defaultStyle,
            connectionRoundness = syncedFlow.connectionRoundness ?: defaultRoundness,
            orthogonalStepMode = syncedFlow.orthogonalStepMode ?: defaultStepMode,
            orthogonalPortLead = syncedFlow.orthogonalPortLead ?: defaultPortLead,
            hideConnectionPointsUnlessHovered = defaultHidePorts,
            nextId = maxId + 1,
            flows = allFlows,
            hasUnsavedChanges = false,
            selectedNodeIds = emptySet(),
            selectedGroupIds = emptySet(),
            selectedLabelIds = emptySet(),
            selectedPointIds = emptySet(),
            draggedNodeId = null,
            currentDragOffset = ModelOffset.Zero,
            ghostPosition = null,
            capturedJunctionIds = emptySet(),
            capturedWaypoints = emptyMap()
        )
    }

    fun buildExternalSyncState(currentState: FlowEditorState, allFlows: List<Flow>): FlowEditorState =
        currentState.copy(
            flow = elementsDelegate.syncSubflowNodes(currentState.flow, allFlows),
            flows = allFlows
        )

    fun buildDiscardedState(
        currentState: FlowEditorState,
        activeFlowName: String,
        allFlows: List<Flow>
    ): FlowEditorState {
        val originalFlow = if (activeFlowName.isBlank()) {
            Flow("")
        } else {
            allFlows.find { it.name == activeFlowName } ?: Flow(activeFlowName)
        }
        val syncedFlow = elementsDelegate.syncSubflowNodes(originalFlow, allFlows).healDuplicateConnections()
        val maxNodeId = syncedFlow.nodes.maxOfOrNull { it.id } ?: -1L
        val maxPointId = syncedFlow.junctions.maxOfOrNull { it.id } ?: -1L
        val maxId = maxOf(maxNodeId, maxPointId)

        return currentState.copy(
            flow = syncedFlow,
            nextId = maxId + 1,
            flows = allFlows,
            pendingConnection = null,
            selectedNodeIds = emptySet(),
            hasUnsavedChanges = false
        )
    }

    fun save(currentState: FlowEditorState, bypassReadOnly: Boolean): FlowEditorState {
        if (currentState.isReadOnly && !bypassReadOnly) return currentState
        if (currentState.flow.name.isBlank()) return currentState
        flowRepository.saveFlow(currentState.flow)
        return currentState.copy(hasUnsavedChanges = false)
    }

    fun saveAs(currentState: FlowEditorState, newName: String, bypassReadOnly: Boolean): FlowEditorState {
        if (currentState.isReadOnly && !bypassReadOnly) return currentState
        if (newName.isBlank()) return currentState
        flowRepository.saveFlow(currentState.flow.copy(name = newName))
        return currentState.copy(hasUnsavedChanges = false)
    }

    fun applyTypeInference(currentState: FlowEditorState): FlowEditorState {
        val result = FlowTypeInference.runTypeInference(currentState.flow)
        return currentState.copy(
            inferredTypes = result.inferredTypes,
            inferredSemanticTypes = result.inferredSemanticTypes,
            validationErrors = result.validationErrors
        )
    }
}
