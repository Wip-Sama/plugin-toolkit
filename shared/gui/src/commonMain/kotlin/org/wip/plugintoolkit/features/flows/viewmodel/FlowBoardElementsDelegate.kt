package org.wip.plugintoolkit.features.flows.viewmodel

import co.touchlab.kermit.Logger
import kotlin.math.round
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ParameterRole
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.features.flows.history.AddGroupCommand
import org.wip.plugintoolkit.features.flows.history.AddLabelCommand
import org.wip.plugintoolkit.features.flows.history.AddNodeCommand
import org.wip.plugintoolkit.features.flows.history.CompositeCommand
import org.wip.plugintoolkit.features.flows.history.ConnectPortsCommand
import org.wip.plugintoolkit.features.flows.history.DeleteGroupCommand
import org.wip.plugintoolkit.features.flows.history.DeleteLabelCommand
import org.wip.plugintoolkit.features.flows.history.DeleteNodesCommand
import org.wip.plugintoolkit.features.flows.history.FlowCommand
import org.wip.plugintoolkit.features.flows.history.MoveBoardElementsCommand
import org.wip.plugintoolkit.features.flows.history.MoveGroupCommand
import org.wip.plugintoolkit.features.flows.history.MoveLabelCommand
import org.wip.plugintoolkit.features.flows.history.MoveNodesCommand
import org.wip.plugintoolkit.features.flows.history.ReplaceNodeCommand
import org.wip.plugintoolkit.features.flows.history.ResizeGroupCommand
import org.wip.plugintoolkit.features.flows.history.UpdateBoundaryNodeCommand
import org.wip.plugintoolkit.features.flows.history.UpdateGroupCommand
import org.wip.plugintoolkit.features.flows.history.UpdateInputPortDefaultCommand
import org.wip.plugintoolkit.features.flows.history.UpdateLabelCommand
import org.wip.plugintoolkit.features.flows.history.UpdateNodeCommand
import org.wip.plugintoolkit.features.flows.history.UpdateSystemNodeSettingsCommand
import org.wip.plugintoolkit.features.flows.logic.FlowCycleDetector
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.logic.FlowTypeInference
import org.wip.plugintoolkit.features.flows.logic.SystemNodesRegistry
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.FlowGroup
import org.wip.plugintoolkit.features.flows.model.FlowLabel
import org.wip.plugintoolkit.features.flows.model.FlowUnpacker
import org.wip.plugintoolkit.features.flows.model.InputPort
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset as ModelOffset
import org.wip.plugintoolkit.features.flows.model.OutputPort
import org.wip.plugintoolkit.features.flows.model.PortConstraints
import org.wip.plugintoolkit.features.flows.model.SubflowPortMapping
import org.wip.plugintoolkit.features.flows.ui.snapToGrid
import org.wip.plugintoolkit.features.flows.ui.toModelOffset

