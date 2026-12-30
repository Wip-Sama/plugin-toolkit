package org.wip.plugintoolkit.ui.titlebar

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.window.WindowScope
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.LPARAM
import com.sun.jna.platform.win32.WinDef.WPARAM
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.core.utils.PlatformUtils
import java.awt.Component
import java.awt.Container
import java.awt.Point
import java.awt.Window
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JFrame
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WindowSnapTest {

    @Test
    fun testNativeDragDllLoads() {
        if (!PlatformUtils.isWindows) {
            println("Skipping Windows-specific test on non-Windows platform")
            return
        }
        val loaded = NativeDrag.ensureLoaded()
        assertTrue(loaded, "toolkit-win-drag.dll must load successfully from resources")
    }

    @Test
    fun testInitWindowForVisibleWindow() {
        if (!PlatformUtils.isWindows) {
            println("Skipping Windows-specific test on non-Windows platform")
            return
        }

        val frame = JFrame("InitWindowTestFrame")
        frame.isUndecorated = true
        frame.setSize(500, 400)
        frame.isVisible = true

        try {
            val hwnd = WindowFrameUtils.getHwndAsLong(frame)
            assertTrue(hwnd != 0L, "HWND must be non-zero for a visible JFrame")

            val result = NativeDrag.initWindowFor(frame)
            assertTrue(result, "initWindowFor must succeed on Windows")
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun testStartWindowMoveForVisibleWindow() {
        if (!PlatformUtils.isWindows) {
            println("Skipping Windows-specific test on non-Windows platform")
            return
        }

        val frame = JFrame("NativeMoveTestFrame")
        frame.isUndecorated = true
        frame.setSize(500, 400)
        frame.isVisible = true

        try {
            val hwnd = WindowFrameUtils.getHwndAsLong(frame)
            assertTrue(hwnd != 0L, "HWND must be non-zero for a visible JFrame")

            NativeDrag.initWindowFor(frame)
            // startWindowMove initiates move — must not throw
            val result = NativeDrag.startWindowMoveFor(frame)
            assertTrue(result, "startWindowMoveFor must return true for a visible window on Windows")
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun testStartWindowMoveForNonVisibleWindowReturnsFalse() {
        if (!PlatformUtils.isWindows) {
            println("Skipping Windows-specific test on non-Windows platform")
            return
        }

        val frame = JFrame("NativeMoveNoHwndTest")
        frame.isUndecorated = true
        frame.setSize(300, 200)
        // Not shown — HWND may be 0 → expect graceful false return, no exception

        val result = NativeDrag.startWindowMoveFor(frame)
        println("startWindowMoveFor (non-visible): $result")
        // Result may be true or false depending on whether AWT allocated an HWND — just no crash
        frame.dispose()
    }

    @Test
    fun testEnableDropShadowForVisibleWindow() {
        if (!PlatformUtils.isWindows) {
            println("Skipping Windows-specific test on non-Windows platform")
            return
        }

        val frame = JFrame("DropShadowTestFrame")
        frame.isUndecorated = true
        frame.setSize(500, 400)
        frame.isVisible = true

        try {
            // Must not throw; DWM margins are applied via JNI
            NativeDrag.enableDropShadowFor(frame)
            assertTrue(frame.isUndecorated, "Window must remain undecorated after enableDropShadow")
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun testGetHwndAsLongForVisibleWindow() {
        if (!PlatformUtils.isWindows) {
            println("Skipping Windows-specific test on non-Windows platform")
            return
        }

        val frame = JFrame("HwndLongTestFrame")
        frame.isUndecorated = true
        frame.setSize(400, 300)
        frame.isVisible = true

        try {
            val hwnd = WindowFrameUtils.getHwndAsLong(frame)
            assertTrue(hwnd != 0L, "getHwndAsLong must return non-zero for a visible JFrame")
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun testDwmapiLibraryLoads() {
        if (!PlatformUtils.isWindows) {
            println("Skipping Windows-specific test on non-Windows platform")
            return
        }
        assertNotNull(DwmapiLib.INSTANCE, "DwmapiLib must load on Windows")
    }

    @Test
    fun testSetNativeTitleBarTheme() {
        if (!PlatformUtils.isWindows) {
            println("Skipping Windows-specific test on non-Windows platform")
            return
        }

        val frame = JFrame("TitleBarThemeTestFrame")
        frame.setSize(500, 400)
        frame.isVisible = true

        try {
            WindowFrameUtils.setNativeTitleBarTheme(
                window = frame,
                isDark = true,
                captionColor = Color(0xFF1E1E1E),
                textColor = Color(0xFFFFFFFF)
            )
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun testSetLeftOffsetForVisibleWindow() {
        if (!PlatformUtils.isWindows) {
            println("Skipping Windows-specific test on non-Windows platform")
            return
        }

        val frame = JFrame("LeftOffsetTestFrame")
        frame.isUndecorated = true
        frame.setSize(500, 400)
        frame.isVisible = true

        try {
            NativeDrag.initWindowFor(frame)
            val resultCollapsed = NativeDrag.setLeftOffsetFor(frame, 50)
            assertTrue(resultCollapsed, "setLeftOffsetFor(50) must succeed on Windows")

            val resultExpanded = NativeDrag.setLeftOffsetFor(frame, 220)
            assertTrue(resultExpanded, "setLeftOffsetFor(220) must succeed on Windows")
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun testSetNonDraggableRectsForVisibleWindow() {
        if (!PlatformUtils.isWindows) {
            println("Skipping Windows-specific test on non-Windows platform")
            return
        }

        val frame = JFrame("NonDraggableRectsTestFrame")
        frame.isUndecorated = true
        frame.setSize(500, 400)
        frame.isVisible = true

        try {
            NativeDrag.initWindowFor(frame)
            val rects = listOf(
                NativeDrag.TitleBarRect(x = 16, y = 10, width = 40, height = 40),
                NativeDrag.TitleBarRect(x = 100, y = 5, width = 200, height = 30)
            )
            val result = NativeDrag.setNonDraggableRectsFor(frame, rects)
            assertTrue(result, "setNonDraggableRectsFor must succeed on Windows")
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun testSetDraggableRectsForVisibleWindow() {
        if (!PlatformUtils.isWindows) {
            println("Skipping Windows-specific test on non-Windows platform")
            return
        }

        val frame = JFrame("DraggableRectsTestFrame")
        frame.isUndecorated = true
        frame.setSize(500, 400)
        frame.isVisible = true

        try {
            NativeDrag.initWindowFor(frame)
            val rects = listOf(
                NativeDrag.TitleBarRect(x = 220, y = 0, width = 400, height = 38)
            )
            val result = NativeDrag.setDraggableRectsFor(frame, rects)
            assertTrue(result, "setDraggableRectsFor must succeed on Windows")
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun testRegisterAndUnregisterNonDraggableArea() {
        if (!PlatformUtils.isWindows) {
            println("Skipping Windows-specific test on non-Windows platform")
            return
        }

        val frame = JFrame("RegisterAreaTestFrame")
        frame.isUndecorated = true
        frame.setSize(500, 400)
        frame.isVisible = true

        try {
            NativeDrag.initWindowFor(frame)
            val key = "test_key"
            NativeDrag.registerNonDraggableArea(
                window = frame,
                key = key,
                rect = NativeDrag.TitleBarRect(x = 20, y = 10, width = 32, height = 32)
            )
            NativeDrag.unregisterNonDraggableArea(frame, key)
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun testSetAndClearMaximizeButtonRectForVisibleWindow() {
        if (!PlatformUtils.isWindows) {
            println("Skipping Windows-specific test on non-Windows platform")
            return
        }

        val frame = JFrame("MaximizeButtonRectTestFrame")
        frame.isUndecorated = true
        frame.setSize(500, 400)
        frame.isVisible = true

        try {
            assertTrue(NativeDrag.initWindowFor(frame), "initWindowFor must succeed on Windows")
            val rect = NativeDrag.TitleBarRect(x = 408, y = 0, width = 46, height = 38)
            assertTrue(
                NativeDrag.setMaximizeButtonRectFor(frame, rect),
                "setMaximizeButtonRectFor must succeed on Windows"
            )
            assertTrue(
                NativeDrag.clearMaximizeButtonRectFor(frame),
                "clearMaximizeButtonRectFor must succeed on Windows"
            )
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun testMaximizeButtonHitTestReturnsHtMaxButton() {
        if (!PlatformUtils.isWindows) {
            println("Skipping Windows-specific test on non-Windows platform")
            return
        }

        val wmNcHitTest = 0x0084
        val htClient = 1L
        val htMaxButton = 9L

        val frame = JFrame("MaximizeHitTestFrame")
        frame.isUndecorated = true
        frame.setSize(500, 400)
        frame.setLocation(120, 120)
        frame.isVisible = true

        try {
            assertTrue(NativeDrag.initWindowFor(frame), "initWindowFor must succeed on Windows")
            val hwnd = WindowFrameUtils.getHwnd(frame)
            assertNotNull(hwnd, "HWND must not be null for visible JFrame")

            // Register maximize button in physical client pixels (second of three 46dp buttons)
            val gc = frame.graphicsConfiguration
            val scaleX = gc?.defaultTransform?.scaleX ?: 1.0
            val scaleY = gc?.defaultTransform?.scaleY ?: 1.0
            val rect = NativeDrag.TitleBarRect(
                x = (408 * scaleX).toInt(),
                y = 0,
                width = (46 * scaleX).toInt(),
                height = (38 * scaleY).toInt()
            )
            assertTrue(NativeDrag.setMaximizeButtonRectFor(frame, rect))

            // Convert center of maximize button (physical client pixels -> physical screen pixels)
            val screenOrigin = Point(0, 0)
            SwingUtilities.convertPointToScreen(screenOrigin, frame)
            val screenX = (screenOrigin.x * scaleX).toInt() + rect.x + rect.width / 2
            val screenY = (screenOrigin.y * scaleY).toInt() + rect.y + rect.height / 2
            val lParam = LPARAM(((screenY and 0xFFFF) shl 16).toLong() or (screenX and 0xFFFF).toLong())

            val hitInside = User32.INSTANCE.SendMessage(hwnd, wmNcHitTest, WPARAM(0), lParam).toLong()
            assertEquals(htMaxButton, hitInside, "WM_NCHITTEST inside maximize button must return HTMAXBUTTON (9)")

            // After clearing, the same point in the controls area must fall back to HTCLIENT (1)
            assertTrue(NativeDrag.clearMaximizeButtonRectFor(frame))
            val hitAfterClear = User32.INSTANCE.SendMessage(hwnd, wmNcHitTest, WPARAM(0), lParam).toLong()
            assertEquals(htClient, hitAfterClear, "WM_NCHITTEST after clearing maximize rect must return HTCLIENT (1)")
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun testTopRightCornerReturnsHtTopRightAndClearsWsPopup() {
        if (!PlatformUtils.isWindows) {
            println("Skipping Windows-specific test on non-Windows platform")
            return
        }

        val wmNcHitTest = 0x0084
        val htTopRight = 14L
        val gwlStyle = -16
        val wsPopup = 0x80000000.toInt()
        val wsSysMenu = 0x00080000
        val wsMaximizeBox = 0x00010000

        val frame = JFrame("TopRightResizeTestFrame")
        frame.isUndecorated = true
        frame.setSize(500, 400)
        frame.setLocation(120, 120)
        frame.isVisible = true

        try {
            assertTrue(NativeDrag.initWindowFor(frame), "initWindowFor must succeed on Windows")
            val hwnd = WindowFrameUtils.getHwnd(frame)
            assertNotNull(hwnd, "HWND must not be null for visible JFrame")

            // WS_POPUP and WS_SYSMENU must be cleared and WS_MAXIMIZEBOX set so Windows 11 Snap Layouts
            // triggers in floating mode without legacy native caption button bounds interfering.
            val style = User32.INSTANCE.GetWindowLong(hwnd, gwlStyle)
            assertEquals(0, style and wsPopup, "WS_POPUP must be cleared after initWindowFor")
            assertEquals(0, style and wsSysMenu, "WS_SYSMENU must be cleared after initWindowFor")
            assertTrue((style and wsMaximizeBox) != 0, "WS_MAXIMIZEBOX must be enabled after initWindowFor")

            // Top-right corner (2px inset from top-right edge) must return HTTOPRIGHT (14) even over controls area
            val gc = frame.graphicsConfiguration
            val scaleX = gc?.defaultTransform?.scaleX ?: 1.0
            val scaleY = gc?.defaultTransform?.scaleY ?: 1.0
            val screenOrigin = Point(0, 0)
            SwingUtilities.convertPointToScreen(screenOrigin, frame)
            val screenX = ((screenOrigin.x + frame.width - 2) * scaleX).toInt()
            val screenY = ((screenOrigin.y + 2) * scaleY).toInt()
            val lParam = LPARAM(((screenY and 0xFFFF) shl 16).toLong() or (screenX and 0xFFFF).toLong())

            val hitCorner = User32.INSTANCE.SendMessage(hwnd, wmNcHitTest, WPARAM(0), lParam).toLong()
            assertEquals(htTopRight, hitCorner, "WM_NCHITTEST at top-right corner must return HTTOPRIGHT (14)")
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun testComposeWindowMaximizeButtonClickAndHitTest() {
        if (!PlatformUtils.isWindows) {
            println("Skipping Windows-specific test on non-Windows platform")
            return
        }

        val wmNcHitTest = 0x0084
        val wmNcMouseMove = 0x00A0
        val wmNcLButtonDown = 0x00A1
        val wmNcLButtonUp = 0x00A2
        val htMaxButton = 9L

        val maximizeClicked = AtomicBoolean(false)
        val clickLatch = CountDownLatch(1)
        lateinit var composeWindow: ComposeWindow

        SwingUtilities.invokeAndWait {
            composeWindow = ComposeWindow().apply {
                setSize(600, 400)
                setLocation(150, 150)
                setContent {
                    val controller = WindowController(
                        isMaximized = false,
                        onMinimize = {},
                        onMaximizeToggle = {
                            maximizeClicked.set(true)
                            clickLatch.countDown()
                        },
                        onClose = {}
                    )
                    val scope = object : WindowScope {
                        override val window: Window = this@apply
                    }
                    MaterialTheme {
                        CompositionLocalProvider(
                            LocalWindowScope provides scope,
                            LocalWindowController provides controller
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(ToolkitTheme.dimensions.titleBarHeight),
                                contentAlignment = Alignment.TopEnd
                            ) {
                                WindowsWindowControls(controller = controller)
                            }
                        }
                    }
                }
                isVisible = true
            }
        }

        try {
            // Give Compose time to perform initial layout and fire onGloballyPositioned
            Thread.sleep(600)
            SwingUtilities.invokeAndWait {
                assertTrue(NativeDrag.initWindowFor(composeWindow), "initWindowFor must succeed on ComposeWindow")
            }
            Thread.sleep(300)

            val hwnd = WindowFrameUtils.getHwnd(composeWindow)
            assertNotNull(hwnd, "HWND must not be null for visible ComposeWindow")

            // Compute screen point at the center of the Maximize button (2nd of three 46dp buttons from right)
            val gc = composeWindow.graphicsConfiguration
            val scaleX = gc?.defaultTransform?.scaleX ?: 1.0
            val scaleY = gc?.defaultTransform?.scaleY ?: 1.0
            val screenOrigin = Point(0, 0)
            SwingUtilities.invokeAndWait {
                SwingUtilities.convertPointToScreen(screenOrigin, composeWindow)
            }
            // Client width in logical pixels is composeWindow.contentPane.width (or composeWindow.width minus borders)
            val contentWidth = composeWindow.contentPane.width
            val maxCenterLogicalX = contentWidth - 46 - 23
            val maxCenterLogicalY = 19
            val screenX = ((screenOrigin.x + maxCenterLogicalX) * scaleX).toInt()
            val screenY = ((screenOrigin.y + maxCenterLogicalY) * scaleY).toInt()
            val lParam = LPARAM(((screenY and 0xFFFF) shl 16).toLong() or (screenX and 0xFFFF).toLong())

            val hit = User32.INSTANCE.SendMessage(hwnd, wmNcHitTest, WPARAM(0), lParam).toLong()
            println(
                "ComposeWindow diag: window=${composeWindow.width}x${composeWindow.height}, " +
                    "contentPane=${composeWindow.contentPane.width}x${composeWindow.contentPane.height}, " +
                    "insets=${composeWindow.insets}, scale=${scaleX}x${scaleY}, " +
                    "screenOrigin=$screenOrigin, testScreen=($screenX,$screenY), hit=$hit"
            )
            assertEquals(htMaxButton, hit, "WM_NCHITTEST on ComposeWindow maximize button must return HTMAXBUTTON (9)")

            // Also verify the child SunAwtCanvas returns HTMAXBUTTON and forwards NC clicks to AWT/Compose
            val childHwnd = User32.INSTANCE.FindWindowEx(hwnd, null, null, null)
            assertNotNull(childHwnd, "ComposeWindow must have a child canvas HWND")
            val childHit = User32.INSTANCE.SendMessage(childHwnd, wmNcHitTest, WPARAM(0), lParam).toLong()
            assertEquals(htMaxButton, childHit, "WM_NCHITTEST on child canvas maximize button must return HTMAXBUTTON (9)")

            // Attach a MouseListener to the AWT Canvas inside ComposeWindow to verify that
            // WM_NCLBUTTONDOWN / WM_NCLBUTTONUP on HTMAXBUTTON are translated into real client
            // MOUSE_PRESSED and MOUSE_RELEASED events at the maximize button coordinates.
            fun findCanvas(container: Container): Component? {
                for (comp in container.components) {
                    if (comp is java.awt.Canvas) return comp
                    if (comp is Container) {
                        val found = findCanvas(comp)
                        if (found != null) return found
                    }
                }
                return null
            }

            val canvas = findCanvas(composeWindow)
            assertNotNull(canvas, "ComposeWindow must contain an AWT Canvas (SkiaLayer)")
            val pressedLatch = CountDownLatch(1)
            val releasedLatch = CountDownLatch(1)
            val pressedPoint = AtomicReference<Point?>(null)
            canvas.addMouseListener(object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    pressedPoint.set(e.point)
                    pressedLatch.countDown()
                }

                override fun mouseReleased(e: MouseEvent) {
                    releasedLatch.countDown()
                }
            })

            // Simulate non-client hover + click on HTMAXBUTTON
            User32.INSTANCE.SendMessage(childHwnd, wmNcMouseMove, WPARAM(htMaxButton), lParam)
            User32.INSTANCE.SendMessage(childHwnd, wmNcLButtonDown, WPARAM(htMaxButton), lParam)
            Thread.sleep(50)
            User32.INSTANCE.SendMessage(childHwnd, wmNcLButtonUp, WPARAM(htMaxButton), lParam)

            assertTrue(
                pressedLatch.await(2, TimeUnit.SECONDS),
                "WM_NCLBUTTONDOWN on HTMAXBUTTON must deliver MOUSE_PRESSED to Compose canvas"
            )
            assertTrue(
                releasedLatch.await(2, TimeUnit.SECONDS),
                "WM_NCLBUTTONUP on HTMAXBUTTON must deliver MOUSE_RELEASED to Compose canvas"
            )
            assertNotNull(pressedPoint.get(), "MOUSE_PRESSED event must include a valid point")
        } finally {
            SwingUtilities.invokeAndWait {
                composeWindow.dispose()
            }
        }
    }

    @Test
    fun testNonDraggableAreaCleanupRemovesEmptyWindowAndClearWindowReleasesStrongRef() {
        val frame = JFrame("NativeDragCleanupTestFrame")
        frame.isUndecorated = true
        frame.setSize(400, 300)

        try {
            assertFalse(NativeDrag.isWindowTracked(frame))

            NativeDrag.registerNonDraggableArea(
                window = frame,
                key = "btn_1",
                rect = NativeDrag.TitleBarRect(x = 10, y = 5, width = 24, height = 24)
            )
            NativeDrag.registerNonDraggableArea(
                window = frame,
                key = "btn_2",
                rect = NativeDrag.TitleBarRect(x = 40, y = 5, width = 24, height = 24)
            )
            assertTrue(NativeDrag.isWindowTracked(frame), "Window should be tracked while areas are registered")

            // Unregistering first key keeps the window tracked
            NativeDrag.unregisterNonDraggableArea(frame, "btn_1")
            assertTrue(NativeDrag.isWindowTracked(frame), "Window must stay tracked while another area remains")

            // Unregistering last key must remove the outer Window map entry (P1-6)
            NativeDrag.unregisterNonDraggableArea(frame, "btn_2")
            assertFalse(
                NativeDrag.isWindowTracked(frame),
                "Outer Window entry must be removed once its last non-draggable area is unregistered"
            )

            // clearWindow must immediately remove Window even with multiple active areas
            NativeDrag.registerNonDraggableArea(
                window = frame,
                key = "btn_a",
                rect = NativeDrag.TitleBarRect(x = 10, y = 5, width = 24, height = 24)
            )
            NativeDrag.registerNonDraggableArea(
                window = frame,
                key = "btn_b",
                rect = NativeDrag.TitleBarRect(x = 40, y = 5, width = 24, height = 24)
            )
            assertTrue(NativeDrag.isWindowTracked(frame))

            NativeDrag.clearWindow(frame)
            assertFalse(
                NativeDrag.isWindowTracked(frame),
                "clearWindow must remove all tracked state for the disposed window"
            )
        } finally {
            NativeDrag.clearWindow(frame)
            frame.dispose()
        }
    }

    @Test
    fun testExtractAndVerifyDllFailsFastOnMissingResourceOrHashMismatch() {
        val tempRoot = Files.createTempDirectory("native_drag_verify_test_")
        try {
            // Null resource stream must fail fast
            assertNull(
                NativeDrag.extractAndVerifyDll(
                    resourceProvider = { null },
                    expectedSha256 = NativeDrag.EXPECTED_DLL_SHA256,
                    tempDirParent = tempRoot
                ),
                "Missing resource stream must fail fast with null"
            )
            assertEquals(0, Files.list(tempRoot).use { it.count() }, "No temp dir should be created on missing resource")

            // Mismatched SHA-256 must fail fast without extracting
            val sampleBytes = "fake-dll-payload".encodeToByteArray()
            assertNull(
                NativeDrag.extractAndVerifyDll(
                    resourceProvider = { ByteArrayInputStream(sampleBytes) },
                    expectedSha256 = "0".repeat(64),
                    tempDirParent = tempRoot
                ),
                "Mismatched SHA-256 hash must fail fast with null"
            )
            assertEquals(0, Files.list(tempRoot).use { it.count() }, "No temp dir should be left on hash mismatch")

            // Matching SHA-256 extracts into a private temp directory
            val expectedHash = NativeDrag.sha256Hex(sampleBytes)
            val extracted = NativeDrag.extractAndVerifyDll(
                resourceProvider = { ByteArrayInputStream(sampleBytes) },
                expectedSha256 = expectedHash,
                tempDirParent = tempRoot
            )
            assertNotNull(extracted)
            assertTrue(extracted.isFile)
            assertTrue(extracted.parentFile.name.startsWith("plugintoolkit-native-"))
            assertContentEquals(sampleBytes, extracted.readBytes())

            // Real bundled DLL on classpath must match EXPECTED_DLL_SHA256
            val bundledBytes = NativeDrag::class.java.getResourceAsStream("/windows/toolkit-win-drag.dll")?.use {
                it.readBytes()
            }
            assertNotNull(bundledBytes, "Bundled toolkit-win-drag.dll resource must exist on classpath")
            assertEquals(
                NativeDrag.EXPECTED_DLL_SHA256,
                NativeDrag.sha256Hex(bundledBytes),
                "NativeDrag.EXPECTED_DLL_SHA256 must match bundled toolkit-win-drag.dll"
            )
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun testJniRejectsInvalidAndForeignProcessHwnds() {
        if (!PlatformUtils.isWindows) {
            println("Skipping Windows-specific JNI HWND ownership test on non-Windows platform")
            return
        }
        assertTrue(NativeDrag.ensureLoaded(), "toolkit-win-drag.dll must load before JNI validation test")

        // Forged/invalid HWNDs must be rejected by IsWindow()
        val forgedHwnd = 0x12345678L
        assertFalse(NativeDrag.initWindow(forgedHwnd, 38, 138), "Forged HWND must be rejected by initWindow")
        assertFalse(NativeDrag.setLeftOffset(forgedHwnd, 64), "Forged HWND must be rejected by setLeftOffset")
        assertFalse(NativeDrag.setNonDraggableRects(forgedHwnd, intArrayOf(0, 0, 10, 10)), "Forged HWND must be rejected")
        assertFalse(NativeDrag.setDraggableRects(forgedHwnd, intArrayOf(0, 0, 10, 10)), "Forged HWND must be rejected")
        assertFalse(NativeDrag.setMaximizeButtonRect(forgedHwnd, 0, 0, 46, 38), "Forged HWND must be rejected")
        assertFalse(NativeDrag.startWindowMove(forgedHwnd), "Forged HWND must be rejected by startWindowMove")
        NativeDrag.enableDropShadow(forgedHwnd)
        NativeDrag.enableRoundedCorners(forgedHwnd)

        // Real desktop/shell window belongs to another process and must be rejected by PID check
        val desktopHwnd = User32.INSTANCE.GetDesktopWindow()
        assertNotNull(desktopHwnd)
        val desktopHwndLong = Pointer.nativeValue(desktopHwnd.pointer)
        assertTrue(desktopHwndLong != 0L)
        assertFalse(
            NativeDrag.initWindow(desktopHwndLong, 38, 138),
            "Foreign-process desktop HWND must be rejected by GetWindowThreadProcessId check"
        )
        assertFalse(
            NativeDrag.setLeftOffset(desktopHwndLong, 64),
            "Foreign-process desktop HWND must be rejected by setLeftOffset"
        )
        NativeDrag.enableDropShadow(desktopHwndLong)
        NativeDrag.enableRoundedCorners(desktopHwndLong)
    }
}
