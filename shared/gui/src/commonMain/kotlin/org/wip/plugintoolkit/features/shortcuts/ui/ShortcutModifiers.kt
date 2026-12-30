package org.wip.plugintoolkit.features.shortcuts.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEvent
import org.wip.plugintoolkit.features.shortcuts.logic.DefaultShortcutCatalog
import org.wip.plugintoolkit.features.shortcuts.logic.ShortcutManager
import org.wip.plugintoolkit.features.shortcuts.utils.KeyMapping

/**
 * Scope for declaring discrete keyboard shortcut handlers on a composable.
 */
interface ShortcutHandlerScope {
    /**
     * Registers a key action trigger. When pressed, checks user-configured triggers
     * (or catalog defaults) and invokes [onTrigger].
     */
    fun onKey(
        actionId: String,
        enabled: Boolean = true,
        onTrigger: () -> Unit
    )

    /**
     * Registers a raw key event handler fallback (for ad-hoc keys like Escape, Copy, Paste).
     * If the handler returns true, the key event is considered consumed.
     */
    fun onRawKey(
        handler: (KeyEvent) -> Boolean
    )
}

private class ShortcutHandlerScopeImpl : ShortcutHandlerScope {
    data class KeyEntry(val actionId: String, val enabled: Boolean, val onTrigger: () -> Unit)

    val keyEntries = mutableListOf<KeyEntry>()
    val rawKeyHandlers = mutableListOf<(KeyEvent) -> Boolean>()

    override fun onKey(actionId: String, enabled: Boolean, onTrigger: () -> Unit) {
        keyEntries.add(KeyEntry(actionId, enabled, onTrigger))
    }

    override fun onRawKey(handler: (KeyEvent) -> Boolean) {
        rawKeyHandlers.add(handler)
    }
}

/**
 * Attaches a declarative keyboard shortcut handler to the current modifier chain.
 */
fun Modifier.shortcutHandler(
    shortcutManager: ShortcutManager?,
    enabled: Boolean = true,
    builder: ShortcutHandlerScope.() -> Unit
): Modifier {
    if (!enabled) return this
    val scope = ShortcutHandlerScopeImpl().apply(builder)
    if (scope.keyEntries.isEmpty() && scope.rawKeyHandlers.isEmpty()) return this

    return this.onKeyEvent { keyEvent ->
        if (keyEvent.type == KeyEventType.KeyDown) {
            for (entry in scope.keyEntries) {
                if (entry.enabled && matchesKey(
                        shortcutManager = shortcutManager,
                        actionId = entry.actionId,
                        key = keyEvent.key,
                        isCtrl = keyEvent.isCtrlPressed,
                        isShift = keyEvent.isShiftPressed,
                        isAlt = keyEvent.isAltPressed,
                        isMeta = keyEvent.isMetaPressed
                    )
                ) {
                    entry.onTrigger()
                    return@onKeyEvent true
                }
            }
        }

        for (rawHandler in scope.rawKeyHandlers) {
            if (rawHandler(keyEvent)) {
                return@onKeyEvent true
            }
        }

        false
    }
}

/**
 * Convenience modifier to handle a single keyboard action.
 */
fun Modifier.onShortcutKey(
    shortcutManager: ShortcutManager?,
    actionId: String,
    enabled: Boolean = true,
    onTrigger: () -> Unit
): Modifier = shortcutHandler(shortcutManager, enabled) {
    onKey(actionId, enabled = true, onTrigger = onTrigger)
}

internal fun matchesKey(
    shortcutManager: ShortcutManager?,
    actionId: String,
    key: Key,
    isCtrl: Boolean,
    isShift: Boolean,
    isAlt: Boolean,
    isMeta: Boolean
): Boolean {
    if (shortcutManager != null) {
        return shortcutManager.isKeyActionTriggered(
            actionId = actionId,
            key = key,
            isCtrl = isCtrl,
            isShift = isShift,
            isAlt = isAlt,
            isMeta = isMeta
        )
    }
    val defaultAction = DefaultShortcutCatalog.actions.firstOrNull { it.id == actionId } ?: return false
    val shortcutKey = KeyMapping.fromComposeKey(key)
    return defaultAction.defaultTriggers.any { trigger ->
        trigger.matchesModifiers(ctrl = isCtrl, shift = isShift, alt = isAlt, meta = isMeta) &&
            trigger.key == shortcutKey
    }
}

internal fun eatPointerEvent(
    shortcutManager: ShortcutManager?,
    event: PointerEvent,
    actionId: String
) {
    if (shortcutManager != null) {
        shortcutManager.eat(event, actionId)
    } else {
        event.changes.forEach { it.consume() }
    }
}
