package org.wip.plugintoolkit.features.flows.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isBackPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isForwardPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import org.wip.plugintoolkit.features.controls.model.PointerButton
import org.wip.plugintoolkit.features.controls.ui.LocalCanvasControlScheme
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import org.wip.plugintoolkit.features.colorpicker.utils.toHex
import kotlinx.serialization.json.JsonElement
import org.jetbrains.compose.resources.stringResource
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ParameterConditionEvaluator
import org.wip.plugintoolkit.api.ParameterRole
import org.wip.plugintoolkit.api.SemanticType
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.features.flows.model.InputPort
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.NodeSerializationUtils
import org.wip.plugintoolkit.features.flows.model.OutputPort
import org.wip.plugintoolkit.features.flows.model.PortConstraints
import org.wip.plugintoolkit.features.flows.ui.node.InputSectionType
import org.wip.plugintoolkit.features.flows.ui.node.NodeInputSection
import org.wip.plugintoolkit.features.flows.ui.node.NodeOutputSection
import org.wip.plugintoolkit.features.flows.model.ValidationError
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.node_hide_advanced_ports
import plugintoolkit.composeapp.generated.resources.node_parameters_section
import plugintoolkit.composeapp.generated.resources.node_show_advanced_ports

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun NodeComponent(
    node: Node,
    connectedInputPortIds: Set<String>,
    connectedOutputPortIds: Set<String> = emptySet(),
    inferredTypes: Map<Pair<Long, String>, DataType> = emptyMap(),
    inferredSemanticTypes: Map<Pair<Long, String>, List<SemanticType>> = emptyMap(),
    validationErrors: List<ValidationError> = emptyList(),
    providedSettings: Map<String, JsonElement> = emptyMap(),
    providedLocks: Map<String, Boolean> = emptyMap(),
    onMove: (Long, Offset, Boolean, Boolean) -> Unit, // id, delta, snap, showGhost
    onEndMove: (Long) -> Unit,
    onDelete: (Long) -> Unit,
    onExpand: (Long) -> Unit,
    onUpdateValue: (Long, String, Any?) -> Unit,
    onStartConnection: (Long, String, Boolean) -> Unit,
    onDragConnection: (Offset) -> Unit = {},
    onDropConnection: (isShiftPressed: Boolean) -> Unit = {},
    onPortPositioned: (Long, String, Boolean, LayoutCoordinates) -> Unit = { _, _, _, _ -> },
    onPortDisposed: (Long, String, Boolean) -> Unit = { _, _, _ -> },
    onPress: (Long, Boolean) -> Unit = { _, _ -> },
    onUpdateBoundaryNode: (Long, String, DataType, List<SemanticType>, PortConstraints?, Boolean, Boolean, Any?) -> Unit = { _, _, _, _, _, _, _, _ -> },
    onUpdateSystemNodeSettings: (Long, String, List<SemanticType>, String?, List<String>?) -> Unit = { _, _, _, _, _ -> },
    onUpdateInputPortDefault: (Long, String, Any?) -> Unit = { _, _, _ -> },
    onToggleCollapse: (Long) -> Unit = {},
    onToggleInputsCollapse: (Long) -> Unit = {},
    onToggleOutputsCollapse: (Long) -> Unit = {},
    highlightedPortId: String? = null,
    highlightedPortIds: Set<String> = emptySet(),
    highlightedPortColor: Color? = null,
    onHoverNode: (Long?) -> Unit = {},
    stateScale: Float,
    stateOffset: Offset,
    selectedNodeIds: Set<Long> = emptySet(),
    isReadOnly: Boolean = false,
    isReady: Boolean = true,
    onFocusLost: () -> Unit = {},
    isPaintToolActive: Boolean = false,
    isWashToolActive: Boolean = false,
    isShiftPressed: Boolean = false,
    isEyedropperActive: Boolean = false,
    onSampleColor: ((String) -> Unit)? = null,
    onPaintNode: ((Long, Boolean) -> Unit)? = null,
    onWashNode: ((Long) -> Unit)? = null,
    onRefreshNode: ((Long) -> Unit)? = null,
    onReplaceNode: ((Long) -> Unit)? = null,
    isDrawingConnection: Boolean = false,
    isNodeHovered: Boolean = false,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val controlScheme = LocalCanvasControlScheme.current
    var showDeleteConfirmation by remember { mutableStateOf(false) }
    var showEditBoundaryDialog by remember { mutableStateOf(false) }
    var showLoadSettingsDialog by remember { mutableStateOf(false) }
    var isCardHovered by remember { mutableStateOf(false) }
    val effectiveNodeHovered = isNodeHovered || isCardHovered
    var isCtrlPressedOnPress by remember { mutableStateOf(false) }

    val currentOnMove by rememberUpdatedState(onMove)
    val currentOnEndMove by rememberUpdatedState(onEndMove)
    val currentOnPress by rememberUpdatedState(onPress)

    var showColorPicker by remember { mutableStateOf(false) }
    var activeColorInputId by remember { mutableStateOf<String?>(null) }
    var inputLocationsCollapsed by remember(node.id) { mutableStateOf(node.isCollapsed) }
    var outputLocationsCollapsed by remember(node.id) { mutableStateOf(node.isCollapsed) }

    LaunchedEffect(node.isCollapsed) {
        inputLocationsCollapsed = node.isCollapsed
        outputLocationsCollapsed = node.isCollapsed
    }

    val currentParamElements = remember(node.inputs) {
        node.inputs.associate { input ->
            input.id to NodeSerializationUtils.anyToJsonElement(input.value ?: input.defaultValue)
        }
    }

    val hasAdvancedPorts = remember(node.inputs, node.outputs) {
        node.inputs.any { it.isAdvanced } || node.outputs.any { it.isAdvanced }
    }

    var showAdvancedPorts by remember(node.id) { mutableStateOf(false) }

    val inactiveConnectedPortIds = remember(
        node.inputs,
        node.outputs,
        currentParamElements,
        providedSettings,
        providedLocks,
        connectedInputPortIds,
        connectedOutputPortIds
    ) {
        val result = mutableSetOf<String>()
        for (input in node.inputs) {
            val isConnected = connectedInputPortIds.contains(input.id)
            val isActive = input.condition == null ||
                ParameterConditionEvaluator.isSatisfied(input.condition, currentParamElements, providedSettings, providedLocks)
            if (!isActive && isConnected) {
                result.add(input.id)
            }
        }
        for (output in node.outputs) {
            val isConnected = connectedOutputPortIds.contains(output.id)
            val isActive = output.condition == null ||
                ParameterConditionEvaluator.isSatisfied(output.condition, currentParamElements, providedSettings, providedLocks)
            if (!isActive && isConnected) {
                result.add(output.id)
            }
        }
        result
    }

    fun isInputPortVisible(input: InputPort): Boolean {
        val isConnected = connectedInputPortIds.contains(input.id)
        val isActive = input.condition == null ||
            ParameterConditionEvaluator.isSatisfied(input.condition, currentParamElements, providedSettings, providedLocks)
        return if (!isActive) {
            isConnected
        } else if (input.isAdvanced) {
            isConnected || showAdvancedPorts
        } else {
            true
        }
    }

    fun isOutputPortVisible(output: OutputPort): Boolean {
        val isConnected = connectedOutputPortIds.contains(output.id)
        val isActive = output.condition == null ||
            ParameterConditionEvaluator.isSatisfied(output.condition, currentParamElements, providedSettings, providedLocks)
        return if (!isActive) {
            isConnected
        } else if (output.isAdvanced) {
            isConnected || showAdvancedPorts
        } else {
            true
        }
    }

    val customNodeColor = remember(node.color) {
        val nColor = node.color
        if (!nColor.isNullOrBlank()) {
            org.wip.plugintoolkit.shared.components.plugin.inputs.parseColorString(nColor)
        } else null
    }

    val (headerColor, onHeaderColor) = if (customNodeColor != null) {
        Pair(customNodeColor, Color.White)
    } else when (node) {
        is Node.CapabilityNode -> {
            if (node.isBroken) {
                Pair(MaterialTheme.colorScheme.error, MaterialTheme.colorScheme.onError)
            } else if (!isReady) {
                Pair(MaterialTheme.colorScheme.tertiary, MaterialTheme.colorScheme.onTertiary)
            } else {
                Pair(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.onPrimary)
            }
        }

        is Node.SystemNode -> {
            if (node.systemAction.lowercase() == "error") {
                Pair(MaterialTheme.colorScheme.error, MaterialTheme.colorScheme.onError)
            } else {
                Pair(ToolkitTheme.colors.success, ToolkitTheme.colors.white)
            }
        }

        is Node.FlowInputNode -> Pair(MaterialTheme.colorScheme.tertiary, MaterialTheme.colorScheme.onTertiary)
        is Node.FlowOutputNode -> Pair(MaterialTheme.colorScheme.tertiary, MaterialTheme.colorScheme.onTertiary)
        is Node.SubFlowNode -> Pair(MaterialTheme.colorScheme.secondary, MaterialTheme.colorScheme.onSecondary)
    }

    val isSelected = remember(node.id, selectedNodeIds) { selectedNodeIds.contains(node.id) }
    val cardBorder = if (isSelected) {
        BorderStroke(ToolkitTheme.dimensions.progressIndicatorStroke, MaterialTheme.colorScheme.primary)
    } else {
        null
    }

    val effectiveHighlightedPortIds = remember(highlightedPortId, highlightedPortIds) {
        if (highlightedPortId != null) highlightedPortIds + highlightedPortId else highlightedPortIds
    }

    Box(
        modifier = modifier
            .width(ToolkitTheme.dimensions.nodeWidth)
            .testTag("node_card_${node.id}")
            .pointerInput(node.id, controlScheme) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.type == PointerEventType.Press) {
                            val button = PointerButton.fromButtons(
                                isPrimary = event.buttons.isPrimaryPressed,
                                isSecondary = event.buttons.isSecondaryPressed,
                                isTertiary = event.buttons.isTertiaryPressed,
                                isBack = event.buttons.isBackPressed,
                                isForward = event.buttons.isForwardPressed
                            ) ?: PointerButton.Primary
                            val km = event.keyboardModifiers
                            isCtrlPressedOnPress = controlScheme.isToggleSelectTriggered(
                                button = button,
                                ctrl = km.isCtrlPressed,
                                shift = km.isShiftPressed,
                                alt = km.isAltPressed,
                                meta = km.isMetaPressed
                            ) || km.isCtrlPressed
                        }
                    }
                }
            }
            .pointerInput(node.id) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        if (event.type == PointerEventType.Press) {
                            event.changes.forEach { it.consume() }
                        }
                    }
                }
            }
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .onPointerEvent(PointerEventType.Enter) {
                    isCardHovered = true
                    onHoverNode(node.id)
                }
                .onPointerEvent(PointerEventType.Exit) {
                    isCardHovered = false
                    onHoverNode(null)
                }
                .pointerInput(node.id, isPaintToolActive, isWashToolActive, isEyedropperActive, isShiftPressed) {
                    detectTapGestures(
                        onTap = {
                            if (isEyedropperActive && onSampleColor != null) {
                                val hex = node.color ?: headerColor.toHex(hexPrefix = true, includeAlpha = false)
                                onSampleColor(hex)
                            } else if (isPaintToolActive && onPaintNode != null) {
                                onPaintNode(node.id, isShiftPressed)
                            } else if (isWashToolActive && onWashNode != null) {
                                onWashNode(node.id)
                            }
                        },
                        onPress = {
                            if (!isEyedropperActive) {
                                currentOnPress(node.id, isCtrlPressedOnPress)
                            }
                        }
                    )
                },
            elevation = CardDefaults.cardElevation(defaultElevation = ToolkitTheme.spacing.small),
            shape = MaterialTheme.shapes.medium,
            border = cardBorder,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column {
                // Header
                NodeHeader(
                    node = node,
                    headerColor = headerColor,
                    onHeaderColor = onHeaderColor,
                    isReady = isReady,
                    isReadOnly = isReadOnly,
                    onPress = currentOnPress,
                    onMove = currentOnMove,
                    onEndMove = currentOnEndMove,
                    onExpand = onExpand,
                    onToggleCollapse = onToggleCollapse,
                    onDelete = onDelete,
                    onShowDeleteConfirmation = { showDeleteConfirmation = true },
                    onShowLoadSettings = { showLoadSettingsDialog = true },
                    onShowEditBoundary = { showEditBoundaryDialog = true },
                    onRefreshNode = onRefreshNode,
                    onReplaceNode = onReplaceNode,
                    isEyedropperActive = isEyedropperActive,
                    onSampleColor = onSampleColor,
                    isPaintToolActive = isPaintToolActive,
                    isWashToolActive = isWashToolActive,
                    onPaintNode = onPaintNode,
                    onWashNode = onWashNode,
                    isShiftPressed = isShiftPressed
                )

                // Body
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ToolkitTheme.spacing.mediumSmall),
                    verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.none)
                ) {
                    val capNode = node as? Node.CapabilityNode
                    val visibleOutputs = node.outputs.filter { output ->
                        capNode?.capability?.parameters?.get(output.id)?.role != ParameterRole.OUTPUT_LOCATION && isOutputPortVisible(output)
                    }
                    val parameters =
                        node.inputs.filter { input ->
                            val role = capNode?.capability?.parameters?.get(input.id)?.role
                            (role == null || role == ParameterRole.STANDARD) && isInputPortVisible(input)
                        }
                    val inputLocations =
                        node.inputs.filter { input ->
                            capNode?.capability?.parameters?.get(input.id)?.role == ParameterRole.INPUT_LOCATION && isInputPortVisible(input)
                        }
                    val outputLocations =
                        node.inputs.filter { input ->
                            capNode?.capability?.parameters?.get(input.id)?.role == ParameterRole.OUTPUT_LOCATION && isInputPortVisible(input)
                        }

                    val inputSections = listOf(
                        Triple(InputSectionType.PARAMETERS, stringResource(Res.string.node_parameters_section), parameters),
                        Triple(InputSectionType.INPUT_LOCATIONS, "Input Locations", inputLocations),
                        Triple(InputSectionType.OUTPUT_LOCATIONS, "Output Locations", outputLocations)
                    ).filter { it.third.isNotEmpty() }

                    inputSections.forEachIndexed { index, (sectionType, title, sectionInputs) ->
                        val isSectionCollapsed = when (sectionType) {
                            InputSectionType.INPUT_LOCATIONS -> inputLocationsCollapsed
                            InputSectionType.OUTPUT_LOCATIONS -> outputLocationsCollapsed
                            InputSectionType.PARAMETERS -> node.isInputsCollapsed
                        }

                        NodeInputSection(
                            sectionType = sectionType,
                            title = title,
                            inputs = sectionInputs,
                            isSectionCollapsed = isSectionCollapsed,
                            onToggleCollapse = {
                                when (sectionType) {
                                    InputSectionType.INPUT_LOCATIONS -> inputLocationsCollapsed = !inputLocationsCollapsed
                                    InputSectionType.OUTPUT_LOCATIONS -> outputLocationsCollapsed = !outputLocationsCollapsed
                                    InputSectionType.PARAMETERS -> onToggleInputsCollapse(node.id)
                                }
                            },
                            node = node,
                            headerColor = headerColor,
                            connectedInputPortIds = connectedInputPortIds,
                            inferredTypes = inferredTypes,
                            inferredSemanticTypes = inferredSemanticTypes,
                            validationErrors = validationErrors,
                            providedSettings = providedSettings,
                            providedLocks = providedLocks,
                            highlightedPortId = highlightedPortId,
                            highlightedPortIds = effectiveHighlightedPortIds,
                            highlightedPortColor = highlightedPortColor,
                            isReadOnly = isReadOnly,
                            onStartConnection = onStartConnection,
                            onDragConnection = onDragConnection,
                            onDropConnection = onDropConnection,
                            onPortPositioned = onPortPositioned,
                            onUpdateValue = onUpdateValue,
                            onFocusLost = onFocusLost,
                            onUpdateInputPortDefault = onUpdateInputPortDefault,
                            inactiveConnectedPortIds = inactiveConnectedPortIds,
                            onPortDisposed = onPortDisposed,
                            isDrawingConnection = isDrawingConnection,
                            isNodeHovered = effectiveNodeHovered,
                            onPress = { id -> currentOnPress(id, isCtrlPressedOnPress) }
                        )
                    }

                    // Outputs Section
                    NodeOutputSection(
                        outputs = visibleOutputs,
                        isOutputsCollapsed = node.isOutputsCollapsed,
                        onToggleOutputsCollapse = { onToggleOutputsCollapse(node.id) },
                        node = node,
                        headerColor = headerColor,
                        inferredTypes = inferredTypes,
                        inferredSemanticTypes = inferredSemanticTypes,
                        validationErrors = validationErrors,
                        highlightedPortId = highlightedPortId,
                        highlightedPortIds = effectiveHighlightedPortIds,
                        highlightedPortColor = highlightedPortColor,
                        isReadOnly = isReadOnly,
                        onStartConnection = onStartConnection,
                        onDragConnection = onDragConnection,
                        onDropConnection = onDropConnection,
                        onPortPositioned = onPortPositioned,
                        inactiveConnectedPortIds = inactiveConnectedPortIds,
                        onPortDisposed = onPortDisposed,
                        isDrawingConnection = isDrawingConnection,
                        isNodeHovered = effectiveNodeHovered
                    )

                    if (hasAdvancedPorts) {
                        HorizontalDivider(
                            modifier = Modifier.fillMaxWidth(),
                            thickness = ToolkitTheme.dimensions.borderThin,
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                        TextButton(
                            onClick = { showAdvancedPorts = !showAdvancedPorts },
                            modifier = Modifier.fillMaxWidth().height(ToolkitTheme.dimensions.segmentedButtonHeight)
                        ) {
                            Icon(
                                imageVector = if (showAdvancedPorts) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = null,
                                modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall)
                            )
                            Spacer(modifier = Modifier.width(ToolkitTheme.spacing.extraSmall))
                            Text(
                                text = if (showAdvancedPorts) {
                                    stringResource(Res.string.node_hide_advanced_ports)
                                } else {
                                    stringResource(Res.string.node_show_advanced_ports)
                                },
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }
            }
        }
    }

    NodeDialogs(
        node = node,
        inferredSemanticTypes = inferredSemanticTypes,
        showDeleteConfirmation = showDeleteConfirmation,
        onDismissDelete = { showDeleteConfirmation = false },
        onConfirmDelete = { onDelete(node.id); showDeleteConfirmation = false },
        showEditBoundaryDialog = showEditBoundaryDialog,
        onDismissEditBoundary = { showEditBoundaryDialog = false },
        onUpdateBoundaryNode = onUpdateBoundaryNode,
        showColorPicker = showColorPicker,
        activeColorInputId = activeColorInputId,
        onDismissColorPicker = { showColorPicker = false; activeColorInputId = null },
        onUpdateValue = onUpdateValue,
        showLoadSettingsDialog = showLoadSettingsDialog,
        onDismissLoadSettings = { showLoadSettingsDialog = false },
        onUpdateSystemNodeSettings = onUpdateSystemNodeSettings,
        onUpdateInputPortDefault = onUpdateInputPortDefault
    )
}
