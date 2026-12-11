package org.wip.plugintoolkit.ui.tray

import java.awt.event.MouseEvent
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ToolkitTrayTest {
    @Test
    fun singleLeftClickOpensOnWindowsAndLinux() {
        assertTrue(
            shouldOpenOnTrayMouseClick(
                button = MouseEvent.BUTTON1,
                clickCount = 1,
                isMacOS = false
            )
        )
    }

    @Test
    fun rightAndMiddleClicksDoNotTriggerLeftClickOpen() {
        assertFalse(
            shouldOpenOnTrayMouseClick(
                button = MouseEvent.BUTTON3,
                clickCount = 1,
                isMacOS = false
            )
        )
        assertFalse(
            shouldOpenOnTrayMouseClick(
                button = MouseEvent.BUTTON2,
                clickCount = 1,
                isMacOS = false
            )
        )
    }

    @Test
    fun doubleClickIsLeftToActionListener() {
        assertFalse(
            shouldOpenOnTrayMouseClick(
                button = MouseEvent.BUTTON1,
                clickCount = 2,
                isMacOS = false
            )
        )
    }

    @Test
    fun macOsLeftClickIsReservedForNativePopupMenu() {
        assertFalse(
            shouldOpenOnTrayMouseClick(
                button = MouseEvent.BUTTON1,
                clickCount = 1,
                isMacOS = true
            )
        )
    }
}
