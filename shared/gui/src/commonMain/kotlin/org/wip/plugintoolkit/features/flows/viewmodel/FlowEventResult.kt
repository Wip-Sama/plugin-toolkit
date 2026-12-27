package org.wip.plugintoolkit.features.flows.viewmodel

import org.wip.plugintoolkit.features.flows.history.FlowCommand

internal data class FlowEventResult(
    val state: FlowEditorState,
    val command: FlowCommand? = null,
    val shouldRunTypeInference: Boolean = false
)
