package org.wip.plugintoolkit.features.flows.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ClearAll
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.layout.ListDetailPaneScaffoldRole
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.SemanticType
import org.wip.plugintoolkit.api.format
import org.wip.plugintoolkit.core.model.localized
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.core.utils.PlatformVerticalScrollbar
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.viewmodel.FlowViewModel
import org.wip.plugintoolkit.features.flows.viewmodel.extractActiveCapabilityNames
import org.wip.plugintoolkit.features.navigation.model.Screen
import org.wip.plugintoolkit.features.job.logic.TimeEstimationService
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.job.viewmodel.JobPredictedDurationTracker
import org.wip.plugintoolkit.features.job.viewmodel.JobViewModel
import org.wip.plugintoolkit.features.plugin.utils.SettingsUtils
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.shared.components.AdaptiveBackNavigationButton
import org.wip.plugintoolkit.shared.components.ToolkitAdaptiveListDetailWorkspace
import org.wip.plugintoolkit.shared.components.ToolkitEmptyState
import org.wip.plugintoolkit.shared.components.ToolkitTextField
import org.wip.plugintoolkit.shared.components.ToolkitTooltipBox
import org.wip.plugintoolkit.shared.components.plugin.DynamicParameterInput
import org.wip.plugintoolkit.shared.components.plugin.JobResultCard
import org.wip.plugintoolkit.shared.components.plugin.PreRunEstimateBanner
import org.wip.plugintoolkit.shared.components.plugin.rememberDebouncedFlowEstimate
import org.wip.plugintoolkit.shared.components.sidebar.SidebarElement
import org.wip.plugintoolkit.shared.components.sidebar.SidebarSection
import org.wip.plugintoolkit.shared.components.sidebar.SidebarSectionData
import org.wip.plugintoolkit.shared.components.sidebar.ToolkitFloatingSidebar
import org.wip.plugintoolkit.shared.components.sidebar.ToolkitFloatingSidebarScaffold
import org.wip.plugintoolkit.features.navigation.LocalGlobalRouter
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.action_clear
import plugintoolkit.composeapp.generated.resources.action_edit
import plugintoolkit.composeapp.generated.resources.flow_collected_automatically
import plugintoolkit.composeapp.generated.resources.flow_execute_button
import plugintoolkit.composeapp.generated.resources.flow_restart_button
import plugintoolkit.composeapp.generated.resources.flow_resume_button
import plugintoolkit.composeapp.generated.resources.flow_pause_button
import plugintoolkit.composeapp.generated.resources.flow_clear_history
import plugintoolkit.composeapp.generated.resources.flow_fill_required_parameters
import plugintoolkit.composeapp.generated.resources.flow_history_title
import plugintoolkit.composeapp.generated.resources.flow_no_history
import plugintoolkit.composeapp.generated.resources.flow_outputs_title
import plugintoolkit.composeapp.generated.resources.flow_run_description
import plugintoolkit.composeapp.generated.resources.flow_run_title
import plugintoolkit.composeapp.generated.resources.flow_search_placeholder
import plugintoolkit.composeapp.generated.resources.flow_select_hint
import plugintoolkit.composeapp.generated.resources.flow_select_title
import plugintoolkit.composeapp.generated.resources.action_set_as_default
import plugintoolkit.composeapp.generated.resources.action_reset_to_default
import plugintoolkit.composeapp.generated.resources.flow_reprocess_failed
import plugintoolkit.composeapp.generated.resources.flow_max_concurrent_executions
import plugintoolkit.composeapp.generated.resources.setting_max_concurrent_executions_unlimited

data class FlowParameter(
    val nodeId: Long,
    val type: ParameterType,
    val label: String,
    val portId: String,
    val dataType: DataType,
    val defaultValue: String,
    val semanticTypes: List<SemanticType> = emptyList(),
    val role: org.wip.plugintoolkit.api.ParameterRole = org.wip.plugintoolkit.api.ParameterRole.STANDARD,
    val pluginId: String = "",
    val isRequired: Boolean = true,
    val constraints: org.wip.plugintoolkit.api.ParameterConstraints? = null,
    val customExtensions: List<String>? = null
)

