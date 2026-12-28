package org.wip.plugintoolkit.features.shortcuts.logic

import org.wip.plugintoolkit.core.model.localized
import org.wip.plugintoolkit.features.shortcuts.model.ShortcutAction
import org.wip.plugintoolkit.features.shortcuts.model.ShortcutActionId
import org.wip.plugintoolkit.features.shortcuts.model.ShortcutGesture
import org.wip.plugintoolkit.features.shortcuts.model.ShortcutKey
import org.wip.plugintoolkit.features.shortcuts.model.ShortcutPointerButton
import org.wip.plugintoolkit.features.shortcuts.model.ShortcutPriorities
import org.wip.plugintoolkit.features.shortcuts.model.ShortcutSituation
import org.wip.plugintoolkit.features.shortcuts.model.ShortcutTrigger
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_branch_wire
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_branch_wire_desc
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_copy
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_copy_desc
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_delete_selected
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_delete_selected_desc
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_escape
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_escape_desc
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_export_image
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_export_image_desc
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_eyedropper
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_eyedropper_desc
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_move_point
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_move_point_desc
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_paint_tool
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_paint_tool_desc
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_paste
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_paste_desc
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_ramification
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_ramification_desc
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_redo
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_redo_desc
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_structured_mode
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_structured_mode_desc
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_undo
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_undo_desc
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_wash_tool
import plugintoolkit.composeapp.generated.resources.shortcut_action_flow_wash_tool_desc

/**
 * Built-in default catalog defining all active discrete keyboard shortcut actions across the toolkit.
 * Pointer gestures are configured separately via `CanvasControlScheme`.
 */
object DefaultShortcutCatalog {

    val keyboardActions: List<ShortcutAction> = listOf(
        // ── Flow Editor Board ─────────────────────────────────────────────
        ShortcutAction(
            id = ShortcutActionId.FLOW_STRUCTURED_MODE,
            title = Res.string.shortcut_action_flow_structured_mode.localized,
            description = Res.string.shortcut_action_flow_structured_mode_desc.localized,
            situation = ShortcutSituation.FlowBoard,
            defaultTriggers = listOf(
                ShortcutTrigger(key = ShortcutKey.M)
            )
        ),
        ShortcutAction(
            id = ShortcutActionId.FLOW_PAINT_TOOL,
            title = Res.string.shortcut_action_flow_paint_tool.localized,
            description = Res.string.shortcut_action_flow_paint_tool_desc.localized,
            situation = ShortcutSituation.FlowBoard,
            defaultTriggers = listOf(
                ShortcutTrigger(key = ShortcutKey.P),
                ShortcutTrigger(key = ShortcutKey.B)
            )
        ),
        ShortcutAction(
            id = ShortcutActionId.FLOW_WASH_TOOL,
            title = Res.string.shortcut_action_flow_wash_tool.localized,
            description = Res.string.shortcut_action_flow_wash_tool_desc.localized,
            situation = ShortcutSituation.FlowBoard,
            defaultTriggers = listOf(
                ShortcutTrigger(key = ShortcutKey.W)
            )
        ),
        ShortcutAction(
            id = ShortcutActionId.FLOW_EYEDROPPER,
            title = Res.string.shortcut_action_flow_eyedropper.localized,
            description = Res.string.shortcut_action_flow_eyedropper_desc.localized,
            situation = ShortcutSituation.FlowBoard,
            defaultTriggers = listOf(
                ShortcutTrigger(key = ShortcutKey.I)
            )
        ),
        ShortcutAction(
            id = ShortcutActionId.FLOW_UNDO,
            title = Res.string.shortcut_action_flow_undo.localized,
            description = Res.string.shortcut_action_flow_undo_desc.localized,
            situation = ShortcutSituation.FlowBoard,
            defaultTriggers = listOf(
                ShortcutTrigger.primary(key = ShortcutKey.Z)
            )
        ),
        ShortcutAction(
            id = ShortcutActionId.FLOW_REDO,
            title = Res.string.shortcut_action_flow_redo.localized,
            description = Res.string.shortcut_action_flow_redo_desc.localized,
            situation = ShortcutSituation.FlowBoard,
            defaultTriggers = listOf(
                ShortcutTrigger.primary(key = ShortcutKey.Y),
                ShortcutTrigger.primary(key = ShortcutKey.Z, shift = true)
            )
        ),
        ShortcutAction(
            id = ShortcutActionId.FLOW_COPY,
            title = Res.string.shortcut_action_flow_copy.localized,
            description = Res.string.shortcut_action_flow_copy_desc.localized,
            situation = ShortcutSituation.FlowBoard,
            defaultTriggers = listOf(
                ShortcutTrigger.primary(key = ShortcutKey.C)
            )
        ),
        ShortcutAction(
            id = ShortcutActionId.FLOW_PASTE,
            title = Res.string.shortcut_action_flow_paste.localized,
            description = Res.string.shortcut_action_flow_paste_desc.localized,
            situation = ShortcutSituation.FlowBoard,
            defaultTriggers = listOf(
                ShortcutTrigger.primary(key = ShortcutKey.V)
            )
        ),
        ShortcutAction(
            id = ShortcutActionId.FLOW_ESCAPE,
            title = Res.string.shortcut_action_flow_escape.localized,
            description = Res.string.shortcut_action_flow_escape_desc.localized,
            situation = ShortcutSituation.FlowBoard,
            defaultTriggers = listOf(
                ShortcutTrigger(key = ShortcutKey.Escape)
            )
        ),
        ShortcutAction(
            id = ShortcutActionId.FLOW_EXPORT_IMAGE,
            title = Res.string.shortcut_action_flow_export_image.localized,
            description = Res.string.shortcut_action_flow_export_image_desc.localized,
            situation = ShortcutSituation.FlowBoard,
            defaultTriggers = listOf(
                ShortcutTrigger.primary(key = ShortcutKey.E, shift = true)
            )
        ),

        // ── Flow Selection ────────────────────────────────────────────────
        ShortcutAction(
            id = ShortcutActionId.FLOW_DELETE_SELECTED,
            title = Res.string.shortcut_action_flow_delete_selected.localized,
            description = Res.string.shortcut_action_flow_delete_selected_desc.localized,
            situation = ShortcutSituation.FlowSelection,
            defaultTriggers = listOf(
                ShortcutTrigger(key = ShortcutKey.Delete),
                ShortcutTrigger(key = ShortcutKey.Backspace)
            ),
            relativePriority = ShortcutPriorities.Relative.HIGHEST
        )
    )

