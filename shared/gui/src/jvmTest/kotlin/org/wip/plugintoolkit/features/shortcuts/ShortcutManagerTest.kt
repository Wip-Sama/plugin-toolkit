package org.wip.plugintoolkit.features.shortcuts

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.DebugSettings
import org.wip.plugintoolkit.features.shortcuts.logic.ShortcutManager
import org.wip.plugintoolkit.features.shortcuts.model.ShortcutActionId
import org.wip.plugintoolkit.features.shortcuts.model.ShortcutKey
import org.wip.plugintoolkit.features.shortcuts.model.ShortcutPriorities
import org.wip.plugintoolkit.features.shortcuts.model.ShortcutPriorityMode
import org.wip.plugintoolkit.features.shortcuts.model.ShortcutSettings
import org.wip.plugintoolkit.features.shortcuts.model.ShortcutSituation
import org.wip.plugintoolkit.features.shortcuts.model.ShortcutTrigger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ShortcutManagerTest {

    private class FakeSettingsPersistence(
        var currentSettings: AppSettings = AppSettings()
    ) : SettingsPersistence {
        override suspend fun load(): AppSettings = currentSettings
        override suspend fun save(settings: AppSettings) {
            currentSettings = settings
        }
        override fun getSettingsDir(): String = ""
        override fun getJobsDir(): String = ""
        override fun openLogFolder() {}
        override fun openLatestLog() {}
    }

    @Test
    fun testDefaultTriggersAndFormatting() {
        val manager = ShortcutManager()

        // Paint tool has P and B
        val paintTriggers = manager.getEffectiveTriggers(ShortcutActionId.FLOW_PAINT_TOOL)
        assertEquals(2, paintTriggers.size)
        assertEquals("[ P ]", paintTriggers[0].format())
        assertEquals("[ B ]", paintTriggers[1].format())
        assertEquals("P / B", manager.formatEffectiveTriggersCompact(ShortcutActionId.FLOW_PAINT_TOOL))

        // Delete selected has Del and Backspace
        val deleteTriggers = manager.getEffectiveTriggers(ShortcutActionId.FLOW_DELETE_SELECTED)
        assertEquals(2, deleteTriggers.size)
        assertEquals("[ Del ]", deleteTriggers[0].format())
        assertEquals("[ Backspace ]", deleteTriggers[1].format())
        assertEquals("Del / Backspace", manager.formatEffectiveTriggersCompact(ShortcutActionId.FLOW_DELETE_SELECTED))

        // Deprecated pointer actions have been pruned from the default catalog
        assertTrue(manager.allActions.none { it.id == "flow.board.pan" })
        assertTrue(manager.allActions.none { it.id == "flow.board.box_select" })
        assertTrue(manager.allActions.none { it.id == "global.skip_confirmation" })
        assertTrue(manager.allActions.none { it.id == "flow.point.move" })
        assertTrue(manager.allActions.none { it.id == "flow.point.ramification" })
        assertTrue(manager.allActions.none { it.id == "flow.point.branch" })
    }

    @Test
    fun testKeyboardKeyMatching() {
        val manager = ShortcutManager()

        // Paint tool triggers with Key.P or Key.B without Ctrl
        assertTrue(
            manager.isKeyActionTriggered(
                actionId = ShortcutActionId.FLOW_PAINT_TOOL,
                key = Key.P,
                isCtrl = false,
                isShift = false,
                isAlt = false
            )
        )
        assertTrue(
            manager.isKeyActionTriggered(
                actionId = ShortcutActionId.FLOW_PAINT_TOOL,
                key = Key.B,
                isCtrl = false,
                isShift = false,
                isAlt = false
            )
        )
        // With Ctrl it does not match
        assertFalse(
            manager.isKeyActionTriggered(
                actionId = ShortcutActionId.FLOW_PAINT_TOOL,
                key = Key.P,
                isCtrl = true,
                isShift = false,
                isAlt = false
            )
        )

        // Undo triggers with Ctrl+Z
        assertTrue(
            manager.isKeyActionTriggered(
                actionId = ShortcutActionId.FLOW_UNDO,
                key = Key.Z,
                isCtrl = true,
                isShift = false,
                isAlt = false
            )
        )
        // Undo does not trigger with Z alone
        assertFalse(
            manager.isKeyActionTriggered(
                actionId = ShortcutActionId.FLOW_UNDO,
                key = Key.Z,
                isCtrl = false,
                isShift = false,
                isAlt = false
            )
        )

        // Redo triggers with Ctrl+Y or Ctrl+Shift+Z
        assertTrue(
            manager.isKeyActionTriggered(
                actionId = ShortcutActionId.FLOW_REDO,
                key = Key.Y,
                isCtrl = true,
                isShift = false,
                isAlt = false
            )
        )
        assertTrue(
            manager.isKeyActionTriggered(
                actionId = ShortcutActionId.FLOW_REDO,
                key = Key.Z,
                isCtrl = true,
                isShift = true,
                isAlt = false
            )
        )
    }

    @Test
    fun testNoConflictInDefaultCatalog() {
        val manager = ShortcutManager()
        val conflicts = manager.findConflicts()
        assertTrue(conflicts.isEmpty(), "Expected no conflicts in default keyboard shortcut catalog")
    }

    @Test
    fun testConflictDetectionInSameSituation() {
        val manager = ShortcutManager()
        val undoTrigger = manager.getEffectiveTrigger(ShortcutActionId.FLOW_UNDO)

        val conflict = manager.checkConflictForTrigger(ShortcutActionId.FLOW_COPY, undoTrigger)
        assertNotNull(conflict)
        assertEquals(ShortcutSituation.FlowBoard, conflict.situation)
        assertEquals(ShortcutActionId.FLOW_COPY, conflict.action1.id)
        assertEquals(ShortcutActionId.FLOW_UNDO, conflict.action2.id)
    }

    @Test
    fun testCustomBindingAndResetLifecycle() = runTest {
        val persistence = FakeSettingsPersistence()
        val repository = SettingsRepository(persistence, backgroundScope)
        repository.isLoaded.first { it }

        val manager = ShortcutManager(repository)

        assertFalse(manager.isCustomized(ShortcutActionId.FLOW_PAINT_TOOL))

        // Remap paint tool to [ K ]
        val customTrigger = ShortcutTrigger(key = ShortcutKey.fromCode("K"))
        manager.updateBindings(ShortcutActionId.FLOW_PAINT_TOOL, listOf(customTrigger))

        assertTrue(manager.isCustomized(ShortcutActionId.FLOW_PAINT_TOOL))
        assertEquals("[ K ]", manager.formatEffectiveTriggers(ShortcutActionId.FLOW_PAINT_TOOL))

        // Check matching
        assertTrue(
            manager.isKeyActionTriggered(
                actionId = ShortcutActionId.FLOW_PAINT_TOOL,
                key = Key.K,
                isCtrl = false,
                isShift = false,
                isAlt = false
            )
        )
        assertFalse(
            manager.isKeyActionTriggered(
                actionId = ShortcutActionId.FLOW_PAINT_TOOL,
                key = Key.P,
                isCtrl = false,
                isShift = false,
                isAlt = false
            )
        )

        // Reset single binding
        manager.resetBinding(ShortcutActionId.FLOW_PAINT_TOOL)
        assertFalse(manager.isCustomized(ShortcutActionId.FLOW_PAINT_TOOL))
        assertEquals("[ P ] / [ B ]", manager.formatEffectiveTriggers(ShortcutActionId.FLOW_PAINT_TOOL))

        // Re-apply and then reset all to defaults
        manager.updateBindings(ShortcutActionId.FLOW_PAINT_TOOL, listOf(customTrigger))
        assertTrue(manager.isCustomized(ShortcutActionId.FLOW_PAINT_TOOL))

        manager.resetAllToDefaults()
        assertFalse(manager.isCustomized(ShortcutActionId.FLOW_PAINT_TOOL))
        assertEquals("[ P ] / [ B ]", manager.formatEffectiveTriggers(ShortcutActionId.FLOW_PAINT_TOOL))
    }

    @Test
    fun testQueriableApiForSituations() {
        val manager = ShortcutManager()

        val boardActions = manager.getActionsForSituation(ShortcutSituation.FlowBoard)
        assertTrue(boardActions.any { it.id == ShortcutActionId.FLOW_PAINT_TOOL })
        assertTrue(boardActions.any { it.id == ShortcutActionId.FLOW_WASH_TOOL })
        assertTrue(boardActions.any { it.id == ShortcutActionId.FLOW_EYEDROPPER })
        assertTrue(boardActions.any { it.id == ShortcutActionId.FLOW_UNDO })
        assertTrue(boardActions.any { it.id == ShortcutActionId.FLOW_REDO })

        val selectionActions = manager.getActionsForSituation(ShortcutSituation.FlowSelection)
        assertTrue(selectionActions.any { it.id == ShortcutActionId.FLOW_DELETE_SELECTED })
    }

    @Test
    fun testSerializationOfShortcutSettings() {
        val json = Json {
            prettyPrint = true
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        val customTriggers = listOf(
            ShortcutTrigger(key = ShortcutKey.fromCode("X", "X")),
            ShortcutTrigger(key = ShortcutKey.fromCode("Y", "Y"), isCtrl = true)
        )

        val settings = AppSettings(
            shortcuts = ShortcutSettings(
                customBindings = mapOf("test.action" to customTriggers),
                priorityMode = ShortcutPriorityMode.PriorityOnly,
                customRelativePriorities = mapOf("test.action" to 5)
            )
        )

        val encoded = json.encodeToString(AppSettings.serializer(), settings)
        val decoded = json.decodeFromString<AppSettings>(encoded)

        assertEquals(1, decoded.shortcuts.customBindings.size)
        assertEquals(ShortcutPriorityMode.PriorityOnly, decoded.shortcuts.priorityMode)
        assertEquals(5, decoded.shortcuts.customRelativePriorities["test.action"])
        val triggers = decoded.shortcuts.customBindings["test.action"]
        assertNotNull(triggers)
        assertEquals(2, triggers.size)
        assertEquals("[ X ]", triggers[0].format())
        assertEquals("[ Ctrl + Y ]", triggers[1].format())
    }

    @Test
    fun testSerializationOfDebugSettings() {
        val original = AppSettings(
            debug = DebugSettings(
                liveShortcutZoning = true,
                showPointerZone = true
            )
        )
        val json = Json { ignoreUnknownKeys = true }
        val encoded = json.encodeToString(AppSettings.serializer(), original)
        val decoded = json.decodeFromString(AppSettings.serializer(), encoded)

        assertTrue(decoded.debug.liveShortcutZoning)
        assertTrue(decoded.debug.showPointerZone)
    }

    @Test
    fun testActiveSituationsAndPointerSituationTracking() {
        val manager = ShortcutManager()
        assertEquals(setOf(ShortcutSituation.Global), manager.activeSituations.value)
        assertNull(manager.pointerSituation.value)

        manager.setActiveSituations(setOf(ShortcutSituation.FlowBoard, ShortcutSituation.FlowSelection))
        val active = manager.activeSituations.value
        assertTrue(active.contains(ShortcutSituation.Global))
        assertTrue(active.contains(ShortcutSituation.FlowBoard))
        assertTrue(active.contains(ShortcutSituation.FlowSelection))

        manager.setPointerSituation(ShortcutSituation.FlowNode)
        assertEquals(ShortcutSituation.FlowNode, manager.pointerSituation.value)
        manager.setPointerSituation(null)
        assertNull(manager.pointerSituation.value)
    }

    @Test
    fun testCrossZoneConflictSubsumptionDetection() = runTest {
        val persistence = FakeSettingsPersistence()
        val repo = SettingsRepository(persistence, backgroundScope)
        repo.isLoaded.first { it }
        val manager = ShortcutManager(repo)

        // Bind FLOW_DELETE_SELECTED (FlowSelection, base 20 + rel 10 = 30) to Ctrl + P
        // while FLOW_PAINT_TOOL (FlowBoard, base 10) uses P -> subsumption conflict
        manager.updateBinding(ShortcutActionId.FLOW_DELETE_SELECTED, ShortcutTrigger(key = ShortcutKey.P, isCtrl = true))
        manager.setActiveSituations(setOf(ShortcutSituation.FlowBoard, ShortcutSituation.FlowSelection))

        val conflicts = manager.findActiveZoneConflicts()
        val subsumption = conflicts.firstOrNull {
            (it.actionA.id == ShortcutActionId.FLOW_PAINT_TOOL && it.actionB.id == ShortcutActionId.FLOW_DELETE_SELECTED) ||
                (it.actionA.id == ShortcutActionId.FLOW_DELETE_SELECTED && it.actionB.id == ShortcutActionId.FLOW_PAINT_TOOL)
        }
        assertNotNull(subsumption)
        assertFalse(subsumption.isExact)
        assertTrue(subsumption.isShadowed)
        assertEquals(ShortcutActionId.FLOW_DELETE_SELECTED, subsumption.dominantAction.id)
        assertEquals(ShortcutActionId.FLOW_PAINT_TOOL, subsumption.shadowedAction.id)
    }

    @Test
    fun testCentralizedPrioritiesWallOfValues() {
        assertEquals(0, ShortcutPriorities.Global.BASE)
        assertEquals(10, ShortcutPriorities.Flow.BOARD)
        assertEquals(20, ShortcutPriorities.Flow.SELECTION)
        assertEquals(30, ShortcutPriorities.Flow.WIRE)
        assertEquals(30, ShortcutPriorities.Flow.NODE)
        assertEquals(40, ShortcutPriorities.Flow.CONNECTION_POINT)
        assertEquals(50, ShortcutPriorities.Tools.JOB_TERMINAL)
        assertEquals(50, ShortcutPriorities.Tools.SETTINGS)

        assertTrue(ShortcutSituation.FlowConnectionPoint.priority > ShortcutSituation.FlowNode.priority)
        assertTrue(ShortcutSituation.FlowNode.priority > ShortcutSituation.FlowSelection.priority)
        assertTrue(ShortcutSituation.FlowSelection.priority > ShortcutSituation.FlowBoard.priority)
        assertTrue(ShortcutSituation.FlowBoard.priority > ShortcutSituation.Global.priority)
    }

    @Test
    fun testEventEatingUpdatesTelemetry() {
        val manager = ShortcutManager()

        val change = PointerInputChange(
            id = PointerId(1L),
            uptimeMillis = 1000L,
            position = Offset(100f, 100f),
            pressed = true,
            previousUptimeMillis = 950L,
            previousPosition = Offset(100f, 100f),
            previousPressed = false,
            isInitiallyConsumed = false
        )
        val event = PointerEvent(changes = listOf(change))

        assertFalse(manager.isConsumed(event))
        assertNull(manager.lastEatenEvent.value)

        manager.eat(event, ShortcutActionId.FLOW_DELETE_SELECTED)

        assertTrue(manager.isConsumed(event))
        val eaten = manager.lastEatenEvent.value
        assertNotNull(eaten)
        assertEquals(ShortcutActionId.FLOW_DELETE_SELECTED, eaten.actionId)
        assertEquals(ShortcutSituation.FlowSelection, eaten.situation)
    }

    @Test
    fun testDynamicElevationAndRelativePriorityModes() = runTest {
        val persistence = FakeSettingsPersistence()
        val repo = SettingsRepository(persistence, backgroundScope)
        repo.isLoaded.first { it }
        val manager = ShortcutManager(settingsRepository = repo)

        assertEquals(ShortcutPriorityMode.ZIndexAndPriority, manager.getPriorityMode())
        assertEquals(10f, manager.getEffectiveActionPriority(ShortcutActionId.FLOW_PAINT_TOOL))

        manager.updateRelativePriority(ShortcutActionId.FLOW_PAINT_TOOL, 25)
        assertEquals(35f, manager.getEffectiveActionPriority(ShortcutActionId.FLOW_PAINT_TOOL))
        assertTrue(manager.isCustomized(ShortcutActionId.FLOW_PAINT_TOOL))

        manager.setSituationElevation(ShortcutSituation.FlowBoard, 100f)
        assertEquals(100f, manager.getEffectivePriority(ShortcutSituation.FlowBoard))

        manager.setPriorityMode(ShortcutPriorityMode.PriorityOnly)
        assertEquals(10f, manager.getEffectivePriority(ShortcutSituation.FlowBoard))

        manager.setPriorityMode(ShortcutPriorityMode.ZIndexAndPriority)
        assertEquals(100f, manager.getEffectivePriority(ShortcutSituation.FlowBoard))

        manager.resetRelativePriority(ShortcutActionId.FLOW_PAINT_TOOL)
        assertFalse(manager.isCustomized(ShortcutActionId.FLOW_PAINT_TOOL))
    }
}