internal class FlowBoardElementsDelegate(
    private val nodeManager: FlowNodeManager,
    private val flowRepository: FlowRepository,
    private val notificationService: NotificationService?
) {
    private companion object {
        const val GROUP_GRID_SIZE = 50f
        const val MIN_GROUP_WIDTH = 150f
        const val MIN_GROUP_HEIGHT = 100f
        const val DEFAULT_GROUP_WIDTH = 350f
        const val DEFAULT_GROUP_HEIGHT = 250f
    }

    fun getSubflowPorts(targetFlow: Flow): Pair<List<InputPort>, List<OutputPort>> =
        FlowTypeInference.getSubflowPorts(targetFlow)

    fun syncSubflowNodes(flow: Flow, allFlows: List<Flow>): Flow {
        val updatedNodes = flow.nodes.map { node ->
            if (node is Node.SubFlowNode) {
                val targetFlow = allFlows.find { it.name == node.flowName }
                if (targetFlow != null) {
                    val (newInputs, newOutputs) = getSubflowPorts(targetFlow)
                    val newInputMappings = targetFlow.nodes.filterIsInstance<Node.FlowInputNode>().map { inputNode ->
                        SubflowPortMapping(
                            portId = "input_${inputNode.id}",
                            boundaryNodeId = inputNode.id
                        )
                    }
                    val newOutputMappings = targetFlow.nodes.filterIsInstance<Node.FlowOutputNode>().map { outputNode ->
                        SubflowPortMapping(
                            portId = "output_${outputNode.id}",
                            boundaryNodeId = outputNode.id
                        )
                    }
                    node.copy(
                        inputs = newInputs,
                        outputs = newOutputs,
                        inputMappings = newInputMappings,
                        outputMappings = newOutputMappings
                    )
                } else {
                    node
                }
            } else {
                node
            }
        }
        return flow.copy(nodes = updatedNodes)
    }

    fun handleEvent(currentState: FlowEditorState, event: FlowEvent): FlowEventResult? = when (event) {
        is FlowEvent.AddCapabilityNode -> addCapabilityNode(currentState, event)
        is FlowEvent.AddSystemNode -> addSystemNode(currentState, event)
        is FlowEvent.AddFlowInputNode -> addFlowInputNode(currentState, event)
        is FlowEvent.AddFlowOutputNode -> addFlowOutputNode(currentState, event)
        is FlowEvent.AddSubFlowNode -> addSubFlowNode(currentState, event)
        is FlowEvent.ExpandSubFlow -> expandSubFlow(currentState, event.nodeId)
        is FlowEvent.MoveNode -> FlowEventResult(
            nodeManager.handleMoveNode(currentState, event.id, event.delta, event.snap, event.showGhost)
        )
        is FlowEvent.EndMoveNode -> endMoveNode(currentState, event)
        is FlowEvent.DeleteNode -> deleteNode(currentState, event.id)
        is FlowEvent.RefreshNode -> refreshNode(currentState, event.nodeId)
        is FlowEvent.RefreshBrokenNodes -> refreshBrokenNodes(currentState)
        is FlowEvent.ReplaceNode -> replaceNode(currentState, event)
        is FlowEvent.UpdateInputPortValue -> FlowEventResult(
            state = nodeManager.handleUpdateInputPortValue(currentState, event.nodeId, event.portId, event.value),
            shouldRunTypeInference = true
        )
        is FlowEvent.UpdateInputPortDefault -> updateInputPortDefault(currentState, event)
        is FlowEvent.UpdateBoundaryNode -> updateBoundaryNode(currentState, event)
        is FlowEvent.UpdateSystemNodeSettings -> updateSystemNodeSettings(currentState, event)
        is FlowEvent.BringToFront -> FlowEventResult(
            nodeManager.handleBringToFront(currentState, event.nodeId, event.isCtrlPressed)
        )
        is FlowEvent.ToggleNodeCollapse -> toggleNodeProperty(
            currentState,
            event.nodeId,
            "Toggle node collapse"
        ) { nodeManager.handleToggleNodeCollapse(currentState, event.nodeId) }
        is FlowEvent.ToggleNodeInputsCollapse -> toggleNodeProperty(
            currentState,
            event.nodeId,
            "Toggle node inputs collapse"
        ) { nodeManager.handleToggleNodeInputsCollapse(currentState, event.nodeId) }
        is FlowEvent.ToggleNodeOutputsCollapse -> toggleNodeProperty(
            currentState,
            event.nodeId,
            "Toggle node outputs collapse"
        ) { nodeManager.handleToggleNodeOutputsCollapse(currentState, event.nodeId) }

        is FlowEvent.AddGroup -> addGroup(currentState, event.position)
        is FlowEvent.UpdateGroup -> updateGroup(currentState, event.group)
        is FlowEvent.DeleteGroup -> deleteGroup(currentState, event.group)
        is FlowEvent.MoveGroup -> moveGroup(currentState, event)
        is FlowEvent.ResizeGroup -> resizeGroup(currentState, event)

        is FlowEvent.AddLabel -> addLabel(currentState, event.position)
        is FlowEvent.UpdateLabel -> updateLabel(currentState, event.label)
        is FlowEvent.DeleteLabel -> deleteLabel(currentState, event.label)
        is FlowEvent.MoveLabel -> moveLabel(currentState, event)

        else -> null
    }

    private fun addCapabilityNode(currentState: FlowEditorState, event: FlowEvent.AddCapabilityNode): FlowEventResult {
        val node = Node.CapabilityNode(
            id = currentState.nextId,
            position = event.position.toModelOffset().snapToGrid(),
            pluginInfo = event.pluginInfo,
            capability = event.capability,
            inputs = event.capability.parameters?.map { (key, meta) ->
                InputPort(
                    id = key,
                    name = key,
                    description = meta.description,
                    dataType = meta.type,
                    semanticTypes = meta.semanticTypes,
                    defaultValue = meta.defaultValue,
                    constraints = meta.constraints?.let { PortConstraints(regex = it.regex) },
                    isAdvanced = meta.isAdvanced,
                    condition = meta.condition
                )
            } ?: emptyList(),
            outputs = (event.capability.outputs?.map { out ->
                OutputPort(
                    id = out.name,
                    name = out.name.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() },
                    description = out.description,
                    dataType = out.type,
                    semanticTypes = out.semanticTypes,
                    isAdvanced = out.isAdvanced,
                    condition = out.condition
                )
            } ?: listOf(
                OutputPort(
                    id = "result",
                    name = "Result",
                    description = "Capability Result",
                    dataType = event.capability.returnType,
                    semanticTypes = event.capability.semanticTypes,
                    isAdvanced = false,
                    condition = null
                )
            )) + (event.capability.parameters?.filter { it.value.role == ParameterRole.OUTPUT_LOCATION }
                ?.map { (key, meta) ->
                    OutputPort(
                        id = key,
                        name = key.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() },
                        description = meta.description,
                        dataType = meta.type,
                        semanticTypes = meta.semanticTypes,
                        isAdvanced = meta.isAdvanced,
                        condition = meta.condition
                    )
                } ?: emptyList())
        )
        return FlowEventResult(
            state = nodeManager.handleAddNode(currentState, node, event.density),
            command = AddNodeCommand(node),
            shouldRunTypeInference = true
        )
    }

    private fun addSystemNode(currentState: FlowEditorState, event: FlowEvent.AddSystemNode): FlowEventResult {
        val node = Node.SystemNode(
            id = currentState.nextId,
            position = event.position.toModelOffset().snapToGrid(),
            title = event.systemAction.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() },
            systemAction = event.systemAction,
            inputs = SystemNodesRegistry.getInputs(event.systemAction),
            outputs = SystemNodesRegistry.getOutputs(event.systemAction)
        )
        return FlowEventResult(
            state = nodeManager.handleAddNode(currentState, node, event.density),
            command = AddNodeCommand(node),
            shouldRunTypeInference = true
        )
    }

    private fun addFlowInputNode(currentState: FlowEditorState, event: FlowEvent.AddFlowInputNode): FlowEventResult {
        val node = Node.FlowInputNode(
            id = currentState.nextId,
            position = event.position.toModelOffset().snapToGrid(),
            outputs = listOf(OutputPort("input_data", "Input Data", DataType.Primitive(PrimitiveType.ANY)))
        )
        return FlowEventResult(
            state = nodeManager.handleAddNode(currentState, node, event.density),
            command = AddNodeCommand(node),
            shouldRunTypeInference = true
        )
    }

    private fun addFlowOutputNode(currentState: FlowEditorState, event: FlowEvent.AddFlowOutputNode): FlowEventResult {
        val node = Node.FlowOutputNode(
            id = currentState.nextId,
            position = event.position.toModelOffset().snapToGrid(),
            inputs = listOf(InputPort("output_data", "Output Data", DataType.Primitive(PrimitiveType.ANY)))
        )
        return FlowEventResult(
            state = nodeManager.handleAddNode(currentState, node, event.density),
            command = AddNodeCommand(node),
            shouldRunTypeInference = true
        )
    }

    private fun addSubFlowNode(currentState: FlowEditorState, event: FlowEvent.AddSubFlowNode): FlowEventResult {
        if (FlowCycleDetector.wouldCreateNestedFlowCycle(
                currentState.flow.name,
                event.flowName,
                currentState.flows
            )
        ) {
            Logger.w { "Failed to add subflow node: adding subflow '${event.flowName}' to '${currentState.flow.name}' would create a nested cycle." }
            notificationService?.toast("Cannot add subflow: Adding this subflow would create a cyclic dependency between flows.")
            return FlowEventResult(currentState)
        }

        val targetFlow = currentState.flows.find { it.name == event.flowName }
        val (inputs, outputs) = if (targetFlow != null) {
            getSubflowPorts(targetFlow)
        } else {
            Pair(emptyList(), emptyList())
        }

        val inputMappings = targetFlow?.nodes?.filterIsInstance<Node.FlowInputNode>()?.map { inputNode ->
            SubflowPortMapping(portId = "input_${inputNode.id}", boundaryNodeId = inputNode.id)
        } ?: emptyList()

        val outputMappings = targetFlow?.nodes?.filterIsInstance<Node.FlowOutputNode>()?.map { outputNode ->
            SubflowPortMapping(portId = "output_${outputNode.id}", boundaryNodeId = outputNode.id)
        } ?: emptyList()

        val node = Node.SubFlowNode(
            id = currentState.nextId,
            position = event.position.toModelOffset().snapToGrid(),
            flowName = event.flowName,
            inputs = inputs,
            outputs = outputs,
            inputMappings = inputMappings,
            outputMappings = outputMappings
        )
        return FlowEventResult(
            state = nodeManager.handleAddNode(currentState, node, event.density),
            command = AddNodeCommand(node),
            shouldRunTypeInference = true
        )
    }

    fun expandSubFlow(currentState: FlowEditorState, nodeId: Long): FlowEventResult {
        val subFlowNode = currentState.flow.nodes.find { it.id == nodeId } as? Node.SubFlowNode
            ?: return FlowEventResult(currentState)
        val targetFlow = currentState.flows.find { it.name == subFlowNode.flowName }
            ?: return FlowEventResult(currentState)

        val unpackedFlow = FlowUnpacker.unpackSubflowInFlow(currentState.flow, nodeId, targetFlow)
        if (FlowUnpacker.hasCycle(unpackedFlow.connections)) {
            notificationService?.toast("Cannot expand subflow: Expansion would introduce a cycle. Enforcing Directed Acyclic Graph (DAG).")
            return FlowEventResult(currentState)
        }

        val deletedConns = currentState.flow.connections.filter { it !in unpackedFlow.connections }
        val addedNodes = unpackedFlow.nodes.filter { it.id != nodeId && it !in currentState.flow.nodes }
        val addedConns = unpackedFlow.connections.filter { it !in currentState.flow.connections }
        val commands = mutableListOf<FlowCommand>()
        commands.add(DeleteNodesCommand(listOf(subFlowNode), deletedConns))
        addedNodes.forEach { commands.add(AddNodeCommand(it)) }
        addedConns.forEach { commands.add(ConnectPortsCommand(it)) }

        val nextId = (unpackedFlow.nodes.maxOfOrNull { it.id } ?: -1L) + 1
        return FlowEventResult(
            state = currentState.copy(
                flow = unpackedFlow,
                nextId = nextId,
                hasUnsavedChanges = true
            ),
            command = CompositeCommand("Expand subflow '${subFlowNode.flowName}'", commands),
            shouldRunTypeInference = true
        )
    }

    private fun endMoveNode(currentState: FlowEditorState, event: FlowEvent.EndMoveNode): FlowEventResult {
        var newState = nodeManager.handleEndMoveNode(currentState, event.id, event.density)
        val isNode = currentState.flow.nodes.any { it.id == event.id }
        val isGroup = currentState.flow.groups.any { it.id == event.id }
        val isLabel = currentState.flow.labels.any { it.id == event.id }
        val isPoint = currentState.flow.junctions.any { it.id == event.id }

        val isSelectedMove = (isNode && currentState.selectedNodeIds.contains(event.id)) ||
            (isGroup && currentState.selectedGroupIds.contains(event.id)) ||
            (isLabel && currentState.selectedLabelIds.contains(event.id)) ||
            (isPoint && currentState.selectedPointIds.contains(event.id))

        val nodesToMove = (if (isSelectedMove) currentState.selectedNodeIds else if (isNode) setOf(event.id) else emptySet()).toMutableSet()
        val groupsToMove = if (isSelectedMove) currentState.selectedGroupIds else if (isGroup) setOf(event.id) else emptySet()
        val labelsToMove = if (isSelectedMove) currentState.selectedLabelIds else if (isLabel) setOf(event.id) else emptySet()
        val pointsToMove = (if (isSelectedMove) currentState.selectedPointIds else if (isPoint) setOf(event.id) else emptySet()) + currentState.capturedJunctionIds

        for (grpId in groupsToMove) {
            currentState.flow.groups.find { it.id == grpId }?.let { nodesToMove.addAll(it.nodeIds) }
        }

        val moves = collectPositionMoves(nodesToMove, { id -> currentState.flow.nodes.find { it.id == id }?.position }, { id -> newState.flow.nodes.find { it.id == id }?.position })

        // Check group containment for moved nodes:
        // Only nodes dropped inside a group become bound, and nodes dropped outside become unbound.
        // Moving an existing group across stationary nodes must never capture them.
        val userMovedNodes = if (isSelectedMove) currentState.selectedNodeIds else if (isNode) setOf(event.id) else emptySet()
        val updatedGroups = newState.flow.groups.map { baseGrp ->
            if (userMovedNodes.isEmpty()) {
                baseGrp
            } else {
                val currentlyBound = baseGrp.nodeIds.toMutableSet()
                for (nodeId in userMovedNodes) {
                    val node = newState.flow.nodes.find { it.id == nodeId }
                    if (node != null) {
                        val isInside = node.position.x >= baseGrp.position.x &&
                            node.position.x <= baseGrp.position.x + baseGrp.size.x &&
                            node.position.y >= baseGrp.position.y &&
                            node.position.y <= baseGrp.position.y + baseGrp.size.y
                        if (isInside) {
                            currentlyBound.add(nodeId)
                        } else {
                            currentlyBound.remove(nodeId)
                        }
                    }
                }
                baseGrp.copy(nodeIds = currentlyBound.toList())
            }
        }

        val groupMoves = collectPositionMoves(groupsToMove, { id -> currentState.flow.groups.find { it.id == id }?.position }, { id -> updatedGroups.find { it.id == id }?.position })
        val labelMoves = collectPositionMoves(labelsToMove, { id -> currentState.flow.labels.find { it.id == id }?.position }, { id -> newState.flow.labels.find { it.id == id }?.position })
        val pointMoves = collectPositionMoves(pointsToMove, { id -> currentState.flow.junctions.find { it.id == id }?.position }, { id -> newState.flow.junctions.find { it.id == id }?.position })

        val pendingCommand = if (groupMoves.isNotEmpty() || labelMoves.isNotEmpty() || pointMoves.isNotEmpty()) {
            MoveBoardElementsCommand(nodeMoves = moves, groupMoves = groupMoves, labelMoves = labelMoves, pointMoves = pointMoves)
        } else if (moves.isNotEmpty()) {
            MoveNodesCommand(moves)
        } else {
            null
        }

        newState = newState.copy(flow = newState.flow.copy(groups = updatedGroups))
        return FlowEventResult(state = newState, command = pendingCommand, shouldRunTypeInference = true)
    }

    private fun collectPositionMoves(
        ids: Set<Long>,
        oldPosLookup: (Long) -> ModelOffset?,
        newPosLookup: (Long) -> ModelOffset?
    ): MutableMap<Long, Pair<ModelOffset, ModelOffset>> {
        val result = mutableMapOf<Long, Pair<ModelOffset, ModelOffset>>()
        for (id in ids) {
            val oldPos = oldPosLookup(id)
            val newPos = newPosLookup(id)
            if (oldPos != null && newPos != null && oldPos != newPos) {
                result[id] = oldPos to newPos
            }
        }
        return result
    }

    private fun deleteNode(currentState: FlowEditorState, nodeId: Long): FlowEventResult {
        val deletedNode = currentState.flow.nodes.find { it.id == nodeId }
        val beforeFlow = currentState.flow
        val deletedState = nodeManager.handleDeleteNode(currentState, nodeId)
        val updatedFlow = deletedState.flow.purgeStrayPoints()
        val newState = deletedState.copy(flow = updatedFlow)
        val pendingCommand = if (deletedNode != null) {
            val updatedConnSet = updatedFlow.connections.toSet()
            val updatedJuncIds = updatedFlow.junctions.map { j -> j.id }.toSet()
            val removedConns = beforeFlow.connections.filter { it !in updatedConnSet }
            val removedJuncs = beforeFlow.junctions.filter { it.id !in updatedJuncIds }
            val nodeIdx = beforeFlow.nodes.indexOfFirst { it.id == nodeId }
            DeleteNodesCommand(
                deletedNodes = listOf(deletedNode),
                cascadeConnections = removedConns,
                cascadeJunctions = removedJuncs,
                originalNodeIndices = if (nodeIdx >= 0) mapOf(nodeId to nodeIdx) else emptyMap(),
                originalSelectedNodeIds = if (currentState.selectedNodeIds.contains(nodeId)) setOf(nodeId) else emptySet()
            )
        } else {
            null
        }
        return FlowEventResult(state = newState, command = pendingCommand, shouldRunTypeInference = true)
    }

    private fun refreshNode(currentState: FlowEditorState, nodeId: Long): FlowEventResult {
        val manifests = flowRepository.getAvailableManifests()
        val (updatedState, refreshed) = nodeManager.handleRefreshNode(currentState, nodeId, manifests)
        return if (refreshed != null && !refreshed.isBroken) {
            notificationService?.toast("Node '${refreshed.title}' refreshed successfully")
            FlowEventResult(state = updatedState, shouldRunTypeInference = true)
        } else {
            val title = refreshed?.title ?: currentState.flow.nodes.find { it.id == nodeId }?.title ?: "node"
            notificationService?.toast("Plugin or capability not found for '$title'")
            FlowEventResult(currentState)
        }
    }

    private fun refreshBrokenNodes(currentState: FlowEditorState): FlowEventResult {
        val manifests = flowRepository.getAvailableManifests()
        val (updatedState, healedCount) = nodeManager.handleRefreshBrokenNodes(currentState, manifests)
        return if (healedCount > 0) {
            notificationService?.toast("$healedCount broken node(s) refreshed successfully")
            FlowEventResult(state = updatedState, shouldRunTypeInference = true)
        } else {
            notificationService?.toast("No broken nodes could be refreshed")
            FlowEventResult(currentState)
        }
    }

    private fun replaceNode(currentState: FlowEditorState, event: FlowEvent.ReplaceNode): FlowEventResult {
        val oldNode = currentState.flow.nodes.find { it.id == event.nodeId } ?: return FlowEventResult(currentState)
        val oldConns = currentState.flow.connections.filter {
            it.sourceNodeId == event.nodeId || it.targetNodeId == event.nodeId
        }
        val newState = nodeManager.handleReplaceNode(
            currentState = currentState,
            nodeId = event.nodeId,
            targetNode = event.targetNode,
            inputMappings = event.inputMappings,
            outputMappings = event.outputMappings
        )
        val newConns = newState.flow.connections.filter {
            it.sourceNodeId == event.nodeId || it.targetNodeId == event.nodeId
        }
        notificationService?.toast("Node replaced successfully")
        return FlowEventResult(
            state = newState,
            command = ReplaceNodeCommand(oldNode, event.targetNode, oldConns, newConns),
            shouldRunTypeInference = true
        )
    }

    private fun updateInputPortDefault(currentState: FlowEditorState, event: FlowEvent.UpdateInputPortDefault): FlowEventResult {
        val oldNode = currentState.flow.nodes.find { it.id == event.nodeId }
        val oldDefault = (oldNode as? Node.FlowInputNode)?.defaultValue
            ?: oldNode?.inputs?.find { it.id == event.portId }?.defaultValue
        val newState = nodeManager.handleUpdateInputPortDefault(currentState, event.nodeId, event.portId, event.defaultValue)
        val command = if (oldDefault != event.defaultValue) {
            UpdateInputPortDefaultCommand(event.nodeId, event.portId, oldDefault, event.defaultValue)
        } else {
            null
        }
        return FlowEventResult(state = newState, command = command, shouldRunTypeInference = true)
    }

    private fun updateBoundaryNode(currentState: FlowEditorState, event: FlowEvent.UpdateBoundaryNode): FlowEventResult {
        val oldNode = currentState.flow.nodes.find { it.id == event.nodeId }
        val newState = nodeManager.handleUpdateBoundaryNode(
            currentState,
            event.nodeId,
            event.portName,
            event.dataType,
            event.semanticTypes,
            event.constraints,
            event.isList,
            event.isRequired,
            event.defaultValue
        )
        val newNode = newState.flow.nodes.find { it.id == event.nodeId }
        val command = if (oldNode != null && newNode != null && oldNode != newNode) {
            UpdateBoundaryNodeCommand(event.nodeId, oldNode, newNode)
        } else {
            null
        }
        return FlowEventResult(state = newState, command = command, shouldRunTypeInference = true)
    }

    private fun updateSystemNodeSettings(currentState: FlowEditorState, event: FlowEvent.UpdateSystemNodeSettings): FlowEventResult {
        val oldNode = currentState.flow.nodes.find { it.id == event.nodeId }
        val newState = nodeManager.handleUpdateSystemNodeSettings(
            currentState,
            event.nodeId,
            event.portId,
            event.semanticTypes,
            event.inputPortId,
            event.extensions
        )
        val newNode = newState.flow.nodes.find { it.id == event.nodeId }
        val command = if (oldNode != null && newNode != null && oldNode != newNode) {
            UpdateSystemNodeSettingsCommand(event.nodeId, oldNode, newNode)
        } else {
            null
        }
        return FlowEventResult(state = newState, command = command, shouldRunTypeInference = true)
    }

    private fun toggleNodeProperty(
        currentState: FlowEditorState,
        nodeId: Long,
        description: String,
        transform: () -> FlowEditorState
    ): FlowEventResult {
        val oldNode = currentState.flow.nodes.find { it.id == nodeId }
        val newState = transform()
        val newNode = newState.flow.nodes.find { it.id == nodeId }
        val command = if (oldNode != null && newNode != null && oldNode != newNode) {
            UpdateNodeCommand(nodeId, oldNode, newNode, description)
        } else {
            null
        }
        return FlowEventResult(state = newState, command = command)
    }

    private fun addGroup(currentState: FlowEditorState, position: ModelOffset): FlowEventResult {
        val newId = (currentState.flow.groups.maxOfOrNull { it.id } ?: 0L) + 1L
        val newGroup = FlowGroup(
            id = newId,
            title = "New Group",
            position = position.snapToGrid(),
            size = ModelOffset(DEFAULT_GROUP_WIDTH, DEFAULT_GROUP_HEIGHT)
        )
        return FlowEventResult(
            state = currentState.copy(
                flow = currentState.flow.copy(groups = currentState.flow.groups + newGroup),
                hasUnsavedChanges = true
            ),
            command = AddGroupCommand(newGroup)
        )
    }

    private fun updateGroup(currentState: FlowEditorState, group: FlowGroup): FlowEventResult {
        val old = currentState.flow.groups.find { it.id == group.id } ?: return FlowEventResult(currentState)
        return FlowEventResult(
            state = currentState.copy(
                flow = currentState.flow.copy(
                    groups = currentState.flow.groups.map { if (it.id == group.id) group else it }
                ),
                hasUnsavedChanges = true
            ),
            command = UpdateGroupCommand(old, group)
        )
    }

    private fun deleteGroup(currentState: FlowEditorState, group: FlowGroup): FlowEventResult {
        val deleted = currentState.flow.groups.find { it.id == group.id } ?: return FlowEventResult(currentState)
        return FlowEventResult(
            state = currentState.copy(
                flow = currentState.flow.copy(
                    groups = currentState.flow.groups.filter { it.id != group.id }
                ),
                selectedGroupIds = currentState.selectedGroupIds - group.id,
                hasUnsavedChanges = true
            ),
            command = DeleteGroupCommand(deleted)
        )
    }

    private fun moveGroup(currentState: FlowEditorState, event: FlowEvent.MoveGroup): FlowEventResult {
        val grp = currentState.flow.groups.find { it.id == event.groupId } ?: return FlowEventResult(currentState)
        val isSelected = currentState.selectedGroupIds.contains(event.groupId)
        val groupsToMove = if (isSelected) currentState.selectedGroupIds else setOf(event.groupId)
        val labelsToMove = if (isSelected) currentState.selectedLabelIds else emptySet()
        val nodeIdsToMove = (if (isSelected) currentState.selectedNodeIds else emptySet()).toMutableSet()
        for (gId in groupsToMove) {
            currentState.flow.groups.find { it.id == gId }?.let { nodeIdsToMove.addAll(it.nodeIds) }
        }

        val targetGroups = currentState.flow.groups.filter { it.id in groupsToMove }
        val capturedJunctions = currentState.flow.junctions.filter { junc ->
            targetGroups.any { g -> g.containsPoint(junc.position) }
        }.map { it.id }.toSet()
        val pointIdsToMove = (if (isSelected) currentState.selectedPointIds else emptySet()) + capturedJunctions

        val capturedWaypoints = mutableMapOf<Connection, Set<Int>>()
        for (conn in currentState.flow.connections) {
            val wpsInside = conn.waypoints.mapIndexedNotNull { index, wp ->
                if (targetGroups.any { g -> g.containsPoint(wp) }) index else null
            }.toSet()
            if (wpsInside.isNotEmpty()) {
                capturedWaypoints[conn] = wpsInside
            }
        }

        val rawNewGrpPos = grp.position + event.delta
        val newGrpPos = if (event.snap) rawNewGrpPos.snapToGrid() else rawNewGrpPos
        val effectiveDelta = newGrpPos - grp.position

        val updatedNodes = currentState.flow.nodes.map { node ->
            if (node.id in nodeIdsToMove) {
                node.copyWithPosition(applyDeltaWithOptionalSnap(node.position, effectiveDelta, event.snap))
            } else {
                node
            }
        }
        val updatedGroups = currentState.flow.groups.map { g ->
            if (g.id in groupsToMove) {
                g.copy(position = applyDeltaWithOptionalSnap(g.position, effectiveDelta, event.snap))
            } else {
                g
            }
        }
        val updatedLabels = currentState.flow.labels.map { l ->
            if (l.id in labelsToMove) {
                l.copy(position = applyDeltaWithOptionalSnap(l.position, effectiveDelta, event.snap))
            } else {
                l
            }
        }
        val updatedJunctions = currentState.flow.junctions.map { pt ->
            if (pt.id in pointIdsToMove) {
                pt.copyWithPosition(applyDeltaWithOptionalSnap(pt.position, effectiveDelta, event.snap))
            } else {
                pt
            }
        }
        val updatedConnections = currentState.flow.connections.map { conn ->
            val capturedWps = capturedWaypoints[conn]
            if (!capturedWps.isNullOrEmpty()) {
                val newWps = conn.waypoints.mapIndexed { index, wp ->
                    if (capturedWps.contains(index)) {
                        applyDeltaWithOptionalSnap(wp, effectiveDelta, event.snap)
                    } else {
                        wp
                    }
                }
                conn.copy(waypoints = newWps)
            } else {
                conn
            }
        }

        return FlowEventResult(
            state = currentState.copy(
                flow = currentState.flow.copy(
                    groups = updatedGroups,
                    labels = updatedLabels,
                    nodes = updatedNodes,
                    junctions = updatedJunctions,
                    connections = updatedConnections
                ),
                hasUnsavedChanges = true
            ),
            command = MoveGroupCommand(event.groupId, grp.position, newGrpPos, nodeIdsToMove, pointIdsToMove)
        )
    }

    private fun resizeGroup(currentState: FlowEditorState, event: FlowEvent.ResizeGroup): FlowEventResult {
        val grp = currentState.flow.groups.find { it.id == event.groupId } ?: return FlowEventResult(currentState)
        val rawX = (grp.size.x + event.sizeDelta.x).coerceAtLeast(MIN_GROUP_WIDTH)
        val rawY = (grp.size.y + event.sizeDelta.y).coerceAtLeast(MIN_GROUP_HEIGHT)
        val rawPosX = grp.position.x + event.positionDelta.x
        val rawPosY = grp.position.y + event.positionDelta.y

        val newSize = if (event.snap) {
            ModelOffset(
                (round(rawX / GROUP_GRID_SIZE) * GROUP_GRID_SIZE).coerceAtLeast(MIN_GROUP_WIDTH),
                (round(rawY / GROUP_GRID_SIZE) * GROUP_GRID_SIZE).coerceAtLeast(MIN_GROUP_HEIGHT)
            )
        } else {
            ModelOffset(rawX, rawY)
        }

        val newPosition = if (event.snap) {
            ModelOffset(
                round(rawPosX / GROUP_GRID_SIZE) * GROUP_GRID_SIZE,
                round(rawPosY / GROUP_GRID_SIZE) * GROUP_GRID_SIZE
            )
        } else {
            ModelOffset(rawPosX, rawPosY)
        }

        val containedNodeIds = currentState.flow.nodes.filter { node ->
            node.position.x >= newPosition.x &&
                node.position.x <= newPosition.x + newSize.x &&
                node.position.y >= newPosition.y &&
                node.position.y <= newPosition.y + newSize.y
        }.map { it.id }

        val updatedGroup = grp.copy(position = newPosition, size = newSize, nodeIds = containedNodeIds)
        return FlowEventResult(
            state = currentState.copy(
                flow = currentState.flow.copy(
                    groups = currentState.flow.groups.map { if (it.id == event.groupId) updatedGroup else it }
                ),
                hasUnsavedChanges = true
            ),
            command = ResizeGroupCommand(
                groupId = event.groupId,
                oldSize = grp.size,
                newSize = newSize,
                oldPosition = grp.position,
                newPosition = newPosition,
                isCommitted = event.snap
            )
        )
    }

    private fun addLabel(currentState: FlowEditorState, position: ModelOffset): FlowEventResult {
        val newId = (currentState.flow.labels.maxOfOrNull { it.id } ?: 0L) + 1L
        val newLabel = FlowLabel(id = newId, text = "Text Note", position = position.snapToGrid())
        return FlowEventResult(
            state = currentState.copy(
                flow = currentState.flow.copy(labels = currentState.flow.labels + newLabel),
                hasUnsavedChanges = true
            ),
            command = AddLabelCommand(newLabel)
        )
    }

    private fun updateLabel(currentState: FlowEditorState, label: FlowLabel): FlowEventResult {
        val old = currentState.flow.labels.find { it.id == label.id } ?: return FlowEventResult(currentState)
        return FlowEventResult(
            state = currentState.copy(
                flow = currentState.flow.copy(
                    labels = currentState.flow.labels.map { if (it.id == label.id) label else it }
                ),
                hasUnsavedChanges = true
            ),
            command = UpdateLabelCommand(old, label)
        )
    }

    private fun deleteLabel(currentState: FlowEditorState, label: FlowLabel): FlowEventResult =
        FlowEventResult(
            state = currentState.copy(
                flow = currentState.flow.copy(labels = currentState.flow.labels.filter { it.id != label.id }),
                selectedLabelIds = currentState.selectedLabelIds - label.id,
                hasUnsavedChanges = true
            ),
            command = DeleteLabelCommand(label)
        )

    private fun moveLabel(currentState: FlowEditorState, event: FlowEvent.MoveLabel): FlowEventResult {
        val lbl = currentState.flow.labels.find { it.id == event.labelId } ?: return FlowEventResult(currentState)
        val isSelected = currentState.selectedLabelIds.contains(event.labelId)
        val labelsToMove = if (isSelected) currentState.selectedLabelIds else setOf(event.labelId)
        val groupsToMove = if (isSelected) currentState.selectedGroupIds else emptySet()
        val nodeIdsToMove = (if (isSelected) currentState.selectedNodeIds else emptySet()).toMutableSet()
        for (gId in groupsToMove) {
            currentState.flow.groups.find { it.id == gId }?.let { nodeIdsToMove.addAll(it.nodeIds) }
        }

        val rawNewLblPos = lbl.position + event.delta
        val newLblPos = if (event.snap) rawNewLblPos.snapToGrid() else rawNewLblPos
        val effectiveDelta = newLblPos - lbl.position

        val updatedLabels = currentState.flow.labels.map { l ->
            if (l.id in labelsToMove) {
                l.copy(position = applyDeltaWithOptionalSnap(l.position, effectiveDelta, event.snap))
            } else {
                l
            }
        }
        val updatedGroups = currentState.flow.groups.map { g ->
            if (g.id in groupsToMove) {
                g.copy(position = applyDeltaWithOptionalSnap(g.position, effectiveDelta, event.snap))
            } else {
                g
            }
        }
        val updatedNodes = currentState.flow.nodes.map { node ->
            if (node.id in nodeIdsToMove) {
                node.copyWithPosition(applyDeltaWithOptionalSnap(node.position, effectiveDelta, event.snap))
            } else {
                node
            }
        }

        return FlowEventResult(
            state = currentState.copy(
                flow = currentState.flow.copy(
                    labels = updatedLabels,
                    groups = updatedGroups,
                    nodes = updatedNodes
                ),
                hasUnsavedChanges = true
            ),
            command = MoveLabelCommand(event.labelId, lbl.position, newLblPos)
        )
    }

    private fun applyDeltaWithOptionalSnap(position: ModelOffset, delta: ModelOffset, snap: Boolean): ModelOffset =
        if (snap) (position + delta).snapToGrid() else position + delta
}
