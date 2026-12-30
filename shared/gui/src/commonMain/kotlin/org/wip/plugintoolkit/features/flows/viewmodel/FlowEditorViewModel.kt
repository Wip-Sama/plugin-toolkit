package org.wip.plugintoolkit.features.flows.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.features.flows.history.FlowHistoryManager
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.logic.PluginRegistry
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository

class FlowEditorViewModel(
    val initialFlowName: String = "",
    val flowRepository: FlowRepository,
    @Suppress("unused") private val settingsPersistence: SettingsPersistence? = null,
    private val notificationService: NotificationService? = null,
    private val pluginRegistry: PluginRegistry? = null,
    private val activeFlowEditorTracker: ActiveFlowEditorTracker? = null,
    private val settingsRepository: SettingsRepository? = null,
    private val jobManager: JobManager? = null,
    val clipboardService: FlowClipboardService = InMemoryFlowClipboardService(),
    val nodeManager: FlowNodeManager = FlowNodeManager(),
    connectionManager: FlowConnectionManager? = null,
    private val pluginManager: PluginManager? = null
) : ViewModel() {

    private val tracker: ActiveFlowEditorTracker = activeFlowEditorTracker ?: ActiveFlowEditorTracker()

    private val connectionManager: FlowConnectionManager = connectionManager ?: FlowConnectionManager(
        notificationService = notificationService,
        viewModelScope = viewModelScope
    )

    private val canvasDelegate = FlowCanvasInteractionDelegate(
        nodeManager = nodeManager,
        clipboardService = clipboardService,
        settingsRepository = settingsRepository,
        notificationService = notificationService
    )

    private val elementsDelegate = FlowBoardElementsDelegate(
        nodeManager = nodeManager,
        flowRepository = flowRepository,
        notificationService = notificationService
    )

    private val wireDelegate = FlowWireRoutingDelegate(
        connectionManager = this.connectionManager,
        notificationService = notificationService
    )

    private val persistenceDelegate = FlowPersistenceDelegate(
        flowRepository = flowRepository,
        settingsRepository = settingsRepository,
        elementsDelegate = elementsDelegate
    )

    val isAutoSaveEnabled: Boolean
        get() = persistenceDelegate.isAutoSaveEnabled()

    val pluginManifests: StateFlow<List<PluginManifest>> = when {
        pluginManager != null -> {
            combine(pluginManager.installedPlugins, pluginManager.loadedPlugins) { installed, loaded ->
                installed
                    .filter { it.isEnabled && it.isValidated && it.pkg in loaded }
                    .mapNotNull { pluginManager.getManifest(it.pkg) }
            }.stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = pluginManager.installedPlugins.value
                    .filter { it.isEnabled && it.isValidated && it.pkg in pluginManager.loadedPlugins.value }
                    .mapNotNull { pluginManager.getManifest(it.pkg) }
            )
        }
        pluginRegistry != null -> {
            pluginRegistry.installedPlugins
                .map { installed ->
                    val available = flowRepository.getAvailableManifests()
                    installed
                        .filter { it.isEnabled && it.isValidated }
                        .mapNotNull { available[it.pkg] }
                }
                .stateIn(
                    scope = viewModelScope,
                    started = SharingStarted.Eagerly,
                    initialValue = emptyList()
                )
        }
        else -> MutableStateFlow(emptyList())
    }

    private val _state = MutableStateFlow(FlowEditorState())
    val state: StateFlow<FlowEditorState> = _state.asStateFlow()

    val historyManager = FlowHistoryManager(maxStackSize = 100)
    val canUndo: StateFlow<Boolean> = historyManager.canUndo
    val canRedo: StateFlow<Boolean> = historyManager.canRedo

    var autosaveDebounceMs: Long = 1000L
    private var autosaveJob: Job? = null
    private var isFlowLoaded = false

    var bypassReadOnlyForTesting: Boolean = false

    init {
        tracker.registerDiscardHandler {
            discardUnsavedChanges()
        }
        viewModelScope.launch {
            _state.collect { currentState ->
                tracker.setHasUnsavedChanges(currentState.hasUnsavedChanges)
            }
        }
        viewModelScope.launch {
            jobManager?.jobs?.collect {
                updateReadOnlyState()
            }
        }
        loadFlow()
    }

    fun undo() {
        if (_state.value.isReadOnly && !bypassReadOnlyForTesting) return
        val revertedState = historyManager.undo(_state.value) ?: return
        _state.value = revertedState
        runTypeInference()
    }

    fun redo() {
        if (_state.value.isReadOnly && !bypassReadOnlyForTesting) return
        val redoneState = historyManager.redo(_state.value) ?: return
        _state.value = redoneState
        runTypeInference()
    }

    internal fun triggerAutoSave(immediate: Boolean = false) {
        autosaveJob?.cancel()
        if (immediate || autosaveDebounceMs <= 0L) {
            handleSave()
        } else {
            autosaveJob = viewModelScope.launch {
                delay(autosaveDebounceMs)
                handleSave()
            }
        }
    }

    private fun loadFlow() {
        viewModelScope.launch {
            flowRepository.flows.collect { allFlows ->
                val activeFlowName = initialFlowName
                val matchingFlow = if (activeFlowName.isBlank()) null else allFlows.find { it.name == activeFlowName }
                if (!isFlowLoaded) {
                    _state.update { currentState ->
                        persistenceDelegate.buildInitialLoadedState(currentState, activeFlowName, allFlows)
                    }
                    historyManager.clear()
                    if (matchingFlow != null || activeFlowName.isBlank() || allFlows.isNotEmpty()) {
                        isFlowLoaded = true
                    }
                    updateReadOnlyState()
                    runTypeInference()
                } else {
                    _state.update { currentState ->
                        persistenceDelegate.buildExternalSyncState(currentState, allFlows)
                    }
                    updateReadOnlyState()
                }
            }
        }
    }

    fun onEvent(event: FlowEvent) {
        val currentState = _state.value
        if (currentState.isReadOnly && !bypassReadOnlyForTesting && persistenceDelegate.isModifyingEventBlockedInReadOnly(event)) {
            notificationService?.toast("Cannot modify the flow because it is currently running or used as a subflow in other flows.")
            return
        }

        when (event) {
            is FlowEvent.Save -> {
                handleSave()
                return
            }
            is FlowEvent.SaveAs -> {
                _state.value = persistenceDelegate.saveAs(currentState, event.name, bypassReadOnlyForTesting)
                return
            }
            is FlowEvent.DiscardChanges -> {
                discardUnsavedChanges()
                return
            }
            else -> {}
        }

        val result = elementsDelegate.handleEvent(currentState, event)
            ?: wireDelegate.handleEvent(currentState, event)
            ?: canvasDelegate.handleEvent(currentState, event)
            ?: return

        if (result.command != null) {
            historyManager.recordExecutedCommand(result.command)
        }

        if (result.state !== currentState) {
            _state.value = result.state
        }

        if (result.shouldRunTypeInference) {
            runTypeInference()
        }

        if (_state.value.hasUnsavedChanges && (!_state.value.isReadOnly || bypassReadOnlyForTesting)) {
            if (isAutoSaveEnabled) {
                triggerAutoSave()
            }
        }
    }

    fun zoomIn() {
        _state.update { canvasDelegate.zoomIn(it) }
    }

    fun zoomOut() {
        _state.update { canvasDelegate.zoomOut(it) }
    }

    fun resetZoom() {
        _state.update { canvasDelegate.resetZoom(it) }
    }

    internal fun updateReadOnlyState() {
        _state.update { persistenceDelegate.computeReadOnlyState(it) }
    }

    private fun handleSave() {
        autosaveJob?.cancel()
        _state.update { persistenceDelegate.save(it, bypassReadOnlyForTesting) }
    }

    private fun runTypeInference() {
        _state.update { persistenceDelegate.applyTypeInference(it) }
    }

    fun discardUnsavedChanges() {
        autosaveJob?.cancel()
        val allFlows = flowRepository.flows.value
        _state.update { currentState ->
            persistenceDelegate.buildDiscardedState(currentState, initialFlowName, allFlows)
        }
        historyManager.clear()
        tracker.setHasUnsavedChanges(false)
        updateReadOnlyState()
        runTypeInference()
    }

    override fun onCleared() {
        super.onCleared()
        autosaveJob?.cancel()
        tracker.registerDiscardHandler(null)
    }
}
