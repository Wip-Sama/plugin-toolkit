package org.wip.plugintoolkit.features.shortcuts

import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.features.shortcuts.logic.ShortcutManager
import org.wip.plugintoolkit.features.shortcuts.model.ShortcutActionId
import org.wip.plugintoolkit.features.shortcuts.ui.eatPointerEvent
import org.wip.plugintoolkit.features.shortcuts.ui.matchesKey
import org.wip.plugintoolkit.features.shortcuts.ui.onShortcutKey
import org.wip.plugintoolkit.features.shortcuts.ui.shortcutHandler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ShortcutModifiersTest {

    @Test
    fun testKeyMatchingWithShortcutManager() {
        val manager = ShortcutManager()

        assertTrue(
            matchesKey(
                shortcutManager = manager,
                actionId = ShortcutActionId.FLOW_UNDO,
                key = Key.Z,
                isCtrl = true,
                isShift = false,
                isAlt = false,
                isMeta = false
            )
        )
        assertFalse(
            matchesKey(
                shortcutManager = manager,
                actionId = ShortcutActionId.FLOW_UNDO,
                key = Key.Z,
                isCtrl = false,
                isShift = false,
                isAlt = false,
                isMeta = false
            )
        )

        assertTrue(
            matchesKey(
                shortcutManager = manager,
                actionId = ShortcutActionId.FLOW_PAINT_TOOL,
                key = Key.P,
                isCtrl = false,
                isShift = false,
                isAlt = false,
                isMeta = false
            )
        )
        assertTrue(
            matchesKey(
                shortcutManager = manager,
                actionId = ShortcutActionId.FLOW_PAINT_TOOL,
                key = Key.B,
                isCtrl = false,
                isShift = false,
                isAlt = false,
                isMeta = false
            )
        )
        assertFalse(
            matchesKey(
                shortcutManager = manager,
                actionId = ShortcutActionId.FLOW_PAINT_TOOL,
                key = Key.P,
                isCtrl = true,
                isShift = false,
                isAlt = false,
                isMeta = false
            )
        )
    }

    @Test
    fun testKeyMatchingCatalogFallbackWhenManagerIsNull() {
        assertTrue(
            matchesKey(
                shortcutManager = null,
                actionId = ShortcutActionId.FLOW_DELETE_SELECTED,
                key = Key.Delete,
                isCtrl = false,
                isShift = false,
                isAlt = false,
                isMeta = false
            )
        )
        assertTrue(
            matchesKey(
                shortcutManager = null,
                actionId = ShortcutActionId.FLOW_DELETE_SELECTED,
                key = Key.Backspace,
                isCtrl = false,
                isShift = false,
                isAlt = false,
                isMeta = false
            )
        )
        assertFalse(
            matchesKey(
                shortcutManager = null,
                actionId = ShortcutActionId.FLOW_DELETE_SELECTED,
                key = Key.A,
                isCtrl = false,
                isShift = false,
                isAlt = false,
                isMeta = false
            )
        )
    }

    @Test
    fun testEatPointerEventUpdatesTelemetry() {
        val manager = ShortcutManager()
        val change = PointerInputChange(
            id = PointerId(1),
            uptimeMillis = 100L,
            position = Offset(10f, 10f),
            pressed = true,
            pressure = 1f,
            previousUptimeMillis = 90L,
            previousPosition = Offset(10f, 10f),
            previousPressed = true,
            isInitiallyConsumed = false
        )
        val event = PointerEvent(listOf(change))

        eatPointerEvent(
            shortcutManager = manager,
            event = event,
            actionId = ShortcutActionId.FLOW_DELETE_SELECTED
        )

        val eaten = manager.lastEatenEvent.value
        assertNotNull(eaten)
        assertEquals(ShortcutActionId.FLOW_DELETE_SELECTED, eaten.actionId)
        assertTrue(change.isConsumed)
    }

    @Test
    fun testModifierChainingDoesNotThrow() {
        val manager = ShortcutManager()
        var triggeredAction = false

        val modifier = Modifier
            .shortcutHandler(manager) {
                onKey(ShortcutActionId.FLOW_UNDO) {
                    triggeredAction = true
                }
                onRawKey { false }
            }
            .onShortcutKey(manager, ShortcutActionId.FLOW_REDO) {
                triggeredAction = true
            }

        assertNotNull(modifier)
        assertFalse(triggeredAction)
    }

    @Test
    fun testCopyPasteEscapeMatching() {
        val manager = ShortcutManager()

        assertTrue(
            matchesKey(
                shortcutManager = manager,
                actionId = ShortcutActionId.FLOW_COPY,
                key = Key.C,
                isCtrl = !FileUtils.isMac,
                isShift = false,
                isAlt = false,
                isMeta = FileUtils.isMac
            )
        )
        assertTrue(
            matchesKey(
                shortcutManager = manager,
                actionId = ShortcutActionId.FLOW_PASTE,
                key = Key.V,
                isCtrl = !FileUtils.isMac,
                isShift = false,
                isAlt = false,
                isMeta = FileUtils.isMac
            )
        )
        assertTrue(
            matchesKey(
                shortcutManager = manager,
                actionId = ShortcutActionId.FLOW_ESCAPE,
                key = Key.Escape,
                isCtrl = false,
                isShift = false,
                isAlt = false,
                isMeta = false
            )
        )
    }
}