enum class ParameterType {
    INPUT, LOAD, SAVE, OUTPUT
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3AdaptiveApi::class)
@Composable
fun FlowRunnerView(
    viewModel: FlowViewModel,
    initialFlowName: String? = null,
    onEditFlow: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val router = LocalGlobalRouter.current
    val scope = rememberCoroutineScope()
    var searchQuery by remember { mutableStateOf("") }
    val searchFocusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(50)
        runCatching { searchFocusRequester.requestFocus() }
    }

    val state by viewModel.state.collectAsState()
    val jobViewModel: JobViewModel = koinInject()
    val timeEstimationService: TimeEstimationService = koinInject()
    val settingsRepository: SettingsRepository = koinInject()
    val predictedDurationTracker: JobPredictedDurationTracker = koinInject()
    val predictedTotals by predictedDurationTracker.predictions.collectAsState()
    val allJobs by jobViewModel.jobs.collectAsState(emptyList())
    val endedJobs by jobViewModel.endedJobs.collectAsState(emptyList())
    val pluginManager: org.wip.plugintoolkit.features.plugin.logic.PluginManager = koinInject()
    val pluginLocksState by pluginManager.pluginLocksState.collectAsState()
    val pluginSettingsState by pluginManager.pluginSettingsState.collectAsState()
    val loadedPlugins by pluginManager.loadedPlugins.collectAsState()
    val providedLocks = remember(pluginLocksState) {
        pluginLocksState.values.fold(emptyMap<String, Boolean>()) { acc, map -> acc + map }
    }

    val vmActiveCapabilities by viewModel.activeCapabilities.collectAsState()
    val activeCapabilities = remember(vmActiveCapabilities, loadedPlugins) {
        if (vmActiveCapabilities.isNotEmpty()) {
            vmActiveCapabilities
        } else {
            extractActiveCapabilityNames(loadedPlugins.mapNotNull { pkg -> pluginManager.getManifest(pkg) })
        }
    }

    val capabilityPluginIds = remember(state.flows) {
        state.flows
            .flatMap { it.nodes }
            .mapNotNull { (it as? Node.CapabilityNode)?.pluginInfo?.id }
            .distinct()
    }
    LaunchedEffect(capabilityPluginIds) {
        val missingIds = capabilityPluginIds.filter { it !in pluginManager.pluginSettingsState.value }
        if (missingIds.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                missingIds.forEach { pluginId ->
                    pluginManager.loadPluginSettings(pluginId)
                }
            }
        }
    }

    val executableFlows = remember(state.flows, activeCapabilities, pluginLocksState, pluginSettingsState) {
        state.flows.filter { flow ->
            val settingsMap = flow.nodes.filterIsInstance<Node.CapabilityNode>().associate {
                it.id to (pluginSettingsState[it.pluginInfo.id]?.settings ?: emptyMap())
            }
            val locksMap = flow.nodes.filterIsInstance<Node.CapabilityNode>().associate {
                it.id to (pluginLocksState[it.pluginInfo.id] ?: providedLocks)
            }
            !flow.isBroken(activeCapabilities, settingsMap, locksMap)
        }
    }

    // Using a simple selection for flows to run
    var selectedFlowToRun by remember { 
        mutableStateOf(
            if (initialFlowName != null) executableFlows.find { it.name == initialFlowName } ?: executableFlows.firstOrNull()
            else executableFlows.firstOrNull()
        ) 
    }

    LaunchedEffect(Unit) {
        // flows are reloaded automatically via flowRepository
    }

    LaunchedEffect(executableFlows) {
        selectedFlowToRun =
            if (selectedFlowToRun == null || !executableFlows.any { it.name == selectedFlowToRun?.name }) {
                executableFlows.firstOrNull()
            } else {
                executableFlows.find { it.name == selectedFlowToRun?.name }
            }
    }

    val filteredFlows = remember(executableFlows, searchQuery) {
        if (searchQuery.isBlank()) executableFlows
        else executableFlows.filter { it.name.contains(searchQuery, ignoreCase = true) }
    }

    val flowElements = filteredFlows.map { flow ->
        SidebarElement(
            id = flow,
            icon = Icons.Default.PlayArrow,
            title = flow.name.localized
        )
    }
    val flowSection = remember(flowElements) {
        SidebarSectionData(title = null, elements = flowElements)
    }

    ToolkitAdaptiveListDetailWorkspace<String>(
        modifier = modifier
            .fillMaxSize()
            .onPreviewKeyEvent { event ->
                if (event.isCtrlPressed && event.key == Key.F && event.type == KeyEventType.KeyDown) {
                    searchFocusRequester.requestFocus()
                    true
                } else false
            },
        listPane = { navigator ->
            ToolkitFloatingSidebar(
                navigationKey = Unit,
                animateNavigation = false,
                modifier = Modifier.fillMaxSize()
            ) {
                ToolkitFloatingSidebarScaffold(
                    title = stringResource(Res.string.flow_select_title),
                    headerExtraContent = {
                        ToolkitTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = ToolkitTheme.spacing.medium)
                                .focusRequester(searchFocusRequester),
                            placeholder = {
                                Text(
                                    stringResource(Res.string.flow_search_placeholder),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.Search,
                                    contentDescription = stringResource(Res.string.flow_search_placeholder),
                                    modifier = Modifier.size(ToolkitTheme.dimensions.iconMediumSmall)
                                )
                            },
                            trailingIcon = if (searchQuery.isNotEmpty()) {
                                {
                                    val clearLabel = stringResource(Res.string.action_clear)
                                    ToolkitTooltipBox(tooltip = clearLabel) {
                                        IconButton(onClick = { searchQuery = "" }) {
                                            Icon(
                                                Icons.Default.Close,
                                                contentDescription = clearLabel,
                                                modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall)
                                            )
                                        }
                                    }
                                }
                            } else null,
                            singleLine = true
                        )
                    }
                ) {
                    val sidebarScroll = rememberScrollState()
                    val sidebarScrollbarReserve = if (sidebarScroll.maxValue > 0) {
                        ToolkitTheme.dimensions.sduiScrollbarEndPadding
                    } else {
                        ToolkitTheme.spacing.none
                    }
                    Box(modifier = Modifier.fillMaxSize()) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(sidebarScroll)
                                .padding(end = sidebarScrollbarReserve)
                        ) {
                            SidebarSection(
                                section = flowSection,
                                currentSelection = selectedFlowToRun,
                                onItemSelected = { flow ->
                                    selectedFlowToRun = flow
                                    if (flow != null) {
                                        scope.launch {
                                            navigator.navigateTo(ListDetailPaneScaffoldRole.Detail, flow.name)
                                        }
                                    }
                                }
                            )
                        }
                        if (sidebarScroll.maxValue > 0) {
                            PlatformVerticalScrollbar(
                                scrollState = sidebarScroll,
                                modifier = Modifier
                                    .align(Alignment.CenterEnd)
                                    .fillMaxHeight()
                            )
                        }
                    }
                }
            }
        },
        detailPane = { navigator ->
            val currentFlow = selectedFlowToRun
            if (currentFlow == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    ToolkitEmptyState(
                        title = stringResource(Res.string.flow_select_hint),
                        icon = Icons.Default.PlayArrow
                    )
                }
            } else {
                val mainScrollState = rememberScrollState()
                val mainScrollbarReserve = if (mainScrollState.maxValue > 0) {
                    ToolkitTheme.dimensions.sduiScrollbarEndPadding
                } else {
                    ToolkitTheme.spacing.none
                }
                Box(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(mainScrollState)
                            .padding(
                                start = ToolkitTheme.spacing.large,
                                top = ToolkitTheme.spacing.large,
                                bottom = ToolkitTheme.spacing.large,
                                end = ToolkitTheme.spacing.large + mainScrollbarReserve
                            )
                    ) {
                        if (navigator.canNavigateBack()) {
                            Box(modifier = Modifier.padding(bottom = ToolkitTheme.spacing.small)) {
                                AdaptiveBackNavigationButton(
                                    onClick = { scope.launch { navigator.navigateBack() } }
                                )
                            }
                        }
                // Parse parameters
                val flowParameters = remember(currentFlow) {
                    currentFlow.nodes.flatMap { node ->
                        when (node) {
                            is Node.FlowInputNode -> {
                                val outPort = node.outputs.firstOrNull()
                                if (outPort != null) {
                                    val inferredType =
                                        currentFlow.getInferredDataTypeForOutput(node.id, outPort.id, outPort.dataType)

                                    val connection =
                                        currentFlow.connections.find { it.sourceNodeId == node.id && it.sourcePortId == outPort.id }
                                    val targetNode = currentFlow.nodes.find { it.id == connection?.targetNodeId }

                                    val inferredSemanticTypes = outPort.semanticTypes.ifEmpty {
                                        val targetPort = targetNode?.inputs?.find { it.id == connection?.targetPortId }
                                        targetPort?.semanticTypes ?: emptyList()
                                    }

                                    val paramPluginId = (targetNode as? Node.CapabilityNode)?.pluginInfo?.id ?: ""

                                    val mappedConstraints = node.constraints?.let { c ->
                                        org.wip.plugintoolkit.api.ParameterConstraints(
                                            minValue = c.min,
                                            maxValue = c.max,
                                            regex = c.regex
                                        )
                                    }

                                    val flowDefault = currentFlow.defaultValues["${node.id}_${outPort.id}"]
                                        ?: currentFlow.defaultValues["${node.id}"]
                                    val resolvedDefault = flowDefault?.let { SettingsUtils.jsonToString(it, inferredType) }
                                        ?: node.defaultValue?.let {
                                            if (it is kotlinx.serialization.json.JsonElement) SettingsUtils.jsonToString(it, inferredType) else it.toString()
                                        }
                                        ?: SettingsUtils.resolveEffectiveValue("", null, inferredType)

                                    listOf(
                                        FlowParameter(
                                            nodeId = node.id,
                                            type = ParameterType.INPUT,
                                            label = outPort.name.replaceFirstChar { it.uppercase() },
                                            portId = outPort.id,
                                            dataType = inferredType,
                                            defaultValue = resolvedDefault,
                                            semanticTypes = inferredSemanticTypes,
                                            pluginId = paramPluginId,
                                            isRequired = node.isRequired,
                                            constraints = mappedConstraints
                                        )
                                    )
                                } else emptyList()
                            }

                            is Node.SystemNode -> {
                                when (node.systemAction.lowercase()) {
                                    "load" -> {
                                        val filePort = node.inputs.find { it.id == "file_path" }
                                        if (filePort != null) {
                                            val isConnected =
                                                currentFlow.connections.any { it.targetNodeId == node.id && it.targetPortId == filePort.id }
                                            if (!isConnected) {
                                                val flowDefault = currentFlow.defaultValues["${node.id}_${filePort.id}"]
                                                val resolvedDefault = flowDefault?.let { SettingsUtils.jsonToString(it, filePort.dataType) }
                                                    ?: filePort.value as? String
                                                    ?: filePort.defaultValue as? String
                                                    ?: "output.txt"
                                                listOf(
                                                    FlowParameter(
                                                        nodeId = node.id,
                                                        type = ParameterType.LOAD,
                                                        label = "${node.title} -> File Path",
                                                        portId = filePort.id,
                                                        dataType = filePort.dataType,
                                                        defaultValue = resolvedDefault,
                                                        semanticTypes = filePort.semanticTypes.ifEmpty {
                                                            org.wip.plugintoolkit.api.parseSemanticTypes(
                                                                "path/file"
                                                            )
                                                        },
                                                        role = org.wip.plugintoolkit.api.ParameterRole.INPUT_LOCATION,
                                                        customExtensions = filePort.constraints?.extensions
                                                    )
                                                )
                                            } else emptyList()
                                        } else emptyList()
                                    }

                                    "save" -> {
                                        val filePort = node.inputs.find { it.id == "file_path" }
                                        if (filePort != null) {
                                            val isConnected =
                                                currentFlow.connections.any { it.targetNodeId == node.id && it.targetPortId == filePort.id }
                                            if (!isConnected) {
                                                val flowDefault = currentFlow.defaultValues["${node.id}_${filePort.id}"]
                                                val resolvedDefault = flowDefault?.let { SettingsUtils.jsonToString(it, filePort.dataType) }
                                                    ?: filePort.value as? String
                                                    ?: filePort.defaultValue as? String
                                                    ?: "output.txt"
                                                listOf(
                                                    FlowParameter(
                                                        nodeId = node.id,
                                                        type = ParameterType.SAVE,
                                                        label = "${node.title} -> File Path",
                                                        portId = filePort.id,
                                                        dataType = filePort.dataType,
                                                        defaultValue = resolvedDefault,
                                                        semanticTypes = filePort.semanticTypes.ifEmpty {
                                                            org.wip.plugintoolkit.api.parseSemanticTypes(
                                                                "file"
                                                            )
                                                        },
                                                        role = org.wip.plugintoolkit.api.ParameterRole.OUTPUT_LOCATION
                                                    )
                                                )
                                            } else emptyList()
                                        } else emptyList()
                                    }

                                    "save_file", "save_folder" -> {
                                        val destPort = node.inputs.find { it.id == "destination_folder" }
                                        if (destPort != null) {
                                            val isConnected =
                                                currentFlow.connections.any { it.targetNodeId == node.id && it.targetPortId == destPort.id }
                                            if (!isConnected) {
                                                val flowDefault = currentFlow.defaultValues["${node.id}_${destPort.id}"]
                                                val resolvedDefault = flowDefault?.let { SettingsUtils.jsonToString(it, destPort.dataType) }
                                                    ?: destPort.value as? String
                                                    ?: destPort.defaultValue as? String
                                                    ?: ""
                                                listOf(
                                                    FlowParameter(
                                                        nodeId = node.id,
                                                        type = ParameterType.SAVE,
                                                        label = "${node.title} -> Destination Folder",
                                                        portId = destPort.id,
                                                        dataType = destPort.dataType,
                                                        defaultValue = resolvedDefault,
                                                        semanticTypes = destPort.semanticTypes.ifEmpty {
                                                            org.wip.plugintoolkit.api.parseSemanticTypes(
                                                                "path"
                                                            )
                                                        },
                                                        role = org.wip.plugintoolkit.api.ParameterRole.OUTPUT_LOCATION
                                                    )
                                                )
                                            } else emptyList()
                                        } else emptyList()
                                    }

                                    else -> emptyList()
                                }
                            }

                            is Node.FlowOutputNode -> {
                                val inPort = node.inputs.firstOrNull()
                                if (inPort != null) {
                                    val inferredType =
                                        currentFlow.getInferredDataTypeForInput(node.id, inPort.id, inPort.dataType)

                                    val inferredSemanticTypes = inPort.semanticTypes.ifEmpty {
                                        val connection =
                                            currentFlow.connections.find { it.targetNodeId == node.id && it.targetPortId == inPort.id }
                                        val sourceNode = currentFlow.nodes.find { it.id == connection?.sourceNodeId }
                                        val sourcePort = sourceNode?.outputs?.find { it.id == connection?.sourcePortId }
                                        sourcePort?.semanticTypes ?: emptyList()
                                    }

                                    listOf(
                                        FlowParameter(
                                            nodeId = node.id,
                                            type = ParameterType.OUTPUT,
                                            label = inPort.name.replaceFirstChar { it.uppercase() },
                                            portId = inPort.id,
                                            dataType = inferredType,
                                            defaultValue = "",
                                            semanticTypes = inferredSemanticTypes
                                        )
                                    )
                                } else emptyList()
                            }

                            else -> emptyList()
                        }
                    }
                }

                // Maintain local state for input values (excluding OUTPUT)
                val parameterValues = remember(currentFlow, flowParameters) {
                    val map = mutableStateMapOf<String, String>()
                    flowParameters.forEach { param ->
                        if (param.type != ParameterType.OUTPUT) {
                            val eff = SettingsUtils.resolveEffectiveValue(param.defaultValue, null, param.dataType)
                            map["${param.nodeId}_${param.portId}"] = eff
                        }
                    }
                    map
                }

                // Filter parameters: SAVE nodes are classified as outputs!
                val baseInputs = flowParameters.filter { it.type != ParameterType.OUTPUT }
                val outputs = flowParameters.filter { it.type == ParameterType.OUTPUT }.toMutableList()

                val inputs = baseInputs.toMutableList()
                if (viewModel.saveResults && outputs.isNotEmpty()) {
                    val outputFileParam = FlowParameter(
                        nodeId = -1L,
                        type = ParameterType.SAVE,
                        label = "_outputFile",
                        portId = "flow_output_file",
                        dataType = DataType.Primitive(org.wip.plugintoolkit.api.PrimitiveType.STRING),
                        defaultValue = "",
                        semanticTypes = org.wip.plugintoolkit.api.parseSemanticTypes("file"),
                        role = org.wip.plugintoolkit.api.ParameterRole.OUTPUT_LOCATION
                    )
                    inputs.add(outputFileParam)
                }

                // Runner Card (Unified Component)
                val executionParameters = inputs.map { param ->
                    val metadata = remember(param) {
                        org.wip.plugintoolkit.api.ParameterMetadata(
                            defaultValue = JsonPrimitive(param.defaultValue),
                            description = "",
                            type = param.dataType,
                            required = param.isRequired,
                            semanticTypes = param.semanticTypes,
                            role = param.role,
                            constraints = param.constraints
                        )
                    }
                    org.wip.plugintoolkit.shared.components.plugin.ExecutionParameter(
                        name = param.label,
                        value = parameterValues["${param.nodeId}_${param.portId}"] ?: param.defaultValue,
                        metadata = metadata,
                        onValueChange = { newValue ->
                            parameterValues["${param.nodeId}_${param.portId}"] = newValue
                        },
                        pluginId = param.pluginId,
                        customExtensions = param.customExtensions
                    )
                }

                val providedSettings = remember(currentFlow, pluginSettingsState) {
                    val pluginIds = currentFlow.nodes.filterIsInstance<Node.CapabilityNode>().map { it.pluginInfo.id }.distinct()
                    val merged = mutableMapOf<String, kotlinx.serialization.json.JsonElement>()
                    pluginIds.forEach { pkg ->
                        val store = pluginSettingsState[pkg]
                        if (store != null) {
                            merged.putAll(store.settings)
                            merged.putAll(store.globalParams)
                        }
                    }
                    merged
                }

                org.wip.plugintoolkit.shared.components.plugin.ExecutionParametersCard(
                    title = stringResource(Res.string.flow_run_title, currentFlow.name),
                    icon = Icons.Default.PlayArrow,
                    description = stringResource(Res.string.flow_run_description),
                    fileAccess = currentFlow.getFileAccess(),
                    isDestructive = currentFlow.isDestructive(),
                    saveResults = viewModel.saveResults,
                    onSaveResultsChange = { viewModel.saveResults = it },
                    parameters = executionParameters,
                    providedSettings = providedSettings,
                    providedLocks = providedLocks
                )


                // Expected Outputs (including SAVE node outputs)
                if (outputs.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(ToolkitTheme.spacing.large))
                    Text(
                        text = stringResource(Res.string.flow_outputs_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(
                            start = ToolkitTheme.spacing.extraSmall,
                            bottom = ToolkitTheme.spacing.small
                        )
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.small)) {
                        outputs.forEach { param ->
                            if (param.type == ParameterType.SAVE) {
                                val metadata = remember(param) {
                                    org.wip.plugintoolkit.api.ParameterMetadata(
                                        defaultValue = JsonPrimitive(param.defaultValue),
                                        description = "Target path to save flow results",
                                        type = param.dataType,
                                        required = true,
                                        semanticTypes = param.semanticTypes
                                    )
                                }
                                var value by remember(param) {
                                    mutableStateOf(
                                        parameterValues["${param.nodeId}_${param.portId}"] ?: param.defaultValue
                                    )
                                }

                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    shape = ToolkitTheme.shapes.large
                                ) {
                                    Box(modifier = Modifier.padding(ToolkitTheme.spacing.medium)) {
                                        DynamicParameterInput(
                                            name = param.label,
                                            metadata = metadata,
                                            value = value,
                                            onValueChange = { newValue ->
                                                value = newValue
                                                parameterValues["${param.nodeId}_${param.portId}"] = newValue
                                            }
                                        )
                                    }
                                }
                            } else {
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    shape = ToolkitTheme.shapes.large
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(ToolkitTheme.spacing.medium),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            "${param.label} (${param.dataType.format()})",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        Text(
                                            stringResource(Res.string.flow_collected_automatically),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(ToolkitTheme.spacing.large))

                // Validate all flow parameters
                val isFlowValid = remember(parameterValues.toMap(), flowParameters) {
                    val allParams = flowParameters.filter { it.type != ParameterType.OUTPUT }
                    allParams.all { param ->
                        val value = parameterValues["${param.nodeId}_${param.portId}"] ?: param.defaultValue
                        val effective = SettingsUtils.resolveEffectiveValue(value, null, param.dataType)
                        val error = SettingsUtils.validateParameter(
                            value = effective,
                            isRequired = param.isRequired,
                            type = param.dataType,
                            constraints = param.constraints
                        )
                        error == null
                    }
                }

                val isFlowLocked = remember(currentFlow.name, state.flows, allJobs) {
                    viewModel.isFlowLocked(currentFlow.name)
                }

                val preRunEstimate = rememberDebouncedFlowEstimate(
                    flow = currentFlow,
                    flowParameters = flowParameters,
                    parameterValues = parameterValues.toMap(),
                    timeEstimationService = timeEstimationService,
                    settingsRepository = settingsRepository
                )

                if (preRunEstimate != null && preRunEstimate.hasEstimate) {
                    PreRunEstimateBanner(
                        estimate = preRunEstimate,
                        modifier = Modifier.padding(bottom = ToolkitTheme.spacing.medium)
                    )
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.small),
                    verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.small)
                ) {
                    FilledTonalButton(
                        onClick = { viewModel.saveFlowDefaults(currentFlow, parameterValues.toMap()) },
                        enabled = !isFlowLocked,
                        shape = ToolkitTheme.shapes.large
                    ) {
                        Icon(
                            Icons.Default.Bookmark,
                            contentDescription = null,
                            modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall)
                        )
                        Spacer(modifier = Modifier.width(ToolkitTheme.spacing.small))
                        Text(
                            text = stringResource(Res.string.action_set_as_default),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    FilledTonalButton(
                        onClick = {
                            flowParameters.forEach { param ->
                                if (param.type != ParameterType.OUTPUT) {
                                    parameterValues["${param.nodeId}_${param.portId}"] = param.defaultValue
                                }
                            }
                        },
                        enabled = currentFlow.defaultValues.isNotEmpty(),
                        shape = ToolkitTheme.shapes.large
                    ) {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall)
                        )
                        Spacer(modifier = Modifier.width(ToolkitTheme.spacing.small))
                        Text(
                            text = stringResource(Res.string.action_reset_to_default),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    FilledTonalButton(
                        onClick = {
                            if (onEditFlow != null) {
                                onEditFlow(currentFlow.name)
                            } else {
                                router.navigateTo(Screen.FlowEditor(currentFlow.name))
                            }
                        },
                        shape = ToolkitTheme.shapes.large
                    ) {
                        Icon(
                            Icons.Default.Edit,
                            contentDescription = null,
                            modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall)
                        )
                        Spacer(modifier = Modifier.width(ToolkitTheme.spacing.small))
                        Text(
                            text = stringResource(Res.string.action_edit),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Button(
                        onClick = { viewModel.executeFlow(currentFlow, parameterValues.toMap()) },
                        modifier = Modifier.widthIn(min = ToolkitTheme.dimensions.genericInputWidthLarge),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                        shape = ToolkitTheme.shapes.large,
                        enabled = isFlowValid
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null)
                        Spacer(modifier = Modifier.width(ToolkitTheme.spacing.small))
                        Text(
                            text = stringResource(Res.string.flow_execute_button),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (!isFlowValid) {
                    Text(
                        text = stringResource(Res.string.flow_fill_required_parameters),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = ToolkitTheme.spacing.extraSmall)
                    )
                }

                Spacer(modifier = Modifier.height(ToolkitTheme.spacing.large))

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = ToolkitTheme.shapes.large
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(ToolkitTheme.spacing.medium),
                        horizontalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.medium),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            modifier = Modifier.size(ToolkitTheme.dimensions.settingsIconContainerSize),
                            shape = ToolkitTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Default.Tune,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(ToolkitTheme.dimensions.settingsIconSize)
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(Res.string.flow_max_concurrent_executions),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = stringResource(Res.string.setting_max_concurrent_executions_unlimited),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        ToolkitTextField(
                            value = currentFlow.maxConcurrentExecutions?.toString() ?: "",
                            onValueChange = { input ->
                                val num = input.filter { it.isDigit() }.toIntOrNull()
                                viewModel.updateFlowMaxConcurrency(currentFlow.name, num)
                            },
                            modifier = Modifier.width(ToolkitTheme.dimensions.genericInputWidth),
                            placeholder = { Text("∞", style = MaterialTheme.typography.bodySmall) },
                            singleLine = true
                        )
                    }
                }

                Spacer(modifier = Modifier.height(ToolkitTheme.spacing.large))

                // Real Execution History
                val flowJobs = remember(allJobs, endedJobs, currentFlow) {
                    (allJobs + endedJobs)
                        .filter { it.type == JobType.Flow && it.capabilityName == currentFlow.name }
                        .distinctBy { it.id }
                        .sortedByDescending { it.enqueuedAt }
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = ToolkitTheme.spacing.medium),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(Res.string.flow_history_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )

                    if (flowJobs.any { it.status == JobStatus.Completed || it.status == JobStatus.Failed || it.status == JobStatus.Cancelled }) {
                        TextButton(onClick = {
                            flowJobs.forEach { job ->
                                if (job.status == JobStatus.Completed || job.status == JobStatus.Failed || job.status == JobStatus.Cancelled) {
                                    jobViewModel.clearEndedJob(job.id)
                                }
                            }
                        }) {
                            Icon(Icons.Default.ClearAll, contentDescription = null)
                            Spacer(modifier = Modifier.width(ToolkitTheme.spacing.extraSmall))
                            Text(stringResource(Res.string.flow_clear_history))
                        }
                    }
                }

                if (flowJobs.isEmpty()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = ToolkitTheme.shapes.large
                    ) {
                        Text(
                            text = stringResource(Res.string.flow_no_history),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(ToolkitTheme.spacing.medium)
                        )
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.medium)) {
                        flowJobs.forEach { job ->
                            val progressState = jobViewModel.jobProgress.collectAsState()
                            val progress = progressState.value[job.id] ?: org.wip.plugintoolkit.features.job.model.JobProgress()

                            val allLogs by jobViewModel.jobLogs.collectAsState()
                            val logs = allLogs[job.id] ?: emptyList()

                            JobResultCard(
                                job = job,
                                progress = progress,
                                logs = logs,
                                onDelete = {
                                    if (job.status == JobStatus.Completed || job.status == JobStatus.Failed || job.status == JobStatus.Cancelled) {
                                        jobViewModel.clearEndedJob(job.id)
                                    } else {
                                        jobViewModel.cancelJob(job.id, force = true)
                                    }
                                },
                                onPause = if (job.status == JobStatus.Running) { { jobViewModel.pauseJob(job.id) } } else null,
                                onResume = if (job.status == JobStatus.Paused || (job.status == JobStatus.Failed && job.resumeState != null)) {
                                    { jobViewModel.resumeJob(job.id) }
                                } else null,
                                onRestart = { jobViewModel.restartJob(job.id) },
                                onCancel = { force -> jobViewModel.cancelJob(job.id, force) },
                                onClear = if (job.status == JobStatus.Completed || job.status == JobStatus.Failed || job.status == JobStatus.Cancelled) {
                                    { jobViewModel.clearEndedJob(job.id) }
                                } else null,
                                predictedTotalMs = predictedTotals[job.id]
                            )
                            Spacer(modifier = Modifier.height(ToolkitTheme.spacing.medium))
                        }
                    }
                }
                    }
                    if (mainScrollState.maxValue > 0) {
                        PlatformVerticalScrollbar(
                            scrollState = mainScrollState,
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .fillMaxHeight()
                        )
                    }
                }
            }
        }
    )
}
