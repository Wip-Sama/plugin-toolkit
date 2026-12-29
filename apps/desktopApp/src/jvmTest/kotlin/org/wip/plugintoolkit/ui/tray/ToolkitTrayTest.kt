package org.wip.plugintoolkit.ui.tray

import androidx.compose.ui.geometry.Size
import java.awt.event.MouseEvent
import kotlin.test.Test
import kotlin.test.assertEquals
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

    @Test
    fun computeScaledTrayIconSizeScalesAndClampsDpi() {
        assertEquals(Size(16f, 16f), computeScaledTrayIconSize(Size(16f, 16f), 1f))
        assertEquals(Size(24f, 24f), computeScaledTrayIconSize(Size(16f, 16f), 1.5f))
        assertEquals(Size(32f, 32f), computeScaledTrayIconSize(Size(16f, 16f), 2f))
        assertEquals(Size(44f, 44f), computeScaledTrayIconSize(Size(22f, 22f), 2f))
        // Clamps sub-1x, extreme, and non-finite DPI scales cleanly without throwing
        assertEquals(Size(16f, 16f), computeScaledTrayIconSize(Size(16f, 16f), 0.5f))
        assertEquals(Size(64f, 64f), computeScaledTrayIconSize(Size(16f, 16f), 8f))
        assertEquals(Size(16f, 16f), computeScaledTrayIconSize(Size(16f, 16f), Float.NaN))
        assertEquals(Size(16f, 16f), computeScaledTrayIconSize(Size(16f, 16f), Float.POSITIVE_INFINITY))
        assertEquals(Size(16f, 16f), computeScaledTrayIconSize(Size(16f, 16f), Float.NEGATIVE_INFINITY))
    }

    @Test
    fun resolveDisplayDpiScaleIsWithinSafeBounds() {
        val scale = resolveDisplayDpiScale()
        assertTrue(scale in 1f..4f, "Expected display DPI scale in [1f, 4f], got $scale")
    }
}