    val actions: List<ShortcutAction> = keyboardActions + legacyFlowPointCompatibilityActions()

    private val actionMap: Map<String, ShortcutAction> = actions.associateBy { it.id }

    fun findAction(id: String): ShortcutAction? = actionMap[id]

    /**
     * Compatibility shim retained solely for out-of-boundary
     * `FlowEditorQoLTest.testPointShortcutCatalogMappings` until a `features/flows/` slice removes it.
     */
    @Suppress("DEPRECATION")
    private fun legacyFlowPointCompatibilityActions(): List<ShortcutAction> = listOf(
        ShortcutAction(
            id = ShortcutActionId.FLOW_MOVE_POINT,
            title = Res.string.shortcut_action_flow_move_point.localized,
            description = Res.string.shortcut_action_flow_move_point_desc.localized,
            situation = ShortcutSituation.FlowConnectionPoint,
            defaultTriggers = listOf(
                ShortcutTrigger(
                    pointerButton = ShortcutPointerButton.Left,
                    gesture = ShortcutGesture.Drag
                )
            ),
            relativePriority = ShortcutPriorities.Relative.HIGH
        ),
        ShortcutAction(
            id = ShortcutActionId.FLOW_CREATE_RAMIFICATION,
            title = Res.string.shortcut_action_flow_ramification.localized,
            description = Res.string.shortcut_action_flow_ramification_desc.localized,
            situation = ShortcutSituation.FlowConnectionPoint,
            defaultTriggers = listOf(
                ShortcutTrigger(
                    isAlt = true,
                    pointerButton = ShortcutPointerButton.Left,
                    gesture = ShortcutGesture.Drag
                )
            ),
            relativePriority = ShortcutPriorities.Relative.HIGH
        ),
        ShortcutAction(
            id = ShortcutActionId.FLOW_BRANCH_WIRE,
            title = Res.string.shortcut_action_flow_branch_wire.localized,
            description = Res.string.shortcut_action_flow_branch_wire_desc.localized,
            situation = ShortcutSituation.FlowWire,
            defaultTriggers = listOf(
                ShortcutTrigger(
                    pointerButton = ShortcutPointerButton.Left,
                    gesture = ShortcutGesture.DoubleClick
                ),
                ShortcutTrigger(
                    isAlt = true,
                    pointerButton = ShortcutPointerButton.Left,
                    gesture = ShortcutGesture.Click
                ),
                ShortcutTrigger(
                    isShift = true,
                    pointerButton = ShortcutPointerButton.Left,
                    gesture = ShortcutGesture.Drag
                )
            ),
            relativePriority = ShortcutPriorities.Relative.NORMAL
        )
    )
}
